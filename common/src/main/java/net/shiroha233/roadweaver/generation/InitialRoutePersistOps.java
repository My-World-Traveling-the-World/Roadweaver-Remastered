/* 文件职责：初始路线的落盘与失败记账 —— 持久化批次、记录失败、处理最终路段。 */
package net.shiroha233.roadweaver.generation;
import net.shiroha233.roadweaver.route.RouteBuildRegistry;
import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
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
import net.shiroha233.roadweaver.generation.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService;
import net.shiroha233.roadweaver.pathlogic.junction.NetworkJunctionDependencies;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.structures.precompute.RoadsideStructurePrecomputer;
import net.shiroha233.roadweaver.structures.precompute.RoadsideVillagePrecomputer;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 组织开局道路的最终发布、状态回写与施工通知。 */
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
            return persistInitialRoadBatchInternal(level, roads, playerOwners, attachments);
        } finally {
            ThreadPoolManager.setSharedRuntimeThreads(ThreadPoolManager.configuredSharedWorkerThreads());
        }
    }

    private static PersistedBatch persistInitialRoadBatchInternal(ServerLevel level, List<RoadData> roads,
            Set<PlannedPathKey> playerOwners, java.util.Collection<InitialNetworkAttachment.Candidate> attachments) {
        long postProcessStartedAt = System.nanoTime();
        InitialGenerationProgressTracker.enterStage(
                InitialGenerationStage.POST_PROCESSING, "merging_final_network");
        InitialGenerationProgressTracker.setConstructionChunkPlan(
                Math.max(1, roads.size()), "merging_final_network");
        Map<PlannedPathKey, RoadData> originalsByEdge = new HashMap<>();
        for (RoadData road : roads) {
            if (road != null && road.hasOwnerPair()) {
                originalsByEdge.put(InitialPlanLifecycleOps.ownerKey(road), road);
            }
        }
        // 候补已由调用方决定，成功道路先在内存形成最终路网，再统一保存。

        var mergeInputs = partitionMergeInputs(roads, attachments);
        ExistingRoadJunctionService.MergeBatchResult mergeBatch =
                ExistingRoadJunctionService.connectPlannedBatchDetailed(level, mergeInputs.network());
        List<RoadData> connected = new ArrayList<>(mergeBatch.roads());
        connected.addAll(mergeInputs.alternatives());
        Set<Long> refinedRoadFingerprints = mergeBatch.refinedRoadFingerprints();
        long mergeMs = elapsedMs(postProcessStartedAt);
        // 记录每路平均耗时，便于区分固定几何成本与随路数增长的成本。

        InitialGenManager.LOGGER.info("【初始网络合并完成，准备持久化】 " + "RoadWeaver initial final network ready before persistence: inputRoads={} finalRoads={} "
                        + "refined={} mergeMs={} msPerRoad={}",
                roads.size(), connected.size(), refinedRoadFingerprints.size(), mergeMs,
                roads.isEmpty() ? mergeMs : mergeMs / roads.size());
        // 在网络合并后汇总避让来源及未解析端点计数，供定位缺失快照和结构准备。
        InitialGenManager.LOGGER.info("RoadWeaver structure-avoidance counters: blindQuery={} fallbackBoxOnly={} "
                        + "droppedPending={} fullPassBatch={} unresolvedEndpointOwner={}"
                        + " (blindQuery>0 说明有避让查询发生在没有可用规划快照的线程上；"
                        + "snapshot=absent 时结构来源整段未生效)",
                net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceCache.blindQueryCount(),
                net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceDiagnostics
                        .fallbackBoxOnlyQueries(),
                net.shiroha233.roadweaver.structures.precompute.StructureInjector.droppedPendingCount(),
                net.shiroha233.roadweaver.search.StructureIndexService.fullPassBatchCount(),
                net.shiroha233.roadweaver.pathlogic.structures.EndpointOwnerResolver
                        .unresolvedEndpointOwnerCount());
        // 合并可能改变最终道路数量，重设进度总量，避免百分比先超出再回落。

        InitialGenerationProgressTracker.setConstructionChunkPlan(
                Math.max(1, connected.size()), "processing_final_roads");
        Set<PlannedPathKey> persistedEdges = new HashSet<>();
        Set<PlannedPathKey> protectedEdges = new HashSet<>();
        List<RoadData> roadsToPersist = new ArrayList<>();
        AtomicLong finalRoadTotalNanos = new AtomicLong();
        AtomicLong finalRoadSlowestNanos = new AtomicLong();
        AtomicInteger finalRoadChanged = new AtomicInteger();
        long finalRoadsStartedAt = System.nanoTime();
        List<CompletableFuture<FinalRoadWork>> finalRoadFutures = new ArrayList<>();
        for (RoadData connectedRoad : connected) {
            final RoadData finalConnectedRoad = connectedRoad;
            // 终态道路任务必须绑定生命周期结果，停服丢队列不能留下 join 等待。
            finalRoadFutures.add(ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.POSTPROCESS, () -> {
                long roadStartedAt = System.nanoTime();
                try {
                    FinalRoadWork work = processFinalRoad(level, finalConnectedRoad, originalsByEdge, StreamsReflowingCompat.openSession(level),
                            refinedRoadFingerprints, !playerOwners.contains(InitialPlanLifecycleOps.ownerKey(finalConnectedRoad)));
                    if (work.road() != null && work.road() != finalConnectedRoad) {
                        finalRoadChanged.incrementAndGet();
                    }
                    return work;
                } finally {
                    long spent = System.nanoTime() - roadStartedAt;
                    finalRoadTotalNanos.addAndGet(spent);
                    finalRoadSlowestNanos.accumulateAndGet(spent, Math::max);
                }
            }));
        }
        // 最终验证也可能等待服务端取证，沿用首轮寻路的等待边界。
        for (FinalRoadWork work : collectFinalRoads(connected, finalRoadFutures, InitialRoadWait.forLevel(level))) {
            if (work.road() != null) {
                roadsToPersist.add(work.road());
                persistedEdges.add(work.owner());
                // 只有通过最终验收的道路才会参与本批交付。
                if (work.road().hasProtectedGap()) protectedEdges.add(work.owner());
            }
        }
        NetworkJunctionDependencies.restoreIndependentRoads(roadsToPersist, mergeBatch.dependencies(), original -> {
            try {
                return processFinalRoad(level, original, originalsByEdge, StreamsReflowingCompat.openSession(level),
                        Set.of(), !playerOwners.contains(InitialPlanLifecycleOps.ownerKey(original))).road();
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                InitialGenManager.LOGGER.error("【主路变化后独立原路定稿失败】 owners={}->{}", original.ownerA2dKey(), original.ownerB2dKey(), failure);
                return null;
            }
        }, donor -> RoadShardStorage.loadByFingerprint(level, RoadShardStorage.computeFingerprint(donor)));
        long finalRoadsMs = elapsedMs(finalRoadsStartedAt);
        int roadCount = Math.max(1, connected.size());
        InitialGenManager.LOGGER.info("【最终道路处理数量与耗时】 " + "RoadWeaver final road processing timing: roads={} changed={} rejected={} wallMs={} "
                        + "avgMs={} slowestMs={} threads={}",
                connected.size(), finalRoadChanged.get(), connected.size() - roadsToPersist.size(), finalRoadsMs,
                (finalRoadTotalNanos.get() / roadCount) / 1_000_000L,
                finalRoadSlowestNanos.get() / 1_000_000L,
                ThreadPoolManager.currentSharedRuntimeThreads());
        InitialGenerationProgressTracker.recordConstructionChunksDone(connected.size());
        // 合并和终验可能改掉主路。两条路仍在同高接通时才交给区块施工。
        var rejectedAttachments = InitialNetworkAttachment.discardAlternatives(roadsToPersist, attachments,
                fingerprint -> RoadShardStorage.loadByFingerprint(level, fingerprint));
        if (!rejectedAttachments.isEmpty()) {
            roadsToPersist.removeIf(road -> rejectedAttachments.contains(InitialPlanLifecycleOps.ownerKey(road)));
            persistedEdges.removeAll(rejectedAttachments);
            protectedEdges.removeAll(rejectedAttachments);
        }
        long persistStartedAt = System.nanoTime();
        var committed = RoadShardStorage.addRoadsDetailed(level, roadsToPersist);
        var constructionChunks = committed.delivered();
        roadsToPersist.removeIf(road -> !committed.acceptedRoads().contains(RoadShardStorage.computeFingerprint(road)));
        persistedEdges.clear();
        protectedEdges.clear();
        for (RoadData road : roadsToPersist) {
            persistedEdges.add(InitialPlanLifecycleOps.ownerKey(road));
            if (road.hasProtectedGap()) protectedEdges.add(InitialPlanLifecycleOps.ownerKey(road));
        }
        // 停服时存储会拒绝交付，不能把只通过几何验收的边报告成已落盘。
        if (!roadsToPersist.isEmpty() && constructionChunks.isEmpty())
            throw new java.util.concurrent.CancellationException("道路批次未交付施工，取消发布开局结果");
        long persistMs = elapsedMs(persistStartedAt);
        List<CompletableFuture<Void>> roadside = new ArrayList<>(roadsToPersist.size());
        try {
            for (RoadData road : roadsToPersist) {
                roadside.add(ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.POSTPROCESS, () -> {
                    preparePublishedRoadside(level, road);
                    return null;
                }));
            }
            InitialRoadWait.forLevel(level).join(CompletableFuture.allOf(roadside.toArray(CompletableFuture[]::new)));
        } finally {
            for (var future : roadside) if (!future.isDone()) future.cancel(true);
        }
        InitialGenManager.LOGGER.info("【初始道路后处理和持久化耗时】 " + "RoadWeaver initial post-processing timing: mergeMs={} finalRoadsMs={} persistMs={} "
                        + "totalMs={} persistedRoads={} constructionChunks={}",
                mergeMs, finalRoadsMs, persistMs, elapsedMs(postProcessStartedAt),
                roadsToPersist.size(), constructionChunks.size());
        return new PersistedBatch(Set.copyOf(persistedEdges), Set.copyOf(protectedEdges),
                constructionChunks);
    }

    /** 只对实际入库的最终道路生成沿路内容，候选回退和淘汰阶段保持只读。 */
    private static void preparePublishedRoadside(ServerLevel level, RoadData road) {
        var cache = new TerrainSamplingCache();
        try {
            WorldgenAvoidance.markRoadCorridorPrepared(road.roadSegmentList());
            RandomSource random = RandomSource.create(level.getSeed()
                    ^ RoadShardStorage.computeFingerprint(road));
            long roadsideStructuresStartedAt = System.nanoTime();
            RoadsideStructurePrecomputer.precomputeStructures(level, road.roadSegmentList(), road.spans(),
                    road.width(), cache, null, random, road.targetY());
            DetailedRoadGenerationStats.recordRoadsideStructure(System.nanoTime() - roadsideStructuresStartedAt);
            long roadsideVillagesStartedAt = System.nanoTime();
            RoadsideVillagePrecomputer.precomputeVillages(level, road.roadSegmentList(), road.spans(),
                    road.width(), cache, null, random, road.targetY());
            DetailedRoadGenerationStats.recordRoadsideVillage(System.nanoTime() - roadsideVillagesStartedAt);
        } catch (RuntimeException roadsideFailure) {
            TaskFailures.rethrowIfCancelledOrFatal(roadsideFailure);
            InitialGenManager.LOGGER.error("【道路已处理，失败的沿路内容已跳过】 " + "RoadWeaver finalized initial road but skipped failed roadside content owners={} -> {}",
                    road.ownerA2dKey(), road.ownerB2dKey(), roadsideFailure);
        } finally {
            cache.clear();
        }
    }

    public static long elapsedMs(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000L;
    }

    /** 单路处理失败只结案该路，整局取消或致命错误才结束批次并取消剩余任务。 */
    static List<FinalRoadWork> collectFinalRoads(List<RoadData> connected,
            List<CompletableFuture<FinalRoadWork>> futures, InitialRoadWait wait) {
        List<FinalRoadWork> results = new ArrayList<>(futures.size());
        try {
            for (int index = 0; index < futures.size(); index++) {
                try {
                    results.add(wait.join(futures.get(index)));
                } catch (CompletionException failure) {
                    Throwable cause = failure;
                    while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
                    if (cause instanceof CancellationException cancelled) throw cancelled;
                    if (cause instanceof Error fatal) throw fatal;
                    RoadData road = connected.get(index);
                    InitialGenManager.LOGGER.error("【单路最终处理失败，其余成功道路继续落盘】 [ROAD-FINAL-FAILED] owners={}->{}",
                            road.ownerA2dKey(), road.ownerB2dKey(), cause);
                    results.add(new FinalRoadWork(InitialPlanLifecycleOps.ownerKey(road), null));
                }
                InitialGenerationProgressTracker.recordFinalRoadDone(index + 1);
            }
            return List.copyOf(results);
        } finally {
            for (var future : futures) {
                if (!future.isDone()) future.cancel(true);
            }
        }
    }

    record MergeInputs(List<RoadData> network, List<RoadData> alternatives) {}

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
                } catch (CancellationException cancelled) {
                    throw cancelled;
                } catch (RuntimeException failure) {
                    InitialGenManager.LOGGER.warn("【开局借道接缝复验异常，继续比较其余接点】 anchor={}", option.anchor(), failure);
                    return null;
                }
            });
        });
    }

    static MergeInputs partitionMergeInputs(List<RoadData> roads,
            Iterable<InitialNetworkAttachment.Candidate> attachments) {
        var provisionalEdges = InitialNetworkAttachment.provisionalEdges(attachments);
        List<RoadData> network = new ArrayList<>(roads.size());
        List<RoadData> alternatives = new ArrayList<>(provisionalEdges.size());
        for (var road : roads) {
            if (road == null) continue;
            // 两个备选都走终验。先隔离它们，才能防止未发布的路线被其它道路当作主路。
            if (road.hasOwnerPair() && provisionalEdges.contains(InitialPlanLifecycleOps.ownerKey(road))) alternatives.add(road);
            else network.add(road);
        }
        return new MergeInputs(network, alternatives);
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
