/* 文件职责：缓存已加载区块的结构边界，让路面铺设 worker 线程无需同步触发主线程 chunk 加载。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.ArrayList;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.util.Unit;
import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

public final class StructureAvoidanceService {
    private StructureAvoidanceService() {}

    /** 用于聚合村庄端点的邻近结构半径。 */
    static final int ENDPOINT_VILLAGE_GROUP_RADIUS_BLOCKS = 96;
    static final int ENDPOINT_PROTECTED_GAP_RADIUS_BLOCKS = 32;

    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    static final int CONSTRUCTION_BELOW = 2;
    static final int CONSTRUCTION_ABOVE = 6;
    static final int PLANNING_CORRIDOR_RADIUS = 192;
    /**
     * 结构起点采集半径与规划走廊对齐，覆盖弯路附近起始区块较远的村庄。
     */
    static final int STRUCTURE_START_REACH_CHUNKS = 11;
    static final int PATH_CORRIDOR_MARGIN_CHUNKS = 1;
    static final int AVOIDANCE_PREDICTION_TILE_CHUNKS = 16;
    static final int STRUCTURE_START_BATCH_SIZE = 16;
    /** 游玩期保留较小预测窗口；开局可用准备好的结构通道，避免无界运行扫描。 */
    static final int STRUCTURE_START_BATCH_WINDOW = 2;
    static final int MAX_PENDING_REQUESTS = 32;
    static final TicketType<Unit> STRUCTURE_SNAPSHOT_TICKET =
            TicketType.create("roadweaver_structure_snapshot", (left, right) -> 0);
    static final int PLANNING_SNAPSHOT_CACHE_CAPACITY = 2048;
    static final int PREPARED_START_CACHE_CAPACITY = 32768;
    /** 预测瓦片缩小时保持原缓存覆盖面积，不能因单位变化意外缩小可复用范围。 */
    static final int OBSTACLE_TILE_CACHE_CAPACITY = 8192;
    /** 限制所选结构原点与实际替换起点的位移，避免远处结构误认领端点。 */
    static final int ENDPOINT_REPLACEMENT_MATCH_BLOCKS = 24;
    /** 模板部件归属修正只做近距离且唯一所有者匹配，不能滥用大范围候选半径。 */
    static final int ENDPOINT_OWNER_INFERENCE_MATCH_BLOCKS = 16;
    /** 群系探针默认关闭，开启后为每个新解析的随机散布起点额外采样一次，仅用于诊断。 */
    static final String BIOME_PROBE_PROPERTY = "roadweaver.biomePrefilterProbe";

    /** 一轮过滤超过这个条数就整体放弃（只告警），避免一次砍掉太多路。 */
    static final int UNKNOWN_ENDPOINT_FILTER_MAX_PER_ROUND = 4;

    /** 世界与配置读取保留在入口；过滤器只接收同次规划的结构数据和路线快照。 */
    public static EndpointFilterOutcome filterUnknownEndpointInsideVillage(
            ServerLevel level, List<StructureConnection> connections) {
        if (level == null || connections == null || connections.isEmpty()) {
            return new EndpointFilterOutcome(connections == null ? List.of() : connections, List.of(), false, "");
        }
        if (!ConfigService.routeSettings().planning().filterUnknownEndpointInsideVillage()) {
            return new EndpointFilterOutcome(connections, List.of(), false, "");
        }
        var storageSnapshot = StructureFileStorage.getStructureSnapshot(level);
        List<StructureInfo> knownInfos = storageSnapshot == null || storageSnapshot.locations() == null
                ? List.of() : storageSnapshot.locations().structureInfos();
        return VillageEndpointFilter.filter(connections, knownInfos,
                connection -> StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(routeKey(level, connection)),
                (endpoint, owner) -> net.shiroha233.roadweaver.search.StructureVerificationService.matchesStart(
                        level, endpoint, owner.structureId(), owner.startChunkKey()));
    }

    static CompletableFuture<Void> preparePlanningSnapshotsOnServerThread(
            ServerLevel level, Collection<StructureConnection> connections, PrepareTiming timing) {
        // 门面保留原入口；准备与发布在独立组件中保持同一次代次和快照。
        // 服务端常规准备入口拥有本轮规划进度，候补路径使用编排器的显式选项。
        return PlanningSnapshotPreparation.preparePlanningSnapshotsOnServerThread(level, connections, timing, true);
    }

    /** 在当前线程激活连接快照，关闭作用域后恢复原上下文。 */
    public static PlanningScope activatePlanningSnapshot(ServerLevel level, StructureConnection connection) {
        return activatePlanningSnapshot(level, connection, 0);
    }

    public static PlanningScope activatePlanningSnapshot(ServerLevel level,
                                                         StructureConnection connection,
                                                         int additionalRoadRadius) {
        PlanningSnapshot selected = level == null || connection == null
                ? PlanningSnapshot.EMPTY
                : StructureAvoidanceCache.PLANNING_SNAPSHOTS.getOrDefault(routeKey(level, connection), PlanningSnapshot.EMPTY);
        return PlanningSnapshotActivation.activate(selected, additionalRoadRadius, SanctuaryPlanningMask.forLevel(level));
    }

    /**
     * 仅在已确认实物结构与道路施工高度带相交时返回真，缺快照由缓存层记录诊断。
     */
    public static boolean shouldAvoidPlanning(BlockPos pos) {
        var snapshot = StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get();
        int radius = snapshot == null ? 0 : snapshot.roadRadius();
        return SanctuaryPlanningMask.blocks(pos, radius) || StructureAvoidanceCache.shouldAvoidPlanning(pos);
    }

    /** 用显式水平余量检查规划位置，避免调用方各自追加不同安全带。 */
    public static boolean shouldAvoidPlanning(BlockPos pos, int horizontalClearance) {
        return SanctuaryPlanningMask.blocks(pos, horizontalClearance)
                || StructureAvoidanceCache.shouldAvoidPlanning(pos, horizontalClearance);
    }

    /** 盘山接点同时遵守快照的临时扩宽与边的实际路幅。半径一致时一次查询就能覆盖两者。 */
    public static boolean shouldAvoidPlanningEndpoint(BlockPos pos, int edgeRadius) {
        var snapshot = StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get();
        int radius = snapshot == null ? 0 : snapshot.roadRadius();
        return shouldAvoidPlanning(pos, radius) || radius != edgeRadius && shouldAvoidPlanning(pos, edgeRadius);
    }

    /** 已记录归属映射日志的端点，用于重复日志去重。 */
    static final java.util.Set<String> ENDPOINT_OWNER_LOGGED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 规划搜索可将建筑作为代价、硬障碍，或连同村庄聚合范围一起避让。 */
    public enum BuildingObstacleMode { PENALTY, HARD_BUILDINGS, HARD_BUILDINGS_AND_CLUSTERS }

    static final ThreadLocal<BuildingObstacleMode> BUILDING_OBSTACLE_MODE =
            ThreadLocal.withInitial(() -> BuildingObstacleMode.PENALTY);

    /** 可 try-with-resources 的作用域句柄。 */
    public interface BuildingObstacleScope extends AutoCloseable {
        @Override
        void close();
    }

    /** 旧档粗稿可能仍在磁盘，当前世界的建筑保护快照需要另行确认。 */
    public static boolean hasPlanningSnapshot(ServerLevel level, StructureConnection edge) {
        var snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(routeKey(level, edge));
        return snapshot != null && snapshot != PlanningSnapshot.EMPTY;
    }

    /** 样条和栅格产物使用同一保护快照复验，避免后处理切入保护列。 */
    public static PlanningSnapshot requirePlanningSnapshot(ServerLevel level, StructureConnection connection) {
        if (level == null || connection == null) {
            throw new PlanningSnapshotUnavailableException("Missing level or structure connection");
        }
        RouteKey key = routeKey(level, connection);
        PlanningSnapshot snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(key);
        if (snapshot == null || snapshot == PlanningSnapshot.EMPTY) {
            throw new PlanningSnapshotUnavailableException(
                    "No complete structure snapshot for route " + connection.from() + " -> " + connection.to());
        }
        return snapshot;
    }

    /** 持有覆盖完整实际走廊的快照，缓存随后淘汰也不影响本次只读复验。 */
    public static PlanningSnapshot findCoveredPlanningSnapshot(
            ServerLevel level, StructureConnection connection, List<BlockPos> path) {
        if (level == null || connection == null || path == null || path.isEmpty()) return null;
        var snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(routeKey(level, connection));
        return PathCorridorBuilder.coversPath(snapshot, path) ? snapshot : null;
    }

    public static PlanningSnapshot requirePlanningSnapshot(ServerLevel level, RoadData road) {
        if (level == null || road == null || !road.hasOwnerPair()) {
            throw new PlanningSnapshotUnavailableException("Road has no persistent endpoint owners");
        }
        RouteKey key = routeKey(level, road);
        PlanningSnapshot snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(key);
        if (snapshot == null || snapshot == PlanningSnapshot.EMPTY) {
            throw new PlanningSnapshotUnavailableException(
                    "No complete structure snapshot for finalized road owners="
                            + road.ownerA2dKey() + " -> " + road.ownerB2dKey());
        }
        return snapshot;
    }

    /** 仅在避让输入确实改变时返回真，调用方据此决定是否值得再搜一次。 */
    public static boolean forceVerticalObstacle(ServerLevel level,
                                      StructureConnection connection,
                                      StructureOwnerKey owner) {
        if (level == null || connection == null || owner == null) return false;
        RouteKey key = routeKey(level, connection);
        boolean[] changed = new boolean[1];
        StructureAvoidanceCache.PLANNING_SNAPSHOTS.computeIfPresent(key, (ignored, snapshot) -> {
            var next = snapshot.forceVerticalOwner(owner);
            changed[0] = next != snapshot;
            return next;
        });
        return changed[0];
    }

    static Throwable unwrapCompletionFailure(Throwable failure) {
        Throwable current = failure;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    static <T> CompletableFuture<T> callOnServerThread(ServerLevel level, Supplier<T> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        var server = level == null ? null : level.getServer();
        if (server == null) {
            result.completeExceptionally(new IllegalStateException("Missing server while preparing structure starts"));
            return result;
        }
        long epoch = ThreadPoolManager.currentEpoch();
        Runnable task = () -> {
            if (result.isDone()) return;
            try {
                if (!ThreadPoolManager.isEpoch(epoch)) {
                    result.completeExceptionally(new CancellationException(
                            "RoadWeaver world epoch changed before structure main-thread work"));
                    return;
                }
                result.complete(action.get());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        };
        if (server.isSameThread()) task.run();
        else server.execute(task);
        return result;
    }

    static int normalizeSource(int source) {
        return source == StructureFileStorage.SOURCE_MANUAL
                ? StructureFileStorage.SOURCE_MANUAL
                : StructureFileStorage.SOURCE_PREDICTED;
    }

    static PreparedStartKey preparedStartKey(ServerLevel level,
                                                     int cx,
                                                     int cz,
                                                     int source,
                                                     Holder<StructureSet> structureSet) {
        return new PreparedStartKey(
                level.dimension().location().toString(),
                level.getSeed(),
                ChunkPos.asLong(cx, cz),
                normalizeSource(source),
                structureSet);
    }

    static void indexConstructionBoxes(Collection<OwnedStructureBox> boxes) {
        if (boxes == null || boxes.isEmpty()) return;
        // 同一区块的一批结构片只合并一次，按最后访问顺序发布，沿用施工缓存的淘汰顺序。
        var grouped = new Long2ObjectLinkedOpenHashMap<List<OwnedStructureBox>>();
        for (OwnedStructureBox owned : boxes) {
            if (owned == null || owned.box() == null) continue;
            BoundingBox box = owned.box();
            int minChunkX = box.minX() >> 4;
            int maxChunkX = box.maxX() >> 4;
            int minChunkZ = box.minZ() >> 4;
            int maxChunkZ = box.maxZ() >> 4;
            for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                    long key = ChunkPos.asLong(cx, cz);
                    var bucket = grouped.getAndMoveToLast(key);
                    if (bucket == null) {
                        bucket = new ArrayList<>();
                        grouped.put(key, bucket);
                        if (grouped.size() > StructureAvoidanceCache.CACHE_CAPACITY) {
                            long oldest = grouped.firstLongKey();
                            mergeConstructionBoxes(oldest, grouped.removeFirst());
                        }
                    }
                    bucket.add(owned);
                }
            }
        }
        for (var entry : grouped.long2ObjectEntrySet()) {
            mergeConstructionBoxes(entry.getLongKey(), entry.getValue());
        }
    }

    /** 同一区块的规划索引、生成线程和迟到的预加载结果互补，空结果不能覆盖已经确认的建筑。 */
    static ChunkEntry mergeConstructionBoxes(long key, Collection<OwnedStructureBox> boxes) {
        synchronized (StructureAvoidanceCache.CHUNK_BBOX_CACHE) {
            var existing = StructureAvoidanceCache.CHUNK_BBOX_CACHE.get(key);
            if (existing != null && existing.ready && existing.boxes.containsAll(boxes)) return existing;
            var merged = new HashSet<>(boxes);
            if (existing != null && existing.ready) merged.addAll(existing.boxes);
            var entry = new ChunkEntry(Set.copyOf(merged), true);
            StructureAvoidanceCache.CHUNK_BBOX_CACHE.put(key, entry);
            return entry;
        }
    }

    static long distanceSquaredToSegment(int px, int pz, BlockPos start, BlockPos end) {
        long dx = (long) end.getX() - start.getX();
        long dz = (long) end.getZ() - start.getZ();
        if (dx == 0L && dz == 0L) {
            long ox = px - start.getX(), oz = pz - start.getZ();
            return ox * ox + oz * oz;
        }
        double t = ((px - start.getX()) * (double) dx + (pz - start.getZ()) * (double) dz)
                / (double) (dx * dx + dz * dz);
        t = Math.max(0D, Math.min(1D, t));
        double ox = px - (start.getX() + t * dx);
        double oz = pz - (start.getZ() + t * dz);
        return (long) Math.ceil(ox * ox + oz * oz);
    }

    static long elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    static RouteKey routeKey(ServerLevel level, StructureConnection connection) {
        long from = new BlockPos(connection.from().getX(), 0, connection.from().getZ()).asLong();
        long to = new BlockPos(connection.to().getX(), 0, connection.to().getZ()).asLong();
        return from <= to
                ? new RouteKey(level.dimension().location().toString(), level.getSeed(), from, to)
                : new RouteKey(level.dimension().location().toString(), level.getSeed(), to, from);
    }

    static RouteKey routeKey(ServerLevel level, RoadData road) {
        if (level == null || road == null || !road.hasOwnerPair()) {
            return new RouteKey("", 0L, Long.MIN_VALUE, Long.MIN_VALUE);
        }
        BlockPos from = PlanningUtils.posFrom2dKey(road.ownerA2dKey());
        BlockPos to = PlanningUtils.posFrom2dKey(road.ownerB2dKey());
        long first = new BlockPos(from.getX(), 0, from.getZ()).asLong();
        long second = new BlockPos(to.getX(), 0, to.getZ()).asLong();
        return first <= second
                ? new RouteKey(level.dimension().location().toString(), level.getSeed(), first, second)
                : new RouteKey(level.dimension().location().toString(), level.getSeed(), second, first);
    }

    static BoundingBox encapsulate(BoundingBox left, BoundingBox right) {
        return new BoundingBox(
                Math.min(left.minX(), right.minX()),
                Math.min(left.minY(), right.minY()),
                Math.min(left.minZ(), right.minZ()),
                Math.max(left.maxX(), right.maxX()),
                Math.max(left.maxY(), right.maxY()),
                Math.max(left.maxZ(), right.maxZ()));
    }

    static boolean containsHorizontal(BoundingBox box, BlockPos pos) {
        return box != null && pos != null
                && pos.getX() >= box.minX() && pos.getX() <= box.maxX()
                && pos.getZ() >= box.minZ() && pos.getZ() <= box.maxZ();
    }

    static String endpointStructureFamily(String structureId) {
        if (structureId == null || structureId.isBlank()) return "";
        int namespace = structureId.indexOf(':');
        String path = namespace >= 0 ? structureId.substring(namespace + 1) : structureId;
        int separator = path.lastIndexOf('/');
        return separator >= 0 ? path.substring(separator + 1) : path;
    }

    static boolean isVillageStructure(String structureId) {
        return structureId != null && structureId.toLowerCase(java.util.Locale.ROOT).contains("village");
    }

    static long horizontalDistanceSquared(BoundingBox box, BlockPos pos) {
        if (box == null || pos == null) return Long.MAX_VALUE;
        long dx = pos.getX() < box.minX() ? (long) box.minX() - pos.getX()
                : pos.getX() > box.maxX() ? (long) pos.getX() - box.maxX() : 0L;
        long dz = pos.getZ() < box.minZ() ? (long) box.minZ() - pos.getZ()
                : pos.getZ() > box.maxZ() ? (long) pos.getZ() - box.maxZ() : 0L;
        return dx * dx + dz * dz;
    }

    static long horizontalDistanceSquared(BlockPos left, BlockPos right) {
        if (left == null || right == null) return Long.MAX_VALUE;
        long dx = (long) left.getX() - right.getX();
        long dz = (long) left.getZ() - right.getZ();
        return dx * dx + dz * dz;
    }

    public interface PlanningScope extends AutoCloseable {
        /** 整条路的终验沿用调用者口径，局部绕行临时追加的路幅只在本层搜索有效。 */
        boolean testInParent(java.util.function.BooleanSupplier test);

        @Override
        void close();
    }

    static void requestMainThreadPreload(ServerLevel level, int cx, int cz, long key) {
        StructureAvoidanceCache.CHUNK_BBOX_CACHE.putIfAbsent(key, ChunkEntry.UNREADY);
        RuntimePreloadKey preloadKey = new RuntimePreloadKey(
                level.dimension().location().toString(), level.getSeed(), key);
        if (StructureAvoidanceCache.IN_FLIGHT_RUNTIME_PRELOADS.containsKey(preloadKey)) return;
        if (StructureAvoidanceDiagnostics.PENDING_REQUESTS.incrementAndGet() > MAX_PENDING_REQUESTS) {
            decrementPendingRequests();
            return;
        }
        var server = level.getServer();
        if (server == null) {
            decrementPendingRequests();
            return;
        }
        CompletableFuture<List<OwnedStructureBox>> shared = new CompletableFuture<>();
        CompletableFuture<List<OwnedStructureBox>> existing = StructureAvoidanceCache.IN_FLIGHT_RUNTIME_PRELOADS.putIfAbsent(preloadKey, shared);
        if (existing != null) {
            decrementPendingRequests();
            return;
        }
        long epoch = ThreadPoolManager.currentEpoch();
        PreparedStartResolver.resolveReferenceChunkBoxesAsync(level, cx, cz)
                .whenComplete((boxes, failure) -> {
                    try {
                        if (!ThreadPoolManager.isEpoch(epoch) || failure != null) {
                            // 失败只结束本次请求。未就绪项可重试，已发布的快照由区块失效流程清理。
                            if (failure != null) shared.completeExceptionally(failure);
                            else shared.completeExceptionally(new java.util.concurrent.CancellationException(
                                    "RoadWeaver world epoch changed while preloading " + new ChunkPos(cx, cz)));
                            return;
                        }
                        mergeConstructionBoxes(key, boxes);
                        shared.complete(boxes);
                    } finally {
                        StructureAvoidanceCache.IN_FLIGHT_RUNTIME_PRELOADS.remove(preloadKey, shared);
                        decrementPendingRequests();
                    }
                });
    }

    static void decrementPendingRequests() {
        StructureAvoidanceDiagnostics.PENDING_REQUESTS.updateAndGet(value -> value <= 0L ? 0L : value - 1L);
    }

    static <K, V> V putIfAbsentBounded(ConcurrentMap<K, V> map,
                                                ConcurrentLinkedQueue<K> order,
                                                K key,
                                                V value,
                                                int capacity) {
        V existing = map.putIfAbsent(key, value);
        if (existing == null) {
            order.add(key);
            trimBounded(map, order, capacity);
        }
        return existing;
    }

    static <K, V> void putBounded(ConcurrentMap<K, V> map,
                                          ConcurrentLinkedQueue<K> order,
                                          K key,
                                          V value,
                                          int capacity) {
        V previous = map.put(key, value);
        if (previous == null) {
            order.add(key);
            trimBounded(map, order, capacity);
        }
    }

    static <K, V> void trimBounded(ConcurrentMap<K, V> map,
                                           ConcurrentLinkedQueue<K> order,
                                           int capacity) {
        while (map.size() > capacity) {
            K eldest = order.poll();
            if (eldest == null) return;
            if (map.remove(eldest) != null && map == StructureAvoidanceCache.PREPARED_START_BOXES) {
                PREPARED_CACHE_EVICTIONS.incrementAndGet();
            }
        }
    }

    /** 仅计入确实从起点缓存移除的条目，预测瓦片和路线快照各自独立淘汰。 */
    static final AtomicLong PREPARED_CACHE_EVICTIONS = new AtomicLong(0);

    /** 保护按实际三维施工走廊相交判定，避免地下房间或空中结构仅因XZ相同拦路。 */
    static boolean intersectsConstructionBand(OwnedStructureBox owned,
                                                      int x, int z, int minY, int maxY) {
        return owned != null && owned.intersects(x, z, minY, maxY, 0);
    }

    static boolean intersectsPlanningBand(OwnedStructureBox owned,
                                                  int x,
                                                  int z,
                                                  int minY,
                                                  int maxY,
                                                  int horizontalMargin) {
        return owned != null && owned.intersects(x, z, minY, maxY, horizontalMargin);
    }
}
