/* 文件职责：保留开局批次发布入口，记录单路失败并提供接缝与终验适配。 */
package net.shiroha233.roadweaver.generation;
import net.shiroha233.roadweaver.route.RouteBuildRegistry;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.BatchGenerationResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.FinalRoadWork;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.PersistedBatch;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 开局生成协调器使用的发布入口与最终校验适配。 */
public final class InitialRoutePersistOps {
    public static void recordInitialRouteFailure(
            Map<PlannedPathKey, GenResult> results, StructureConnection task,
            int step, String reason, Throwable failure) {
        if (task == null) return;
        PlannedPathKey key = PlannedPathKey.of(task);
        results.putIfAbsent(key, new GenResult(key, task,
                RoadGenerationService.InitialTaskResult.FAILED, null));
        if (step != -1) {
            if (InitialGenerationProgressTracker.currentRoutePhase()
                    == InitialGenerationProgressTracker.RoutePhase.ORIGINAL) {
                InitialGenManager.failed.incrementAndGet();
            }
            InitialGenerationProgressTracker.routePhaseAttemptCompleted(false);
            InitialGenerationProgressTracker.updateConnections(
                    Math.max(0, InitialGenManager.total.get()), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
        }
        if (failure == null) {
            InitialGenManager.LOGGER.warn("【初始路线标记为可重试失败】 " + "RoadWeaver initial route marked retryable failure: step={} route={}->{} reason={}",
                    step, task.from(), task.to(), reason);
        } else {
            InitialGenManager.LOGGER.error("【初始路线标记为可重试失败】 " + "RoadWeaver initial route marked retryable failure: step={} route={}->{} reason={}",
                    step, task.from(), task.to(), reason, failure);
        }
    }

    public static PersistedBatch persistInitialRoadBatch(ServerLevel level, BatchGenerationResult batch,
            java.util.Collection<InitialNetworkAttachment.Candidate> attachments) {
        var roads = batch.roads();
        if (roads.isEmpty()) return new PersistedBatch(Set.of(), Set.of(), Set.of());
        var playerOwners = new HashSet<PlannedPathKey>();
        for (var result : batch.results().values()) {
            // 开局恢复也可能拿到手绘连接。先用仍带 Y 的连接确认来源，合并后才能用所有者追踪。
            if (result.road() != null && RouteBuildRegistry.isPlayerRoute(level, result.effectiveConnection())) {
                playerOwners.add(InitialPlanLifecycleOps.ownerKey(result.road()));
            }
        }
        // 开局最后的合并精修与定稿临时借用开局线程预算，结束后恢复运行期配置。

        ThreadPoolManager.setSharedRuntimeThreads(Math.max(
                ThreadPoolManager.configuredSharedWorkerThreads(),
                ThreadPoolManager.initialGenerationThreadCapacity()));
        try {
            return new InitialRoadBatchPublisher(level, playerOwners, attachments).publish(roads);
        } finally {
            ThreadPoolManager.setSharedRuntimeThreads(ThreadPoolManager.configuredSharedWorkerThreads());
        }
    }

    public static long elapsedMs(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000L;
    }

    static CompletableFuture<Map<PlannedPathKey, GenResult>> checkAttachmentApproaches(ServerLevel level,
            List<InitialNetworkAttachment.Candidate> options, Map<PlannedPathKey, GenResult> drafts) {
        return ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.POSTPROCESS, () -> {
            var cache = new TerrainSamplingCache();
            var streams = StreamsReflowingCompat.openSession(level);
            var appearance = ConfigService.get().roadAppearance();
            int risePerTwo = appearance.slopeLimitEnabled() ? Math.max(1, appearance.maxSlopeStepPerTwoSegments()) : -1;
            return InitialNetworkAttachment.repairApproaches(options, drafts, risePerTwo, (road, option) -> {
                try {
                    // 接缝改高后按实地列重算跨度，并用与发布一致的挖填、水和保护体积判据。
                    var reconciled = RoadPlanConsistencyService.reconcile(level, road, cache, null, streams,
                            ConfigService.get().bridgeMinWaterDepth());
                    if (reconciled == null || !RoadDataValidator.validateFinalRoad(reconciled).valid()
                            || !RoadPathCalculator.hasBuildableConstructionHeight(reconciled, level, cache)
                            || !FinalRoadWaterValidator.validate(level, reconciled, cache, streams).safe()
                            || !FinalRoadStructureValidator.validate(level, option.branch(), reconciled, cache, streams).safe()) {
                        return null;
                    }
                    return reconciled;
                } catch (RuntimeException failure) {
                    TaskFailures.rethrowIfCancelledOrFatal(failure);
                    InitialGenManager.LOGGER.warn("【开局借道接缝复验异常，继续比较其余接点】 anchor={}", option.anchor(), failure);
                    return null;
                }
            });
        });
    }

