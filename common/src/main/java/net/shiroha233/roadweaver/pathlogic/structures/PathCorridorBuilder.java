/* 文件职责：枚举弦线和实际路线覆盖的结构起点，供避让快照解析。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.search.StructurePredictor;
import net.shiroha233.roadweaver.search.StructurePredictor.AvoidanceStructureCandidate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 弦线用于首次规划，实际路线按折线覆盖的区块扩展走廊，补齐绕行段的结构候选。
 * 两者共用预测瓦片，按结构起始区块和结构集去重，定位点偏移不会改变起点身份。
 */
public final class PathCorridorBuilder {
    private static final List<List<ChunkPos>> CORRIDOR_OFFSETS = corridorOffsets();

    static Map<RouteKey, PathCorridorPlan> buildPathCorridors(
            ServerLevel level,
            Map<StructureConnection, List<BlockPos>> paths,
            boolean onlyUncoveredChunks,
            java.util.function.Consumer<PlanningSnapshot> retainSnapshot) {
        Map<RouteKey, PathCorridorPlan> result = new LinkedHashMap<>();
        for (Map.Entry<StructureConnection, List<BlockPos>> entry : paths.entrySet()) {
            StructureConnection connection = entry.getKey();
            List<BlockPos> path = entry.getValue();
            if (connection == null || path == null || path.isEmpty()) continue;

            Set<Long> pathChunks = pathChunks(path);
            if (pathChunks.isEmpty()) continue;

            RouteKey routeKey = StructureAvoidanceService.routeKey(level, connection);
            PlanningSnapshot previousSnapshot = onlyUncoveredChunks
                    ? StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(routeKey)
                    : null;
            LongSet coveredChunks = previousSnapshot == null
                    ? LongSets.emptySet()
                    : previousSnapshot.coveredCandidateChunks();
            LongSet candidateChunks = expandPathChunks(pathChunks, coveredChunks);
            boolean skipped = candidateChunks.isEmpty();
            DetailedRoadGenerationStats.recordCorridorRefresh(candidateChunks.size(), 0, skipped);
            if (skipped && retainSnapshot != null) retainSnapshot.accept(previousSnapshot);
            if (!skipped) {
                result.put(routeKey, new PathCorridorPlan(
                        connection, List.copyOf(path), Set.copyOf(pathChunks),
                        LongSets.unmodifiable(candidateChunks), previousSnapshot));
            }
        }
        return result;
    }

    /** 复验命中已覆盖走廊时直接使用持有的不可变快照，避免反复排队和切换线程。 */
    static boolean coversPath(PlanningSnapshot snapshot, List<BlockPos> path) {
        return snapshot != null && snapshot != PlanningSnapshot.EMPTY
                && !snapshot.coveredCandidateChunks().isEmpty()
                && checkCoverage(pathChunks(path), snapshot.coveredCandidateChunks(), null);
    }

    private static Set<Long> pathChunks(List<BlockPos> path) {
        LongSet chunks = new LongLinkedOpenHashSet();
        BlockPos previous = null;
        for (BlockPos point : path) {
            if (point == null) continue;
            int chunkX = point.getX() >> 4;
            int chunkZ = point.getZ() >> 4;
            if (previous == null) chunks.add(ChunkPos.asLong(chunkX, chunkZ));
            else if (chunkX != previous.getX() >> 4 || chunkZ != previous.getZ() >> 4) {
                addChunkLine(chunks, previous.getX() >> 4, previous.getZ() >> 4, chunkX, chunkZ);
            }
            previous = point;
        }
        return chunks;
    }

    /** 中间一项是完整圆盘，周围八项是从相邻区块走来时超出上一个圆盘的部分。 */
    private static List<List<ChunkPos>> corridorOffsets() {
        int reach = StructureAvoidanceService.STRUCTURE_START_REACH_CHUNKS
                + StructureAvoidanceService.PATH_CORRIDOR_MARGIN_CHUNKS;
        List<List<ChunkPos>> offsets = new ArrayList<>(9);
        for (int stepX = -1; stepX <= 1; stepX++) {
            for (int stepZ = -1; stepZ <= 1; stepZ++) {
                List<ChunkPos> added = new ArrayList<>();
                for (int dx = -reach; dx <= reach; dx++) {
                    for (int dz = -reach; dz <= reach; dz++) {
                        if (dx * dx + dz * dz > reach * reach) continue;
                        int oldX = dx + stepX;
                        int oldZ = dz + stepZ;
                        if ((stepX != 0 || stepZ != 0) && oldX * oldX + oldZ * oldZ <= reach * reach) continue;
                        added.add(new ChunkPos(dx, dz));
                    }
                }
                offsets.add(List.copyOf(added));
            }
        }
        return List.copyOf(offsets);
    }

