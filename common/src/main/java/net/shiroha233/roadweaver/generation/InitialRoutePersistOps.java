/* 文件职责：初始路线的落盘与失败记账 —— 持久化批次、记录失败、处理最终路段。 */
package net.shiroha233.roadweaver.generation;

// 日志保留原诊断标记与字段以兼容分析工具；中文主说明使用编译期常量，避免热路径翻译开销。

import net.shiroha233.roadweaver.pathlogic.structures.EndpointFilterOutcome;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.planning.ConflictWindowOps;
import static net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance.*;
import static net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator.*;
import static net.shiroha233.roadweaver.pathlogic.structures.PreparedStartResolver.*;
import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.server.MinecraftServer;
import net.shiroha233.roadweaver.compat.GreatWallPrewarmCompat;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.generation.LoadedChunkRoadBackfill;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressSnapshot;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.persistence.RoadPositionQuery;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.files.InitialGenerationCheckpointStore;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.structures.precompute.RoadsideStructurePrecomputer;
import net.shiroha233.roadweaver.structures.precompute.RoadsideVillagePrecomputer;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.planning.ConnectionFallbackService;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.structures.placement.SpawnCabinPlacer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

// 仍留在同包其它类里的常量与工具。
import static net.shiroha233.roadweaver.generation.InitialGenManager.*;
import static net.shiroha233.roadweaver.generation.InitialRouteSubmitOps.*;
import static net.shiroha233.roadweaver.generation.InitialPlanLifecycleOps.*;

