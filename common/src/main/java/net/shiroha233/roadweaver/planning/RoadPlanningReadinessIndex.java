/* 文件职责：协调主世界每个 32×32 区块区域的规划请求、状态发布和道路与河流供给。 */
package net.shiroha233.roadweaver.planning;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprintService;
import net.shiroha233.roadweaver.persistence.files.FileStoragePathResolver;
import net.shiroha233.roadweaver.persistence.files.InitialGenerationCheckpointStore;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.shiroha233.roadweaver.planning.ReadinessRegionTable.Entry;
import net.shiroha233.roadweaver.planning.ReadinessRegionTable.State;
import net.shiroha233.roadweaver.planning.ReadinessRegionTable.Snapshot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 对外提供区域规划就绪查询。READY 表示覆盖记录已持久化，区块施工另由生成流程推进。
 * {@link ReadinessRegionTable} 维护状态与积压量，队列提供待选区域，在途集合防止重复启动。
 * {@link ReadinessCoverageStore} 保存世界覆盖记录，{@link ReadinessPathCache} 复用近期路径查询。
 */
public final class RoadPlanningReadinessIndex {
    public static final int REGION_CHUNKS = 32;

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final boolean READINESS_TIMINGS = "on".equalsIgnoreCase(
            System.getProperty("roadweaver.chunkyReadinessTimings", "off"));
    private static final int READINESS_SCHEMA = ReadinessCoverageStore.SCHEMA;
    private static final int PLAN_MARGIN_CHUNKS = REGION_CHUNKS;
    private static final int FALLBACK_CORRIDOR_CHUNKS = 12;
    private static final int MAX_PLAN_ATTEMPTS = 3;
    private static final String READY_FILE = "chunky-ready-regions-v2.txt";

    private static final Map<WorldKey, ReadinessCoverageStore> WORLDS = new ConcurrentHashMap<>();
    private static final ReadinessRegionTable<RegionKey, WorldKey> ENTRIES =
            new ReadinessRegionTable<>(RegionKey::world);
    private static final Map<WorldKey, ReadinessPathCache> PLANNED_PATHS =
            new ConcurrentHashMap<>();
    private static final ConcurrentLinkedQueue<RegionKey> QUEUE = new ConcurrentLinkedQueue<>();
    private static final Set<RegionKey> ACTIVE = ConcurrentHashMap.newKeySet();
    private static volatile boolean runtimePausedForDimension;
    private static volatile int currentSupplyLanes = 0;
    private static volatile int currentStreamsThreads = 0;

    // 时钟仅用于周期诊断。调度直接读取状态转换后的计数，同一游戏刻内即可观察变化。
    private static final java.util.concurrent.atomic.AtomicLong CURRENT_TICK =
            new java.util.concurrent.atomic.AtomicLong();

    /** 测试读取已处理的主世界游戏刻计数。 */
    static long currentTickForTest() {
        return CURRENT_TICK.get();
    }

    private RoadPlanningReadinessIndex() {
    }

    /** 为外部预生成器保留稳定可反射入口，签名变更须同步消费者。 */
    public static String requestRegion(Object levelObject, int regionX, int regionZ) {
        if (!(levelObject instanceof ServerLevel level) || !Level.OVERWORLD.equals(level.dimension())) {
            return State.UNSUPPORTED.name();
        }
        ReadinessCoverageStore world = worldState(level);
        long packed = packRegion(regionX, regionZ);
        if (world.contains(packed)) return State.READY.name();

        RegionKey key = key(level, regionX, regionZ);

        // 先读已有运行态，再判断容量和复用初始覆盖，避免重复查询检查点与连接表。
        // FAILED在重试额度内重新入队；其它已有状态直接返回。
        Entry existing = ENTRIES.get(key);
        if (existing != null) return queueRequest(world, key, existing, false);

        // 满额时对外返回QUEUED，由Chunky重试；本次请求尚未写入队列或台账。
        if (backlogSaturated(worldKey(level))) {
            return State.QUEUED.name();
        }

        if (adoptCompletedInitialCoverage(level, regionX, regionZ)) return State.READY.name();

        Entry created = new Entry(State.QUEUED);
        Entry entry = ENTRIES.putIfAbsent(key, created);
        return queueRequest(world, key, entry == null ? created : entry, entry == null);
    }