    /** 每个圆盘都已完整检查过，跳过交集仍保留首次插入顺序。路径折返去重后若跳过了相邻块则重扫整圆。 */
    static LongSet expandPathChunks(Set<Long> pathChunks, LongSet coveredChunks) {
        LongSet candidates = new LongOpenHashSet();
        checkCoverage(pathChunks, coveredChunks, candidates);
        return candidates;
    }

    /** 只问是否覆盖时首个缺块即可返回，实际补扫才收集完整差集。 */
    private static boolean checkCoverage(Set<Long> pathChunks, LongSet coveredChunks, LongSet missing) {
        ChunkPos previous = null;
        for (long key : pathChunks) {
            ChunkPos current = new ChunkPos(key);
            int index = 4;
            if (previous != null) {
                int dx = current.x - previous.x;
                int dz = current.z - previous.z;
                if (dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1) index = (dx + 1) * 3 + dz + 1;
            }
            for (ChunkPos offset : CORRIDOR_OFFSETS.get(index)) {
                long chunk = ChunkPos.asLong(current.x + offset.x, current.z + offset.z);
                if (coveredChunks.contains(chunk)) continue;
                if (missing == null) return false;
                missing.add(chunk);
            }
            previous = current;
        }
        return missing == null || missing.isEmpty();
    }

    /**
     * 初次弦线快照已解析原生候选、已知起点和传送石的交集。
     * 点到线段距离是凸函数，四角均在已知起点走廊内，才能证明整块都已覆盖。
     * 边缘和新绕行区域继续走原来的预测与精确占地解析。
     */
    static LongSet initialCoveredChunks(StructureConnection connection, LongSet waystoneChunks) {
        var covered = new LongOpenHashSet();
        long radiusSquared = (long) StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS
                * StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        for (long key : waystoneChunks) {
            int minX = ChunkPos.getX(key) << 4;
            int minZ = ChunkPos.getZ(key) << 4;
            if (StructureAvoidanceService.distanceSquaredToSegment(minX, minZ,
                    connection.from(), connection.to()) <= radiusSquared
                    && StructureAvoidanceService.distanceSquaredToSegment(minX + 15, minZ,
                    connection.from(), connection.to()) <= radiusSquared
                    && StructureAvoidanceService.distanceSquaredToSegment(minX, minZ + 15,
                    connection.from(), connection.to()) <= radiusSquared
                    && StructureAvoidanceService.distanceSquaredToSegment(minX + 15, minZ + 15,
                    connection.from(), connection.to()) <= radiusSquared) {
                covered.add(key);
            }
        }
        return LongSets.unmodifiable(covered);
    }

    static void addChunkLine(Set<Long> chunks, int x0, int z0, int x1, int z1) {
        int dx = Math.abs(x1 - x0);
        int dz = Math.abs(z1 - z0);
        int sx = x0 < x1 ? 1 : -1;
        int sz = z0 < z1 ? 1 : -1;
        int error = dx - dz;
        int x = x0;
        int z = z0;
        while (true) {
            chunks.add(ChunkPos.asLong(x, z));
            if (x == x1 && z == z1) return;
            int doubled = error * 2;
            if (doubled > -dz) {
                error -= dz;
                x += sx;
            }
            if (doubled < dx) {
                error += dx;
                z += sz;
            }
        }
    }

