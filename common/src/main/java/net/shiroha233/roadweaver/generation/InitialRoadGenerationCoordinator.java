/* 文件职责：协调开局道路的预热、生成、修复与最终发布。 */
package net.shiroha233.roadweaver.generation;

import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.BatchGenerationResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.PersistedBatch;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 开局入口按预热、生成、修复、发布和交付施工顺序推进，各波次持有自己的结果。 */
final class InitialRoadGenerationCoordinator {
    private final ServerLevel level;
    private final WorldDataProvider provider;
    private final ConnectionRecoveryBudget.Ledger recoveryBudgets;

    private InitialRoadGenerationCoordinator(ServerLevel level) {
        this.level = level;
        this.provider = WorldDataProvider.getInstance();
        this.recoveryBudgets = TerrainSamplingSessions.forLevel(level).recoveryBudgets();
    }

    public static void blockUntilDoneInternal(ServerLevel level) {
        if (!InitialGenManager.active || level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        try (var scope = ConfigService.useRouteSettings(ConfigService.captureRouteSettings())) {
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
        var connections = provider.getStructureConnections(level);
        var pending = InitialGenManager.filterPlanned(connections);
        boolean prioritize = ConfigService.routeSettings().performance().spawnFirst();
        int total = pending.size();
        SamplingTelemetry.beginNetworkPlan(pending);
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("initial.routes_loaded", level.dimension().location().toString(),
                    "seed=" + level.getSeed() + " total_connections=" + connections.size()
                            + " pending=" + total + " spawn_first=" + prioritize);
        }
        InitialGenManager.logWarmup("planned");
        InitialGenManager.logPersistedReuse(connections, total);
        InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION, 0, total);
        List<StructureConnection> junctions = List.of();
        if (!pending.isEmpty()) {
            // 与旧版一样，整网首轮同时投递。出生点优先只排队，不改变首轮、局修和终验的范围。
            var split = prioritize ? SpawnFirstRoutes.selectAfterCoarse(level, pending, connections)
                    : new SpawnFirstRoutes(pending, List.of(), false);
            var ordered = split.ordered(pending);
            boolean spawnPriority = !split.first().isEmpty() && !split.remaining().isEmpty();
            SamplingTelemetry.setSpawnPriority(spawnPriority);
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("initial.wave.begin", level.dimension().location().toString(),
                        "requested=" + ordered.size() + " spawn_priority=" + (spawnPriority ? split.first().size() : 0)
                                + " spawn_connected=" + split.connected()
                                + " selection=" + (prioritize ? "coarse_quality" : "default"));
            }
            InitialGenManager.awaitGreatWallPrewarm(level);
            var batch = generate(ordered, connections, ThreadPoolManager.currentEpoch());
            junctions = publish(batch);
        }
        // 空网和断点重进也要交付已存道路的施工区块，再写整网完成标记。
        InitialPlanLifecycleOps.flushAndFinish(level, junctions);
    }

    private InitialRouteBatch prepareRoutes(List<StructureConnection> roadTasks) throws Exception {
        if (InitialGenManager.active) {
            InitialGenManager.total.set(roadTasks.size());
            InitialGenManager.done.set(0);
            InitialGenManager.failed.set(0);
            SamplingTelemetry.enterStage(InitialGenerationStage.ROAD_GENERATION, "generating_roads");
            SamplingTelemetry.updateConnections(roadTasks.size(), 0, 0, 0);
        }
        SamplingTelemetry.beginRoutePhase(
                SamplingTelemetry.RoutePhase.ORIGINAL, roadTasks.size(),
                "waiting_for_initial_routes");
        InitialGenManager.prewarmInitialRiverPlates(level, roadTasks);
        InitialGenerationEvents.fireRiversPrewarmed();
        DetailedRoadGenerationStats.reset();
        SamplingTelemetry.setRoutePhaseOperation(
                SamplingTelemetry.RoutePhase.ORIGINAL, "generating_original_routes");

        return new InitialRouteBatch(level, roadTasks, recoveryBudgets);
    }

    /** 整网共享一次求坡、局修、借道及入库流程。 */
    private PublishedBatch generate(List<StructureConnection> tasks, List<StructureConnection> connections, long epoch) throws Exception {
        boolean trace = RoadFlowDiagnostics.enabled();
        long startedAt = trace ? System.nanoTime() : 0L;
        String outcome = "exception";
        try (var columns = TerrainSamplingSessions.forLevel(level).beginColumnBatch(level.getHeight())) {
            PublishedBatch batch = generateBatch(tasks, connections, epoch);
            outcome = "completed";
            return batch;
        } catch (Exception | Error failure) {
            outcome = "exception:" + failure.getClass().getSimpleName();
            throw failure;
        } finally {
            if (trace) {
                RoadFlowDiagnostics.log("route_batch.end", level.dimension().location().toString(),
                        "outcome=" + outcome + " requested=" + tasks.size()
                                + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
            }
        }
    }

    private PublishedBatch generateBatch(
            List<StructureConnection> tasks, List<StructureConnection> connections, long epoch) throws Exception {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        if (InitialGenManager.active) {
            InitialGenManager.total.set(tasks.size());
            InitialGenManager.done.set(0);
            InitialGenManager.failed.set(0);
            SamplingTelemetry.enterStage(InitialGenerationStage.ROAD_GENERATION, "preparing_routes");
            SamplingTelemetry.updateConnections(tasks.size(), 0, 0, 0);
            SamplingTelemetry.beginRouteBatch();
        }
        long batchStart = System.nanoTime();
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("route_batch.begin", level.dimension().location().toString(),
                    "requested=" + tasks.size() + " epoch=" + epoch);
        }
        long deferredStartedAt = System.nanoTime();
        InitialGenManager.awaitInitialFuture(level, RouteRefinementOps.prepareDeferredRoutes(
                level, tasks, () -> SpawnFirstRoutes.hasDrafts(level, tasks)));
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("route_batch.deferred_refinement", level.dimension().location().toString(),
                    "result=completed duration_us=" + (System.nanoTime() - deferredStartedAt) / 1_000L);
        }
        ThreadPoolManager.requireCurrentEpoch(epoch);
        var filter = StructureAvoidanceService.filterUnknownEndpointInsideVillage(level, tasks);
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("route_batch.endpoint_filter", level.dimension().location().toString(),
                    "requested=" + tasks.size() + " kept=" + filter.kept().size()
                            + " filtered=" + filter.filteredCount());
        }
        if (InitialGenManager.active) SamplingTelemetry.recordFilteredRoutes(filter.filtered());
        if (filter.kept().isEmpty()) return PublishedBatch.filteredOnly(filter.filtered());
        InitialRouteBatch routes = prepareRoutes(filter.kept());
        long startedAt = System.nanoTime();
        var waves = new InitialRouteWaves(level, routes);
        long originalStartedAt = System.nanoTime();
        waves.runOriginal();
        long originalEnd = System.nanoTime();
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("route_batch.original_wave", level.dimension().location().toString(),
                    "result=completed resolved=" + routes.resolved.size()
                            + " remaining=" + routes.remaining.size()
                            + " duration_us=" + (originalEnd - originalStartedAt) / 1_000L);
        }
        summarizeOriginal(routes, startedAt, filter.filteredCount());
        // 借道保留为备选，原边继续局修，最终发布时按实际接通结果决定取舍。
        var attachments = attach(routes, connections);
        if (!routes.remaining.isEmpty()) {
            long repairStartedAt = System.nanoTime();
            waves.runLocalRepair();
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("route_batch.local_repair", level.dimension().location().toString(),
                        "result=completed resolved=" + routes.resolved.size()
                                + " remaining=" + routes.remaining.size()
                                + " duration_us=" + (System.nanoTime() - repairStartedAt) / 1_000L);
            }
        }
        long connectivityStartedAt = System.nanoTime();
        var supplements = InitialConnectivityRepair.run(level, connections,
                routes, ConfigService.routeSettings().planning().planMaxEdgeLenBlocks());
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("route_batch.connectivity_repair", level.dimension().location().toString(),
                    "edges=" + supplements.size()
                            + " duration_us=" + (System.nanoTime() - connectivityStartedAt) / 1_000L);
        }
        BatchGenerationResult finalBatch = routes.finish();
        DetailedRoadGenerationStats.logSummary(System.nanoTime() - startedAt);
        ThreadPoolManager.requireCurrentEpoch(epoch);
        long persistStart = System.nanoTime();
        var receipt = new InitialRoadReceipt(routes.tasks, supplements, finalBatch.results());
        PersistedBatch persisted = InitialRoutePersistOps.persistInitialRoadBatch(level, finalBatch, attachments.values(), receipt);
        for (var road : persisted.roads()) PublishedRoadsideContent.prepare(level, road);
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("route_batch.persist", level.dimension().location().toString(),
                    "roads=" + persisted.roads().size() + " chunks=" + persisted.chunkKeys().size()
                            + " duration_us=" + (System.nanoTime() - persistStart) / 1_000L);
        }
        InitialGenManager.LOGGER.info("【开局道路批次耗时】 [INITIAL-BATCH] background=false routes={} prepareUs={} originalUs={} repairUs={} persistUs={}",
                routes.tasks.size(), (startedAt - batchStart) / 1_000L, (originalEnd - startedAt) / 1_000L,
                (persistStart - originalEnd) / 1_000L, (System.nanoTime() - persistStart) / 1_000L);
        return new PublishedBatch(filter.filtered(), finalBatch.results(), persisted, supplements, attachments,
                routes.missingInputOriginals());
    }

    /** 与玩家改线和运行期发布串行，始终在服务端线程读取最新连接表。 */
    private List<StructureConnection> publish(PublishedBatch batch) {
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("route_batch.publish.begin", level.dimension().location().toString(),
                    "results=" + batch.results().size() + " roads=" + batch.persisted().roads().size()
                            + " chunks=" + batch.persisted().chunkKeys().size());
        }
        InitialPlanLifecycleOps.batchUpdateConnectionStatus(provider, level, batch);
        if (!batch.results().isEmpty()) InitialRoadReceipt.clear(level);
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("route_batch.publish.end", level.dimension().location().toString(),
                    "result=completed results=" + batch.results().size());
        }
        return InitialNetworkAttachment.publishedJunctions(batch.attachments().values(), batch.persisted());
    }

    private void summarizeOriginal(InitialRouteBatch routes, long detailedGenerationStartedAt, int filteredRouteCount) {
        SamplingTelemetry.settleRoutePhase(
                SamplingTelemetry.RoutePhase.ORIGINAL,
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
                    routes.configuredStep, ConfigService.routeSettings().planning().attachToExistingRoadRadiusBlocks());
        } catch (ExecutionException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            InitialGenManager.LOGGER.warn("【借道批次未完成，未解决连接继续局部规划】 [ROAD-ATTACH-FAILED]", failure.getCause());
            return Map.of();
        }
    }

    record PublishedBatch(List<StructureConnection> filtered, Map<PlannedPathKey, GenResult> results,
                          PersistedBatch persisted, List<StructureConnection> supplements,
                          Map<PlannedPathKey, InitialNetworkAttachment.Candidate> attachments,
                          Set<PlannedPathKey> missingInputOriginals) {
        PublishedBatch(List<StructureConnection> filtered, Map<PlannedPathKey, GenResult> results,
                       PersistedBatch persisted, List<StructureConnection> supplements,
                       Map<PlannedPathKey, InitialNetworkAttachment.Candidate> attachments) {
            this(filtered, results, persisted, supplements, attachments, Set.of());
        }

        static PublishedBatch filteredOnly(List<StructureConnection> filtered) {
            return new PublishedBatch(filtered, Map.of(), new PersistedBatch(Set.of(), Set.of(), Set.of()), List.of(), Map.of());
        }
    }
}
