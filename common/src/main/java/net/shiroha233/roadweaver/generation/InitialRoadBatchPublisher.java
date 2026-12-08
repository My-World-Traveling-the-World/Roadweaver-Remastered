/* 文件职责：开局道路批次的网络合并、终验收集、实际入库与沿路内容发布。 */
package net.shiroha233.roadweaver.generation;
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
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.generation.InitialGenManager.FinalRoadWork;
import net.shiroha233.roadweaver.generation.InitialGenManager.PersistedBatch;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService;
import net.shiroha233.roadweaver.pathlogic.junction.NetworkJunctionDependencies;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.structures.precompute.RoadsideStructurePrecomputer;
import net.shiroha233.roadweaver.structures.precompute.RoadsideVillagePrecomputer;
import net.shiroha233.roadweaver.util.TaskFailures;

import net.shiroha233.roadweaver.persistence.chunk.RoadChunkChanges;

/** 一次批次持有自己的终验环境和耗时统计，发布结果只包含存储已接纳的道路。 */
final class InitialRoadBatchPublisher {
    private final ServerLevel level;
    private final Set<PlannedPathKey> playerOwners;
    private final java.util.Collection<InitialNetworkAttachment.Candidate> attachments;
    private final Map<PlannedPathKey, RoadData> originalsByEdge = new HashMap<>();
    private final AtomicLong finalRoadTotalNanos = new AtomicLong();
    private final AtomicLong finalRoadSlowestNanos = new AtomicLong();
    private final AtomicInteger finalRoadChanged = new AtomicInteger();

    InitialRoadBatchPublisher(ServerLevel level, Set<PlannedPathKey> playerOwners,
            java.util.Collection<InitialNetworkAttachment.Candidate> attachments) {
        this.level = level;
        this.playerOwners = playerOwners;
        this.attachments = attachments;
    }

    PersistedBatch publish(List<RoadData> roads) {
        long startedAt = System.nanoTime();
        InitialGenerationProgressTracker.enterStage(InitialGenerationStage.POST_PROCESSING, "merging_final_network");
        InitialGenerationProgressTracker.setConstructionChunkPlan(Math.max(1, roads.size()), "merging_final_network");
        for (RoadData road : roads) {
            if (road != null && road.hasOwnerPair()) originalsByEdge.put(InitialPlanLifecycleOps.ownerKey(road), road);
        }
        var mergeBatch = merge(roads);
        var connected = mergeBatch.roads();
        long mergeMs = InitialRoutePersistOps.elapsedMs(startedAt);
        long finalRoadsStartedAt = System.nanoTime();
        List<RoadData> roadsToPersist = finalizeRoads(connected, mergeBatch);
        long finalRoadsMs = InitialRoutePersistOps.elapsedMs(finalRoadsStartedAt);
        var rejectedAttachments = InitialNetworkAttachment.discardAlternatives(roadsToPersist, attachments,
                fingerprint -> RoadShardStorage.loadByFingerprint(level, fingerprint));
        roadsToPersist.removeIf(road -> rejectedAttachments.contains(InitialPlanLifecycleOps.ownerKey(road)));
        long persistStartedAt = System.nanoTime();
        PersistedBatch persisted = commit(level, roadsToPersist);
        long persistMs = InitialRoutePersistOps.elapsedMs(persistStartedAt);
        prepareRoadside(roadsToPersist);
        InitialGenManager.LOGGER.info("【初始道路后处理和持久化耗时】 " + "RoadWeaver initial post-processing timing: mergeMs={} finalRoadsMs={} persistMs={} "
                        + "totalMs={} persistedRoads={} constructionChunks={}",
                mergeMs, finalRoadsMs, persistMs, InitialRoutePersistOps.elapsedMs(startedAt),
                roadsToPersist.size(), persisted.chunkKeys().size());
        return persisted;
    }

    /** 未发布备选先与主网络隔离，终验完成后再由实际接通情况决定取舍。 */
    private ExistingRoadJunctionService.MergeBatchResult merge(List<RoadData> roads) {
        long startedAt = System.nanoTime();
        var mergeInputs = partitionMergeInputs(roads, attachments);
        ExistingRoadJunctionService.MergeBatchResult mergeBatch =
                ExistingRoadJunctionService.connectPlannedBatchDetailed(level, mergeInputs.network());
        List<RoadData> connected = new ArrayList<>(mergeBatch.roads());
        connected.addAll(mergeInputs.alternatives());
        Set<Long> refinedRoadFingerprints = mergeBatch.refinedRoadFingerprints();
        long mergeMs = InitialRoutePersistOps.elapsedMs(startedAt);
        // 记录每路平均耗时，便于区分固定几何成本与随路数增长的成本。

        InitialGenManager.LOGGER.info("【初始网络合并完成，准备持久化】 " + "RoadWeaver initial final network ready before persistence: inputRoads={} finalRoads={} "
                        + "refined={} mergeMs={} msPerRoad={}",
                roads.size(), connected.size(), refinedRoadFingerprints.size(), mergeMs,
                mergeMs / roads.size());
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
        return new ExistingRoadJunctionService.MergeBatchResult(connected, refinedRoadFingerprints, mergeBatch.dependencies());
    }

    /** 两类备选各自参与终验，合并时只让正式主网络提供接驳依据。 */
    record MergeInputs(List<RoadData> network, List<RoadData> alternatives) {}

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

