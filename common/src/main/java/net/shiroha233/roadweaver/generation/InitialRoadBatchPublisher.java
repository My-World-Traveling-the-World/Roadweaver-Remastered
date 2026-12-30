/* 文件职责：开局道路批次的网络合并、终验收集、实际入库与沿路内容发布。 */
package net.shiroha233.roadweaver.generation;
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
import java.util.function.Consumer;
import java.util.function.LongFunction;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.generation.InitialGenManager.FinalRoadWork;
import net.shiroha233.roadweaver.generation.InitialGenManager.PersistedBatch;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService;
import net.shiroha233.roadweaver.pathlogic.junction.NetworkJunctionDependencies;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.util.RouteFailureScope;

import net.shiroha233.roadweaver.persistence.chunk.RoadChunkChanges;

/** 一次批次持有自己的终验环境和耗时统计，发布结果只包含存储已接纳的道路。 */
final class InitialRoadBatchPublisher {
    private final ServerLevel level;
    private final long epoch = ThreadPoolManager.currentEpoch();
    private final Set<PlannedPathKey> playerOwners;
    private final java.util.Collection<InitialNetworkAttachment.Candidate> attachments;
    private final Map<PlannedPathKey, RoadData> originalsByEdge = new HashMap<>();
    // 仅用原稿的对象身份回查编号，避免把同一水平坐标上不同高程的原路混在一起。
    private InitialRoadReceipt.OriginalRoutes validationRoutes;
    private final AtomicLong finalRoadTotalNanos = new AtomicLong();
    private final AtomicLong finalRoadSlowestNanos = new AtomicLong();
    private final AtomicInteger finalRoadChanged = new AtomicInteger();
    private final Set<PlannedPathKey> missingInputEdges = new HashSet<>();

    InitialRoadBatchPublisher(ServerLevel level, Set<PlannedPathKey> playerOwners,
            java.util.Collection<InitialNetworkAttachment.Candidate> attachments) {
        this.level = level;
        this.playerOwners = playerOwners;
        this.attachments = attachments;
    }

    PersistedBatch publish(List<RoadData> roads, InitialRoadReceipt receipt) {
        // 合路、并行定稿与失主回退必须沿用同一组桥涵和坡度参数。
        try (var scope = ConfigService.useRouteSettings(ConfigService.captureRouteSettings())) {
            return publishBatch(roads, receipt);
        }
    }