    static Map<RouteKey, List<AvoidanceStructureCandidate>> predictObstacleCandidatesForCorridors(
            ServerLevel level, Map<RouteKey, PathCorridorPlan> corridors, boolean trackInitialProgress, long epoch) {
        Map<RouteKey, Set<ObstacleTileKey>> tilesByRoute = new LinkedHashMap<>();
        Set<ObstacleTileKey> requiredTiles = new LinkedHashSet<>();
        for (var entry : corridors.entrySet()) {
            var tiles = corridorTiles(level, entry.getValue().candidateChunks());
            tilesByRoute.put(entry.getKey(), tiles);
            requiredTiles.addAll(tiles);
        }
        var batch = new ObstacleTileCache.Batch(epoch);
        var batchTiles = loadTiles(level, requiredTiles, trackInitialProgress, "predicting_road_corridor_structure_tiles", batch);
        Map<RouteKey, List<AvoidanceStructureCandidate>> result = new HashMap<>();
        for (var entry : tilesByRoute.entrySet()) {
            var chunks = corridors.get(entry.getKey()).candidateChunks();
            var candidates = corridorCandidates(chunks, entry.getValue(), batchTiles);
            batch.corridorCandidates += candidates.size();
            result.put(entry.getKey(), candidates);
        }
        logCorridorScope(corridors, requiredTiles.size(), result, batch);
        return result;
    }

    /** 保留瓦片首次出现的顺序，负区块坐标向下取整。 */
    private static Set<ObstacleTileKey> corridorTiles(ServerLevel level, LongSet chunks) {
        int size = StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS;
        String dimension = level.dimension().location().toString();
        long seed = level.getSeed();
        LongSet seen = new LongOpenHashSet();
        Set<ObstacleTileKey> tiles = new LinkedHashSet<>();
        for (long chunkKey : chunks) {
            int x = Math.floorDiv(ChunkPos.getX(chunkKey), size);
            int z = Math.floorDiv(ChunkPos.getZ(chunkKey), size);
            if (seen.add(ChunkPos.asLong(x, z))) tiles.add(new ObstacleTileKey(dimension, seed, x, z));
        }
        return tiles;
    }

    private static List<AvoidanceStructureCandidate> corridorCandidates(LongSet chunks, Set<ObstacleTileKey> tiles,
            Map<ObstacleTileKey, List<AvoidanceStructureCandidate>> batchTiles) {
        Set<PredictedCandidateKey> seen = new HashSet<>();
        List<AvoidanceStructureCandidate> candidates = new ArrayList<>();
        for (ObstacleTileKey tile : tiles) {
            for (var candidate : batchTiles.get(tile)) {
                if (predictedStartInCorridor(candidate, chunks) && seen.add(predictedIdentity(candidate))) {
                    candidates.add(candidate);
                }
            }
        }
        return List.copyOf(candidates);
    }

    /** 批次持有全部瓦片，避免全局缓存淘汰早期结果后漏掉保护候选。 */
    private static Map<ObstacleTileKey, List<AvoidanceStructureCandidate>> loadTiles(ServerLevel level,
            Set<ObstacleTileKey> requiredTiles, boolean trackInitialProgress, String progressStage,
            ObstacleTileCache.Batch batch) {
        if (trackInitialProgress) SamplingTelemetry.setPlanningTilePlan(requiredTiles.size(), progressStage);
        Map<ObstacleTileKey, List<AvoidanceStructureCandidate>> batchTiles = new HashMap<>();
        for (ObstacleTileKey tile : requiredTiles) {
            batchTiles.put(tile, StructureAvoidanceCache.OBSTACLE_TILES.load(tile, batch, () -> predictTile(level, tile)));
            if (trackInitialProgress) SamplingTelemetry.recordPlanningTileDone();
        }
        return batchTiles;
    }

    private static List<AvoidanceStructureCandidate> predictTile(ServerLevel level, ObstacleTileKey tile) {
        int size = StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS;
        int minX = tile.tileX() * size;
        int minZ = tile.tileZ() * size;
        return StructurePredictor.predictAvoidanceStructuresInRect(level, minX, minZ, minX + size - 1, minZ + size - 1);
    }