    /** 首次查询和登记之间可能完成了开局批写。登记后再查一次，接住刚错过批次的请求。 */
    private static String queueRequest(ReadinessCoverageStore store, RegionKey key, Entry entry, boolean created) {
        if (applyCoverage(store, key, entry)) return State.READY.name();
        if (created || entry.state() == State.FAILED && entry.attempts < MAX_PLAN_ATTEMPTS
                && ENTRIES.transitionFrom(key, entry, State.FAILED, State.QUEUED)) {
            QUEUE.add(key);
            LOGGER.info("【区域规划请求已加入Chunky就绪队列】 region=[{},{}]", key.regionX, key.regionZ);
        }
        return entry.state().name();
    }

    /** 单个世界中QUEUED与PLANNING区域的总数上限，饱和后等待调用方重试。 */
    private static final int MAX_BACKLOG_REGIONS = 512;

    /** 唯一区域的 QUEUED + PLANNING 为实际积压；历史 READY 和重复队列键不占名额。 */
    private static boolean backlogSaturated(WorldKey world) {
        return supplySnapshot(world).pending() >= MAX_BACKLOG_REGIONS;
    }

    /** 只读就绪查询供外部预生成器使用，不能因查询创建施工任务。 */
    public static String regionState(Object levelObject, int regionX, int regionZ) {
        if (!(levelObject instanceof ServerLevel level) || !Level.OVERWORLD.equals(level.dimension())) {
            return State.UNSUPPORTED.name();
        }
        if (worldState(level).contains(packRegion(regionX, regionZ))) return State.READY.name();
        Entry entry = ENTRIES.get(key(level, regionX, regionZ));
        return entry == null ? State.UNPLANNED.name() : entry.state().name();
    }

    public static String progressSummary(Object levelObject) {
        if (!(levelObject instanceof ServerLevel level)) return "RoadWeaver unavailable";
        WorldKey worldKey = worldKey(level);
        // 进度与调度读取同一口径，避免两个独立扫描在并发转换间互相矛盾。
        Snapshot supply = supplySnapshot(worldKey);
        boolean yielding = RuntimeLoadPolicy.isChunkyRunning();
        return "ready=" + worldState(level).size()
                + ", queued=" + supply.queued()
                + ", planning=" + supply.planning()
                + ", readyAhead=" + supply.readyAhead()
                + ", yielding=" + yielding
                + ", lanes=" + (yielding ? 0 : currentSupplyLanes)
                + ", streams=" + (yielding ? 0 : currentStreamsThreads)
                + ", failed=" + supply.failed();
    }

    /** 接收外部预生成生命周期信号，避免误把普通游玩当独占生成。 */
    public static void setChunkyPreflightActive(boolean active) {
        RuntimeLoadPolicy.setChunkyPreflightActive(active);
    }

    /** 在Chunky占用世界生成时切换道路协作预算，不接管Chunky调度。 */
    public static void setChunkyExclusiveActive(boolean active) {
        RuntimeLoadPolicy.setChunkyExclusiveActive(active);
    }

    /** 区域被Chunky接受后通知协调器，避免同一READY反复供给。 */
    public static void markRegionDispatched(Object levelObject, int regionX, int regionZ) {
        if (!(levelObject instanceof ServerLevel level) || !Level.OVERWORLD.equals(level.dimension())) return;
        ENTRIES.markDispatched(key(level, regionX, regionZ));
    }

