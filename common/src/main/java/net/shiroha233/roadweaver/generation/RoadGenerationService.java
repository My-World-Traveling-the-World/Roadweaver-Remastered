/* 文件职责：调度道路生成任务并维护规划路径缓存生命周期。 */
package net.shiroha233.roadweaver.generation;

import net.shiroha233.roadweaver.util.RouteFailureScope;
import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.PathFeatureConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileCache;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.chunk.RoadSnapshot;
import net.shiroha233.roadweaver.persistence.files.RoadFileStorage;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.planning.ConnectionTopologyReconciler;
import net.shiroha233.roadweaver.planning.PlanningBoundsOps;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.pathlogic.postprocess.RoadSnapService;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 调度运行期道路生成并维护在途任务与规划路径生命周期。 */
public final class RoadGenerationService {
    private RoadGenerationService() {}

    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    static final ConcurrentLinkedQueue<StructureConnection> QUEUE = new ConcurrentLinkedQueue<>();
    static final ConcurrentHashMap<PlannedPathKey, Boolean> PROCESSED = new ConcurrentHashMap<>();
    static volatile AtomicInteger RUNNING_COUNT = new AtomicInteger();
    /** 普通与空闲通道共用总在途额度，避免两个入口分别突破上限。 */
    private static volatile RuntimeGenerationBudget runtimeBudget = new RuntimeGenerationBudget();
    static final Set<Future<?>> ALL_RUNNING = ConcurrentHashMap.newKeySet();
    static final ConcurrentHashMap<PlannedPathKey, RunningTask> RUNNING_TASKS = new ConcurrentHashMap<>();
    static final CachedPlayerList PLAYER_LIST_CACHE = new CachedPlayerList();
    static final int PLAYER_LIST_REFRESH_TICKS = 5;
    static volatile boolean runtimePausedForDimension;
    static long CURRENT_TICK = 0L;
    /** 在IO通道预热即将被队列读取的持久粗路径，降低首批tick同步读盘。 */
    static final AtomicBoolean PLANNED_PATH_PREWARM_STARTED = new AtomicBoolean();
    /** 施工缺口可单独替换分片，手绘接管也可能保留原端点。三个输入都相同才能复用去重结果。 */
    private static RoadSnapshot reconciledRoads;
    private static long reconciledVersion;
    static ServerLevel reconciledLevel;
    static List<StructureConnection> reconciledInput;
    static ConnectionTopologyReconciler.Result reconciledResult;

    public static long currentTick() {
        return CURRENT_TICK;
    }

    static final ResourceLocation ROAD_CF_ID = ResourceLocation.fromNamespaceAndPath("roadweaver", "road_feature");

    /**
     * 使用正式生成链重算道路，供并排改线替换批次候选，保留完整桥隧和施工校验。
     * 调用方通过CorridorBan提供线程内禁行走廊，由本次寻路配置快照接收。
     * 普通重建失败返回null供调用方保留原路，取消和致命错误继续向上传播。
     */
    public static RoadData regenerateRoadWithoutPersist(ServerLevel level, StructureConnection conn) {
        if (level == null || conn == null) return null;
        var settings = ConfigService.captureRouteSettings();
        try (var scope = ConfigService.useRouteSettings(settings)) {
            var registry = level.registryAccess()
                    .registryOrThrow(net.minecraft.core.registries.Registries.CONFIGURED_FEATURE);
            ConfiguredFeature<?, ?> feature = registry.get(ROAD_CF_ID);
            PathFeatureConfig featureConfig = (feature != null && feature.config() instanceof PathFeatureConfig rfc)
                    ? rfc : new PathFeatureConfig();
            RoadGenerationConfig genConfig = RoadGenerationConfig.from(settings);
            return RoadTaskExecutor.createRoad(level, conn, featureConfig, genConfig)
                    .generateRoad(false);
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("【并行道路改线无法重建，保留原路线】 " + "RoadWeaver braid reroute could not regenerate {}->{}; keeping the original route",
                    conn.from(), conn.to(), failure);
            return null;
        }
    }