    private static void logCorridorScope(Map<RouteKey, PathCorridorPlan> corridors, int predictionTiles,
            Map<RouteKey, List<AvoidanceStructureCandidate>> result, ObstacleTileCache.Batch batch) {
        if (corridors.isEmpty() || !StructureAvoidanceService.LOGGER.isInfoEnabled()) return;
        long pathChunks = corridors.values().stream().mapToLong(corridor -> corridor.pathChunks().size()).sum();
        long candidateChunks = corridors.values().stream()
                .mapToLong(corridor -> corridor.candidateChunks().size()).sum();
        Map<String, Integer> candidatesBySet = new HashMap<>();
        for (List<AvoidanceStructureCandidate> candidates : result.values()) {
            for (AvoidanceStructureCandidate candidate : candidates) {
                String id = candidate.structureSet().unwrapKey()
                        .map(key -> key.location().toString())
                        .orElse(candidate.structureSet().value().getClass().getName());
                candidatesBySet.merge(id, 1, Integer::sum);
            }
        }
        String topSets = candidatesBySet.entrySet().stream()
                .sorted((left, right) -> Integer.compare(right.getValue(), left.getValue()))
                .limit(8)
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .reduce((left, right) -> left + "," + right)
                .orElse("none");
        StructureAvoidanceService.LOGGER.info("【路径结构走廊预测范围】 RoadWeaver corridor prediction scope: routes={} pathChunks={} candidateChunks={} predictionTiles={} predictedCandidates={} topSets={} "
                        + "obstacleTiles={} obstacleTileCacheHits={} obstacleTileShared={}",
                corridors.size(), pathChunks, candidateChunks, predictionTiles, batch.corridorCandidates, topSets,
                batch.predictions, batch.hits, batch.shared);
    }

    static Set<PreparedStartKey> collectCorridorStartKeys(
            ServerLevel level,
            StructureFileStorage.StructureSnapshot storageSnapshot,
            Set<Long> candidateChunks,
            List<BlockPos> corridorPath,
            List<AvoidanceStructureCandidate> obstacleCandidates) {
        Set<PreparedStartKey> starts = new LinkedHashSet<>();
        List<StructureInfo> known = storageSnapshot.locations().structureInfos();
        if (known != null && !known.isEmpty()) {
            var bounds = corridorBounds(corridorPath);
            for (StructureInfo info : known) {
                if (info == null || info.pos() == null) continue;
                long chunkKey = ChunkPos.asLong(info.pos().getX() >> 4, info.pos().getZ() >> 4);
                // 绕行时村庄锚点可能落在区块圆盘外，按实际折线距离补入沿途村庄。
                boolean reachable = candidateChunks.contains(chunkKey)
                        || bounds.contains(info.pos()) && withinCorridorPath(info.pos(), corridorPath);
                if (!reachable) continue;
                collectCandidateStartKey(level, info, storageSnapshot.sourceAt(info.pos()), starts);
            }
        }
        collectPredictedStarts(level, obstacleCandidates, starts);
        return Set.copyOf(starts);
    }

    /** 折线之外的锚点按其坐标复查。包围框之外的结构与每条线段都相距至少一个走廊半径。 */
    record CorridorBounds(long minX, long maxX, long minZ, long maxZ) {
        boolean contains(BlockPos position) {
            return position.getX() >= minX && position.getX() <= maxX
                    && position.getZ() >= minZ && position.getZ() <= maxZ;
        }
    }

    static CorridorBounds corridorBounds(List<BlockPos> path) {
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        if (path != null) {
            for (BlockPos point : path) {
                if (point == null) continue;
                minX = Math.min(minX, point.getX());
                maxX = Math.max(maxX, point.getX());
                minZ = Math.min(minZ, point.getZ());
                maxZ = Math.max(maxZ, point.getZ());
            }
        }
        long reach = StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        return new CorridorBounds(minX - reach, maxX + reach, minZ - reach, maxZ + reach);
    }

    /** 按走廊折线段距离判定覆盖，避免仅查离散节点漏掉边中区域。 */
    static boolean withinCorridorPath(BlockPos pos, List<BlockPos> corridorPath) {
        if (pos == null || corridorPath == null || corridorPath.isEmpty()) return false;
        long reachSquared = (long) StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS * StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        BlockPos previous = null;
        for (BlockPos point : corridorPath) {
            if (point == null) continue;
            if (previous == null) {
                previous = point;
                continue;
            }
            if (StructureAvoidanceService.distanceSquaredToSegment(pos.getX(), pos.getZ(), previous, point) <= reachSquared) {
                return true;
            }
            previous = point;
        }
        return false;
    }