/**
 * 初始路线的落盘与失败记账。
 *
 * <h2>为什么失败要单独记账</h2>
 * <p>某条路生成失败不该让整批回滚 —— 其余路照常落盘，失败的那条记下来
 * （{@code recordInitialRouteFailure}）供后续重试或上报。
 * **批量作业里「一条失败拖垮全批」是最常见的事故形态。**</p>
 *
 * <h2>★ 最终路段的处理是单独一步</h2>
 * <p>{@code processFinalRoad} 处理的是「所有批次都落完之后」的收尾：
 * 水体验证、缺口修补、状态归一。它必须在全部落盘之后跑，否则会改到还没落盘的路。</p>
 *
 * <p>本类是从 2174 行的 {@code InitialGenManager} 里<b>纯搬迁</b>出来的，
 * 判据与阈值一字未改（含缩进）。</p>
 */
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
                failed.incrementAndGet();
            }
            InitialGenerationProgressTracker.routePhaseAttemptCompleted(false);
            InitialGenerationProgressTracker.updateConnections(
                    Math.max(0, total.get()), generating.get(), done.get(), failed.get());
        }
        if (failure == null) {
            LOGGER.warn("【初始路线标记为可重试失败】 " + "RoadWeaver initial route marked retryable failure: step={} route={}->{} reason={}",
                    step, task.from(), task.to(), reason);
        } else {
            LOGGER.error("【初始路线标记为可重试失败】 " + "RoadWeaver initial route marked retryable failure: step={} route={}->{} reason={}",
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
            if (result.road() != null && RoadGenerationService.isPlayerRouteSafe(level, result.effectiveConnection())) {
                playerOwners.add(ownerKey(result.road()));
            }
        }
        // P0-post C: the merge refine and the per-road finalization both run on the
        // shared runtime pool, which the precision waves have already restored to
        // the configured size (3 by default). Post-processing is the last startup
        // phase and nothing else competes for CPU, so lend it the startup lane
        // budget. Real-machine log (16 routes, 6 merged) showed refineMs=77410 on
        // 3 threads versus donorSelectMs=1069 after the caching fix: the pool size,
        // not the algorithm, was the remaining bottleneck.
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
                originalsByEdge.put(ownerKey(road), road);
            }
        }
        // Candidate retries are already resolved by the caller. Merge the final
        // successful routes as one immutable topology before writing any road
        // data or starting construction.
        var mergeInputs = partitionMergeInputs(roads, attachments);
        ExistingRoadJunctionService.MergeBatchResult mergeBatch =
                ExistingRoadJunctionService.connectPlannedBatchDetailed(level, mergeInputs.network());
        List<RoadData> connected = new ArrayList<>(mergeBatch.roads());
        connected.addAll(mergeInputs.alternatives());
        Set<Long> refinedRoadFingerprints = mergeBatch.refinedRoadFingerprints();
        long mergeMs = elapsedMs(postProcessStartedAt);
        // msPerRoad is the number E3 needs: nine roads and 22 seconds is either a fixed geometry cost
        // per road or something quadratic, and the ratio separates them without a profiler.
        LOGGER.info("【初始网络合并完成，准备持久化】 " + "RoadWeaver initial final network ready before persistence: inputRoads={} finalRoads={} "
                        + "refined={} mergeMs={} msPerRoad={}",
                roads.size(), connected.size(), refinedRoadFingerprints.size(), mergeMs,
                roads.isEmpty() ? mergeMs : mergeMs / roads.size());
        // ── ★ 批 6「5 条可观测」的落地出口（2026-11-15）──────────────────
        //
        // 问题：这 5 个计数器一直存在、也在累加、也有单测，但**生产侧一个读者都没有**
        // （全源码里各只出现 1 次 —— 就是它自己的 getter 定义）。
        // 后果：真机上「避让完全正常（盲查 0）」与「避让一直失明（盲查 50 万）」
        // 在日志里完全同形 —— 这是病根 C 在观测层的残留。
        //
        // 这里把它们**一次性打在同一行**，放在已经有 inputRoads/finalRoads 的那条汇总日志之后，
        // 好处是排查时一个 grep 就能拿到「这一局规划阶段避让到底发生了什么」。
        // 只加日志、不改任何判据或返回值。
        LOGGER.info("RoadWeaver structure-avoidance counters: blindQuery={} fallbackBoxOnly={} "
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
        // Re-baseline the progress plan after network merge: merging can
        // produce more final roads than the input batch, otherwise the
        // percentage overshoots 100 and jumps back down.
        InitialGenerationProgressTracker.setConstructionChunkPlan(
                Math.max(1, connected.size()), "processing_final_roads");
        StreamsReflowingCompat.SamplingSession streams = StreamsReflowingCompat.openSession(level);
        Set<PlannedPathKey> persistedEdges = new HashSet<>();
        Set<PlannedPathKey> protectedEdges = new HashSet<>();
        int processedFinalRoads = 0;
        List<RoadData> roadsToPersist = new ArrayList<>();
        AtomicReference<Throwable> firstFinalRoadFailure = new AtomicReference<>();
        AtomicLong finalRoadTotalNanos = new AtomicLong();
        AtomicLong finalRoadSlowestNanos = new AtomicLong();
        AtomicInteger finalRoadChanged = new AtomicInteger();
        AtomicInteger finalRoadRejected = new AtomicInteger();
        long finalRoadsStartedAt = System.nanoTime();
        List<CompletableFuture<FinalRoadWork>> finalRoadFutures = new ArrayList<>();
        for (RoadData connectedRoad : connected) {
            final RoadData finalConnectedRoad = connectedRoad;
            // 终态道路任务必须绑定生命周期结果，停服丢队列不能留下 join 等待。
            finalRoadFutures.add(ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.POSTPROCESS, () -> {
                long roadStartedAt = System.nanoTime();
                try {
                    FinalRoadWork work = processFinalRoad(level, finalConnectedRoad, originalsByEdge, streams,
                            refinedRoadFingerprints, !playerOwners.contains(ownerKey(finalConnectedRoad)));
                    if (work.road() == null) {
                        finalRoadRejected.incrementAndGet();
                    } else if (work.road() != finalConnectedRoad) {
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
        var wait = InitialRoadWait.forLevel(level);
        for (CompletableFuture<FinalRoadWork> future : finalRoadFutures) {
            try {
                FinalRoadWork work = wait.join(future);
                processedFinalRoads++;
                InitialGenerationProgressTracker.recordFinalRoadDone(processedFinalRoads);
                if (work.road() != null) {
                    roadsToPersist.add(work.road());
                    persistedEdges.add(work.owner());
                    // 只有通过最终验收的道路才会参与本批交付。
                    if (work.road().hasProtectedGap()) protectedEdges.add(work.owner());
                }
            } catch (Throwable failure) {
                firstFinalRoadFailure.compareAndSet(null, failure);
            }
        }
        if (firstFinalRoadFailure.get() != null) {
            throw new IllegalStateException("initial final-road processing failed", firstFinalRoadFailure.get());
        }
        long finalRoadsMs = elapsedMs(finalRoadsStartedAt);
        int roadCount = Math.max(1, connected.size());
        LOGGER.info("【最终道路处理数量与耗时】 " + "RoadWeaver final road processing timing: roads={} changed={} rejected={} wallMs={} "
                        + "avgMs={} slowestMs={} threads={}",
                connected.size(), finalRoadChanged.get(), finalRoadRejected.get(), finalRoadsMs,
                (finalRoadTotalNanos.get() / roadCount) / 1_000_000L,
                finalRoadSlowestNanos.get() / 1_000_000L,
                ThreadPoolManager.currentSharedRuntimeThreads());
        InitialGenerationProgressTracker.recordConstructionChunksDone(connected.size());
        // 合并和终验可能改掉主路。两条路仍在同高接通时才交给区块施工。
        var rejectedAttachments = InitialNetworkAttachment.discardAlternatives(roadsToPersist, attachments,
                fingerprint -> RoadShardStorage.loadByFingerprint(level, fingerprint));
        if (!rejectedAttachments.isEmpty()) {
            roadsToPersist.removeIf(road -> rejectedAttachments.contains(ownerKey(road)));
            persistedEdges.removeAll(rejectedAttachments);
            protectedEdges.removeAll(rejectedAttachments);
        }
        long persistStartedAt = System.nanoTime();
        var constructionChunks = RoadShardStorage.addRoads(level, roadsToPersist);
        // 停服时存储会拒绝交付，不能把只通过几何验收的边报告成已落盘。
        if (!roadsToPersist.isEmpty() && constructionChunks.isEmpty())
            throw new java.util.concurrent.CancellationException("道路批次未交付施工，取消发布开局结果");
        long persistMs = elapsedMs(persistStartedAt);
        LOGGER.info("【初始道路后处理和持久化耗时】 " + "RoadWeaver initial post-processing timing: mergeMs={} finalRoadsMs={} persistMs={} "
                        + "totalMs={} persistedRoads={} constructionChunks={}",
                mergeMs, finalRoadsMs, persistMs, elapsedMs(postProcessStartedAt),
                roadsToPersist.size(), constructionChunks.size());
        return new PersistedBatch(Set.copyOf(persistedEdges), Set.copyOf(protectedEdges),
                constructionChunks);
    }

    public static long elapsedMs(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000L;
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
                    LOGGER.warn("【开局借道接缝复验异常，继续比较其余接点】 anchor={}", option.anchor(), failure);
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
            if (road.hasOwnerPair() && provisionalEdges.contains(ownerKey(road))) alternatives.add(road);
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

    // 四项终态复验由正式路径统一编排，允许离线用确定的水域和保护盒结果核验顺序。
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
        DetailedRoadGenerationStats.beginRouteTiming(connectedRoad.ownerA2dKey() + "->" + connectedRoad.ownerB2dKey());
        try {
            RoadData road = RoadDataValidator.normalizeDuplicateJunctions(connectedRoad);
                // 原路已经通过正式验收。合并结果与自身相同只证明去重没有修改，不能免掉复验。
                RoadData original = originalsByEdge.get(ownerKey(connectedRoad));
                boolean alreadyRefined = road == connectedRoad && refinedRoadFingerprints.contains(
                        RoadShardStorage.computeFingerprint(connectedRoad));
                if (road != null && road.hasOwnerPair() && road != original && !alreadyRefined) {
                    RoadData postJunctionRepair = checks.repair().apply(road);
                    if (postJunctionRepair == null) {
                        LOGGER.error("【合并后施工连续性无法修复，拒绝该路线】 " + "RoadWeaver rejected initial merged road because construction continuity repair failed owners={} -> {}",
                                road.ownerA2dKey(), road.ownerB2dKey());
                        LOGGER.warn("【路线被过滤：合并后施工连续性修复失败】 " + "RoadWeaver route filtered: reason=merged_construction_continuity_repair_failed owners={} -> {}",
                                road.ownerA2dKey(), road.ownerB2dKey());
                        return new FinalRoadWork(ownerKey(connectedRoad), null);
                    }
                    road = postJunctionRepair;
                }
                // Junction merging and height repair can change the physical
                // water/tunnel/bridge spans. Reconcile spans once more before
                // the final validators inspect or persist the merged road.
                if (road != null && road != original) {
                    RoadData reconciled = checks.reconcile().apply(road);
                    if (reconciled == null) {
                        LOGGER.error("【最终跨度协调失败，拒绝初始路线】 " + "RoadWeaver rejected initial merged road during final span reconciliation owners={} -> {}",
                                road.ownerA2dKey(), road.ownerB2dKey());
                        LOGGER.warn("【路线被过滤：最终跨度协调失败】 " + "RoadWeaver route filtered: reason=final_span_reconcile_failed owners={} -> {}",
                                road.ownerA2dKey(), road.ownerB2dKey());
                        return new FinalRoadWork(ownerKey(connectedRoad), null);
                    }
                    road = reconciled;
                }
                RoadDataValidator.ValidationResult validation = RoadDataValidator.validateForPublication(road);
                if (!validation.valid() && "invalid-height-step".equals(validation.reason())) {
                    int repairedIndex = validation.index();
                    RoadData smoothed = RoadDataValidator.repairFinalHeightSteps(road);
                    if (smoothed != road) {
                        road = smoothed;
                        validation = RoadDataValidator.validateForPublication(road);
                        LOGGER.info("【已修复最终道路的局部纵断面】 " + "RoadWeaver repaired finalized local height profile owners={} -> {} index={}",
                                road.ownerA2dKey(), road.ownerB2dKey(), repairedIndex);
                    }
                }
                if (!validation.valid() && "full-width-clearance-conflict".equals(validation.reason())
                        && original != null && original != road && RoadDataValidator.validateForPublication(original).valid()) {
                    LOGGER.warn("【路口改写争用完整路幅，保留已终验原路】 [ROAD-PUBLISH-FOOTPRINT] owners={}->{} station={} pos={} detail={}",
                            road.ownerA2dKey(), road.ownerB2dKey(), validation.index(), validation.position(), validation.detail());
                    road = original;
                    validation = RoadDataValidator.validateForPublication(original);
                }
                if (!validation.valid()) {
                    LOGGER.error("【最终道路数据无效，拒绝写入】 " + "RoadWeaver rejected invalid finalized initial road owners={} -> {} "
                                    + "reason={} index={} pos={} detail={}",
                            road == null ? "null" : road.ownerA2dKey(),
                            road == null ? "null" : road.ownerB2dKey(),
                            validation.reason(), validation.index(),
                            validation.position(), validation.detail());
                    LOGGER.warn("【路线被过滤：最终道路数据无效】 " + "RoadWeaver route filtered: reason=invalid_finalized_initial_road:{} owners={} -> {}",
                            validation.reason(), road == null ? "null" : road.ownerA2dKey(),
                            road == null ? "null" : road.ownerB2dKey());
                    return new FinalRoadWork(ownerKey(connectedRoad), null);
                }
                FinalRoadWaterValidator.ValidationResult waterValidation =
                        road == original ? FinalRoadWaterValidator.ValidationResult.success()
                                : checks.water().apply(road);
                if (!waterValidation.safe()) {
                    FinalRoadWaterValidator.ValidationResult originalWater = original != null && original != road
                            ? checks.water().apply(original)
                            : null;
                    if (originalWater != null && originalWater.safe()) {
                        LOGGER.warn("【路口改写导致入水，保留已通过校验的原路】 " + "RoadWeaver discarded underwater initial junction rewrite and retained the "
                                        + "validated original road owners={} -> {} collision={}",
                                road.ownerA2dKey(), road.ownerB2dKey(), waterValidation.collision());
                        road = original;
                    } else {
                        FinalRoadWaterValidator.Collision collision = waterValidation.collision();
                        // 0.8.322：循环标记保护缺口（旧实现只标一格，多个水洼时整条路仍被拒）。
                        RoadData gapped = collision != null
                                && "ordinary_construction_in_water".equals(waterValidation.reason())
                                ? FinalRoadWaterValidator.retainProtectedGaps(
                                        road, FinalRoadWaterValidator.MAX_PROTECTED_GAP_FALLBACK,
                                        checks.water()::apply)
                                : null;
                        if (gapped != null) {
                            road = gapped;
                            LOGGER.warn("【初始路线保留河流保护缺口】 " + "RoadWeaver retained initial river protection gaps owners={} -> {} "
                                            + "firstSegment={} pos={} source={}",
                                    road.ownerA2dKey(), road.ownerB2dKey(),
                                    collision == null ? -1 : collision.segmentIndex(),
                                    collision == null ? null : collision.position(),
                                    collision == null ? null : collision.source());
                        } else {
                            LOGGER.error("【最终初始道路入水，拒绝该路线】 " + "RoadWeaver rejected finalized initial road in water owners={} -> {} reason={} "
                                            + "segment={} pos={} targetY={} waterSurfaceY={} bedY={} span={} source={}",
                                    road.ownerA2dKey(), road.ownerB2dKey(), waterValidation.reason(),
                                    collision == null ? -1 : collision.segmentIndex(),
                                    collision == null ? null : collision.position(),
                                    collision == null ? null : collision.targetY(),
                                    collision == null ? null : collision.waterSurfaceY(),
                                    collision == null ? null : collision.bedY(),
                                    collision == null ? null : collision.activeSpan(),
                                    collision == null ? null : collision.source());
                            LOGGER.warn("【路线被过滤：最终道路入水】 " + "RoadWeaver route filtered: reason=finalized_initial_road_in_water:{} owners={} -> {}",
                                    waterValidation.reason(), road.ownerA2dKey(), road.ownerB2dKey());
                            return new FinalRoadWork(ownerKey(connectedRoad), null);
                        }
                    }
                }
                FinalRoadStructureValidator.ValidationResult structureValidation =
                        road == original ? FinalRoadStructureValidator.ValidationResult.success()
                                : checks.structure().apply(road);
                if (!structureValidation.safe()) {
                    RoadData gapped = FinalRoadStructureValidator.retainVerifiedBuildingGaps(
                            level, new StructureConnection(
                                    PlanningUtils.posFrom2dKey(road.ownerA2dKey()),
                                    PlanningUtils.posFrom2dKey(road.ownerB2dKey()),
                                    ConnectionStatus.GENERATING),
                            road, roadsideCache, streams);
                    if (gapped != null) {
                        FinalRoadStructureValidator.ValidationResult gapValidation = checks.structure().apply(gapped);
                        // 留缺口会降低接坡；结构安全不能代替水域安全。
                        if (gapValidation.safe() && checks.water().apply(gapped).safe()) {
                            LOGGER.warn("【初始路网校验后保留已确认建筑的保护缺口】 " + "RoadWeaver retained verified-building protection gaps after initial network junction validation owners={} -> {}",
                                    road.ownerA2dKey(), road.ownerB2dKey());
                            road = gapped;
                            structureValidation = gapValidation;
                        }
                    }
                }
                if (!structureValidation.safe()) {
                    if (original != null && original != road) {
                        FinalRoadStructureValidator.ValidationResult originalValidation = checks.structure().apply(original);
                        if (originalValidation.safe()) {
                            LOGGER.warn("【路口改写不安全，保留已通过校验的原路】 " + "RoadWeaver discarded unsafe initial junction rewrite and retained the "
                                            + "validated original road owners={} -> {} collision={}",
                                    road.ownerA2dKey(), road.ownerB2dKey(), structureValidation.collision());
                            road = original;
                        } else {
                            LOGGER.error("【初始路线最终施工体积校验失败，拒绝该路线】 " + "RoadWeaver rejected initial road after final construction-volume validation "
                                            + "owners={} -> {} collision={}",
                                    road.ownerA2dKey(), road.ownerB2dKey(), structureValidation.collision());
                            LOGGER.warn("【路线被过滤：施工体积与保护区域相交】 " + "RoadWeaver route filtered: reason=initial_construction_volume_intersection:{} owners={} -> {}",
                                    structureValidation.reason(), road.ownerA2dKey(), road.ownerB2dKey());
                            return new FinalRoadWork(ownerKey(connectedRoad), null);
                        }
                    } else {
                        LOGGER.error("【初始路线最终施工体积校验失败，拒绝该路线】 " + "RoadWeaver rejected initial road after final construction-volume validation "
                                        + "owners={} -> {} collision={}",
                                road.ownerA2dKey(), road.ownerB2dKey(), structureValidation.collision());
                        LOGGER.warn("【路线被过滤：施工体积与保护区域相交】 " + "RoadWeaver route filtered: reason=initial_construction_volume_intersection:{} owners={} -> {}",
                                structureValidation.reason(), road.ownerA2dKey(), road.ownerB2dKey());
                        return new FinalRoadWork(ownerKey(connectedRoad), null);
                    }
                }
                // 开局合并可能重写跨度，自动改写等终态路口通过验收后进行。
                var appearance = ConfigService.get().roadAppearance();
                var beforeRoles = road;
                road = RoadPlanConsistencyService.finalizeTunnelRoles(
                        level, road, roadsideCache, streams,
                        automatic ? candidate -> checks.structure().apply(candidate).safe() : null,
                        appearance.slopeLimitEnabled() ? appearance.maxSlopeStepPerTwoSegments() : -1);
                var finalValidation = RoadDataValidator.validateForPublication(road);
                if (!finalValidation.valid()) {
                    LOGGER.warn("【桥隧断面调整未通过最终发布检查，沿用已终验方案】 [ROAD-PUBLISH-FOOTPRINT] owners={}->{} reason={} station={} pos={} detail={}",
                            road.ownerA2dKey(), road.ownerB2dKey(), finalValidation.reason(), finalValidation.index(),
                            finalValidation.position(), finalValidation.detail());
                    road = beforeRoles;
                    if (!RoadDataValidator.validateForPublication(road).valid()) road = original;
                    if (!RoadDataValidator.validateForPublication(road).valid()) {
                        LOGGER.warn("【最终发布没有可用候选，交回规划】 [ROAD-PUBLISH-FOOTPRINT] owners={}->{}",
                                connectedRoad.ownerA2dKey(), connectedRoad.ownerB2dKey());
                        return new FinalRoadWork(ownerKey(connectedRoad), null);
                    }
                }
                markRoadCorridorPrepared(road.roadSegmentList());
                try {
                    RandomSource random = RandomSource.create(level.getSeed()
                            ^ RoadShardStorage.computeFingerprint(road));
                    long roadsideStructuresStartedAt = System.nanoTime();
                    RoadsideStructurePrecomputer.precomputeStructures(level, road.roadSegmentList(), road.spans(),
                            road.width(), roadsideCache, null, random, road.targetY());
                    DetailedRoadGenerationStats.recordRoadsideStructure(System.nanoTime() - roadsideStructuresStartedAt);
                    long roadsideVillagesStartedAt = System.nanoTime();
                    RoadsideVillagePrecomputer.precomputeVillages(level, road.roadSegmentList(), road.spans(),
                            road.width(), roadsideCache, null, random, road.targetY());
                    DetailedRoadGenerationStats.recordRoadsideVillage(System.nanoTime() - roadsideVillagesStartedAt);
                } catch (RuntimeException roadsideFailure) {
                    LOGGER.error("【道路已处理，失败的沿路内容已跳过】 " + "RoadWeaver finalized initial road but skipped failed roadside content owners={} -> {}",
                            road.ownerA2dKey(), road.ownerB2dKey(), roadsideFailure);
                }
            return new FinalRoadWork(ownerKey(road), road);
        } finally {
            roadsideCache.clear();
            DetailedRoadGenerationStats.logRouteTiming();
        }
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