    public static int protectedGapRuns(RoadData road) {
        if (road == null || road.spans() == null) return 0;
        int runs = 0;
        for (RoadSpan span : road.spans()) {
            if (span != null && span.type() == SpanType.PROTECTED_GAP) runs++;
        }
        return runs;
    }

    public static double protectedGapBlocks(RoadData road) {
        if (road == null || road.spans() == null) return 0.0D;
        double blocks = 0.0D;
        for (RoadSpan span : road.spans()) {
            if (span == null || span.type() != SpanType.PROTECTED_GAP) continue;
            if (span.start() == null || span.end() == null) continue;
            blocks += Math.hypot(span.end().getX() - span.start().getX(),
                    span.end().getZ() - span.start().getZ());
        }
        return blocks;
    }

    public static boolean leavesFewerGaps(RoadData candidate, RoadData reference) {
        if (candidate == null) return false;
        if (reference == null) return true;
        int candidateRuns = protectedGapRuns(candidate);
        int referenceRuns = protectedGapRuns(reference);
        if (candidateRuns != referenceRuns) return candidateRuns < referenceRuns;
        return protectedGapBlocks(candidate) < protectedGapBlocks(reference) - 0.5D;
    }

    public static FinalRoadWork processFinalRoad(ServerLevel level,
                                                   RoadData connectedRoad,
                                                   Map<PlannedPathKey, RoadData> originalsByEdge,
                                                   StreamsReflowingCompat.SamplingSession streams,
                                                   Set<Long> refinedRoadFingerprints,
                                                   boolean automatic) {
        TerrainSamplingCache roadsideCache = new TerrainSamplingCache();
        return processFinalRoad(level, connectedRoad, originalsByEdge, streams, refinedRoadFingerprints, roadsideCache,
                new FinalChecks(
                        road -> RoadPathCalculator.repairAfterNetworkMerge(road, level, roadsideCache,
                                new StructureConnection(PlanningUtils.posFrom2dKey(road.ownerA2dKey()),
                                        PlanningUtils.posFrom2dKey(road.ownerB2dKey()), ConnectionStatus.GENERATING)),
                        road -> RoadPlanConsistencyService.reconcile(level, road, roadsideCache, null, streams,
                                ConfigService.get().bridgeMinWaterDepth()),
                        road -> timedFinalWaterValidation(level, road, roadsideCache, streams),
                        road -> timedFinalStructureValidation(level, road, roadsideCache, streams)), automatic);
    }

    // 四项检查交给单路发布处理器按实际施工次序执行，离线回归可替换结果来源。
    record FinalChecks(java.util.function.UnaryOperator<RoadData> repair,
                       java.util.function.UnaryOperator<RoadData> reconcile,
                       java.util.function.Function<RoadData, FinalRoadWaterValidator.ValidationResult> water,
                       java.util.function.Function<RoadData, FinalRoadStructureValidator.ValidationResult> structure) {}

    static FinalRoadWork processFinalRoad(ServerLevel level,
                                          RoadData connectedRoad,
                                          Map<PlannedPathKey, RoadData> originalsByEdge,
                                          StreamsReflowingCompat.SamplingSession streams,
                                          Set<Long> refinedRoadFingerprints,
                                          TerrainSamplingCache roadsideCache,
                                          FinalChecks checks, boolean automatic) {
        return new InitialFinalRoadProcessor(level, streams, roadsideCache, checks, automatic)
                .process(connectedRoad, originalsByEdge, refinedRoadFingerprints);
    }

    public static FinalRoadWaterValidator.ValidationResult timedFinalWaterValidation(
            ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams) {
        long startedAt = System.nanoTime();
        try {
            return FinalRoadWaterValidator.validate(level, road, cache, streams);
        } finally {
            DetailedRoadGenerationStats.RouteTiming timing = DetailedRoadGenerationStats.routeTiming();
            if (timing != null) timing.addValidation(System.nanoTime() - startedAt);
        }
    }

    public static FinalRoadStructureValidator.ValidationResult timedFinalStructureValidation(
            ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams) {
        long startedAt = System.nanoTime();
        try {
            return FinalRoadStructureValidator.validate(level, road, cache, streams);
        } finally {
            DetailedRoadGenerationStats.RouteTiming timing = DetailedRoadGenerationStats.routeTiming();
            if (timing != null) timing.addValidation(System.nanoTime() - startedAt);
        }
    }
}