    static Map<RouteKey, List<AvoidanceStructureCandidate>> predictObstacleCandidates(
            ServerLevel level, Collection<StructureConnection> connections, boolean trackInitialProgress,
            ObstacleTileCache.Batch batch) {
        Map<RouteKey, List<AvoidanceStructureCandidate>> result = new HashMap<>();
        int reachBlocks = StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS + StructureAvoidanceService.STRUCTURE_START_REACH_CHUNKS * 16;
        long reachSquared = (long) reachBlocks * reachBlocks;
        Map<RouteKey, RoutePredictionBounds> routeBounds = new LinkedHashMap<>();
        Set<ObstacleTileKey> requiredTiles = new LinkedHashSet<>();
        for (StructureConnection connection : connections) {
            if (connection == null) continue;
            RouteKey routeKey = StructureAvoidanceService.routeKey(level, connection);
            int minChunkX = Math.floorDiv(Math.min(connection.from().getX(), connection.to().getX()) - reachBlocks, 16);
            int maxChunkX = Math.floorDiv(Math.max(connection.from().getX(), connection.to().getX()) + reachBlocks, 16);
            int minChunkZ = Math.floorDiv(Math.min(connection.from().getZ(), connection.to().getZ()) - reachBlocks, 16);
            int maxChunkZ = Math.floorDiv(Math.max(connection.from().getZ(), connection.to().getZ()) + reachBlocks, 16);
            int minTileX = Math.floorDiv(minChunkX, StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS);
            int maxTileX = Math.floorDiv(maxChunkX, StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS);
            int minTileZ = Math.floorDiv(minChunkZ, StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS);
            int maxTileZ = Math.floorDiv(maxChunkZ, StructureAvoidanceService.AVOIDANCE_PREDICTION_TILE_CHUNKS);

            RoutePredictionBounds bounds = new RoutePredictionBounds(
                    connection, minChunkX, maxChunkX, minChunkZ, maxChunkZ,
                    minTileX, maxTileX, minTileZ, maxTileZ, reachSquared);
            routeBounds.put(routeKey, bounds);
            for (int tileX = minTileX; tileX <= maxTileX; tileX++) {
                for (int tileZ = minTileZ; tileZ <= maxTileZ; tileZ++) {
                    requiredTiles.add(new ObstacleTileKey(
                            level.dimension().location().toString(), level.getSeed(), tileX, tileZ));
                }
            }
        }

        var batchTiles = loadTiles(level, requiredTiles, trackInitialProgress, "predicting_structure_obstacle_tiles", batch);
        for (Map.Entry<RouteKey, RoutePredictionBounds> routeEntry : routeBounds.entrySet()) {
            RoutePredictionBounds bounds = routeEntry.getValue();
            Set<PredictedCandidateKey> seenStarts = new HashSet<>();
            List<AvoidanceStructureCandidate> routeCandidates = new ArrayList<>();
            for (int tileX = bounds.minTileX(); tileX <= bounds.maxTileX(); tileX++) {
                for (int tileZ = bounds.minTileZ(); tileZ <= bounds.maxTileZ(); tileZ++) {
                    ObstacleTileKey tileKey = new ObstacleTileKey(
                            level.dimension().location().toString(), level.getSeed(), tileX, tileZ);
                    List<AvoidanceStructureCandidate> tileCandidates =
                            batchTiles.get(tileKey);
                    if (tileCandidates == null) continue;
                    for (AvoidanceStructureCandidate candidate : tileCandidates) {
                        if (!predictedStartInLineScope(candidate, bounds)) continue;
                        PredictedCandidateKey candidateKey = predictedIdentity(candidate);
                        if (seenStarts.add(candidateKey)) routeCandidates.add(candidate);
                    }
                }
            }
            batch.corridorCandidates += routeCandidates.size();
            result.put(routeEntry.getKey(), List.copyOf(routeCandidates));
        }
        return result;
    }

