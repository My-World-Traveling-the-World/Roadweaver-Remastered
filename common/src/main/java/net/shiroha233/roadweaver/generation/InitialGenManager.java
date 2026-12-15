/* 文件职责：协调首次世界加载时的道路规划、生成、进度与持久化。 */
package net.shiroha233.roadweaver.generation;

import net.shiroha233.roadweaver.core.model.ProfileConflict;

import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.MinecraftServer;
import net.shiroha233.roadweaver.compat.GreatWallPrewarmCompat;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationProgressSnapshot;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.files.InitialGenerationCheckpointStore;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.structures.placement.SpawnCabinPlacer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/** 管理开局道路批次及其进度、预热和重入生命周期。 */
public final class InitialGenManager {
    static final int INITIAL_HEIGHT_PREFETCH_BATCH_COLUMNS = 4096;
    private InitialGenManager() {}

    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    /** 此间隔只控制诊断心跳，不应误读为任务超时或取消保证。 */
    static final long INITIAL_ROUTE_WATCHDOG_LOG_MS = 5_000L;

    static volatile boolean active;
    static volatile boolean roadGenerationWorkersActive;
    static final AtomicInteger total = new AtomicInteger(0);
    static final AtomicInteger done = new AtomicInteger(0);
    static final AtomicInteger generating = new AtomicInteger(0);
    static final AtomicInteger failed = new AtomicInteger(0);

    public static boolean isActive() { return active; }

    /** 进服等待结束后，只有原开局拓扑中的待建边仍由续建批次负责。 */
    public static boolean isContinuing(ServerLevel level) {
        return InitialRoadContinuation.running(level);
    }

    public static boolean reservedForContinuation(ServerLevel level, StructureConnection edge) {
        return InitialRoadContinuation.reserved(level, edge);
    }

    public static void tickContinuation(ServerLevel level) {
        InitialRoadContinuation.tick(level);
    }

    /** 停服时清除本次开局的活动标记和进度，使下一次加载能重新调度。模组监听器跨存档保留。 */
    public static void resetForServerStop() {
        InitialRoadContinuation.stop();
        active = false;
        roadGenerationWorkersActive = false;
        total.set(0);
        done.set(0);
        generating.set(0);
        failed.set(0);
        SamplingTelemetry.reset();
    }

    public static boolean isRoadGenerationWorkersActive() { return roadGenerationWorkersActive; }
    public static int getTotal() { return total.get(); }
    public static int getDone() { return done.get(); }
    public static int getGenerating() { return generating.get(); }
    public static int getFailed() { return failed.get(); }
    public static InitialGenerationProgressSnapshot getProgressSnapshot() {
        return SamplingTelemetry.snapshot(active);
    }