    public static void onServerStarting() {
        net.shiroha233.roadweaver.route.RouteBuildService.setCancellationListener(RuntimeConnectionUpdates::cancelPending);
        ALL_RUNNING.clear();
        RUNNING_TASKS.clear();
        QUEUE.clear();
        PROCESSED.clear();
        RUNNING_COUNT = new AtomicInteger();
        runtimeBudget = new RuntimeGenerationBudget();
        PLAYER_LIST_CACHE.clear();
        runtimePausedForDimension = false;
        PLANNED_PATH_PREWARM_STARTED.set(false);
        PlannedPathCache.clearAll();
        CoarseTerrainTileCache.clearAll();
        WorldgenAvoidance.clearAll();
        RoadPlanningReadinessIndex.clearRuntime();
        ConnectionDeletionService.clearRuntime();
        RoadPathCalculator.clearRuntimeHints();
    }

    /** 非Fabric入口兼容重置；Fabric在SERVER_STARTING负责同一生命周期。 */
    public static void onServerStarted() {
        onServerStarting();
    }

    /** 老存档跳过开局、主世界恢复时，上一轮认领的任务已经失效，待建队列只接收 PLANNED。 */
    public static void recoverInterrupted(ServerLevel level) {
        if (level == null || InitialGenManager.isActive() || RoadLifecycle.isStopping()) return;
        RuntimeConnectionUpdates.reactivateMissingInput(level);
        var snapshot = WorldDataProvider.getInstance().connectionSnapshot(level);
        if (snapshot.active().stream().anyMatch(edge -> edge.status() == ConnectionStatus.GENERATING))
            InitialGenManager.downgradeStaleGenerating(level, snapshot.all());
    }

    public static void setRuntimePausedForDimension(ServerLevel level, boolean paused) {
        if (!paused && runtimePausedForDimension) recoverInterrupted(level);
        setRuntimePausedForDimension(paused);
    }

    /** 只有玩家位于主世界时才允许普通道路后台工作。 */
    public static void setRuntimePausedForDimension(boolean paused) {
        if (runtimePausedForDimension == paused) return;
        runtimePausedForDimension = paused;
        if (!paused) {
            LOGGER.info("【恢复主世界游玩期道路任务】 " + "RoadWeaver Overworld runtime road work resumed.");
            return;
        }
        // 先使旧代次续接失效，再取消Future，避免仍在协作取消过程中的工作线程发布过期结果。

        ThreadPoolManager.invalidateRuntimeEpoch();
        ALL_RUNNING.forEach(f -> { try { if (f != null) f.cancel(true); } catch (Throwable ignored) {} });
        ALL_RUNNING.clear();
        RUNNING_TASKS.values().forEach(task -> { try { if (task.future != null) task.future.cancel(true); } catch (Throwable ignored) {} });
        RUNNING_TASKS.clear();
        QUEUE.clear();
        PROCESSED.clear();
        RUNNING_COUNT = new AtomicInteger();
        runtimeBudget = new RuntimeGenerationBudget();
        LOGGER.info("【离开主世界，暂停游玩期道路任务并保留计划】 " + "RoadWeaver runtime roads paused outside minecraft:overworld; world plans retained.");
    }

    public static void onServerStopping() {
        ALL_RUNNING.forEach(f -> f.cancel(true));
        ALL_RUNNING.clear();
        RUNNING_TASKS.clear();
        QUEUE.clear();
        PROCESSED.clear();
        RUNNING_COUNT = new AtomicInteger();
        runtimeBudget = new RuntimeGenerationBudget();
        PLAYER_LIST_CACHE.clear();
        PlanningBoundsOps.resetAll();
        PlannedPathCache.clearAll();
        CoarseTerrainTileCache.clearAll();
        WorldgenAvoidance.clearAll();
        RoadPlanningReadinessIndex.clearRuntime();
        ConnectionDeletionService.clearRuntime();
        RoadPathCalculator.clearRuntimeHints();
        IdleRoadGenerationService.onServerStopping();
        reconciledLevel = null;
        reconciledRoads = null;
        reconciledInput = null;
        reconciledResult = null;
        PLANNED_PATH_PREWARM_STARTED.set(false);
    }

