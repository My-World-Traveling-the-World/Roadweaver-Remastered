/* 文件职责：为道路施工和装饰查询区块结构占地，管理预加载、走廊标记与失效。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;


/**
 * 生成线程同步等待区块可能与自身形成循环等待。这里只读已有区块，
 * 缺失时异步补录，期间沿用规划快照中已确认的模板占地。
 */
public final class WorldgenAvoidance {
    public static boolean shouldAvoid(WorldGenLevel world, BlockPos pos) {
        return shouldAvoidConstruction(world, pos, null);
    }

    /** 施工保留端点归属，装饰传空道路，按全部建筑的实际占地避让。 */
    public static boolean shouldAvoidConstruction(WorldGenLevel world, BlockPos pos, RoadData road) {
        if (!ConfigService.routeSettings().structureAvoidanceEnabled() || world == null || pos == null) return false;
        ServerLevel level = world.getLevel();
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return false;

        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        long key = ChunkPos.asLong(cx, cz);
        ChunkEntry entry = StructureAvoidanceCache.CHUNK_BBOX_CACHE.get(key);

        if (entry == null || !entry.ready) {
            ChunkEntry resolved = resolveWorldgenEntry(world, cx, cz);
            if (resolved == null) {
                StructureAvoidanceService.requestMainThreadPreload(level, cx, cz, key);
                entry = StructureAvoidanceCache.CHUNK_BBOX_CACHE.get(key);
            } else {
                entry = StructureAvoidanceService.mergeConstructionBoxes(key, resolved.boxes);
            }
        }
        return intersectsPrepared(entry, world, pos, road, false);
    }

    public static boolean shouldAvoidAny(WorldGenLevel world, Iterable<BlockPos> positions) {
        for (BlockPos pos : positions) {
            if (shouldAvoid(world, pos)) {
                return true;
            }
        }
        return false;
    }

    /** 全路隧道准入只查结构快照，不触发区块加载。 */
    public static boolean shouldAvoidPrepared(WorldGenLevel world, BlockPos pos, RoadData road) {
        if (!ConfigService.routeSettings().structureAvoidanceEnabled() || world == null || pos == null) return false;
        ChunkEntry entry = StructureAvoidanceCache.CHUNK_BBOX_CACHE.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
        return intersectsPrepared(entry, world, pos, road, false);
    }

    /** 精确施工体积按所属端点查询，不叠加旧的垂直结构安全带。 */
    public static boolean shouldAvoidPreparedExact(WorldGenLevel world, BlockPos pos, RoadData road) {
        if (!ConfigService.routeSettings().structureAvoidanceEnabled() || world == null || pos == null) return false;
        ChunkEntry entry = StructureAvoidanceCache.CHUNK_BBOX_CACHE.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
        return intersectsPrepared(entry, world, pos, road, true);
    }

    /** 村口仅放行空地和可清理覆盖物。既有村道、墙体和屋檐都按实际模板位置保留。 */
    private static boolean intersectsPrepared(ChunkEntry entry, WorldGenLevel world, BlockPos pos,
                                              RoadData road, boolean exact) {
        int minY = exact ? pos.getY() : pos.getY() - StructureAvoidanceService.CONSTRUCTION_BELOW;
        int maxY = exact ? pos.getY() : pos.getY() + StructureAvoidanceService.CONSTRUCTION_ABOVE;
        if (entry == null || !entry.ready) {
            return road != null && verifiedInSnapshot(world, pos, road, minY, maxY);
        }
        Set<StructureOwnerKey> endpointOwners = EndpointOwnerResolver.endpointOwnersForRoad(world.getLevel(), road);
        for (OwnedStructureBox owned : entry.boxes) {
            if (endpointOwners.contains(owned.owner())) {
                if (StructureAvoidanceService.isVillageStructure(owned.owner().structureId())
                        && owned.intersectsSolid(pos.getX(), pos.getZ(), minY, maxY)) return true;
            } else if (StructureAvoidanceService.intersectsConstructionBand(
                    owned, pos.getX(), pos.getZ(), minY, maxY)) return true;
        }
        // 当前块只拿到部分结构或被标记为空时，仍保留规划期已确认的模板体素。
        return road != null && verifiedInSnapshot(world, pos, road, minY, maxY);
    }