    public static void begin(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        if (active) return;
        if (!shouldRunInitialGeneration(level)) return;

        // 先取断点（必须在 begin() 覆写 checkpoint 之前读），
        // 再决定是「从头开始」还是「从断点续接」。
        java.util.Optional<InitialGenerationCheckpointStore.ResumePoint> resume = resolveResumePoint(level);
        InitialGenerationStage resumeStage = resume.map(point -> parseStage(point.phaseName())).orElse(null);

        int radius = Math.max(1, ConfigService.get().planning().initialPlanRadiusChunks());
        boolean sameArea = resumeStage == InitialGenerationStage.ROAD_GENERATION
                && InitialGenerationCheckpointStore.matchesInitialArea(level, radius);
        active = true;
        InitialGenerationCheckpointStore.begin(level, radius);
        total.set(0);
        done.set(0);
        generating.set(0);
        failed.set(0);
        SamplingTelemetry.reset();
        SamplingTelemetry.updateConnections(0, 0, 0, 0);
        ThreadPoolManager.prepareInitialGeneration();

        // 记录本次实际生效的开关，便于比较不同运行中的道路行为。

        try {
            ModConfig config = ConfigService.get();
            var appearance = config.roadAppearance();
            LOGGER.info("【启动时实际读取的道路外观与规划配置】 " + "RoadWeaver config appearance: width={} clearHeight={} tunnelClearHeight={} "
                            + "tunnelDrySeal={} culvert={} culvertMaxStations={} culvertMaxWaterDepth={} "
                            + "slopeByArcLength={} slopeLimitEnabled={} maxSlopeStepPer2={} bridge={} "
                            + "planningAlgorithm={}",
                    appearance.roadWidth(), appearance.roadClearHeight(), appearance.tunnelClearHeight(),
                    appearance.tunnelDrySeal(), appearance.culvertEnabled(), appearance.culvertMaxStations(),
                    appearance.culvertMaxWaterDepth(), appearance.slopeByArcLength(),
                    appearance.slopeLimitEnabled(), appearance.maxSlopeStepPerTwoSegments(),
                    config.bridgeEnabled(), config.planning().planningAlgorithm());
        } catch (Throwable couldNotRead) {
            LOGGER.warn("【无法读取启动配置摘要】 " + "RoadWeaver config appearance could not be read for the startup line", couldNotRead);
        }

        if (resumeStage != null) {
            InitialGenerationCheckpointStore.ResumePoint point = resume.orElseThrow();
            LOGGER.info("【检测到未完成的开局规划，复用持久缓存继续余路】 " + "RoadWeaver initial generation RESUMING: "
                            + "phase={} done={}/{} atLastSave. "
                            + "Persisted work (structure scan tiles, coarse terrain tiles, completed connections) "
                            + "is reused; the remaining connections continue from where the previous session stopped.",
                    resumeStage.name(), point.done(), point.total());
        } else if (resume.isPresent()) {
            LOGGER.info("【没有可用阶段检查点，从头调度并复用匹配缓存】 " + "RoadWeaver initial generation starting from the beginning: "
                    + "checkpoint has no usable phase (legacy schema or malformed file). "
                    + "Persisted caches are still reused where their keys match.");
        }
        // 崩溃残留的 GENERATING 必须降级，否则 filterPlanned() 永远看不到它们
        // （statusPriority: GENERATING=3 > PLANNED=2，既不做也不重置）。
        try {
            StructureFileStorage.requireReadableConnections(level);
            int downgraded = downgradeStaleGenerating(WorldDataProvider.getInstance(), level);
            if (downgraded > 0) LOGGER.info("【上次未结束的生成任务已重置为待规划】 count={}", downgraded);
            InitialRoadReceipt.recover(level);
            net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingStats.reset();
            net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplingStats.reset();
            DetailedRoadGenerationStats.reset();

            ModConfig cfg = ConfigService.get();
            if (cfg.roadAppearance().spawnCabinEnabled()) {
                SpawnCabinPlacer.ensurePlaced(level);
            }
            // 中断后重进也必须从干净的开局交接开始。
            TerrainSamplingSessions.forLevel(level).clearInitialBand();
            if (sameArea && cfg.performance().spawnFirst()) {
                var saved = WorldDataProvider.getInstance().getStructureConnections(level);
                // 已发布拓扑包含还没做地形采样的远端。复核首村道路后由下一阶段直接接管。
                if (SpawnFirstRoutes.connected(level, saved, List.of())) {
                    recordCheckpoint(level, resumeStage, resume.get().done(), resume.get().total());
                    total.set(saved.size());
                    return;
                }
            }
            StructureFileStorage.pruneUnknownNonSpawnEndpoints(level);
            var planning = RoadPlanningService.initialPlanAsync(level);
            var server = level.getServer();
            if (server == null) {
                throw new IllegalStateException("Server stopped during initial road planning");
            }
            // 开局等待期间继续泵送服务端任务，运行期动态规划不使用这个阻塞入口。

            if (server.isSameThread()) server.managedBlock(planning::isDone);
            planning.join();

            WorldDataProvider provider = WorldDataProvider.getInstance();
            List<StructureConnection> conns = provider.getStructureConnections(level);
            total.set(conns == null ? 0 : conns.size());
            // 路线阶段总数在村庄、出生点及状态过滤后再发布，避免把原始拓扑边数误当施工任务数。

            SamplingTelemetry.updateConnections(
                    total.get(), generating.get(), done.get(), failed.get());
            InitialPlanLifecycleOps.update(level);
        } catch (Throwable failure) {
            TerrainSamplingSessions.forLevel(level).clearInitialBand();
            InitialPlanLifecycleOps.abort("begin", failure);
            TaskFailures.rethrowIfCancelledOrFatal(failure);
        }
    }