    // ==================== tick 调度 ====================

    static RuntimeGenerationBudget.Permit tryAcquireRuntimeSlot(int limit) {
        return runtimeBudget.tryAcquire(limit);
    }

    static int runtimeGenerationLimit() {
        return Math.max(1, Math.min(128, ConfigService.get().performance().maxConcurrentGenerations()));
    }

    public static boolean runtimeGenerationEnabled(ServerLevel level) {
        return ConfigService.get().roadAppearance().roadsEnabled()
                && !InitialGenManager.waitingForStartup() && !InitialGenManager.startupFailed(level);
    }

    public static void cancelConnection(StructureConnection connection) {
        if (connection == null) return;
        // 同一待建边可能在普通队列排队后被闲时窗口认领。
        IdleRoadGenerationService.cancelConnection(connection);
        PlannedPathKey key = PlannedPathKey.of(connection);
        QUEUE.removeIf(candidate -> PlannedPathKey.of(candidate).equals(key));
        PROCESSED.remove(key);
        RunningTask task = RUNNING_TASKS.remove(key);
        if (task != null) {
            Future<?> future = task.future;
            if (future != null) future.cancel(true);
            finishRunningTask(key, task);
        }
    }

    static void discardPlannedPath(ServerLevel level, StructureConnection connection) {
        PlannedPathCache.discard(level, PlannedPathKey.of(connection));
        WorldgenAvoidance.discardPlanningSnapshot(level, connection);
    }

    static void finishRunningTask(PlannedPathKey key, RunningTask task) {
        if (!task.released.compareAndSet(false, true)) return;
        RUNNING_TASKS.remove(key, task);
        task.counter.decrementAndGet();
        task.permit.close();
    }

    /** 先绑定结果终态再登记，覆盖排队取消和任务先于登记完成的两种交接。 */
    static void registerRunningTask(PlannedPathKey key, RunningTask task, CompletableFuture<Void> future) {
        task.future = future;
        future.whenComplete((ignored, failure) -> {
            if (future.isCancelled() && task.counter == RUNNING_COUNT) {
                var current = RUNNING_TASKS.get(key);
                if (current == null || current == task) PROCESSED.remove(key);
            }
            finishRunningTask(key, task);
        });
        RUNNING_TASKS.put(key, task);
        if (task.released.get()) RUNNING_TASKS.remove(key, task);
        ALL_RUNNING.add(future);
    }

    // ==================== 生成与持久化编排：失败和副作用由各入口契约区分 ====================

    public static boolean generateTask(ServerLevel level, StructureConnection conn) {
        var attempt = RoadTaskExecutor.generateConfiguredAttempt(level, conn, true);
        return RuntimeConnectionUpdates.acceptDirect(level, attempt).success();
    }

    /** 生成并持久化实际道路，返回最终采用的连接与道路；原连接失败时可尝试就近挂接。 */
    public static GenerationResult generateTaskResult(ServerLevel level, StructureConnection conn) {
        return RuntimeConnectionUpdates.acceptDirect(level, generateRuntimeAttempt(level, conn));
    }

