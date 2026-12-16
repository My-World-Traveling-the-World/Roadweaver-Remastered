/* 文件职责：提供待生成路径的内存前台缓存，并协调文件持久层。 */
package net.shiroha233.roadweaver.planning.path;

import net.shiroha233.roadweaver.core.model.PlannedPathKey;

import java.io.IOException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprintService;
import net.shiroha233.roadweaver.persistence.files.FileStoragePathResolver;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 持久路径仓库的进程内前台。
 */
public final class PlannedPathCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int PATH_WORLDGEN_SCHEMA = 1;
    private static final Map<ServerLevel, ConcurrentHashMap<PlannedPathKey, Entry>> BY_LEVEL =
            Collections.synchronizedMap(new IdentityHashMap<>());
    /** 规划共用归属与粗路线同生命周期保存，避免路线存在而所有者信息丢失。 */
    private static final Map<ServerLevel, ConcurrentHashMap<PlannedPathKey, List<ReuseRange>>> REUSE_BY_LEVEL =
            Collections.synchronizedMap(new IdentityHashMap<>());

    private PlannedPathCache() {}

    /** 同一世界同一端点对共用发布标记。就绪缓存只留标记，撤回后可释放原路线的全部备选。 */
    public static Object revision(ServerLevel level, PlannedPathKey key) {
        return revision(level, key, null);
    }

    /** 发布后只认可本轮实际交付的不可变稿，不能把并发替换的版本记作自己的结果。 */
    public static Object revision(ServerLevel level, PlannedPathKey key, List<BlockPos> expected) {
        var paths = BY_LEVEL.get(level);
        Entry entry = paths == null ? null : paths.get(key);
        return entry == null || expected != null && entry.path() != expected ? null : entry.revision();
    }

    /** 备选只来自仍在内存的粗稿，读回的旧格式路径按原流程定稿。 */
    public static List<PlannedRoute> planningAlternatives(List<BlockPos> primary) {
        return PlannedRoute.alternativesOf(primary);
    }

    public static void register(ServerLevel level,
                                TerrainSamplingMode effectiveMode,
                                PathfindingCostConfig config,
                                Map<StructureConnection, List<BlockPos>> paths) {
        if (level == null || effectiveMode == null || config == null || paths == null || paths.isEmpty()) return;
        String computedFingerprint = fingerprintOrNull(level, effectiveMode, config);
        registerInternal(memory(level), store(level), computedFingerprint, paths,
                level.dimension().location());
    }

    /** 粗路径内存发布同步，持久写走有限IO执行器；写失败保留内存并告警，不可把内存命中当落盘保证。 */
    static void registerInternal(ConcurrentHashMap<PlannedPathKey, Entry> memory,
                                 PlannedPathStore store,
                                 String fingerprint,
                                 Map<StructureConnection, List<BlockPos>> paths,
                                 Object dimensionIdForLog) {
        boolean persistent = fingerprint != null;
        String effectiveFingerprint = persistent ? fingerprint : "";
        for (Map.Entry<StructureConnection, List<BlockPos>> item : paths.entrySet()) {
            StructureConnection connection = item.getKey();
            List<BlockPos> path = item.getValue();
            if (connection == null || path == null || path.isEmpty()) continue;
            PlannedPathKey key = PlannedPathKey.of(connection);
            List<BlockPos> immutablePath = PlannedRoute.freeze(path);
            Entry entry = new Entry(effectiveFingerprint, immutablePath);
            memory.put(key, entry);
            if (persistent) {
                submitPersistence(memory, store, key, entry, dimensionIdForLog);
            }
        }
    }

    private static void submitPersistence(ConcurrentHashMap<PlannedPathKey, Entry> memory, PlannedPathStore store,
                                          PlannedPathKey key,
                                          Entry entry,
                                          Object dimensionIdForLog) {
        PENDING_WRITES.incrementAndGet();
        try {
            writeExecutor().execute(() -> {
                try {
                    PlannedPathIo.locked(store, key, () -> {
                        if (memory.get(key) != entry) return null;
                        store.save(key, entry.fingerprint(), entry.path());
                        return null;
                    });
                } catch (IOException failure) {
                    LOGGER.warn("持久化待生成路径失败 dimension={} key={}", dimensionIdForLog, key, failure);
                } catch (RuntimeException failure) {
                    TaskFailures.rethrowIfCancelledOrFatal(failure);
                    LOGGER.warn("持久化待生成路径异常 dimension={} key={}", dimensionIdForLog, key, failure);
                } finally {
                    PENDING_WRITES.decrementAndGet();
                }
            });
        } catch (RuntimeException | Error rejected) {
            PENDING_WRITES.decrementAndGet();
            throw rejected;
        }
    }

    private static final AtomicInteger PENDING_WRITES = new AtomicInteger();
    private static volatile ExecutorService WRITE_EXECUTOR;
    private static volatile int WRITE_EXECUTOR_CAPACITY;

    private static ExecutorService writeExecutor() {
        ExecutorService executor = WRITE_EXECUTOR;
        if (executor != null) return executor;
        synchronized (PlannedPathCache.class) {
            if (WRITE_EXECUTOR == null) {
                if (net.shiroha233.roadweaver.runtime.RoadLifecycle.isStopping())
                    throw new java.util.concurrent.RejectedExecutionException("道路路径写入器正在停止");
                int workers = Math.max(1, Math.min(4, ThreadPoolManager.initialGenerationThreadCapacity()));
                WRITE_EXECUTOR_CAPACITY = workers;
                WRITE_EXECUTOR = Executors.newFixedThreadPool(workers, runnable -> {
                    Thread thread = new Thread(runnable, "RW-PlannedPathWriter");
                    thread.setDaemon(true);
                    return thread;
                });
            }
            return WRITE_EXECUTOR;
        }
    }

    /** 写线程受开局通道预算及固定上限约束，避免规划批次创建无界线程。 */
    static int writeExecutorCapacity() {
        writeExecutor();
        return WRITE_EXECUTOR_CAPACITY;
    }

    private static void awaitPendingWrites(long timeout, TimeUnit unit) {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (PENDING_WRITES.get() > 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    public static Optional<List<BlockPos>> find(ServerLevel level,
                                                StructureConnection connection,
                                                TerrainSamplingMode effectiveMode,
                                                PathfindingCostConfig config) {
        if (level == null || connection == null || effectiveMode == null || config == null) return Optional.empty();
        var entry = findEntry(level, PlannedPathKey.of(connection), fingerprintOrNull(level, effectiveMode, config));
        return entry == null ? Optional.empty() : Optional.of(entry.path());
    }

    /** 同一轮选路或预热共用配置指纹，逐路读取当前稿，遇到首条缺稿可以立即结束。 */
    public static Function<StructureConnection, List<BlockPos>> batchReader(ServerLevel level,
            TerrainSamplingMode mode, PathfindingCostConfig cost) {
        return reader(level, mode, cost);
    }

    public static DraftReader reader(ServerLevel level, TerrainSamplingMode mode, PathfindingCostConfig cost) {
        return new DraftReader(level, fingerprintOrNull(level, mode, cost));
    }

    /** 续建用实际读取指纹判断配置是否仍匹配，避免每批配置副本使共用段索引失效。 */
    public record DraftReader(ServerLevel level, String fingerprint)
            implements Function<StructureConnection, List<BlockPos>> {
        /** 只保存端点和发布标记，已撤回的长路线可以随即回收。 */
        public record Stamp(PlannedPathKey key, Object revision) {
            public boolean current(ServerLevel level) {
                return PlannedPathCache.revision(level, key) == revision;
            }
        }

        public Stamp stamp(StructureConnection edge, List<BlockPos> path) {
            var key = PlannedPathKey.of(edge);
            var version = revision(level, key, path);
            return version == null ? null : new Stamp(key, version);
        }

        @Override public List<BlockPos> apply(StructureConnection edge) {
            if (edge == null) return List.of();
            var entry = findEntry(level, PlannedPathKey.of(edge), fingerprint);
            return entry == null ? List.of() : entry.path();
        }
    }

    /** 补稿时对整批只编码一次配置。路径与发布标记必须来自同一次缓存读取。 */
    public static Map<StructureConnection, Draft> drafts(ServerLevel level, List<StructureConnection> tasks,
            TerrainSamplingMode mode, PathfindingCostConfig cost) {
        var fingerprint = fingerprintOrNull(level, mode, cost);
        var found = new LinkedHashMap<StructureConnection, Draft>();
        for (var edge : tasks) {
            TaskFailures.throwIfInterrupted();
            var entry = findEntry(level, PlannedPathKey.of(edge), fingerprint);
            if (entry != null && entry.path().size() >= 2) found.put(edge, new Draft(entry.path(), entry.revision()));
        }
        return found;
    }

    public record Draft(List<BlockPos> path, Object revision) {}

    private static Entry findEntry(ServerLevel level, PlannedPathKey key, String computedFingerprint) {
        boolean persistent = computedFingerprint != null;
        String fingerprint = persistent ? computedFingerprint : "";
        ConcurrentHashMap<PlannedPathKey, Entry> memory = memory(level);
        Entry cached = memory.get(key);
        if (cached != null && cached.fingerprint().equals(fingerprint)) {
            return cached;
        }
        if (!persistent) return null;
        Entry loaded;
        PlannedPathStore store = store(level);
        try {
            loaded = PlannedPathIo.locked(store, key, () -> {
                Entry current = memory.get(key);
                if (current != null && current.fingerprint().equals(fingerprint)) return current;
                var candidate = store.load(key, fingerprint).map(path -> new Entry(fingerprint, path)).orElse(null);
                // 读盘期间可发布新路径，旧读取只能替换自己看到的版本。
                if (candidate != null) {
                    if (current == null) memory.putIfAbsent(key, candidate);
                    else memory.replace(key, current, candidate);
                }
                return memory.get(key);
            });
        } catch (IOException failure) {
            LOGGER.warn("读取待生成路径失败 dimension={} key={}", level.dimension().location(), key, failure);
            return null;
        }
        return loaded != null && loaded.fingerprint().equals(fingerprint) ? loaded : null;
    }

    public static void discard(ServerLevel level, StructureConnection connection) {
        if (level == null || connection == null) return;
        // 路径退出规划态时清掉该连接的AUTO倾向，后续同端点新路线重新计算。

        RouteProfileTendency.clear(connection);
        PlannedPathKey key = PlannedPathKey.of(connection);
        discard(level, key, false);
    }

    /** 扩域重算可直接按本轮路径身份失效，覆盖本轮新发现的连接。 */
    public static void discard(ServerLevel level, PlannedPathKey key) {
        discard(level, key, true);
    }

    private static void discard(ServerLevel level, PlannedPathKey key, boolean invalidateDonor) {
        synchronized (BY_LEVEL) {
            ConcurrentHashMap<PlannedPathKey, List<ReuseRange>> reuse = REUSE_BY_LEVEL.get(level);
            if (reuse != null) {
                reuse.remove(key);
                if (invalidateDonor) reuse.replaceAll((branch, ranges) -> ranges.stream()
                        .filter(range -> !range.primaryKey().equals(key)).toList());
            }
        }
        discardInternal(memory(level), store(level), key);
    }

    static void discardInternal(ConcurrentHashMap<PlannedPathKey, Entry> memory,
                                PlannedPathStore store, PlannedPathKey key) {
        try {
            PlannedPathIo.locked(store, key, () -> {
                memory.remove(key);
                store.delete(key);
                return null;
            });
        } catch (IOException failure) {
            LOGGER.warn("删除待生成路径失败 key={}", key, failure);
        }
    }

    public static void clear(ServerLevel level) {
        net.shiroha233.roadweaver.pathlogic.grade.UnknownEndpointHeightRegistry.clear(level);
        if (level == null) return;
        awaitPendingWrites(5, TimeUnit.SECONDS);
        synchronized (BY_LEVEL) {
            var removed = BY_LEVEL.remove(level);
            if (removed != null) removed.clear();
            REUSE_BY_LEVEL.remove(level);
        }
        synchronized (STORES) {
            STORES.remove(level);
        }
    }

    public static void clearAll() {
        // 清除内存前有界等待持久化写入，保存已经完成的规划成果。

        awaitPendingWrites(5, TimeUnit.SECONDS);
        synchronized (PlannedPathCache.class) {
            if (WRITE_EXECUTOR != null) WRITE_EXECUTOR.shutdown();
            WRITE_EXECUTOR = null;
            WRITE_EXECUTOR_CAPACITY = 0;
        }
        RouteProfileTendency.clearAll();
        net.shiroha233.roadweaver.pathlogic.grade.UnknownEndpointHeightRegistry.clearAll();
        synchronized (BY_LEVEL) {
            BY_LEVEL.values().forEach(Map::clear);
            BY_LEVEL.clear();
            REUSE_BY_LEVEL.clear();
        }
        synchronized (STORES) {
            STORES.clear();
        }
    }

    /** 共用站点匹配的水平容差。 */
    private static final int REUSE_MATCH_TOLERANCE =
            Math.max(1, net.shiroha233.roadweaver.core.constants.RoadConstants.ROAD_SNAP_THRESHOLD);
    /** 严格匹配完全无共享段时才扩大到兼容容差，仍须方向、高度及最短连续段校验。 */
    private static final int REUSE_MATCH_WIDE_TOLERANCE =
            Math.max(REUSE_MATCH_TOLERANCE, REUSE_MATCH_TOLERANCE * 3);
    /** 共用站点匹配的最大高度差，避免误合并分层交叉。 */
    private static final int REUSE_MATCH_MAX_HEIGHT_DELTA = 1;
    /** 至少连续若干站才形成共用段，避免偶然交叉就让出路面。 */
    private static final int REUSE_MATCH_MIN_RUN = 4;

    /** 记录主路身份而非主路坐标冒充次路站点；消费时按次路真实最终几何匹配。 */
    public static void recordReuse(ServerLevel level, StructureConnection connection,
                                   PlannedPathKey primaryKey, List<BlockPos> primaryPath) {
        if (level == null || connection == null || primaryKey == null) return;
        PlannedPathKey key = PlannedPathKey.of(connection);
        if (key.equals(primaryKey)) return;
        if (primaryPath == null || primaryPath.isEmpty()) return;
        synchronized (BY_LEVEL) {
            REUSE_BY_LEVEL.computeIfAbsent(level, ignored -> new ConcurrentHashMap<>())
                    .compute(key, (ignored, existing) -> {
                        List<ReuseRange> ranges = new java.util.ArrayList<>(existing == null
                                ? List.of() : existing);
                        // 按主路身份去重，主路坐标重新精采后仍属于同一共用关系。

                        boolean known = false;
                        for (ReuseRange current : ranges) {
                            if (current.primaryKey().equals(primaryKey)) {
                                known = true;
                                break;
                            }
                        }
                        if (!known) ranges.add(new ReuseRange(primaryKey, primaryPath, Math.max(1,
                                net.shiroha233.roadweaver.pathfinding.sampling.FastHeightSampler.verticalSampleStep(level) - 1)));
                        return List.copyOf(ranges);
                    });
        }
    }

    /** 从规划归属映射到最终次路的NETWORK_REUSE跨度，距离、高度与连续段均须满足。 */
    public static List<RoadSpan> plannedReuseSpans(ServerLevel level,
                                                   StructureConnection connection,
                                                   List<RoadSegmentPlacement> segments) {
        if (level == null || connection == null || segments == null || segments.size() < 2) return List.of();
        List<ReuseRange> ranges;
        synchronized (BY_LEVEL) {
            ConcurrentHashMap<PlannedPathKey, List<ReuseRange>> reuse = REUSE_BY_LEVEL.get(level);
            ranges = reuse == null ? null : reuse.get(PlannedPathKey.of(connection));
        }
        if (ranges == null || ranges.isEmpty()) return List.of();

        List<RoadSpan> result = new java.util.ArrayList<>();
        int droppedNoPrimary = 0;
        int droppedNoOverlap = 0;
        int droppedTooShort = 0;
        for (ReuseRange range : ranges) {
            // 记录随附主路坐标快照，主路生成并清缓存后，次路仍能识别共用走廊。

            List<BlockPos> primaryPath = range.primaryPath();
            if (primaryPath == null || primaryPath.isEmpty()) {
                droppedNoPrimary++;
                continue;
            }
            boolean[] shared = sharedStations(primaryPath, segments, range.heightTolerance());
            int runStart = -1;
            int runs = 0;
            int stations = 0;
            for (int i = 0; i <= shared.length; i++) {
                boolean inside = i < shared.length && shared[i];
                if (inside) {
                    if (runStart < 0) runStart = i;
                    stations++;
                    continue;
                }
                if (runStart >= 0 && i - runStart >= REUSE_MATCH_MIN_RUN) {
                    result.add(new RoadSpan(segments.get(runStart).middlePos(),
                            segments.get(i - 1).middlePos(), SpanType.NETWORK_REUSE));
                    runs++;
                } else if (runStart >= 0) {
                    droppedTooShort++;
                }
                runStart = -1;
            }
            if (runs == 0) droppedNoOverlap++;
            if (runs > 0) {
                LOGGER.info("【规划路径已匹配既有主路复用段】 " + "RoadWeaver planned reuse matched primary={} connection={}->{} "
                                + "runs={} stations={} segments={}",
                        range.primaryKey(), connection.from(), connection.to(),
                        runs, stations, segments.size());
            }
        }
        if (droppedNoPrimary > 0 || droppedNoOverlap > 0 || droppedTooShort > 0) {
            LOGGER.info("【规划复用范围筛选与丢弃原因统计】 " + "RoadWeaver planned reuse dropped ranges={} kept={} noPrimaryPath={} "
                            + "noOverlap={} shortRuns={} segments={} connection={}->{}",
                    ranges.size(), result.size(), droppedNoPrimary, droppedNoOverlap,
                    droppedTooShort, segments.size(), connection.from(), connection.to());
        }
        return List.copyOf(result);
    }

    /** 同时匹配水平距离与记录高程，避免把仅XZ接近的立交当作共用地面走廊。 */
    static boolean[] sharedStations(List<BlockPos> primary,
                                    List<RoadSegmentPlacement> segments) {
        return sharedStations(primary, segments, REUSE_MATCH_MAX_HEIGHT_DELTA);
    }

    /** 规划粗稿保留其量化窗口，最终是否让出施工仍由实际主路路面确认。 */
    static boolean[] sharedStations(List<BlockPos> primary, List<RoadSegmentPlacement> segments, int heightTolerance) {
        boolean[] shared = new boolean[segments.size()];
        if (primary == null || primary.isEmpty()) return shared;
        // 先用标准容差匹配，完全没有合格连续段时再用宽容差，适应后处理及村界裁切造成的偏移。

        int[] tolerances = {REUSE_MATCH_TOLERANCE, REUSE_MATCH_WIDE_TOLERANCE};
        matchAtTolerance(primary, segments, shared, tolerances[0], heightTolerance);
        if (hasRun(shared)) return shared;
        matchAtTolerance(primary, segments, shared, tolerances[1], heightTolerance);
        return shared;
    }

    /** 掩码须包含达到最短长度的连续段，孤立真值不能持久为共用跨度。 */
    private static boolean hasRun(boolean[] mask) {
        int run = 0;
        for (boolean value : mask) {
            run = value ? run + 1 : 0;
            if (run >= REUSE_MATCH_MIN_RUN) return true;
        }
        return false;
    }

    private static void matchAtTolerance(List<BlockPos> primary,
                                         List<RoadSegmentPlacement> segments,
                                         boolean[] shared,
                                         int tolerance, int heightTolerance) {
        java.util.Arrays.fill(shared, false);
        int cell = Math.max(1, tolerance);
        // 按容差尺寸分桶主路，避免逐站与整条主路两两比较。

        Map<Long, List<BlockPos>> grid = new java.util.HashMap<>();
        for (BlockPos point : primary) {
            if (point == null) continue;
            grid.computeIfAbsent(cellKey(Math.floorDiv(point.getX(), cell),
                            Math.floorDiv(point.getZ(), cell)),
                    ignored -> new java.util.ArrayList<>()).add(point);
        }
        // 容差内候选最多位于相邻一格桶，查询与建桶使用相同的格坐标。

        for (int i = 0; i < segments.size(); i++) {
            RoadSegmentPlacement segment = segments.get(i);
            if (segment == null || segment.middlePos() == null) continue;
            BlockPos middle = segment.middlePos();
            int gx = Math.floorDiv(middle.getX(), cell);
            int gz = Math.floorDiv(middle.getZ(), cell);
            boolean found = false;
            outer:
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    List<BlockPos> bucket = grid.get(cellKey(gx + dx, gz + dz));
                    if (bucket == null) continue;
                    for (BlockPos point : bucket) {
                        if (Math.max(Math.abs(point.getX() - middle.getX()),
                                Math.abs(point.getZ() - middle.getZ())) > tolerance) continue;
                        if (Math.abs((long) point.getY() - middle.getY()) > Math.max(1, heightTolerance)) continue;
                        found = true;
                        break outer;
                    }
                }
            }
            shared[i] = found;
        }
    }

    /** 输入已是分桶格坐标，不能再次按世界坐标缩放。 */
    private static long cellKey(int gridX, int gridZ) {
        return ((long) gridX << 32) ^ (gridZ & 0xffffffffL);
    }

    private static ConcurrentHashMap<PlannedPathKey, Entry> memory(ServerLevel level) {
        synchronized (BY_LEVEL) {
            return BY_LEVEL.computeIfAbsent(level, ignored -> new ConcurrentHashMap<>());
        }
    }

    /** 保留主路身份及其规划坐标快照，避免主路生成后缓存驱逐让次路丢失共用决策。 */
    public record ReuseRange(PlannedPathKey primaryKey, List<BlockPos> primaryPath, int heightTolerance) {
        public ReuseRange {
            primaryPath = primaryPath == null ? List.of() : List.copyOf(primaryPath);
        }
    }

    private static PlannedPathStore store(ServerLevel level) {
        // 每个世界复用一个无状态存储路径对象，减少写任务重复分配。

        synchronized (STORES) {
            PlannedPathStore cached = STORES.get(level);
            if (cached != null) return cached;
            PlannedPathStore created = new FilePlannedPathStore(
                    FileStoragePathResolver.categoryRoot(level, "planned_paths"));
            STORES.put(level, created);
            return created;
        }
    }

    private static final Map<ServerLevel, PlannedPathStore> STORES =
            Collections.synchronizedMap(new IdentityHashMap<>());

    private static String fingerprintOrNull(ServerLevel level,
                                            TerrainSamplingMode effectiveMode,
                                            PathfindingCostConfig config) {
        try {
            return PlannedPathFingerprintService.create(
                    WorldgenFingerprintService.forLevel(level, PATH_WORLDGEN_SCHEMA),
                    effectiveMode,
                    config);
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("计算待生成路径指纹失败 dimension={}，仅使用内存路径",
                    level.dimension().location(), failure);
            return null;
        }
    }

    record Entry(String fingerprint, List<BlockPos> path, Object revision) {
        Entry(String fingerprint, List<BlockPos> path) {
            this(fingerprint, path, new Object());
        }
    }
}