    /** 主世界每次调度按积压量、提前就绪量及现有供给计算并发上限，再补足在途任务。 */
    public static void tick(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        // 暂停期间也推进诊断时钟；状态计数随每次转换立即更新。
        long tick = CURRENT_TICK.incrementAndGet();
        if (runtimePausedForDimension) return;
        var store = worldState(level);
        WorldKey world = worldKey(level);
        // 先发布上一刻已完成的区域，再按剩余积压补位。没有空闲通道也要收取结果。
        if (!ACTIVE.isEmpty()) {
            drainCompleted(store, world, key -> regionPlanningDataReady(level, key.regionX, key.regionZ));
        }
        // 每二十个游戏刻计时一次，减少诊断对调度的干扰。
        boolean sampleScan = READINESS_TIMINGS && tick % 20L == 0L;
        long scanStart = sampleScan ? System.nanoTime() : 0L;
        Snapshot supply = supplySnapshot(world);
        if (sampleScan) {
            long scanUs = (System.nanoTime() - scanStart) / 1000;
            LOGGER.info("【READY即时统计读取耗时】 " + "[CHUNKY-READINESS-TIMING] phase=scan source=incremental tick={} entriesApprox={} queued={} planning={} readyAhead={} scanUs={}",
                    tick, ENTRIES.size(), supply.queued(), supply.planning(), supply.readyAhead(), scanUs);
        }
        int desiredLanes = RuntimeLoadPolicy.recommendedCoordinatorLanes(
                supply.pending(), supply.readyAhead(), currentSupplyLanes);
        applySupplyCapacity(desiredLanes, supply);
        if (desiredLanes <= 0) return;

        int activeForWorld = activeCount(world);
        while (activeForWorld < desiredLanes) {
            RegionKey activeKey = pollForWorld(world);
            if (activeKey == null) return;
            Entry entry = ENTRIES.get(activeKey);
            if (entry == null || entry.state() != State.QUEUED || applyCoverage(store, activeKey, entry)) continue;
            if (!ACTIVE.add(activeKey)) continue;
            if (!ENTRIES.transitionFrom(activeKey, entry, State.QUEUED, State.PLANNING)) {
                ACTIVE.remove(activeKey);
                continue;
            }
            startPlanning(level, activeKey, entry);
            activeForWorld++;
        }
    }

    /** 初始道路分片与状态提交后再发布覆盖，避免先报READY后存盘。 */
    public static void markInitialCoverageReady(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        var area = InitialGenerationCheckpointStore.initialArea(level);
        if (area == null) return;
        // 初始规划已提交，整批共用同一份连接表。已取得路径的边对所有区域都满足就绪条件。
        var active = WorldDataProvider.getInstance().connectionSnapshot(level).active();
        var unresolved = active.stream().filter(edge -> plannedPath(level, edge) == null).toList();
        var world = worldKey(level);
        var regions = new ArrayList<Long>();
        for (int regionX = Math.floorDiv(area.minChunkX(), REGION_CHUNKS);
             regionX <= Math.floorDiv(area.maxChunkX(), REGION_CHUNKS); regionX++) {
            for (int regionZ = Math.floorDiv(area.minChunkZ(), REGION_CHUNKS);
                 regionZ <= Math.floorDiv(area.maxChunkZ(), REGION_CHUNKS); regionZ++) {
                if (!coverageContainsRegion(area, regionX, regionZ)) continue;
                var key = new RegionKey(world, regionX, regionZ);
                if (unresolved.stream().anyMatch(edge -> corridorTouchesRegion(edge, key))) continue;
                regions.add(packRegion(regionX, regionZ));
            }
        }
        int marked;
        try {
            marked = commitCoverage(worldState(level), world, regions);
        } catch (IOException | RuntimeException failure) {
            // 批量替换失败时沿用上次提交。后续区域请求仍会独立核验并重试。
            LOGGER.error("【初始READY覆盖持久化失败】 regions={}", regions.size(), failure);
            return;
        }
        LOGGER.info("【初始Chunky规划覆盖已登记】 " + "RoadWeaver registered initial Chunky-ready coverage: marked={} {}.",
                marked, progressSummary(level));
    }

    /** 只回看本批区域，提交期间新登记的请求也能收到 READY。 */
    private static int commitCoverage(ReadinessCoverageStore store, WorldKey world, List<Long> regions) throws IOException {
        int marked = store.markAllReady(regions);
        for (long packed : regions) {
            var key = new RegionKey(world, (int) (packed >> 32), (int) packed);
            var entry = ENTRIES.get(key);
            if (entry != null) applyCoverage(store, key, entry);
        }
        return marked;
    }

    /** 当前连接触及正在规划的区域时，为协调器保留处理通道。 */
    public static boolean shouldReserveForCoordinator(ServerLevel level, StructureConnection connection) {
        if (level == null || connection == null) return false;
        WorldKey world = worldKey(level);
        for (RegionKey activeKey : ACTIVE) {
            if (!activeKey.world.equals(world)) continue;
            Entry entry = ENTRIES.get(activeKey);
            if (entry != null && entry.state() == State.PLANNING
                    && connectionTouchesRegion(level, connection, activeKey)) return true;
        }
        return false;
    }