    private PersistedBatch publishBatch(List<RoadData> roads, InitialRoadReceipt receipt) {
        long startedAt = System.nanoTime();
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "merging_final_network");
        SamplingTelemetry.setConstructionChunkPlan(roads.size(), "merging_final_network");
        validationRoutes = receipt != null && InitialGenManager.active ? new InitialRoadReceipt.OriginalRoutes(receipt) : null;
        for (RoadData road : roads) {
            if (road != null && road.hasOwnerPair()) originalsByEdge.put(InitialPlanLifecycleOps.ownerKey(road), road);
        }
        var mergeBatch = merge(roads);
        var connected = mergeBatch.roads();
        long mergeMs = InitialRoutePersistOps.elapsedMs(startedAt);
        long finalRoadsStartedAt = System.nanoTime();
        List<RoadData> roadsToPersist = finalizeRoads(connected, mergeBatch);
        long finalRoadsMs = InitialRoutePersistOps.elapsedMs(finalRoadsStartedAt);
        long persistStartedAt = System.nanoTime();
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "saving_final_network");
        PersistedBatch persisted = commitAlternatives(roadsToPersist, mergeBatch.dependencies(),
                receipt == null ? null : selected -> receipt.stage(level, selected));
        long persistMs = InitialRoutePersistOps.elapsedMs(persistStartedAt);
        InitialGenManager.LOGGER.info("【初始道路后处理和持久化耗时】 " + "RoadWeaver initial post-processing timing: mergeMs={} finalRoadsMs={} persistMs={} "
                        + "totalMs={} persistedRoads={} constructionChunks={}",
                mergeMs, finalRoadsMs, persistMs, InitialRoutePersistOps.elapsedMs(startedAt),
                persisted.roads().size(), persisted.chunkKeys().size());
        return new PersistedBatch(persisted.edges(), persisted.protectedEdges(), persisted.chunkKeys(),
                persisted.roads(), Set.copyOf(missingInputEdges));
    }

    /** 等所有终稿到齐再按最新存档判定。用户删除原边时，其暂选支路也随之撤销。 */
    PersistedBatch commitAlternatives(List<RoadData> roads) {
        return commitAlternatives(roads, List.of(), null);
    }

    PersistedBatch commitAlternatives(List<RoadData> roads, List<NetworkJunctionDependencies.Dependency> dependencies,
            Consumer<List<RoadData>> stageReceipt) {
        var unavailable = new HashSet<Long>();
        while (true) {
            ThreadPoolManager.requireCurrentEpoch(epoch);
            var selected = new ArrayList<>(roads);
            var expected = selectAlternatives(selected, dependencies, unavailable);
            ThreadPoolManager.requireCurrentEpoch(epoch);
            if (stageReceipt != null) stageReceipt.accept(selected);
            ThreadPoolManager.requireCurrentEpoch(epoch);
            var committed = RoadShardStorage.addConnectionRoads(level, selected, expected);
            if (!committed.acceptedRoads().isEmpty() || !excludeChangedDonors(expected, unavailable)) {
                return publishedRoads(selected, committed);
            }
            // 上次提交没有写入分片。重新从全部终稿选择，重验依赖链并按实际入选道路重写回执。
            if (stageReceipt != null) InitialRoadReceipt.clear(level);
        }
    }

    /** 只有完整存档确认又一条供路失配才能重试。每条供路至多触发一次回退。 */
    private boolean excludeChangedDonors(Map<Long, RoadData> expected, Set<Long> unavailable) {
        if (expected.isEmpty()) return false;
        ThreadPoolManager.requireCurrentEpoch(epoch);
        var current = RoadShardStorage.constructionSnapshot(level);
        if (current == null) return false;
        int before = unavailable.size();
        for (var entry : expected.entrySet()) {
            if (!entry.getValue().equals(current.byFingerprint(entry.getKey()))) unavailable.add(entry.getKey());
        }
        return unavailable.size() > before;
    }

    private Map<Long, RoadData> selectAlternatives(List<RoadData> roads,
            List<NetworkJunctionDependencies.Dependency> dependencies, Set<Long> unavailable) {
        var versions = new HashMap<Long, RoadData>();
        LongFunction<RoadData> saved = fingerprint -> {
            if (unavailable.contains(fingerprint)) return null;
            var road = versions.computeIfAbsent(fingerprint, key -> RoadShardStorage.loadByFingerprint(level, key));
            return InitialNetworkAttachment.suppressed(level, road) ? null : road;
        };
        var savedDonors = new java.util.IdentityHashMap<RoadData, RoadData>();
        // 删除标记可能在终验执行期间写入，需在失主恢复前撤掉这些供路。
        roads.removeIf(road -> InitialNetworkAttachment.suppressed(level, road));
        NetworkJunctionDependencies.restoreIndependentRoads(roads, dependencies, this::restoreIndependent,
                donor -> saved.apply(RoadShardStorage.computeFingerprint(donor)), savedDonors::put);
        var excluded = new HashSet<PlannedPathKey>();
        var automatic = InitialNetworkAttachment.automaticEdges(level);
        for (var option : attachments) {
            if (!automatic.test(option.original()) || !automatic.test(option.branch())) {
                excluded.add(InitialNetworkAttachment.flatKey(option.branch()));
            }
        }
        roads.removeIf(road -> excluded.contains(InitialPlanLifecycleOps.ownerKey(road))
                || InitialNetworkAttachment.suppressed(level, road));
        var discarded = InitialNetworkAttachment.discardAlternatives(level, roads, attachments,
                saved, savedDonors::put);
        roads.removeIf(road -> discarded.contains(InitialPlanLifecycleOps.ownerKey(road)));
        // 只保留最终入选的支路，旁路失败回退原路时，不因被淘汰主路的编辑而撤销整批。
        var expected = new HashMap<Long, RoadData>();
        for (var road : roads) {
            var donor = savedDonors.get(road);
            if (donor == null) continue;
            expected.put(RoadShardStorage.computeFingerprint(donor), donor);
        }
        return expected;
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
                        + "injectionRetryExhausted={} fullPassBatch={} unresolvedEndpointOwner={}"
                        + " (blindQuery>0 说明有避让查询发生在没有可用规划快照的线程上；"
                        + "snapshot=absent 时结构来源整段未生效)",
                net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceCache.blindQueryCount(),
                net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceDiagnostics
                        .fallbackBoxOnlyQueries(),
                net.shiroha233.roadweaver.structures.precompute.StructureInjector.retryExhaustedCount(),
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

    /** 终验任务统一收集，保留全部通过验收的备选供提交时复核。 */
    private List<RoadData> finalizeRoads(List<RoadData> connected,
            ExistingRoadJunctionService.MergeBatchResult mergeBatch) {
        long startedAt = System.nanoTime();
        SamplingTelemetry.setConstructionChunkPlan(connected.size(), "processing_final_roads");
        List<RoadData> roadsToPersist = new ArrayList<>();
        var settings = ConfigService.captureRouteSettings();
        var work = collectFinalRoads(connected, road -> ThreadPoolManager.supplyAsync(
                ThreadPoolManager.TaskRole.POSTPROCESS, () -> {
                    try (var scope = ConfigService.useRouteSettings(settings)) {
                        return processRoad(road, mergeBatch.refinedRoadFingerprints());
                    }
                }),
                InitialRoadWait.forLevel(level));
        for (FinalRoadWork result : work) {
            if (result.road() != null) roadsToPersist.add(result.road());
            else if (result.failureReason() == RouteFailureScope.Reason.MISSING_INPUT) missingInputEdges.add(result.owner());
        }
        int roadCount = Math.max(1, connected.size());
        InitialGenManager.LOGGER.info("【最终道路处理数量与耗时】 " + "RoadWeaver final road processing timing: roads={} changed={} rejected={} wallMs={} "
                        + "avgMs={} slowestMs={} threads={}",
                connected.size(), finalRoadChanged.get(), connected.size() - roadsToPersist.size(), InitialRoutePersistOps.elapsedMs(startedAt),
                (finalRoadTotalNanos.get() / roadCount) / 1_000_000L,
                finalRoadSlowestNanos.get() / 1_000_000L, ThreadPoolManager.currentSharedRuntimeThreads());
        SamplingTelemetry.recordConstructionChunksDone(connected.size());
        return roadsToPersist;
    }

    private RoadData restoreIndependent(RoadData original) {
        try {
            var result = InitialRoutePersistOps.processFinalRoad(level, original, originalsByEdge, StreamsReflowingCompat.openSession(level),
                    Set.of(), !playerOwners.contains(InitialPlanLifecycleOps.ownerKey(original)));
            if (result.road() == null && result.failureReason() == RouteFailureScope.Reason.MISSING_INPUT)
                missingInputEdges.add(result.owner());
            return result.road();
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            if (RouteFailureScope.classify(failure) == RouteFailureScope.Reason.MISSING_INPUT)
                missingInputEdges.add(InitialPlanLifecycleOps.ownerKey(original));
            InitialGenManager.LOGGER.error("【主路变化后独立原路定稿失败】 owners={}->{}", original.ownerA2dKey(), original.ownerB2dKey(), failure);
            return null;
        }
    }

    private FinalRoadWork processRoad(RoadData road, Set<Long> refinedRoadFingerprints) {
        long startedAt = System.nanoTime();
        var original = validationRoutes == null ? null : validationRoutes.find(road);
        if (original != null) SamplingTelemetry.beginRoadTask("processing_final_roads", original, -1);
        try {
            FinalRoadWork work = InitialRoutePersistOps.processFinalRoad(level, road, originalsByEdge,
                    StreamsReflowingCompat.openSession(level), refinedRoadFingerprints,
                    !playerOwners.contains(InitialPlanLifecycleOps.ownerKey(road)));
            if (work.road() != null && work.road() != road) finalRoadChanged.incrementAndGet();
            return work;
        } finally {
            if (original != null) SamplingTelemetry.finishRoadTask();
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
            // 按实际结束时间报进度，按原序收结果。保留原 Future，取消仍直接传到工作任务。
            var checked = SamplingTelemetry.finalRoadCounter();
            for (var future : futures) {
                future.whenComplete((value, error) -> {
                    if (!future.isCancelled()) checked.run();
                });
            }
            for (int index = 0; index < futures.size(); index++) {
                try {
                    results.add(wait.join(futures.get(index)));
                } catch (CompletionException failure) {
                    TaskFailures.rethrowIfCancelledOrFatal(failure);
                    Throwable cause = TaskFailures.unwrap(failure);
                    RoadData road = connected.get(index);
                    InitialGenManager.LOGGER.error("【单路最终处理失败，其余成功道路继续落盘】 [ROAD-FINAL-FAILED] owners={}->{}",
                            road.ownerA2dKey(), road.ownerB2dKey(), cause);
                    results.add(new FinalRoadWork(InitialPlanLifecycleOps.ownerKey(road), null,
                            RouteFailureScope.classify(cause)));
                }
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
        return publishedRoads(roads, RoadShardStorage.addConnectionRoads(level, roads, Map.of()));
    }

    private static PersistedBatch publishedRoads(List<RoadData> roads, RoadChunkChanges committed) {
        if (!roads.isEmpty() && committed.delivered().isEmpty())
            throw new CancellationException("道路批次未交付施工，取消发布开局结果");
        roads.removeIf(road -> !committed.acceptedRoads().contains(RoadShardStorage.computeFingerprint(road)));
        Set<PlannedPathKey> persistedEdges = new HashSet<>();
        Set<PlannedPathKey> protectedEdges = new HashSet<>();
        for (RoadData road : roads) {
            persistedEdges.add(InitialPlanLifecycleOps.ownerKey(road));
            if (road.hasProtectedGap()) protectedEdges.add(InitialPlanLifecycleOps.ownerKey(road));
        }
        return new PersistedBatch(Set.copyOf(persistedEdges), Set.copyOf(protectedEdges), committed.delivered(), List.copyOf(roads));
    }

}