    /** 同步入口等待生成池结果，服务端主线程在等待期间继续处理世界取样请求。 */
    public static GenerationResult generateTaskBlocking(ServerLevel level, StructureConnection conn) {
        // 同步 API 还要核对生成请求是否仍在连接表中，由它接纳或撤销路口。
        var pending = ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.GENERATION,
                () -> generateRuntimeAttempt(level, conn).result());
        var server = level.getServer();
        if (server != null && server.isSameThread()) server.managedBlock(pending::isDone);
        return pending.join();
    }

    /** 自动运行期和闲时共用完整结果，保留实际接入连接及道路。 */
    static GenerationAttempt generateRuntimeAttempt(ServerLevel level, StructureConnection conn) {
        // 近端挂接和原路共用本次提交的配置，避免挂接用新路宽重试旧草稿。
        try (var ignored = ConnectionDeletionService.beginTask(level, conn);
             var settings = ConfigService.useRouteSettings(ConfigService.captureRouteSettings());
             var recovery = ConnectionRecoveryBudget.begin()) {
            GenerationAttempt attempt = RoadTaskExecutor.generateConfiguredAttempt(level, conn, true);
            if (attempt.outcome().success() || ConnectionDeletionService.shouldAbort(level, conn)) {
                return attempt;
            }
            // 原连接失败后尝试短接附近已有道路，接入段仍经过完整生成与施工校验。
            GenerationAttempt attached = RoadTaskExecutor.tryAttachAndRegenerate(level, conn, true);
            return attached != null ? attached : attempt;
        }
    }

    /** 一次生成结果区分失败、无需新路的成功和产生道路的成功，避免空道路被统一解释为失败。 */
    // 高程拒绝见证只在本次开局传递，不改变存档连接状态或公共接口。
    record GenerationOutcome(boolean success, RoadData road,
            ProfileConflict profileConflict, RouteFailureScope.Reason failureReason) {
        GenerationOutcome(boolean success, RoadData road, ProfileConflict profileConflict) {
            this(success, road, profileConflict, success
                    ? RouteFailureScope.Reason.NONE
                    : RouteFailureScope.reason(profileConflict));
        }
        static GenerationOutcome failed() {
            return failed(null);
        }

        static GenerationOutcome failed(ProfileConflict conflict) {
            return new GenerationOutcome(false, null, conflict);
        }

        static GenerationOutcome completedWithoutRoad() {
            return new GenerationOutcome(true, null, null);
        }

        static GenerationOutcome completed(RoadData road) {
            return new GenerationOutcome(true, road, null);
        }
    }

    record GenerationAttempt(StructureConnection connection, GenerationOutcome outcome) {

        GenerationResult result() {
            return new GenerationResult(outcome.success(), connection, outcome.road(),
                    outcome.failureReason() == RouteFailureScope.Reason.MISSING_INPUT);
        }
    }

    public record GenerationResult(boolean success,
                                   StructureConnection effectiveConnection,
                                   RoadData road, boolean missingInput) {
        public GenerationResult(boolean success, StructureConnection effectiveConnection, RoadData road) {
            this(success, effectiveConnection, road, false);
        }

        public ConnectionStatus finalStatus() {
            if (!success) return ConnectionStatus.FAILED;
            return road != null && road.hasProtectedGap()
                    ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.COMPLETED;
        }
    }

    public enum InitialTaskResult {
        COMPLETED,
        FAILED
    }

    public record InitialGenerationResult(InitialTaskResult result, RoadData road, StructureConnection connection,
            ProfileConflict profileConflict, RouteFailureScope.Reason failureReason) {
        public InitialGenerationResult(InitialTaskResult result, RoadData road, StructureConnection connection,
                ProfileConflict profileConflict) {
            this(result, road, connection, profileConflict, result == InitialTaskResult.COMPLETED
                    ? RouteFailureScope.Reason.NONE
                    : RouteFailureScope.reason(profileConflict));
        }
        /** 普通失败仍保留空证据；不要求每一种失败都有纵断面见证。 */
        public InitialGenerationResult(InitialTaskResult result, RoadData road, StructureConnection connection) {
            this(result, road, connection, null);
        }

        public InitialGenerationResult(InitialTaskResult result, RoadData road) {
            this(result, road, null);
        }
    }

    /** 以指定采样步长生成开局候选，优先消费已有粗走廊，重试、结案及发布由批次协调器负责。 */
    public static InitialGenerationResult generateInitialRoadAtStep(
            ServerLevel level, StructureConnection conn, int step) {
        return generateInitialRoadAtStep(level, conn, step, false);
    }

    /** 只在局部拼接已写入路径缓存时提交重生成，避免缺稿任务重新扩大为整路采样。 */
    public static boolean hasLocalRepairReboundPath(ServerLevel level, StructureConnection conn, int step) {
        if (level == null || conn == null) return false;
        try {
            ModConfig cfg = ConfigService.routeSettings();
            int safeStep = Math.max(RoadConstants.PATH_GRID_STEP_MIN, step);
            return PlannedPathCache.find(level, conn,
                    TerrainSamplingSessions.forLevel(level).effectiveMode(),
                    cfg.pathfindingCost().withPathGridStep(safeStep)).isPresent();
        } catch (Throwable ignored) {
            TaskFailures.rethrowIfCancelledOrFatal(ignored);
            return false;
        }
    }

    public static InitialGenerationResult generateInitialRoadAtStep(
            ServerLevel level, StructureConnection conn, int step, boolean localOnly) {
        if (level == null || conn == null || !Level.OVERWORLD.equals(level.dimension())) {
            return new InitialGenerationResult(InitialTaskResult.FAILED, null, conn);
        }
        int safeStep = Math.max(RoadConstants.PATH_GRID_STEP_MIN, step);
        try (ConnectionDeletionService.TaskScope ignored =
                     ConnectionDeletionService.beginTask(level, conn)) {
            if (ConnectionDeletionService.shouldAbort(level, conn)) {
                return new InitialGenerationResult(InitialTaskResult.FAILED, null, conn);
            }
            if (localOnly) {
                if (!hasLocalRepairReboundPath(level, conn, safeStep)) {
                    LOGGER.warn("【缺少绑定路径，局部重试拒绝扩大为整路采样】 " + "RoadWeaver local-only retry refused full-route sampling: missing rebound path "
                                    + "step={} connection={}->{}",
                            safeStep, conn.from(), conn.to());
                    return new InitialGenerationResult(InitialTaskResult.FAILED, null, conn, null,
                            RouteFailureScope.Reason.MISSING_INPUT);
                }
            }
            GenerationOutcome outcome = RoadTaskExecutor.generateTaskInternal(level, conn, false, safeStep);

        if (!outcome.success() && localOnly) {
            // 最后一轮局部修复失败后尝试接入既有道路，此时首轮网络已经形成。
            GenerationAttempt attached = RoadTaskExecutor.tryAttachAndRegenerate(level, conn, false);
            if (attached != null) {
                return new InitialGenerationResult(InitialTaskResult.COMPLETED,
                        attached.outcome().road(), attached.connection());
            }
        }
            return new InitialGenerationResult(
                    outcome.success() ? InitialTaskResult.COMPLETED : InitialTaskResult.FAILED,
                    outcome.road(), conn, outcome.profileConflict(), outcome.failureReason());
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.error("【初始道路单步生成失败】 " + "Initial road single-step generation failed for connection {} -> {} step={} localOnly={}",
                    conn.from(), conn.to(), safeStep, localOnly, failure);
            return new InitialGenerationResult(InitialTaskResult.FAILED, null, conn, null, RouteFailureScope.classify(failure));
        }
    }

    // ==================== 安全生成包装 ====================

    static void executeOnMainThread(ServerLevel level, long epoch, Runnable action) {
        var server = level.getServer();
        if (server != null) {
            server.execute(() -> {
                if (!ThreadPoolManager.isEpoch(epoch)) return;
                action.run();
            });
        } else {
            if (!ThreadPoolManager.isEpoch(epoch)) return;
            action.run();
        }
    }

    // ==================== 状态更新辅助 ====================

    /** 围绕已提交道路协调邻近存量路并加入补建队列。 */
    static void reconcileSavedRoadsAndBackfill(ServerLevel level,
                                                       GenerationAttempt attempt,
                                                       long epoch) {
        reconcileSavedRoadsAndBackfill(level, attempt, epoch, null);
    }

    /**
     * 协调已存道路后补建，手绘路线按其实际经过区块预加载。
     * @param playerRoute 调用方在完成状态发布前取得的路线，发布会清除手绘登记。
     */
    static void reconcileSavedRoadsAndBackfill(ServerLevel level,
                                                       GenerationAttempt attempt,
                                                       long epoch,
                                                       @org.jetbrains.annotations.Nullable
                                                       net.shiroha233.roadweaver.route.PlayerRoute playerRoute) {
        if (level == null || attempt == null || attempt.connection() == null) return;
        // 五态 · GAMEPLAY_IDLE 节流信号:一条运行时道路完成持久化后记录,
        // Idle 规划的下一次 region 提交将至少间隔 runtimeRoadCompletionMinIntervalMs。
        RuntimeLoadPolicy.noteRoadCompletion();
        CompletableFuture<Void> reconciliation = RoadSnapService.snapAroundConnectionAsync(
                level, attempt.connection().from(), attempt.connection().to());

        reconciliation.whenComplete((ignored, failure) -> executeOnMainThread(level, epoch, () -> {
            if (failure != null) {
                LOGGER.warn("【已存道路协调失败，保留持久化原路线】 " + "RoadWeaver saved-road reconciliation failed; retaining persisted routes", failure);
            }
            if (attempt.outcome().road() != null) {
                // 道路已持久化后再预加载手绘区块，保证施工能读到实际计划。
                if (playerRoute != null) {
                    net.shiroha233.roadweaver.route.RouteBuildService
                            .preloadRouteChunks(level, playerRoute);
                } else {
                    LoadedChunkRoadBackfill.placeLoadedRoad(level, attempt.outcome().road());
                }
            }

        }));
    }


    static void removeProcessed(ServerLevel level, StructureConnection conn) {
        PROCESSED.remove(PlannedPathKey.of(conn));
    }

    // ==================== 队列刷新 ====================

    /** 重开后的粗路径预热走IO通道并使用相同模式指纹，避免首批tick逐文件冷读。 */
    static void submitPlannedPathPrewarm(ServerLevel level) {
        long epoch = ThreadPoolManager.currentEpoch();
        String world = level.dimension().location() + "/level-" + Integer.toHexString(System.identityHashCode(level));
        var timing = new PlannedPathPrewarmTiming(epoch, world);
        try {
            // 保持 MAP_READ 通道；关联完成结果才能观察尚未开跑就被换代取消的任务。
            ThreadPoolManager.runAsync(ThreadPoolManager.TaskRole.MAP_READ, () -> {
                timing.start();
                prewarmPlannedPaths(level, epoch, timing);
            }).whenComplete((ignored, failure) -> timing.finish(failure,
                    ThreadPoolManager.isEpoch(epoch) && !RoadLifecycle.isStopping()));
        } catch (RuntimeException | Error failure) {
            timing.finish(failure, ThreadPoolManager.isEpoch(epoch) && !RoadLifecycle.isStopping());
            throw failure;
        }
    }

    private static void prewarmPlannedPaths(ServerLevel level, long epoch, PlannedPathPrewarmTiming timing) {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        var active = WorldDataProvider.getInstance().connectionSnapshot(level).active();
        timing.connections(active.size());
        if (active.isEmpty()) return;
        var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
        var readDraft = PlannedPathCache.batchReader(level, mode, ConfigService.get().pathfindingCost());
        int warmed = 0;
        for (StructureConnection connection : active) {
            ThreadPoolManager.requireCurrentEpoch(epoch);
            timing.reading();
            var path = readDraft.apply(connection);
            timing.read(path);
            warmed++;
        }
        ThreadPoolManager.requireCurrentEpoch(epoch);
        LOGGER.info("【已在服务端线程外预热规划路径】 " + "RoadWeaver prewarmed planned paths off the server thread: connections={}", warmed);
    }

    static ConnectionTopologyReconciler.Result reconcileConnections(ServerLevel level,
                                                                            List<StructureConnection> list) {
        var roads = RoadFileStorage.peekSnapshot(level);
        long version = StructureFileStorage.snapshotVersion(level);
        if (level == reconciledLevel && roads == reconciledRoads && version == reconciledVersion
                && list == reconciledInput && reconciledResult.removed().isEmpty()) {
            return reconciledResult;
        }
        ConnectionTopologyReconciler.Result result = ConnectionTopologyReconciler.reconcile(level, list, List.of());
        reconciledLevel = level;
        reconciledRoads = roads;
        reconciledVersion = version;
        reconciledInput = List.copyOf(list);
        reconciledResult = result;
        return result;
    }

    // ==================== 优先级轮询 ====================

    /** 显式值为手绘调度上限，自动值至少为二，刷新不会改动已经占用的共享额度。 */
    static int playerRoutePriorityLimit() {
        int configured = ConfigService.get().performance().playerRoutePriorityMaxThreads();
        return configured > 0 ? configured : Math.max(2, runtimeGenerationLimit());
    }

    /** 从连接表统计排队及生成中的手绘连接，暂停调度时仍可确定优先模式。 */
    static int countPendingPlayerRouteConnections(ServerLevel level) {
        return net.shiroha233.roadweaver.route.RouteBuildProgress
                .countActivePlayerRouteConnections(level);
    }

    static long playerDistance2(StructureConnection c, List<ServerPlayer> players) {
        if (players == null || players.isEmpty()) return Long.MAX_VALUE;
        long best = Long.MAX_VALUE;
        int mx = (c.from().getX() + c.to().getX()) >> 1;
        int mz = (c.from().getZ() + c.to().getZ()) >> 1;
        BlockPos mid = new BlockPos(mx, 0, mz);
        for (ServerPlayer p : players) {
            BlockPos pb = p.blockPosition();
            best = Math.min(best, dist2XZ(pb, c.from()));
            best = Math.min(best, dist2XZ(pb, c.to()));
            best = Math.min(best, dist2XZ(pb, mid));
        }
        return best;
    }

    static long dist2XZ(BlockPos a, BlockPos b) {
        long dx = (long) a.getX() - b.getX();
        long dz = (long) a.getZ() - b.getZ();
        return dx * dx + dz * dz;
    }

    static List<ServerPlayer> getCachedPlayers(ServerLevel level) {
        CachedPlayerList cache = PLAYER_LIST_CACHE;
        if (CURRENT_TICK - cache.lastTick >= PLAYER_LIST_REFRESH_TICKS || cache.players == null) {
            List<ServerPlayer> fresh = new ArrayList<>();
            var server = level.getServer();
            if (server == null) return null;
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                if (p != null && p.serverLevel() == level) fresh.add(p);
            }
            cache.players = fresh;
            cache.lastTick = CURRENT_TICK;
        }
        return cache.players;
    }

    static final class CachedPlayerList {
        long lastTick = Long.MIN_VALUE;
        List<ServerPlayer> players = null;

        void clear() {
            lastTick = Long.MIN_VALUE;
            players = null;
        }
    }

    static final class RunningTask {
        final AtomicBoolean released = new AtomicBoolean(false);
        final AtomicInteger counter = RUNNING_COUNT;
        final RuntimeGenerationBudget.Permit permit;
        volatile Future<?> future;

        RunningTask(RuntimeGenerationBudget.Permit permit) {
            this.permit = permit;
            counter.incrementAndGet();
        }
    }
}