    public static void clearRuntime() {
        for (Entry entry : ENTRIES.values()) {
            CompletableFuture<Void> future = entry.planningFuture;
            if (future != null) future.cancel(true);
        }
        ENTRIES.clear();
        QUEUE.clear();
        ACTIVE.clear();
        // 同步写入也必须先排空，再允许同一路径的新会话加载或提交。
        for (ReadinessCoverageStore store : WORLDS.values()) store.close();
        WORLDS.clear();
        PLANNED_PATHS.clear();
        RuntimeLoadPolicy.setChunkyPreflightActive(false);
        RuntimeLoadPolicy.setChunkyExclusiveActive(false);
        currentSupplyLanes = 0;
        currentStreamsThreads = 0;
        ThreadPoolManager.setChunkySupplyThreads(0);
        RuntimeLoadPolicy.setStreamsSupplyThreads(0);
        runtimePausedForDimension = false;
    }

    /**
     * 维度暂停时取消在途的就绪任务，将规划中的区域退回队列，清零两类供给及其本地记录。
     * 恢复后的首个主世界调度周期重新分配通道。外部预生成器管理自身的暂停与恢复。
     */
    public static void setRuntimePausedForDimension(boolean paused) {
        if (runtimePausedForDimension == paused) return;
        runtimePausedForDimension = paused;
        if (!paused) {
            LOGGER.info("【返回主世界，恢复Chunky就绪规划】 " + "RoadWeaver Chunky readiness planning resumed in minecraft:overworld.");
            return;
        }
        for (Map.Entry<RegionKey, Entry> candidate : ENTRIES.entrySet()) {
            Entry entry = candidate.getValue();
            CompletableFuture<Void> future = entry.planningFuture;
            if (future != null) future.cancel(true);
            entry.planningFuture = null;
            ENTRIES.transitionFrom(candidate.getKey(), entry, State.PLANNING, State.QUEUED);
        }
        ACTIVE.clear();
        QUEUE.clear();
        for (Map.Entry<RegionKey, Entry> queued : ENTRIES.entrySet()) {
            if (queued.getValue().state() == State.QUEUED) QUEUE.add(queued.getKey());
        }
        currentSupplyLanes = 0;
        currentStreamsThreads = 0;
        ThreadPoolManager.setChunkySupplyThreads(0);
        RuntimeLoadPolicy.setStreamsSupplyThreads(0);
        LOGGER.info("【离开主世界，暂停Chunky就绪规划】 " + "RoadWeaver Chunky readiness planning paused outside minecraft:overworld.");
    }