    public static boolean shouldRunInitialGeneration(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return false;
        if (!InitialGenerationCheckpointStore.isAvailable(level)) return false;
        if (InitialGenerationCheckpointStore.hasCompleted(level)) return false;
        if (InitialGenerationCheckpointStore.isActive(level)) return true;
        WorldDataProvider provider = WorldDataProvider.getInstance();
        List<StructureConnection> conns = provider.getStructureConnections(level);
        if (conns != null && !conns.isEmpty()) return false;
        return !RoadShardStorage.hasAnyRoad(level);
    }

    /** 仅在开始新批次前读取存档中仍处于活动状态且带有阶段的断点，防止同次开局重复续接。 */
    static java.util.Optional<InitialGenerationCheckpointStore.ResumePoint> resolveResumePoint(ServerLevel level) {
        if (active) return java.util.Optional.empty();
        java.util.Optional<InitialGenerationCheckpointStore.ResumePoint> point =
                InitialGenerationCheckpointStore.readResumePoint(level);
        if (point.isEmpty()) return java.util.Optional.empty();
        // 只有 state=ACTIVE（= 上轮没跑完）才续接；COMPLETED 由 shouldRun 拦掉。
        if (!InitialGenerationCheckpointStore.isActive(level)) return java.util.Optional.empty();
        return point.filter(InitialGenerationCheckpointStore.ResumePoint::hasPhase);
    }