    /** 只有已解码模板体素才算确认建筑；回落盒需进一步解析，不能直接制造施工缺口。 */
    public static boolean isVerifiedPreparedStructureBlock(WorldGenLevel world,
                                                            BlockPos pos,
                                                            RoadData road) {
        if (world == null || pos == null || road == null
                || !ConfigService.routeSettings().structureAvoidanceEnabled()) return false;
        return verifiedInSnapshot(world, pos, road, pos.getY(), pos.getY());
    }

    private static boolean verifiedInSnapshot(WorldGenLevel world, BlockPos pos, RoadData road, int minY, int maxY) {
        PlanningSnapshot snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(StructureAvoidanceService.routeKey(world.getLevel(), road));
        if (snapshot == null || snapshot == PlanningSnapshot.EMPTY) return false;
        return isVerifiedBuilding(snapshot.findConstructionCollision(pos.getX(), pos.getZ(), minY, maxY, minY));
    }

    static boolean isVerifiedBuilding(OwnedStructureBox owned) {
        return owned != null && "template-blocks".equals(owned.occupancyKind());
    }

    public static void invalidate(ServerLevel level, int cx, int cz) {
        if (level == null) return;
        StructureAvoidanceCache.CHUNK_BBOX_CACHE.remove(ChunkPos.asLong(cx, cz));
    }

    public static void clearAll() {
        StructureAvoidanceCache.RUNTIME_CORRIDORS.cancelAll();
        StructureAvoidanceCache.CHUNK_BBOX_CACHE.clear();
        StructureAvoidanceCache.PLANNING_SNAPSHOTS.clear();
        StructureAvoidanceCache.ROUTE_ENDPOINT_OWNERS.clear();
        // 与起点成功入库共用临界区，先摘除旧请求，再在锁外通知等待者，避免回调把旧结果写入新世界。
        List<CompletableFuture<List<OwnedStructureBox>>> pending;
        synchronized (StructureAvoidanceCache.IN_FLIGHT_STARTS) {
            pending = List.copyOf(StructureAvoidanceCache.IN_FLIGHT_STARTS.values());
            StructureAvoidanceCache.IN_FLIGHT_STARTS.clear();
            StructureAvoidanceCache.PREPARED_START_BOXES.clear();
            StructureAvoidanceCache.STARTUP_PINNED_START_BOXES.clear();
            StructureAvoidanceCache.PREPARED_START_ORDER.clear();
        }
        pending.forEach(future -> future.cancel(true));
        StructureAvoidanceCache.OBSTACLE_TILE_CANDIDATES.clear();
        StructureAvoidanceCache.PLANNING_SNAPSHOT_ORDER.clear();
        StructureAvoidanceCache.OBSTACLE_TILE_ORDER.clear();
        StructureAvoidanceCache.IN_FLIGHT_CHUNK_REQUESTS.values().forEach(f -> f.cancel(true));
        StructureAvoidanceCache.IN_FLIGHT_CHUNK_REQUESTS.clear();
        StructureAvoidanceCache.IN_FLIGHT_RUNTIME_PRELOADS.values().forEach(f -> f.cancel(true));
        StructureAvoidanceCache.IN_FLIGHT_RUNTIME_PRELOADS.clear();
        StructureAvoidanceCache.IN_FLIGHT_ROUTE_CORRIDORS.values().forEach(f -> f.cancel(true));
        StructureAvoidanceCache.IN_FLIGHT_ROUTE_CORRIDORS.clear();
        ExecutorService nativeExecutor = StructureAvoidanceCache.NATIVE_DIRECT_EXECUTOR.getAndSet(null);
        if (nativeExecutor != null) nativeExecutor.shutdownNow();
        StructureAvoidanceCache.UNSUPPORTED_PIECE_CLASSES.clear();
        StructureAvoidanceCache.BIOME_INTERSECTIONS.clear();
        StructureAvoidanceDiagnostics.PENDING_REQUESTS.set(0L);
        StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.remove();
        StructureAvoidanceCache.STRUCTURE_SELECTION_RANDOM.remove();
        PieceOccupancy.clearResolveDiagnostics();
    }

    public static void discardPlanningSnapshot(ServerLevel level, StructureConnection connection) {
        if (level == null || connection == null) return;
        RouteKey key = StructureAvoidanceService.routeKey(level, connection);
        StructureAvoidanceCache.PLANNING_SNAPSHOTS.remove(key);
        StructureAvoidanceCache.PLANNING_SNAPSHOT_ORDER.remove(key);
        StructureAvoidanceCache.ROUTE_ENDPOINT_OWNERS.remove(key);
        CompletableFuture<Void> inFlight = StructureAvoidanceCache.IN_FLIGHT_ROUTE_CORRIDORS.remove(key);
        if (inFlight != null) inFlight.cancel(true);
    }