    private static void startPlanning(ServerLevel level, RegionKey key, Entry entry) {
        int attempt = ++entry.attempts;
        entry.planningStartedAtNanos = System.nanoTime();
        int minChunkX = key.regionX * REGION_CHUNKS - PLAN_MARGIN_CHUNKS;
        int minChunkZ = key.regionZ * REGION_CHUNKS - PLAN_MARGIN_CHUNKS;
        int maxChunkX = (key.regionX + 1) * REGION_CHUNKS - 1 + PLAN_MARGIN_CHUNKS;
        int maxChunkZ = (key.regionZ + 1) * REGION_CHUNKS - 1 + PLAN_MARGIN_CHUNKS;
        long epoch = ThreadPoolManager.currentEpoch();
        LOGGER.info("【开始准备Chunky区域，当前重试次数如下】 " + "RoadWeaver preparing Chunky region [{},{}], attempt={}/{} with guaranteed coordinator progress.",
                key.regionX, key.regionZ, entry.attempts, MAX_PLAN_ATTEMPTS);
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("readiness.region.begin", key.regionX + "," + key.regionZ,
                    "attempt=" + entry.attempts + " epoch=" + epoch
                            + " min_chunk=" + minChunkX + "," + minChunkZ
                            + " max_chunk=" + maxChunkX + "," + maxChunkZ);
        }
        entry.planningEpoch = epoch;
        entry.planningFuture = AsyncPlanningOps.planRectForChunkyAsync(
                level, minChunkX << 4, minChunkZ << 4, (maxChunkX << 4) + 15, (maxChunkZ << 4) + 15)
                .thenCompose(ignored -> prepareStreams(
                        () -> !RoadLifecycle.isStopping() && ThreadPoolManager.isEpoch(epoch)
                                && ENTRIES.get(key) == entry && entry.attempts == attempt && entry.state() == State.PLANNING
                                && regionPlanningDataReady(level, key.regionX, key.regionZ),
                        () -> prewarmRegionStreamsAsync(level, key), level.getServer()));
    }

    /** 邻区可能刚好补齐走廊草稿。补齐后仍须串上真实河流任务，持续缺稿沿用区域重试额度。 */
    static CompletableFuture<Void> prepareStreams(BooleanSupplier pathsReady,
            Supplier<CompletableFuture<Void>> prewarm, Executor server) {
        if (pathsReady.getAsBoolean()) return prewarm.get();
        return CompletableFuture.supplyAsync(pathsReady::getAsBoolean, server)
                .thenCompose(ready -> ready ? prewarm.get()
                        : CompletableFuture.failedFuture(new IllegalStateException("missing planned path before stream prewarm")));
    }

    /** 准备当前区域所需的Streams河流数据。 */
    private static CompletableFuture<Void> prewarmRegionStreamsAsync(
            ServerLevel level, RegionKey region) {
        if (!StreamsReflowingCompat.requiresPrewarm()) return CompletableFuture.completedFuture(null);
        List<BlockPos> positions = new ArrayList<>();
        var seen = new LongOpenHashSet();
        // 已结案的连接也可能保留穿过本区域的草稿，河流预热仍按完整表取路径。
        for (var connection : WorldDataProvider.getInstance().connectionSnapshot(level).all()) {
            List<BlockPos> path = plannedPath(level, connection);
            if (path == null || !pathTouchesRegion(path, region)) continue;
            for (BlockPos position : path) {
                if (position == null) continue;
                long key = ((long) position.getX() << 32) ^ (position.getZ() & 0xffffffffL);
                if (seen.add(key)) positions.add(new BlockPos(position.getX(), 0, position.getZ()));
            }
        }
        if (positions.isEmpty()) return CompletableFuture.completedFuture(null);
        LOGGER.info("【Chunky区域河流预热开始】 " + "RoadWeaver Chunky prewarm phase=PREWARM region=[{},{}] positions={}",
                region.regionX, region.regionZ, positions.size());
        return StreamsReflowingCompat.prewarmRoutesAsync(level, positions,
                "chunky-region-" + region.regionX + "," + region.regionZ);
    }

    private static boolean adoptCompletedInitialCoverage(ServerLevel level, int regionX, int regionZ) {
        // 开局仍在运行时直接返回，完成后再检查持久化覆盖与区域路径。
        if (InitialGenManager.isActive()) return false;
        if (InitialGenManager.shouldRunInitialGeneration(level)) return false;
        var area = InitialGenerationCheckpointStore.initialArea(level);
        if (!coverageContainsRegion(area, regionX, regionZ)) return false;
        if (!regionPlanningDataReady(level, regionX, regionZ)) return false;
        return adoptCoverageReady(worldState(level), key(level, regionX, regionZ));
    }

    private static boolean adoptCoverageReady(ReadinessCoverageStore store, RegionKey key) {
        try {
            if (markCoverageReady(store, key)) {
                LOGGER.info("【已复用初始规划覆盖作为Chunky就绪结果】 " + "RoadWeaver adopted existing initial planning coverage for Chunky region [{},{}].",
                        key.regionX, key.regionZ);
            }
            return true;
        } catch (IOException | RuntimeException failure) {
            // 写失败不能仍向 requestRegion 返回 READY；让它走原有入队与限次重试。
            LOGGER.error("【复用READY覆盖时持久化失败】 " + "RoadWeaver could not persist adopted readiness region [{},{}].", key.regionX, key.regionZ, failure);
            return false;
        }
    }

    /** 只认领完整落在原开局规划范围中的区域，负坐标同样按区块边界判断。 */
    static boolean coverageContainsRegion(InitialGenerationCheckpointStore.InitialArea area, int regionX, int regionZ) {
        if (area == null) return false;
        long minX = (long) regionX * REGION_CHUNKS;
        long minZ = (long) regionZ * REGION_CHUNKS;
        return minX >= area.minChunkX() && minX + REGION_CHUNKS - 1 <= area.maxChunkX()
                && minZ >= area.minChunkZ() && minZ + REGION_CHUNKS - 1 <= area.maxChunkZ();
    }

    private static boolean regionPlanningDataReady(ServerLevel level, int regionX, int regionZ) {
        var active = WorldDataProvider.getInstance().connectionSnapshot(level).active();
        if (active.isEmpty()) return true;
        RegionKey key = key(level, regionX, regionZ);
        return regionPlanningDataReady(active,
                connection -> corridorTouchesRegion(connection, key),
                connection -> plannedPath(level, connection) != null);
    }

    /** 缺稿时只有端点走廊内的区域会等待。先查走廊，远处的边省去路径查询。 */
    static boolean regionPlanningDataReady(List<StructureConnection> connections,
            java.util.function.Predicate<StructureConnection> touches,
            java.util.function.Predicate<StructureConnection> hasPath) {
        if (connections == null) return false;
        for (StructureConnection connection : connections) {
            if (requiresPath(connection) && touches.test(connection) && !hasPath.test(connection)) return false;
        }
        return true;
    }

    private static boolean requiresPath(StructureConnection connection) {
        return connection != null && (connection.status() == null || connection.status().requiresPlannedPath());
    }

    /** 草稿发布或撤回时刷新。同批路径最多复用两秒，随后按当前采样模式和配置重查。 */
    private static List<BlockPos> plannedPath(ServerLevel level, StructureConnection connection) {
        return PLANNED_PATHS.computeIfAbsent(worldKey(level), ignored -> new ReadinessPathCache())
                .get(connection, key -> PlannedPathCache.revision(level, key), () -> PlannedPathCache.find(
                        level,
                        connection,
                        TerrainSamplingSessions.forLevel(level).effectiveMode(),
                        ConfigService.get().pathfindingCost()).orElse(null));
    }

    private static boolean connectionTouchesRegion(
            ServerLevel level,
            StructureConnection connection,
            RegionKey key) {
        List<BlockPos> planned = plannedPath(level, connection);
        return planned == null ? corridorTouchesRegion(connection, key) : pathTouchesRegion(planned, key);
    }

    private static boolean pathTouchesRegion(List<BlockPos> path, RegionKey key) {
        for (BlockPos position : path) {
            if (Math.floorDiv(position.getX() >> 4, REGION_CHUNKS) == key.regionX
                    && Math.floorDiv(position.getZ() >> 4, REGION_CHUNKS) == key.regionZ) return true;
        }
        return false;
    }

    /** 仅缺草稿时用端点外扩的走廊估算影响区域。 */
    private static boolean corridorTouchesRegion(StructureConnection connection, RegionKey key) {
        int minChunkX = key.regionX * REGION_CHUNKS;
        int minChunkZ = key.regionZ * REGION_CHUNKS;
        int maxChunkX = minChunkX + REGION_CHUNKS - 1;
        int maxChunkZ = minChunkZ + REGION_CHUNKS - 1;

        int fromX = connection.from().getX() >> 4;
        int fromZ = connection.from().getZ() >> 4;
        int toX = connection.to().getX() >> 4;
        int toZ = connection.to().getZ() >> 4;
        int edgeMinX = Math.min(fromX, toX) - FALLBACK_CORRIDOR_CHUNKS;
        int edgeMaxX = Math.max(fromX, toX) + FALLBACK_CORRIDOR_CHUNKS;
        int edgeMinZ = Math.min(fromZ, toZ) - FALLBACK_CORRIDOR_CHUNKS;
        int edgeMaxZ = Math.max(fromZ, toZ) + FALLBACK_CORRIDOR_CHUNKS;
        return edgeMaxX >= minChunkX && edgeMinX <= maxChunkX
                && edgeMaxZ >= minChunkZ && edgeMinZ <= maxChunkZ;
    }

    private static boolean markCoverageReady(ReadinessCoverageStore store, RegionKey key) throws IOException {
        boolean added = store.markReady(packRegion(key.regionX, key.regionZ));
        Entry entry = ENTRIES.get(key);
        if (entry != null) applyCoverage(store, key, entry);
        return added;
    }

    private static boolean applyCoverage(ReadinessCoverageStore store, RegionKey key, Entry entry) {
        if (!store.contains(packRegion(key.regionX, key.regionZ))) return false;
        return ENTRIES.transition(key, entry, State.READY);
    }

    private record Completion(RegionKey key, Entry entry, CompletableFuture<Void> future) {
        boolean current() {
            return !RoadLifecycle.isStopping() && ThreadPoolManager.isEpoch(entry.planningEpoch)
                    && ENTRIES.get(key) == entry && entry.planningFuture == future;
        }
    }

    /** 主线程只查看在途通道。一个调度刻内能提交的区域共写一次，不等还在计算的邻区。 */
    static void drainCompleted(ReadinessCoverageStore store, WorldKey world, Predicate<RegionKey> pathsReady) {
        List<Completion> batch = new ArrayList<>();
        for (RegionKey key : ACTIVE) {
            if (!key.world.equals(world)) continue;
            Entry entry = ENTRIES.get(key);
            CompletableFuture<Void> future = entry == null ? null : entry.planningFuture;
            if (future == null || !future.isDone()) continue;
            Completion result = new Completion(key, entry, future);
            if (!result.current()) continue;
            if (store.contains(packRegion(key.regionX, key.regionZ))) {
                finishPlanning(result, null, "existing_coverage");
                continue;
            }
            try {
                future.getNow(null);
                if (!pathsReady.test(key)) throw new IllegalStateException("final persisted path verification failed");
                batch.add(result);
            } catch (CompletionException failure) {
                finishPlanning(result, failure.getCause() == null ? failure : failure.getCause(), null);
            } catch (RuntimeException failure) {
                finishPlanning(result, failure, null);
            }
        }
        if (batch.isEmpty()) return;
        try {
            store.markAllReady(batch.stream().map(r -> packRegion(r.key.regionX, r.key.regionZ)).toList());
        } catch (IOException | RuntimeException failure) {
            for (Completion result : batch) finishPlanning(result, failure, null);
            return;
        }
        for (Completion result : batch) finishPlanning(result, null, "planned_coverage");
        if (READINESS_TIMINGS) LOGGER.info("【本刻合并提交区域数】 [CHUNKY-READINESS-TIMING] phase=commit regions={}", batch.size());
    }

    private static void finishPlanning(Completion result, Throwable problem, String source) {
        // 写入期间可能停服、换档或重启同一区域的任务。
        if (!result.current()) return;
        RegionKey key = result.key;
        Entry entry = result.entry;
        long startedAt = entry.planningStartedAtNanos;
        entry.planningFuture = null;
        ACTIVE.remove(key);
        if (problem == null) {
            ENTRIES.transition(key, entry, State.READY);
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("readiness.region.end", key.regionX + "," + key.regionZ,
                        "result=ready source=" + source + " attempt=" + entry.attempts
                                + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
            }
            LOGGER.info("【Chunky区域规划已持久化就绪，尚不代表方块竣工】 RoadWeaver Chunky region READY [{},{}].",
                    key.regionX, key.regionZ);
            return;
        }
        boolean retry = entry.attempts < MAX_PLAN_ATTEMPTS;
        if (!ENTRIES.transitionFrom(key, entry, State.PLANNING, retry ? State.QUEUED : State.FAILED)) {
            return;
        }
        entry.lastFailure = problem;
        if (retry) {
            QUEUE.add(key);
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("readiness.region.end", key.regionX + "," + key.regionZ,
                        "result=retry_queued attempt=" + entry.attempts
                                + " cause=" + problem.getClass().getSimpleName()
                                + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
            }
            LOGGER.warn("【Chunky区域规划失败，将重试】 " + "RoadWeaver planning retry for Chunky region [{},{}].", key.regionX, key.regionZ, problem);
        } else {
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("readiness.region.end", key.regionX + "," + key.regionZ,
                        "result=failed attempt=" + entry.attempts
                                + " cause=" + problem.getClass().getSimpleName()
                                + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
            }
            LOGGER.error("【Chunky区域规划重试耗尽，准备失败】 " + "RoadWeaver could not prepare Chunky region [{},{}].", key.regionX, key.regionZ, problem);
        }
    }

    private static Snapshot supplySnapshot(WorldKey world) {
        return ENTRIES.snapshot(world);
    }

    private static int activeCount(WorldKey world) {
        int count = 0;
        for (RegionKey key : ACTIVE) {
            if (key.world.equals(world)) count++;
        }
        return count;
    }

    private static void applySupplyCapacity(int desiredLanes, Snapshot supply) {
        int roadThreads = Math.max(0, desiredLanes);
        // 河流并发受道路通道数约束，预检时最多四个，其他阶段还受道路工作线程上限约束。
        int streamsThreads;
        if (RuntimeLoadPolicy.isChunkyPreflightActive()) {
            streamsThreads = desiredLanes <= 0 ? 0
                    : Math.max(1, Math.min(4, desiredLanes));
        } else {
            streamsThreads = desiredLanes <= 0 ? 0
                    : Math.max(1, Math.min(RuntimeLoadPolicy.maximumRoadWorkerThreads(), desiredLanes));
        }
        if (roadThreads != Math.max(0, currentSupplyLanes)) {
            ThreadPoolManager.setChunkySupplyThreads(roadThreads);
        }
        if (streamsThreads != currentStreamsThreads) {
            RuntimeLoadPolicy.setStreamsSupplyThreads(streamsThreads);
        }
        if (currentSupplyLanes == desiredLanes && currentStreamsThreads == streamsThreads) return;
        currentSupplyLanes = desiredLanes;
        currentStreamsThreads = streamsThreads;
        LOGGER.info(
                "【Chunky规划供给状态与道路、河流并发通道】 " + "RoadWeaver Chunky supply capacity: pending={}, queued={}, inFlight={}, readyAhead={}, lanes={}, streams={}.",
                supply.pending(), supply.queued(), supply.planning(), supply.readyAhead(),
                desiredLanes, streamsThreads);
    }

    private static RegionKey pollForWorld(WorldKey world) {
        int attempts = Math.max(1, QUEUE.size());
        while (attempts-- > 0) {
            RegionKey key = QUEUE.poll();
            if (key == null) return null;
            if (key.world.equals(world)) return key;
            QUEUE.add(key);
        }
        return null;
    }

    private static ReadinessCoverageStore worldState(ServerLevel level) {
        return WORLDS.computeIfAbsent(worldKey(level), ignored -> loadReady(level));
    }

    private static ReadinessCoverageStore loadReady(ServerLevel level) {
        // 世界相关路径和指纹只在门面解析；文件边界负责原格式，离线可直接打开同一实现。
        return ReadinessCoverageStore.open(readyPath(level), readinessFingerprint(level));
    }

    /** 由用途标识、世界生成指纹及规划算法配置生成就绪文件的复用标识。 */
    private static String readinessFingerprint(ServerLevel level) {
        Hasher hasher = Hashing.sha256().newHasher();
        putString(hasher, "roadweaver:chunky_readiness");
        putString(hasher, WorldgenFingerprintService.forLevel(level, READINESS_SCHEMA).namespace());
        putString(hasher, ConfigService.planningAlgorithmFingerprintPayload());
        return hasher.hash().toString();
    }

    private static void putString(Hasher hasher, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        hasher.putInt(bytes.length);
        hasher.putBytes(bytes);
    }

    private static Path readyPath(ServerLevel level) {
        return FileStoragePathResolver.categoryRoot(level, "planning-readiness").resolve(READY_FILE);
    }

    private static RegionKey key(ServerLevel level, int regionX, int regionZ) {
        return new RegionKey(worldKey(level), regionX, regionZ);
    }

    private static WorldKey worldKey(ServerLevel level) {
        return new WorldKey(level.dimension().location().toString(), level.getSeed());
    }

    private static long packRegion(int regionX, int regionZ) {
        return ((long) regionX << 32) ^ (regionZ & 0xffffffffL);
    }

    record WorldKey(String dimension, long seed) { }
    record RegionKey(WorldKey world, int regionX, int regionZ) { }
}