    static Set<PreparedStartKey> collectPlanningStartKeys(ServerLevel level,
                                                                  StructureConnection connection,
                                                                  StructureFileStorage.StructureSnapshot storageSnapshot,
                                                                  List<AvoidanceStructureCandidate> obstacleCandidates) {
        int minX = Math.min(connection.from().getX(), connection.to().getX()) - StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        int maxX = Math.max(connection.from().getX(), connection.to().getX()) + StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        int minZ = Math.min(connection.from().getZ(), connection.to().getZ()) - StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        int maxZ = Math.max(connection.from().getZ(), connection.to().getZ()) + StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        List<StructureInfo> known = storageSnapshot.locations().structureInfos();

        Set<PreparedStartKey> starts = new LinkedHashSet<>();
        if (known != null) {
            for (StructureInfo info : known) {
                if (info == null || info.pos() == null) continue;
                BlockPos pos = info.pos();
                if (pos.getX() < minX || pos.getX() > maxX || pos.getZ() < minZ || pos.getZ() > maxZ) continue;
                if (StructureAvoidanceService.distanceSquaredToSegment(pos.getX(), pos.getZ(), connection.from(), connection.to())
                        > (long) StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS * StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS) continue;
                collectCandidateStartKey(level, info, storageSnapshot.sourceAt(pos), starts);
            }
        }
        collectPredictedStarts(level, obstacleCandidates, starts);
        return Set.copyOf(starts);
    }

    static boolean predictedStartInCorridor(AvoidanceStructureCandidate candidate, LongSet chunks) {
        return chunks.contains(candidate.startChunk().toLong());
    }

    static boolean predictedStartInLineScope(AvoidanceStructureCandidate candidate, RoutePredictionBounds bounds) {
        ChunkPos start = candidate.startChunk();
        if (start.x < bounds.minChunkX() || start.x > bounds.maxChunkX()
                || start.z < bounds.minChunkZ() || start.z > bounds.maxChunkZ()) return false;
        BlockPos from = bounds.connection().from();
        BlockPos to = bounds.connection().to();
        BlockPos locate = candidate.pos();
        if (StructureAvoidanceService.distanceSquaredToSegment(locate.getX(), locate.getZ(), from, to) <= bounds.reachSquared()) return true;
        if (ChunkPos.asLong(locate) == start.toLong()) return false;
        // 定位点跨到了邻块时，检查原区块的覆盖。加半个区块对角线做宽筛，具体占地由结构盒判定。
        double reach = Math.sqrt(bounds.reachSquared()) + 12.0;
        return StructureAvoidanceService.distanceSquaredToSegment(start.getMiddleBlockX(), start.getMiddleBlockZ(), from, to) <= reach * reach;
    }

    static PredictedCandidateKey predictedIdentity(AvoidanceStructureCandidate candidate) {
        return new PredictedCandidateKey(candidate.startChunk().toLong(), candidate.structureSet());
    }

    private static void collectPredictedStarts(ServerLevel level, List<AvoidanceStructureCandidate> candidates,
                                               Set<PreparedStartKey> starts) {
        if (candidates == null || candidates.isEmpty()) return;
        collectPredictedStarts(level.dimension().location().toString(), level.getSeed(), candidates, starts);
    }

    /** 放置规则已在预测瓦片时检查。只用真实起始区块建键，定位偏移不能改变解析位置。 */
    static void collectPredictedStarts(String dimension, long seed, List<AvoidanceStructureCandidate> candidates,
                                       Set<PreparedStartKey> starts) {
        for (AvoidanceStructureCandidate candidate : candidates) {
            starts.add(new PreparedStartKey(dimension, seed, candidate.startChunk().toLong(),
                    StructureFileStorage.SOURCE_PREDICTED, candidate.structureSet()));
        }
    }

    static void collectCandidateStartKey(ServerLevel level,
                                                 StructureInfo info,
                                                 int source,
                                                 Set<PreparedStartKey> starts) {
        if (info == null || info.pos() == null) return;
        int cx = info.pos().getX() >> 4;
        int cz = info.pos().getZ() >> 4;
        starts.add(StructureAvoidanceService.preparedStartKey(level, cx, cz, source, null));
    }
}