    public static void prepareConstructionChunk(WorldGenLevel world, ChunkPos chunkPos) {
        if (world == null || chunkPos == null || !ConfigService.routeSettings().structureAvoidanceEnabled()) return;
        if (!Level.OVERWORLD.equals(world.getLevel().dimension())) return;
        ChunkEntry resolved = resolveWorldgenEntry(world, chunkPos.x, chunkPos.z);
        if (resolved == null) return;
        StructureAvoidanceService.mergeConstructionBoxes(chunkPos.toLong(), resolved.boxes);
    }

    /** 登记已准备的道路走廊，供施工阶段复用保护证据。 */
    public static void markRoadCorridorPrepared(List<RoadSegmentPlacement> segments) {
        if (segments == null) return;
        synchronized (StructureAvoidanceCache.CHUNK_BBOX_CACHE) {
            for (RoadSegmentPlacement segment : segments) {
                if (segment == null) continue;
                markPrepared(segment.middlePos());
                if (segment.positions() != null) for (BlockPos pos : segment.positions()) markPrepared(pos);
            }
        }
    }

    static void markPrepared(BlockPos pos) {
        if (pos == null) return;
        long key = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
        ChunkEntry existing = StructureAvoidanceCache.CHUNK_BBOX_CACHE.get(key);
        if (existing == null || !existing.ready) {
            StructureAvoidanceCache.CHUNK_BBOX_CACHE.put(key, new ChunkEntry(Collections.emptySet(), true));
        }
    }

    /** 仅读取当前生成区域已暴露区块，不为保护检查请求新区块。 */
    static ChunkEntry resolveWorldgenEntry(WorldGenLevel world, int cx, int cz) {
        try {
            if (!(world.getLevel() instanceof ServerLevel level)) return null;
            // 此入口可在C2ME生成线程执行，跨线程getChunk即使禁止生成也可能等待自身依赖而死锁。

            ChunkAccess chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) return null;
            Set<OwnedStructureBox> boxes = new HashSet<>();
            Set<ManualStartReference> collectedStarts = new HashSet<>();
            Map<Long, ChunkAccess> startChunks = new HashMap<>();
            long currentChunk = chunk.getPos().toLong();
            startChunks.put(currentChunk, chunk);
            for (Map.Entry<Structure, StructureStart> start : chunk.getAllStarts().entrySet()) {
                collectedStarts.add(new ManualStartReference(start.getKey(), currentChunk));
                collectPieces(level, EndpointOwnerResolver.levelOwner(level, start.getKey(), currentChunk),
                        start.getValue(), boxes);
                StructureAvoidanceDiagnostics.WORLDGEN_START_COLLECTIONS.incrementAndGet();
            }
            for (Map.Entry<Structure, LongSet> reference : chunk.getAllReferences().entrySet()) {
                for (long startChunkLong : reference.getValue()) {
                    // 原版引用表也包含本块起点；模板占地按实例比较，不能依赖结果 HashSet 去重。
                    if (!collectedStarts.add(new ManualStartReference(reference.getKey(), startChunkLong))) {
                        StructureAvoidanceDiagnostics.WORLDGEN_DUPLICATE_START_REFERENCES.incrementAndGet();
                        continue;
                    }
                    ChunkAccess startChunk = startChunks.get(startChunkLong);
                    if (startChunk == null) {
                        ChunkPos startPos = new ChunkPos(startChunkLong);
                        startChunk = level.getChunkSource().getChunkNow(startPos.x, startPos.z);
                        if (startChunk == null) return null;
                        startChunks.put(startChunkLong, startChunk);
                    }
                    collectPieces(level, EndpointOwnerResolver.levelOwner(level, reference.getKey(), startChunkLong),
                            startChunk.getStartForStructure(reference.getKey()), boxes);
                    StructureAvoidanceDiagnostics.WORLDGEN_START_COLLECTIONS.incrementAndGet();
                }
            }
            return new ChunkEntry(Set.copyOf(boxes), true);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    static void collectPieces(ServerLevel level,
                                      StructureOwnerKey owner,
                                      StructureStart start,
                                      Collection<OwnedStructureBox> boxes) {
        if (start == null || !start.isValid()) return;
        for (StructurePiece piece : start.getPieces()) {
            boxes.add(new OwnedStructureBox(owner, piece.getBoundingBox(), PieceOccupancy.forPiece(level, piece)));
        }
    }
}
