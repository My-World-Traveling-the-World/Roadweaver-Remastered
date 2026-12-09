/* 文件职责：协调开局道路的预热、生成、修复与最终发布。 */
package net.shiroha233.roadweaver.generation;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.BatchGenerationResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.PersistedBatch;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.pathlogic.structures.EndpointFilterOutcome;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 开局入口按预热、生成、修复、发布和交付施工顺序推进，各波次持有自己的结果。 */
final class InitialRoadGenerationCoordinator {
    private final ServerLevel level;
    private final WorldDataProvider provider;
    private int filteredRouteCount;

    private InitialRoadGenerationCoordinator(ServerLevel level) {
        this.level = level;
        this.provider = WorldDataProvider.getInstance();
    }

    public static void blockUntilDoneInternal(ServerLevel level) {
        if (!InitialGenManager.active || level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        try {
            new InitialRoadGenerationCoordinator(level).run();
        } catch (Throwable failure) {
            InitialPlanLifecycleOps.abort("blockUntilDone", failure);
            TaskFailures.rethrowIfCancelledOrFatal(failure);
        } finally {
            // 空批次或取消也释放本次首轮路径交接。
            TerrainSamplingSessions.forLevel(level).clearInitialBand();
        }
    }

    private void run() throws Exception {
        List<StructureConnection> connections = provider.getStructureConnections(level);
        if (connections.isEmpty()) {
            InitialGenManager.total.set(0);
            InitialPlanLifecycleOps.flushAndFinish(level, List.of());
            return;
        }
        var tasks = prepareTasks(connections);
        PublishedBatch published = tasks.isEmpty()
                ? new PublishedBatch(Set.of(), List.of()) : generate(tasks, connections);
        InitialPlanLifecycleOps.ensureInitialConnectionsTerminal(provider, level);
        // 已发布道路的全部影响区块进入补建队列，物理施工由实际区块加载驱动。
        DeferredInitialRoadConstructionService.enqueue(level, published.chunks());
        InitialGenManager.LOGGER.info("【初始规划就绪，方块施工等待区块实际加载】 "
                        + "RoadWeaver initial planning ready; physical construction deferred to Chunky/player-loaded chunks: chunks={}",
                published.chunks().size());
        InitialPlanLifecycleOps.flushAndFinish(level, published.junctions());
    }

    private List<StructureConnection> prepareTasks(List<StructureConnection> list) {
        List<StructureConnection> roadTasks = InitialGenManager.filterPlanned(list);
        // 同一村庄聚合盒内的未知端点先过滤，避免为重复入口生成道路。
        EndpointFilterOutcome endpointFilter =
                StructureAvoidanceService.filterUnknownEndpointInsideVillage(level, roadTasks);
        if (endpointFilter.filteredCount() > 0) {
            roadTasks = endpointFilter.kept();
            InitialGenManager.markFilteredConnections(provider, level, endpointFilter.filtered());
        }
        filteredRouteCount = endpointFilter.filteredCount();
        if (filteredRouteCount > 0) {
            InitialGenManager.LOGGER.info("【初始路线过滤与保留数量】 " + "RoadWeaver initial route filter summary: filtered={} kept={}",
                    filteredRouteCount, roadTasks.size());
        }
        InitialGenManager.total.set(roadTasks.size());
        // 汇总持久数据复用情况，便于区分恢复已有成果和重新计算。
        InitialGenManager.logPersistedReuse(level, roadTasks.size());

        InitialGenerationProgressTracker.enterStage(InitialGenerationStage.ROAD_GENERATION, "generating_roads");
        InitialGenerationProgressTracker.updateRetryStates(0, 0);
        InitialGenerationProgressTracker.updateConnections(InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
        // 检查点只记录阶段进展，已完成道路仍以存储实际结果为准。
        InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION, 0, roadTasks.size());
        InitialGenManager.LOGGER.info("【开始初始道路生成阶段，逐路记录检查点】 " + "RoadWeaver initial road generation phase starting: plannedRoutes={} (alreadyCompleted={} "
                        + "failed={} filtered={} protectedGap={}) - a checkpoint is written after every route "
                        + "for stage diagnostics; road data is committed after batch finalization.",
                roadTasks.size(), InitialGenManager.countByStatus(list, ConnectionStatus.COMPLETED),
                InitialGenManager.countByStatus(list, ConnectionStatus.FAILED), InitialGenManager.countByStatus(list, ConnectionStatus.FILTERED),
                InitialGenManager.countByStatus(list, ConnectionStatus.PROTECTED_GAP));
        return roadTasks;
    }

    private InitialRouteBatch prepareRoutes(List<StructureConnection> roadTasks) throws Exception {
        // 河流和高度预热之前先发布原路线阶段，避免HUD只有汇总总数而阶段行仍为零。

        InitialGenerationProgressTracker.beginRoutePhase(
                InitialGenerationProgressTracker.RoutePhase.ORIGINAL, roadTasks.size(),
                "waiting_for_initial_routes");
        // 长城就绪等待先于道路自身预热，避免双方精采和结构加载同时争用资源。

        InitialGenManager.awaitGreatWallPrewarm(level);
        List<BlockPos> prewarmedRoutePositions = InitialGenManager.prewarmInitialRiverPlates(level, roadTasks);
        // 河流预热完成后通过公开生命周期通知关联模组。
        net.shiroha233.roadweaver.apiimpl.ApiBackendImpl.fireRiversPrewarmed();
        DetailedRoadGenerationStats.reset();
        InitialGenerationProgressTracker.setRoutePhaseOperation(
                InitialGenerationProgressTracker.RoutePhase.ORIGINAL, "generating_original_routes");

        return new InitialRouteBatch(level, roadTasks, prewarmedRoutePositions);
    }

    private PublishedBatch generate(List<StructureConnection> tasks, List<StructureConnection> connections) throws Exception {
        InitialRouteBatch routes = prepareRoutes(tasks);
        long startedAt = System.nanoTime();
        var waves = new InitialRouteWaves(level, routes);
        waves.runOriginal();
        summarizeOriginal(routes, startedAt);
        // 借道保留为备选，原边继续局修，最终发布时按实际接通结果决定取舍。
        var attachments = attach(routes, connections);
        if (!routes.remaining.isEmpty()) waves.runLocalRepair();
        var supplements = InitialConnectivityRepair.run(level, provider.getStructureConnections(level),
                routes.remaining, routes.resolved, routes.profileFailures, routes.configuredStep,
                ConfigService.get().planning().planMaxEdgeLenBlocks(), routes.generatedRoads);
        BatchGenerationResult finalBatch = routes.finish();
        DetailedRoadGenerationStats.logSummary(System.nanoTime() - startedAt);
        PersistedBatch persisted = InitialRoutePersistOps.persistInitialRoadBatch(level, finalBatch, attachments.values());
        InitialPlanLifecycleOps.batchUpdateConnectionStatus(provider, level, finalBatch.results(), persisted, supplements, attachments);
        return new PublishedBatch(persisted.chunkKeys(), InitialNetworkAttachment.publishedJunctions(attachments.values(), persisted));
    }

    private void summarizeOriginal(InitialRouteBatch routes, long detailedGenerationStartedAt) {
        InitialGenerationProgressTracker.settleRoutePhase(
                InitialGenerationProgressTracker.RoutePhase.ORIGINAL,
                routes.resolved.size(), 0, 0, routes.remaining.size(),
                routes.remaining.isEmpty() ? "finished" : "handed_to_local");
        int waveClean = 0;
        int waveProtectedGap = 0;
        for (GenResult waveResult : routes.resolved.values()) {
            if (waveResult.road() == null) continue;
            if (waveResult.road().hasProtectedGap()) waveProtectedGap++;
            else waveClean++;
        }
        InitialGenManager.LOGGER.info("【初始道路波次结果与耗时】 " + "RoadWeaver initial route wave summary: step={} requested={} resolved={} clean={} "
                        + "protectedGap={} handedToLocalRepair={} filtered={} wallMs={}",
                routes.configuredStep, routes.tasks.size(), routes.resolved.size(), waveClean, waveProtectedGap,
                routes.remaining.size(), filteredRouteCount, InitialRoutePersistOps.elapsedMs(detailedGenerationStartedAt));
    }

    private Map<PlannedPathKey, InitialNetworkAttachment.Candidate> attach(
            InitialRouteBatch routes, List<StructureConnection> list) throws InterruptedException {
        try {
            return InitialNetworkAttachment.run(level, routes.remaining, routes.tasks, list, routes.generatedRoads, routes.resolved,
                    routes.configuredStep, ConfigService.get().planning().attachToExistingRoadRadiusBlocks());
        } catch (ExecutionException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            InitialGenManager.LOGGER.warn("【借道批次未完成，未解决连接继续局部规划】 [ROAD-ATTACH-FAILED]", failure.getCause());
            return Map.of();
        }
    }

    private record PublishedBatch(Set<Long> chunks, List<StructureConnection> junctions) {}
}
