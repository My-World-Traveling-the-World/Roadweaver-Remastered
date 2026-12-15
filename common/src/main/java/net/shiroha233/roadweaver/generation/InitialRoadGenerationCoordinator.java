/* 文件职责：协调开局道路的预热、生成、修复与最终发布。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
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
    private boolean riversNotified;

    InitialRoadGenerationCoordinator(ServerLevel level) {
        this.level = level;
        this.provider = WorldDataProvider.getInstance();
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
        var junctions = new ArrayList<StructureConnection>();
        boolean prioritize = ConfigService.routeSettings().performance().spawnFirst();
        int total = pending.size();
        InitialGenManager.logWarmup("planned");
        InitialGenManager.logPersistedReuse(connections, total);
        InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION, 0, total);
        while (!pending.isEmpty()) {
            var split = prioritize ? SpawnFirstRoutes.select(level, pending, connections)
                    : new SpawnFirstRoutes(pending, List.of(), false);
            if (split.connected()) break;
            if (!riversNotified) InitialGenManager.awaitGreatWallPrewarm(level);
            var published = generate(split.first(), connections, ThreadPoolManager.currentEpoch());
            junctions.addAll(publish(published));
            pending = split.remaining();
            if (pending.isEmpty()) break;
            // 只有已经落库且无保护缺口的整条通路才可放行。首选失败后继续尝试其他村口。
            connections = provider.getStructureConnections(level);
            if (SpawnFirstRoutes.connected(level, connections, junctions)) break;
        }
        if (pending.isEmpty()) {
            InitialPlanLifecycleOps.flushAndFinish(level, junctions);
        } else {
            InitialPlanLifecycleOps.releaseSpawn(level, total - pending.size(), total);
            InitialRoadContinuation.start(level, pending, junctions, total);
        }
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
        if (InitialGenManager.active && !riversNotified) {
            InitialGenerationEvents.fireRiversPrewarmed();
            riversNotified = true;
        }
        DetailedRoadGenerationStats.reset();
        SamplingTelemetry.setRoutePhaseOperation(
                SamplingTelemetry.RoutePhase.ORIGINAL, "generating_original_routes");

        return new InitialRouteBatch(level, roadTasks);
    }

    /** 首批、首村候补和后台续建共用同一条求坡、局修、借道及入库链。 */
    PublishedBatch generate(List<StructureConnection> tasks, List<StructureConnection> connections, long epoch) throws Exception {
        ThreadPoolManager.requireCurrentEpoch(epoch);
        long batchStart = System.nanoTime();
        InitialGenManager.awaitInitialFuture(level, RouteRefinementOps.prepareDeferredRoutes(
                level, tasks, () -> SpawnFirstRoutes.hasDrafts(level, tasks)));
        ThreadPoolManager.requireCurrentEpoch(epoch);
        var filter = StructureAvoidanceService.filterUnknownEndpointInsideVillage(level, tasks);
        if (filter.kept().isEmpty()) return PublishedBatch.filteredOnly(filter.filtered());
        InitialRouteBatch routes = prepareRoutes(filter.kept());
        long startedAt = System.nanoTime();
        var waves = new InitialRouteWaves(level, routes);
        waves.runOriginal();
        long originalEnd = System.nanoTime();
        summarizeOriginal(routes, startedAt, filter.filteredCount());
        // 借道保留为备选，原边继续局修，最终发布时按实际接通结果决定取舍。
        var attachments = attach(routes, connections);
        if (!routes.remaining.isEmpty()) waves.runLocalRepair();
        var supplements = InitialConnectivityRepair.run(level, connections,
                routes, ConfigService.routeSettings().planning().planMaxEdgeLenBlocks());
        BatchGenerationResult finalBatch = routes.finish();
        DetailedRoadGenerationStats.logSummary(System.nanoTime() - startedAt);
        ThreadPoolManager.requireCurrentEpoch(epoch);
        long persistStart = System.nanoTime();
        var receipt = new InitialRoadReceipt(routes.tasks, supplements, finalBatch.results());
        PersistedBatch persisted = InitialRoutePersistOps.persistInitialRoadBatch(level, finalBatch, attachments.values(), receipt);
        for (var road : persisted.roads()) PublishedRoadsideContent.prepare(level, road);
        InitialGenManager.LOGGER.info("【开局道路批次耗时】 [INITIAL-BATCH] background={} routes={} prepareUs={} originalUs={} repairUs={} persistUs={}",
                routes.continuation, routes.tasks.size(), (startedAt - batchStart) / 1_000L, (originalEnd - startedAt) / 1_000L,
                (persistStart - originalEnd) / 1_000L, (System.nanoTime() - persistStart) / 1_000L);
        return new PublishedBatch(filter.filtered(), finalBatch.results(), persisted, supplements, attachments);
    }

    /** 与玩家改线和运行期发布串行，始终在服务端线程读取最新连接表。 */
    List<StructureConnection> publish(PublishedBatch batch) {
        InitialPlanLifecycleOps.batchUpdateConnectionStatus(provider, level, batch);
        DeferredInitialRoadConstructionService.enqueue(level, batch.persisted().chunkKeys());
        if (!batch.results().isEmpty()) InitialRoadReceipt.clear(level);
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
                          Map<PlannedPathKey, InitialNetworkAttachment.Candidate> attachments) {
        static PublishedBatch filteredOnly(List<StructureConnection> filtered) {
            return new PublishedBatch(filtered, Map.of(), new PersistedBatch(Set.of(), Set.of(), Set.of()), List.of(), Map.of());
        }
    }
}
