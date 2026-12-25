/* 文件职责：存放结构避让共享缓存、在途请求及当前线程的规划快照，记录缺快照查询。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.shiroha233.roadweaver.search.StructurePredictor;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 路线快照、预备起点、障碍瓦片与在途请求由工作线程共享。
 * 位置查询只读当前线程激活的快照，跨线程执行时需在目标线程绑定相应作用域。
 */
public final class StructureAvoidanceCache {
    private StructureAvoidanceCache() {}

    /** 判断当前线程是否绑定了快照对象。桥隧观测使用此条件，空哨兵也算已绑定。 */
    public static boolean planningSnapshotPresent() {
        return ACTIVE_PLANNING_SNAPSHOT.get() != null;
    }

    /** 位置查询需要真实快照。缺少绑定或绑定了空哨兵时均缺少判定依据。 */
    static boolean isUsableSnapshot(PlanningSnapshot snapshot) {
        return snapshot != null && snapshot != PlanningSnapshot.EMPTY;
    }

    private static final java.util.concurrent.atomic.AtomicLong BLIND_QUERIES =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicBoolean BLIND_WARNED =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("roadweaver");

    /**
     * 按显式水平半径检查建筑施工带，负半径按零处理。
     * 快照不可用时累计一次缺快照查询并返回允许通行，此时仍需后续施工检查。
     */
    public static boolean shouldAvoidPlanning(BlockPos pos, int horizontalClearance) {
        PlanningSnapshot snapshot = ACTIVE_PLANNING_SNAPSHOT.get();
        if (!isUsableSnapshot(snapshot)) {
            noteBlindQuery();
            return false;
        }
        return snapshot.blocks(pos, Math.max(0, horizontalClearance));
    }

    /** 沿用快照记录的道路半径，快照缺失时与显式半径查询共用降级和计数逻辑。 */
    public static boolean shouldAvoidPlanning(BlockPos pos) {
        PlanningSnapshot snapshot = ACTIVE_PLANNING_SNAPSHOT.get();
        if (!isUsableSnapshot(snapshot)) {
            noteBlindQuery();
            return false;
        }
        return snapshot.blocks(pos);
    }

    /** 缺快照时逐次累计，首次警告并在每满十万次时报告总数。 */
    private static void noteBlindQuery() {
        long n = BLIND_QUERIES.incrementAndGet();
        if (BLIND_WARNED.compareAndSet(false, true)) {
            LOGGER.warn("【未绑定规划快照，结构避让本次视为不阻挡；若穿建筑请检查线程快照作用域】 " + "RoadWeaver structure avoidance queried WITHOUT a planning snapshot"
                    + " (first of possibly many) — each such query returns false,"
                    + " which is indistinguishable from \"no structure here\"."
                    + " If routes cut through buildings, check the planning-snapshot thread scope.");
        }
        if (n % 100_000L == 0L) {
            LOGGER.warn("【未绑定快照的结构避让查询累计数量】 " + "RoadWeaver structure avoidance blind queries reached {}", n);
        }
    }

    /** 自上次重置以来，所有线程在缺少可用快照时发起的查询总数。 */
    public static long blindQueryCount() {
        return BLIND_QUERIES.get();
    }

    /** 重置计数与警告位（测试用）。 */
    public static void resetBlindQueryCount() {
        BLIND_QUERIES.set(0);
        BLIND_WARNED.set(false);
    }

    /** 区块包围盒缓存按最近访问顺序淘汰，容量按区块条目计。 */
    static final int CACHE_CAPACITY = 8192;

    static final ConcurrentMap<RouteKey, PlanningSnapshot> PLANNING_SNAPSHOTS = new ConcurrentHashMap<>();
    static final ConcurrentMap<RouteKey, Set<StructureOwnerKey>> ROUTE_ENDPOINT_OWNERS = new ConcurrentHashMap<>();
    static final ConcurrentMap<PreparedStartKey, List<OwnedStructureBox>> PREPARED_START_BOXES = new ConcurrentHashMap<>();
    static final ConcurrentMap<PreparedStartKey, List<OwnedStructureBox>> STARTUP_PINNED_START_BOXES = new ConcurrentHashMap<>();
    static final ConcurrentMap<ObstacleTileKey, List<StructurePredictor.AvoidanceStructureCandidate>> OBSTACLE_TILE_CANDIDATES = new ConcurrentHashMap<>();
    static final ConcurrentMap<PreparedStartKey, CompletableFuture<List<OwnedStructureBox>>> IN_FLIGHT_STARTS = new ConcurrentHashMap<>();
    static final ConcurrentMap<ChunkRequestKey, CompletableFuture<ChunkResult<ChunkAccess>>> IN_FLIGHT_CHUNK_REQUESTS = new ConcurrentHashMap<>();
    static final ConcurrentMap<RuntimePreloadKey, CompletableFuture<List<OwnedStructureBox>>> IN_FLIGHT_RUNTIME_PRELOADS = new ConcurrentHashMap<>();
    static final ConcurrentMap<RouteKey, CompletableFuture<Void>> IN_FLIGHT_ROUTE_CORRIDORS = new ConcurrentHashMap<>();
    static final CorridorSnapshotQueue RUNTIME_CORRIDORS = new CorridorSnapshotQueue();
    static final AtomicReference<ExecutorService> NATIVE_DIRECT_EXECUTOR = new AtomicReference<>();
    static final Set<String> UNSUPPORTED_PIECE_CLASSES = ConcurrentHashMap.newKeySet();
    static final BiomeIntersectionCache<Holder<Biome>> BIOME_INTERSECTIONS = new BiomeIntersectionCache<>(512);
    static final ConcurrentLinkedQueue<RouteKey> PLANNING_SNAPSHOT_ORDER = new ConcurrentLinkedQueue<>();
    static final ConcurrentLinkedQueue<PreparedStartKey> PREPARED_START_ORDER = new ConcurrentLinkedQueue<>();
    static final ConcurrentLinkedQueue<ObstacleTileKey> OBSTACLE_TILE_ORDER = new ConcurrentLinkedQueue<>();
    static final ThreadLocal<PlanningSnapshot> ACTIVE_PLANNING_SNAPSHOT = new ThreadLocal<>();
    static final ThreadLocal<WorldgenRandom> STRUCTURE_SELECTION_RANDOM =
            ThreadLocal.withInitial(() -> new WorldgenRandom(new LegacyRandomSource(0L)));
    static final Map<Long, ChunkEntry> CHUNK_BBOX_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<Long, ChunkEntry>(CACHE_CAPACITY, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, ChunkEntry> eldest) {
                    return size() > CACHE_CAPACITY;
                }
            });
}