    /**
     * 把断点里的阶段名解析成枚举。无法识别时返回 {@code null}（调用方按从头开始处理）。
     */
    static InitialGenerationStage parseStage(String phaseName) {
        if (phaseName == null || phaseName.isBlank()) return null;
        try {
            return InitialGenerationStage.valueOf(phaseName.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            LOGGER.warn("【检查点阶段未知，从初始阶段重新调度】 " + "RoadWeaver checkpoint contains unknown phase '{}'; restarting initial generation from the beginning",
                    phaseName);
            return null;
        }
    }

    /** 把上轮中断时仍在生成的连接改回待规划，供本次按 {@code PLANNED} 筛选。返回重置的连接数。 */
    static int downgradeStaleGenerating(WorldDataProvider provider, ServerLevel level) {
        List<StructureConnection> current = provider.getStructureConnections(level);
        if (current == null || current.isEmpty()) return 0;
        List<StructureConnection> updated = new ArrayList<>(current);
        List<StructureConnection> downgraded = new ArrayList<>();
        for (int i = 0; i < updated.size(); i++) {
            StructureConnection connection = updated.get(i);
            if (connection == null || connection.status() != ConnectionStatus.GENERATING) continue;
            StructureConnection planned = new StructureConnection(
                    connection.from(), connection.to(), ConnectionStatus.PLANNED);
            updated.set(i, planned);
            downgraded.add(planned);
        }
        if (downgraded.isEmpty()) return 0;
        provider.setStructureConnections(level, updated);
        for (StructureConnection connection : downgraded) {
            LOGGER.info("【遗留生成状态已回退为待规划以便重试】 " + "RoadWeaver initial resume: downgraded stale GENERATING connection to PLANNED {} -> {}",
                    connection.from(), connection.to());
        }
        return downgraded.size();
    }

    /** 保存当前阶段与已处理数量供诊断，重进时按实际道路存储重新确认未完成工作。 */
    static void recordCheckpoint(ServerLevel level, InitialGenerationStage stage, int done, int total) {
        if (level == null || stage == null || !active) return;
        InitialGenerationCheckpointStore.recordProgress(level, stage.name(), done, total);
    }

    /** 统计某状态的连接数，仅用于日志可读性。 */
    static int countByStatus(List<StructureConnection> connections, ConnectionStatus status) {
        if (connections == null || status == null) return 0;
        int count = 0;
        for (StructureConnection connection : connections) {
            if (connection != null && connection.status() == status) count++;
        }
        return count;
    }

    /** 路线的站点数（{@code targetY} 是每条路的施工契约，长度即站数），仅用于日志。 */
    static int roadStationCount(RoadData road) {
        if (road == null || road.targetY() == null) return 0;
        return road.targetY().size();
    }

    /** 汇总读档时已有的连接状态，区分历史成果与本轮待生成任务。 */
    static void logPersistedReuse(ServerLevel level, int plannedRoutes) {
        try {
            int completed = 0;
            int protectedGap = 0;
            int failed = 0;
            int filtered = 0;
            int pending = 0;
            List<StructureConnection> all = WorldDataProvider.getInstance().getStructureConnections(level);
            if (all != null) {
                for (StructureConnection connection : all) {
                    if (connection == null || connection.status() == null) continue;
                    switch (connection.status()) {
                        case COMPLETED -> completed++;
                        case PROTECTED_GAP -> protectedGap++;
                        case FAILED -> failed++;
                        case FILTERED -> filtered++;
                        case PLANNED, GENERATING -> pending++;
                    }
                }
            }
            LOGGER.info("【已恢复存档连接状态，以下计数不代表本次重新生成】 " + "RoadWeaver initial persisted-state reuse: connections total={} "
                            + "(completed={} protectedGap={} failed={} filtered={} stillPending={}). "
                            + "These are loaded from state.json and are NOT regenerated.",
                    completed + protectedGap + failed + filtered + pending,
                    completed, protectedGap, failed, filtered, pending);
            LOGGER.info("【本次仍需规划或生成的道路数量】 " + "RoadWeaver initial work to do: {} route(s) need planning/generation this session "
                            + "(structure-scan tiles and coarse terrain tiles already on disk will be reused "
                            + "automatically; watch 'memoryHits='/'diskHits=' in the coarse terrain load timing line).",
                    plannedRoutes);
        } catch (Throwable ignored) {
            // 诊断日志失败绝不能影响生成流程。
        }
    }

    /** 同步等待开局生成。协调器提前返回或抛出异常时，仍向监听器发送本轮计数和耗时。 */
    public static void blockUntilDone(ServerLevel level) {
        InitialGenerationEvents.fireInitialGenerationStart();
        long startedAt = System.nanoTime();
        try {
            InitialPlanWaiter.blockUntilDoneInternal(level);
        } finally {
            InitialGenerationEvents.fireInitialGenerationEnd(
                    total.get(), done.get(), failed.get(), InitialRoutePersistOps.elapsedMs(startedAt));
        }
    }

    static List<StructureConnection> filterPlanned(List<StructureConnection> list) {
        List<StructureConnection> out = new ArrayList<>();
        for (StructureConnection c : list) {
            if (c.status() == ConnectionStatus.PLANNED) out.add(c);
        }
        return out;
    }

    /**
     * 把规划前过滤掉的连接落到终态 FILTERED（内存 + 落库 + 地图补丁）。
     * FILTERED 不是 PLANNED/GENERATING，因此不会被运行期规划、施工或局部修复重新拾起。
     */
    static void markFilteredConnections(WorldDataProvider provider,
                                                ServerLevel level,
                                                List<StructureConnection> filtered) {
        if (filtered == null || filtered.isEmpty()) return;
        Set<PlannedPathKey> keys = new HashSet<>();
        for (StructureConnection connection : filtered) {
            if (connection != null) keys.add(PlannedPathKey.of(connection));
        }
        if (keys.isEmpty()) return;
        List<StructureConnection> current = provider.getStructureConnections(level);
        if (current == null || current.isEmpty()) return;
        List<StructureConnection> updated = new ArrayList<>(current);
        boolean changed = false;
        for (int i = 0; i < updated.size(); i++) {
            StructureConnection connection = updated.get(i);
            if (connection == null || connection.status() != ConnectionStatus.PLANNED
                    || !keys.contains(PlannedPathKey.of(connection))) continue;
            if (!active && !InitialNetworkAttachment.allowsAutomaticReplacement(level, connection)) continue;
            StructureConnection filteredConnection = new StructureConnection(
                    connection.from(), connection.to(), ConnectionStatus.FILTERED);
            updated.set(i, filteredConnection);
            MapPatchService.publishConnection(level, filteredConnection);
            changed = true;
        }
        if (changed) provider.setStructureConnections(level, updated);
    }

    /** 在进度面板标记长城等待阶段。前置检查负责确认就绪，兼容等待只将明确的终态失败交回开局流程。 */
    static void awaitGreatWallPrewarm(ServerLevel level) {
        SamplingTelemetry.enterStage(
                InitialGenerationStage.ROAD_GENERATION, "waiting_for_wall_prewarm");
        try {
            GreatWallPrewarmCompat.awaitPrewarmForInitialGeneration(level).join();
        } catch (Throwable failure) {
            // 严格入口之后仍可能收到终态失败，交给初始流程统一结案，不能继续施工。
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            if (failure.getCause() instanceof GreatWallPrewarmCompat.WallPrewarmFailedException terminal) {
                throw terminal;
            }
            LOGGER.warn("【长城兼容等待失败，恢复当前流程；本条未确认长城就绪】 " + "RoadWeaver Great Wall compatibility wait failed; resuming this flow without confirming wall readiness.", failure);
        } finally {
            SamplingTelemetry.enterStage(
                    InitialGenerationStage.ROAD_GENERATION, "generating_roads");
        }
    }

    /** 河流预热和后续精确预取复用一次收集的粗路线坐标；不可用返回null，让调用方走自己的收集路径。 */
    static List<BlockPos> prewarmInitialRiverPlates(ServerLevel level,
                                                  List<StructureConnection> tasks) {
        if (!StreamsReflowingCompat.isAvailable() || tasks == null || tasks.isEmpty()) return null;
        ModConfig config = ConfigService.routeSettings();
        List<BlockPos> allPlannedPositions = new ArrayList<>();
        int plannedPaths = 0;
        for (StructureConnection task : tasks) {
            List<BlockPos> path = PlannedPathCache.find(
                    level,
                    task,
                    TerrainSamplingSessions.forLevel(level).effectiveMode(),
                    config.pathfindingCost()).orElse(null);
            if (path == null || path.isEmpty()) continue;
            allPlannedPositions.addAll(path);
            plannedPaths++;
        }
        if (allPlannedPositions.isEmpty()) return null;
        LOGGER.info("【初始道路全局河流预热规模】 " + "RoadWeaver initial global Streams prewarm: plannedPaths={} positions={}",
                plannedPaths, allPlannedPositions.size());
        StreamsReflowingCompat.prewarmInitialRoutes(level, allPlannedPositions);
        return allPlannedPositions;
    }

    record GenResult(
            PlannedPathKey originalKey,
            StructureConnection effectiveConnection,
            RoadGenerationService.InitialTaskResult result,
            RoadData road,
            ProfileConflict profileConflict) {
        /** 成功、取消和非高程失败都不伪造剖面冲突。 */
        GenResult(PlannedPathKey originalKey, StructureConnection effectiveConnection,
                  RoadGenerationService.InitialTaskResult result, RoadData road) {
            this(originalKey, effectiveConnection, result, road, null);
        }
    }

    record BatchGenerationResult(
            Map<PlannedPathKey, GenResult> results,
            List<RoadData> roads) {}

    /** 取最终准备落盘的跨度，合并前的原路不能决定状态是否有缺口。 */
    record PersistedBatch(Set<PlannedPathKey> edges, Set<PlannedPathKey> protectedEdges, Set<Long> chunkKeys,
                          List<RoadData> roads) {
        PersistedBatch(Set<PlannedPathKey> edges, Set<PlannedPathKey> protectedEdges, Set<Long> chunkKeys) {
            this(edges, protectedEdges, chunkKeys, List.of());
        }
    }

    /** 服务端主线程等待时继续处理受管理任务，避免区块请求与等待形成死锁。 */
    static <T> T awaitInitialFuture(ServerLevel level, Future<T> future)
            throws InterruptedException, ExecutionException {
        if (future == null) return null;
        MinecraftServer server = level == null ? null : level.getServer();
        if (server != null && server.isSameThread()) {
            server.managedBlock(future::isDone);
        }
        return future.get();
    }

    /** 携带最终待验证道路及原连接键，避免改线后丢失任务归属。 */
    record FinalRoadWork(PlannedPathKey owner, RoadData road) {}

    record ConnectionChange(StructureConnection original, StructureConnection updated) {
    }

}