    /** 终验任务统一收集，主路变化导致的失接次路再按原路独立定稿。 */
    private List<RoadData> finalizeRoads(List<RoadData> connected,
            ExistingRoadJunctionService.MergeBatchResult mergeBatch) {
        long startedAt = System.nanoTime();
        InitialGenerationProgressTracker.setConstructionChunkPlan(Math.max(1, connected.size()), "processing_final_roads");
        List<RoadData> roadsToPersist = new ArrayList<>();
        var work = collectFinalRoads(connected, road -> ThreadPoolManager.supplyAsync(
                ThreadPoolManager.TaskRole.POSTPROCESS, () -> processRoad(road, mergeBatch.refinedRoadFingerprints())),
                InitialRoadWait.forLevel(level));
        for (FinalRoadWork result : work) {
            if (result.road() != null) roadsToPersist.add(result.road());
        }
        NetworkJunctionDependencies.restoreIndependentRoads(roadsToPersist, mergeBatch.dependencies(), original -> {
            try {
                return InitialRoutePersistOps.processFinalRoad(level, original, originalsByEdge, StreamsReflowingCompat.openSession(level),
                        Set.of(), !playerOwners.contains(InitialPlanLifecycleOps.ownerKey(original))).road();
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                InitialGenManager.LOGGER.error("【主路变化后独立原路定稿失败】 owners={}->{}", original.ownerA2dKey(), original.ownerB2dKey(), failure);
                return null;
            }
        }, donor -> RoadShardStorage.loadByFingerprint(level, RoadShardStorage.computeFingerprint(donor)));
        int roadCount = Math.max(1, connected.size());
        InitialGenManager.LOGGER.info("【最终道路处理数量与耗时】 " + "RoadWeaver final road processing timing: roads={} changed={} rejected={} wallMs={} "
                        + "avgMs={} slowestMs={} threads={}",
                connected.size(), finalRoadChanged.get(), connected.size() - roadsToPersist.size(), InitialRoutePersistOps.elapsedMs(startedAt),
                (finalRoadTotalNanos.get() / roadCount) / 1_000_000L,
                finalRoadSlowestNanos.get() / 1_000_000L, ThreadPoolManager.currentSharedRuntimeThreads());
        InitialGenerationProgressTracker.recordConstructionChunksDone(connected.size());
        return roadsToPersist;
    }

    private FinalRoadWork processRoad(RoadData road, Set<Long> refinedRoadFingerprints) {
        long startedAt = System.nanoTime();
        try {
            FinalRoadWork work = InitialRoutePersistOps.processFinalRoad(level, road, originalsByEdge,
                    StreamsReflowingCompat.openSession(level), refinedRoadFingerprints,
                    !playerOwners.contains(InitialPlanLifecycleOps.ownerKey(road)));
            if (work.road() != null && work.road() != road) finalRoadChanged.incrementAndGet();
            return work;
        } finally {
            long spent = System.nanoTime() - startedAt;
            finalRoadTotalNanos.addAndGet(spent);
            finalRoadSlowestNanos.accumulateAndGet(spent, Math::max);
        }
    }

    /** 提交与收集共同拥有在途任务，任何阶段退出都撤销未完成工作。 */
    static List<FinalRoadWork> collectFinalRoads(List<RoadData> connected,
            java.util.function.Function<RoadData, CompletableFuture<FinalRoadWork>> submit, InitialRoadWait wait) {
        var futures = new ArrayList<CompletableFuture<FinalRoadWork>>(connected.size());
        try {
            for (RoadData road : connected) futures.add(submit.apply(road));
        } catch (RuntimeException | Error failure) {
            for (var future : futures) if (!future.isDone()) future.cancel(true);
            throw failure;
        }
        return collectFinalRoads(connected, futures, wait);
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
                    TaskFailures.rethrowIfCancelledOrFatal(failure);
                    Throwable cause = TaskFailures.unwrap(failure);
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

    /** 入库回执决定最终发布集合，调用方后续只为其中的道路生成沿路内容。 */
    static PersistedBatch commit(ServerLevel level, List<RoadData> roads) {
        RoadChunkChanges committed = RoadShardStorage.addRoadsDetailed(level, roads);
        if (!roads.isEmpty() && committed.delivered().isEmpty())
            throw new CancellationException("道路批次未交付施工，取消发布开局结果");
        roads.removeIf(road -> !committed.acceptedRoads().contains(RoadShardStorage.computeFingerprint(road)));
        Set<PlannedPathKey> persistedEdges = new HashSet<>();
        Set<PlannedPathKey> protectedEdges = new HashSet<>();
        for (RoadData road : roads) {
            persistedEdges.add(InitialPlanLifecycleOps.ownerKey(road));
            if (road.hasProtectedGap()) protectedEdges.add(InitialPlanLifecycleOps.ownerKey(road));
        }
        return new PersistedBatch(Set.copyOf(persistedEdges), Set.copyOf(protectedEdges), committed.delivered());
    }

    private void prepareRoadside(List<RoadData> roads) {
        List<CompletableFuture<Void>> futures = new ArrayList<>(roads.size());
        try {
            for (RoadData road : roads) {
                futures.add(ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.POSTPROCESS, () -> {
                    preparePublishedRoadside(road);
                    return null;
                }));
            }
            InitialRoadWait.forLevel(level).join(CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)));
        } finally {
            for (var future : futures) if (!future.isDone()) future.cancel(true);
        }
    }

    /** 只对实际入库的最终道路生成沿路内容，候选回退和淘汰阶段保持只读。 */
    private void preparePublishedRoadside(RoadData road) {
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

}
