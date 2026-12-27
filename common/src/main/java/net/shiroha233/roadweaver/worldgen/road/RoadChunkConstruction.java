/* 文件职责：持有单次区块施工事务，协调计划刷新、拒建落盘、装饰及完成台账。 */
package net.shiroha233.roadweaver.worldgen.road;

import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadBuildEvidence;
import net.shiroha233.roadweaver.pathlogic.bridge.SharedBridgeConstruction;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import net.shiroha233.roadweaver.decoration.system.DecorationExecutor;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.core.model.ConstructionGapReport;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.*;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkTransaction;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionTransactionCursor;
import net.shiroha233.roadweaver.worldgen.road.RoadSliceConstruction.RefusalAccumulator;

final class RoadChunkConstruction implements ConstructionChunkTransaction.Access<RoadChunkPlan> {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    /** 空计划区块累计计数，每分钟至多输出一次摘要。 */
    private static final java.util.concurrent.atomic.AtomicLong EMPTY_WORLDGEN_PLAN_CHUNKS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong EMPTY_WORLDGEN_PLAN_SUMMARY_AT =
            new java.util.concurrent.atomic.AtomicLong();
    private static final long EMPTY_WORLDGEN_PLAN_SUMMARY_INTERVAL_MS = 60_000L;
    /** 记录发生未施工结案的区块事务累计次数。 */
    private static final java.util.concurrent.atomic.AtomicLong ROAD_CHUNKS_ABANDONED =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong ROAD_CHUNKS_ABANDONED_SUMMARY_AT =
            new java.util.concurrent.atomic.AtomicLong();
    private static final long ROAD_CHUNKS_ABANDONED_SUMMARY_INTERVAL_MS = 60_000L;

    private final WorldGenLevel world;
    private final ServerLevel server;
    private final ChunkPos currentChunk;
    private final ModConfig cfg;
    private final RoadChunkPlan checkedPlan;
    private final RoadSliceConstruction sliceConstruction;
    private final Set<Decoration> decorations;
    private final Map<Long, RefusalAccumulator> refusals;
    private final Set<Long> completedRoads = new HashSet<>();
    private final Set<Long> incompleteRoads = new HashSet<>();
    private final Set<Long> malformedRoads = new HashSet<>();
    private final Map<Long, Object> constructionVersions = new HashMap<>();
    private final long transactionStarted = System.nanoTime();
    private RoadChunkSlice pavedSlice;
    private boolean refusalWriteFailed;
    private boolean settled;
    private boolean incremental;
    private int nextPreparation;
    private int nextSlice;
    private SharedBridgeConstruction sharedBridges;
    private RoadSliceConstruction.SliceWork activeSlice;
    private Iterator<Decoration> pendingDecorations;
    private RoadDensityStamp decorationStamp;
    private final long epoch = ThreadPoolManager.currentEpoch();
    private ConstructionGapWrite<RefusalCommit> refusalWrite;
    private RoadChunkPlan repairedPlan;

    RoadChunkConstruction(WorldGenLevel world, ServerLevel server, ChunkPos currentChunk,
            RandomSource random, ModConfig cfg, RoadChunkPlan checkedPlan) {
        this.world = world;
        this.server = server;
        this.currentChunk = currentChunk;
        this.cfg = cfg;
        this.checkedPlan = checkedPlan;
        sliceConstruction = new RoadSliceConstruction(world, server, currentChunk, random, cfg);
        decorations = sliceConstruction.decorations();
        refusals = sliceConstruction.refusals();
    }

    /** 维度与区块共同标识耗时样本，事务统一负责单次修复、结案和预留释放。 */
    boolean run() {
        boolean trace = RoadFlowDiagnostics.enabled();
        String scope = trace || ConstructionChunkTransaction.timingsEnabled()
                ? server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z : "";
        long startedAt = System.nanoTime();
        String outcome = "exception";
        if (trace) RoadFlowDiagnostics.log("construction.chunk.begin", scope, "mode=synchronous");
        try {
            boolean placed = new ConstructionChunkTransaction<>(this).run(scope);
            outcome = placed ? "placed" : "no_completed_slice";
            return placed;
        } finally {
            if (trace) {
                RoadFlowDiagnostics.log("construction.chunk.end", scope,
                        "outcome=" + outcome + " completed_roads=" + completedRoads.size()
                                + " incomplete_roads=" + incompleteRoads.size()
                                + " malformed_roads=" + malformedRoads.size()
                                + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
            }
        }
    }

    @Override public String initialTimingContext() {
        if (!PathFeature.awaitingFirstChunk(server, currentChunk)) return null;
        return server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z
                + (incremental ? " source=backfill" : " source=worldgen") + " initialCandidate=true";
    }

    ConstructionTransactionCursor<RoadChunkPlan> loadedCursor() {
        incremental = true;
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("construction.chunk.begin",
                    server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z,
                    "mode=incremental");
        }
        return ConstructionTransactionCursor.observed(this,
                server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z);
    }

    @Override public boolean isCurrent(RoadChunkPlan plan) {
        // 只读版本检查，缓存失效或计划换代均交回原队列重新读取。
        return !incremental || RoadWorldgenPlanCache.peek(server, currentChunk, cfg) == plan;
    }

    @Override public boolean ownerAlive() {
        return RoadLifecycle.allowsWrites() && ThreadPoolManager.isEpoch(epoch);
    }

    @Override public RoadChunkPlan loadInitial() {
        boolean trace = RoadFlowDiagnostics.enabled();
        long startedAt = System.nanoTime();
        RoadChunkPlan plan = checkedPlan == null
                ? RoadWorldgenPlanCache.get(server, currentChunk, cfg) : checkedPlan;
        if (trace) {
            RoadFlowDiagnostics.log("construction.plan.load",
                    server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z,
                    "source=" + (checkedPlan == null ? "cache_or_compile" : "prechecked")
                            + " outcome=" + plan.outcome() + " slices=" + plan.slices().size()
                            + " revision=" + plan.revision()
                            + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
        }
        return plan;
    }
    @Override public boolean isEmpty(RoadChunkPlan plan) {
        plan.requireAvailable();
        return plan.slices().isEmpty();
    }
    @Override public void emptyPlan() {
        recordEmptyPlan(server, currentChunk);
    }

    /** 已编译且版本仍匹配的空块可以省去配置复制和施工游标。暂缓或未命中时由完整事务重试。 */
    static boolean consumeCachedEmpty(ServerLevel server, ChunkPos currentChunk, ModConfig settings) {
        if (ConstructionChunkTransaction.timingsEnabled()) return false;
        RoadChunkPlan cached = RoadWorldgenPlanCache.peek(server, currentChunk, settings);
        if (cached == null || cached.outcome() != RoadChunkPlan.Outcome.EMPTY_CONFIRMED) return false;
        recordEmptyPlan(server, currentChunk);
        return true;
    }

    private static void recordEmptyPlan(ServerLevel server, ChunkPos currentChunk) {
        // 分片仍有道路而计划为空时记录指纹和跨度供核对。占地圆盘擦边或改线后也可能合法为空，实际缺站还须对照编译器的本地索引和掩码命中记录。

        var shards = RoadShardStorage.queryChunk(server, currentChunk);
        if (shards != null && !shards.isEmpty()) {

            // 仅在调试模式计算逐路指纹，常规日志每分钟汇总一次。
            if (LOGGER.isDebugEnabled()) {
                for (RoadData shardRoad : shards) {
                    if (shardRoad == null) continue;
                    LOGGER.debug("【区块编译计划为空的道路分片明细】 " + "RoadWeaver empty worldgen plan detail chunk={},{} shardRoadId={} "
                                    + "stations={} spans={} compilerMaskHits=unavailable "
                                    + "compilerChunkIntersects=unavailable compilerLocalIndices=unavailable",
                            currentChunk.x, currentChunk.z,
                            RoadShardStorage.computeFingerprint(shardRoad),
                            shardRoad.roadSegmentList() == null ? 0 : shardRoad.roadSegmentList().size(),
                            shardRoad.spans() == null ? 0 : shardRoad.spans().size());
                }
                LOGGER.debug("【区块有道路分片但无施工计划，可能仅擦边或路线已迁移】 " + "RoadWeaver chunk has {} road shard(s) but empty worldgen plan chunk={},{} "
                                + "(benign when the road disc only grazes this chunk or the route moved; "
                                + "cross-check the compiler 'produced 0 localIndices' diagnostic)",
                        shards.size(), currentChunk.x, currentChunk.z);
            }
            EMPTY_WORLDGEN_PLAN_CHUNKS.incrementAndGet();
            logEmptyWorldgenPlanSummary();
        }

    }
    @Override public void prepare(RoadChunkPlan plan) {
        while (!prepareSlice(plan)) {
            // 同步生成入口保持九个邻块全部准备后才开始铺设。
        }
    }
    @Override public boolean prepareSlice(RoadChunkPlan plan) {
        boolean trace = RoadFlowDiagnostics.enabled();
        long startedAt = trace ? System.nanoTime() : 0L;
        if (nextPreparation == 0 && LOGGER.isDebugEnabled()) {
            LOGGER.debug("【当前区块施工计划版本与片段数】 " + "RoadWeaver chunk plan chunk={},{} slices={} revision={}",
                    currentChunk.x, currentChunk.z, plan.slices().size(),
                    plan.revision());
        }
        int dx = nextPreparation / 3 - 1;
        int dz = nextPreparation % 3 - 1;
        WorldgenAvoidance.prepareConstructionChunk(
                world, new ChunkPos(currentChunk.x + dx, currentChunk.z + dz));
        if (trace) {
            RoadFlowDiagnostics.log("construction.prepare.neighbor",
                    server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z,
                    "neighbor_dx=" + dx + " neighbor_dz=" + dz + " index=" + (nextPreparation + 1)
                            + " result=ready duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
        }
        return ++nextPreparation == 9;
    }
    @Override public void process(RoadChunkPlan plan) {
        while (!processSlice(plan)) {
            // 同步入口按同一切片顺序完整消费。
        }
    }
    @Override public boolean repairRefusals() {
        long startedAt = RoadFlowDiagnostics.enabled() ? System.nanoTime() : 0L;
        RefusalRepair result = persistConstructionRefusalGaps(server, refusals);
        // 写盘故障允许下一轮再试，不能把一次 I/O 失败记成永久缺口。
        refusalWriteFailed = result == RefusalRepair.WRITE_FAILED;
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("construction.refusal_repair",
                    server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z,
                    "result=" + result + " roads=" + refusals.size()
                            + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
        }
        return result == RefusalRepair.APPLIED;
    }
    @Override public boolean awaitingRefusalRepair() {
        return refusalWrite != null;
    }
    @Override public ConstructionChunkTransaction.RepairStep repairRefusalsSlice() {
        if (!incremental) return ConstructionChunkTransaction.Access.super.repairRefusalsSlice();
        try {
            if (refusalWrite == null) {
                var reports = refusalReports(refusals);
                if (reports.isEmpty()) return ConstructionChunkTransaction.RepairStep.UNCHANGED;
                refusalWrite = new ConstructionGapWrite<>(
                        action -> ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.POSTPROCESS, action),
                        this::ownerAlive, active -> {
                            RefusalRepair result = persistRefusalReports(server, reports);
                            active.run();
                            RoadChunkPlan refreshed = result == RefusalRepair.APPLIED
                                    ? RoadWorldgenPlanCache.refreshExisting(server, currentChunk, cfg) : null;
                            return new RefusalCommit(result, refreshed);
                        }, () -> { }, server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z);
            }
            var completed = refusalWrite.poll();
            if (completed == null) return ConstructionChunkTransaction.RepairStep.PENDING;
            repairedPlan = completed.refreshed();
            refusalWrite.close();
            refusalWrite = null;
            refusalWriteFailed = completed.result() == RefusalRepair.WRITE_FAILED;
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("construction.refusal_write." + (refusalWriteFailed ? "fail" : "commit"),
                        server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z,
                        "result=" + completed.result() + " roads=" + refusals.size());
            }
            return completed.result() == RefusalRepair.APPLIED
                    ? ConstructionChunkTransaction.RepairStep.APPLIED
                    : ConstructionChunkTransaction.RepairStep.UNCHANGED;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            if (refusalWrite != null) refusalWrite.close();
            refusalWrite = null;
            refusalWriteFailed = true;
            LOGGER.warn("【施工拒绝缺口后台提交未完成，保留重试】 chunk={}", currentChunk, failure);
            return ConstructionChunkTransaction.RepairStep.UNCHANGED;
        }
    }
    @Override public RoadChunkPlan loadRefreshed() {
        if (incremental) {
            RoadChunkPlan plan = repairedPlan;
            repairedPlan = null;
            if (plan == null || !isCurrent(plan)) throw new RoadChunkPlan.Deferred();
            plan.requireAvailable();
            return plan;
        }
        // 缺口提交改变版本，不能继续消费回填预检或第一轮计划。
        boolean trace = RoadFlowDiagnostics.enabled();
        long startedAt = trace ? System.nanoTime() : 0L;
        RoadChunkPlan plan = RoadWorldgenPlanCache.get(server, currentChunk, cfg);
        if (trace) {
            RoadFlowDiagnostics.log("construction.plan.reload",
                    server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z,
                    "outcome=" + plan.outcome() + " slices=" + plan.slices().size()
                            + " revision=" + plan.revision()
                            + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
        }
        return plan;
    }
    @Override public void resetRefusals() {
        // 缺口已经落盘仍须保留危险拒建原因，重放跳站不能把本块改记成实际完工。
        for (RefusalAccumulator refusal : refusals.values()) {
            refusal.stations().values().removeIf(reason -> !RoadSliceConstruction.mustRemainUnbuilt(reason));
        }
        refusals.values().removeIf(refusal -> refusal.stations().isEmpty());
    }
    private boolean roadOccupied(BlockPos pos) {
        return decorationStamp.isOccupied(pos.getX() & 15, pos.getZ() & 15);
    }

    @Override public void decorate() {
        DecorationExecutor.tryPlaceDecorations(decorations, currentChunk, this::roadOccupied);
    }
    @Override public boolean decorateSlice() {
        if (!incremental) return ConstructionChunkTransaction.Access.super.decorateSlice();
        // 修补也会新增装饰，等两轮铺设都结束才固定遍历顺序。
        if (pendingDecorations == null) pendingDecorations = decorations.iterator();
        if (pendingDecorations.hasNext()) DecorationExecutor.tryPlaceNext(pendingDecorations, currentChunk, this::roadOccupied);
        return !pendingDecorations.hasNext();
    }
    @Override public void commitCompleted() {
        if (completedRoads.isEmpty()) return;
        // 世界生成时仍可能处于 FEATURES 之前。只取正在施工的区块，禁止为提交台账加载邻块。
        var chunk = world == server ? server.getChunkSource().getChunkNow(currentChunk.x, currentChunk.z)
                : world.getChunk(currentChunk.x, currentChunk.z,
                        net.minecraft.world.level.chunk.status.ChunkStatus.EMPTY, false);
        if (chunk == null) throw new RoadChunkPlan.Deferred();
        chunk.setUnsaved(true);
        boolean trace = RoadFlowDiagnostics.enabled();
        for (long roadFingerprint : completedRoads) {
            long startedAt = trace ? System.nanoTime() : 0L;
            markCurrentConstruction(roadFingerprint,
                    () -> RoadConstructionLedger.markComplete(server, currentChunk, roadFingerprint));
            if (pavedSlice != null && pavedSlice.fingerprint() == roadFingerprint) {
                PathFeature.pavementCommitted(server, currentChunk, world == server, transactionStarted);
            }
            if (trace) {
                RoadFlowDiagnostics.log("construction.ledger.complete",
                        server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z
                                + ":" + Long.toUnsignedString(roadFingerprint, 16),
                        "result=committed source=" + (world == server ? "loaded" : "worldgen")
                                + " status=" + chunk.getPersistedStatus() + " dirty=" + chunk.isUnsaved()
                                + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
            }
        }
    }
    private void markCurrentConstruction(long roadFingerprint, Runnable mark) {
        // 计划编译和落块期间可能已发布新路，旧任务不能抢回同指纹的完工或放弃记录。
        boolean committed = incremental
                ? RoadShardStorage.tryCommitConstruction(server, roadFingerprint,
                        constructionVersions.get(roadFingerprint), mark)
                : RoadShardStorage.commitConstruction(server, roadFingerprint,
                        constructionVersions.get(roadFingerprint), mark);
        if (!committed) throw new RoadChunkPlan.Deferred();
    }
    @Override public boolean finish(RoadChunkPlan evidencePlan, boolean gapRepairApplied) {
        // 无法施工的格式错误和已有拒建原因分别结案，其他失败仍保留重试资格。
        Set<Long> abandoned = Set.of();
        if (!refusalWriteFailed && (!refusals.isEmpty() || !malformedRoads.isEmpty())) {
            abandoned = new HashSet<>();
            for (long roadFingerprint : malformedRoads) {
                if (!incompleteRoads.contains(roadFingerprint)) continue;
                markCurrentConstruction(roadFingerprint,
                        () -> RoadConstructionLedger.markAbandoned(server, currentChunk, roadFingerprint));
                abandoned.add(roadFingerprint);
            }
            for (var refusal : refusals.values()) {
                long roadFingerprint = refusal.fingerprint();
                // 同区块的道路独立结案，拒建记录不得连带终止未给出原因的其它道路。
                // 超限填方或岩浆导致的断口仍记为未完工，免得重放后记成已通行。
                if (!refusal.stations().isEmpty() && incompleteRoads.contains(roadFingerprint)) {
                    markCurrentConstruction(roadFingerprint,
                            () -> RoadConstructionLedger.markAbandoned(server, currentChunk, roadFingerprint));
                    abandoned.add(roadFingerprint);
                }
            }
        }
        if (!abandoned.isEmpty()) {
            ROAD_CHUNKS_ABANDONED.incrementAndGet();
            LOGGER.warn("【道路真实断口已结案为未施工】 RoadWeaver chunk={},{} roads={} gapRepairApplied={} action=unbuilt_settled",
                    currentChunk.x, currentChunk.z, abandoned.size(), gapRepairApplied);
            logAbandonedSummary();
        } else if (!incompleteRoads.isEmpty() && completedRoads.isEmpty() && !gapRepairApplied) {
            LOGGER.warn("【区块道路片段均未结案，需检查隧道或体积拒绝原因】 " + "RoadWeaver chunk={},{} has road slice(s) but none completed; "
                            + "likely tunnel/volume rejected",
                    currentChunk.x, currentChunk.z);
        }
        if (RoadBuildEvidence.enabled()) {
            // 仅用本次实际处理集合判状态；台账可能记录放弃，不能借此冒报成功落块。
            Set<Long> reported = new HashSet<>();
            for (var slice : evidencePlan.slices()) {
                long fingerprint = slice.fingerprint();
                if (!reported.add(fingerprint)) continue;
                var outcome = RoadBuildEvidence.outcome(completedRoads.contains(fingerprint),
                        incompleteRoads.contains(fingerprint), abandoned.contains(fingerprint));
                LOGGER.info("【道路区块施工结案证据】 " + "{}", RoadBuildEvidence.chunk(server.dimension().location().toString(),
                        server.getSeed(), slice.road(), fingerprint, currentChunk.x, currentChunk.z,
                        slice.segmentCount(), outcome, gapRepairApplied));
            }
        }
        // 只有全部未完工片段都已提交拒建记录才可释放预留。换代中断或写回失败时仍须重试。
        settled = !refusalWriteFailed && abandoned.containsAll(incompleteRoads);
        return !completedRoads.isEmpty();
    }
    @Override public void release() {
        if (refusalWrite != null) {
            refusalWrite.close();
            refusalWrite = null;
        }
        repairedPlan = null;
        try {
            // 后续切片延后时也刷新已经实际落块的部分，完成台账仍由提交阶段负责。
            if (!completedRoads.isEmpty()) net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi
                    .completed(server, currentChunk.x, currentChunk.z);
        } finally {
            // 只有整个区块结案后才释放巨树预留；Deferred/取消/异常期间必须继续保护树体。
            if (settled) HugeTreeReservation.releaseChunk(server, currentChunk);
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("construction.chunk.release",
                        server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z,
                        "settled=" + settled + " completed_roads=" + completedRoads.size()
                                + " incomplete_roads=" + incompleteRoads.size()
                                + " refusal_write_failed=" + refusalWriteFailed);
            }
        }
    }

    /** 每轮复用已成功落块的共桥证据；重绘前重新收集，暂停期间保留原片段和随机源。 */
    @Override public boolean processSlice(RoadChunkPlan plan) {
        decorationStamp = plan.densityStamp();
        var slices = plan.slices();
        var slice = slices.get(nextSlice);
        long fingerprint = slice.fingerprint();
        boolean trace = RoadFlowDiagnostics.enabled();
        String scope = trace ? server.dimension().location() + ":" + currentChunk.x + "," + currentChunk.z
                + ":" + Long.toUnsignedString(fingerprint, 16) : "";
        long startedAt = System.nanoTime();
        if (slice.source() == null || !RoadShardStorage.isCurrentConstruction(server, fingerprint,
                slice.source().version())) {
            if (trace) {
                RoadFlowDiagnostics.log("construction.slice", scope,
                        "result=deferred reason=construction_version_changed");
            }
            throw new RoadChunkPlan.Deferred();
        }
        if (activeSlice == null) {
            if (nextSlice == 0 && slices.size() > 1 && cfg.bridgeShareRadius() > 0) {
                sharedBridges = new SharedBridgeConstruction();
            }
            if (RoadConstructionLedger.isSettled(server, currentChunk, fingerprint)) {
                if (trace) {
                    RoadFlowDiagnostics.log("construction.slice", scope,
                            "result=skipped reason=ledger_settled duration_us="
                                    + (System.nanoTime() - startedAt) / 1_000L);
                }
                return nextSlice(slices.size());
            }
            constructionVersions.put(fingerprint, slice.source().version());
            activeSlice = sliceConstruction.processRoadSlice(slice, sharedBridges);
            if (activeSlice.status() == RoadSliceConstruction.SliceWork.Status.DISABLED) {
                if (trace) {
                    RoadFlowDiagnostics.log("construction.slice", scope,
                            "result=skipped reason=roads_disabled duration_us="
                                    + (System.nanoTime() - startedAt) / 1_000L);
                }
                return nextSlice(slices.size());
            }
            if (activeSlice.status() == RoadSliceConstruction.SliceWork.Status.MALFORMED) {
                incompleteRoads.add(fingerprint);
                malformedRoads.add(fingerprint);
                completedRoads.remove(fingerprint);
                activeSlice = null;
                if (trace) {
                    RoadFlowDiagnostics.log("construction.slice", scope,
                            "result=malformed segment_count=" + slice.segmentCount()
                                    + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
                }
                return nextSlice(slices.size());
            }
            // 片段准备本身也可能用尽额度，首站留给下一次推进。
            if (incremental) {
                if (trace) {
                    RoadFlowDiagnostics.log("construction.slice", scope,
                            "result=yielded step=prepare duration_us="
                                    + (System.nanoTime() - startedAt) / 1_000L);
                }
                return false;
            }
        }
        if (!activeSlice.advance(incremental)) {
            if (trace) {
                int offset = activeSlice.state().cursor().nextOffset() - 1;
                RoadFlowDiagnostics.log("construction.slice", scope,
                        "result=yielded step=" + (offset < 0 ? "clearance" : "station_writes")
                                + " station=" + (offset < 0 ? -1 : slice.segmentIndexAt(offset))
                                + " tick=" + server.getServer().getTickCount() + " duration_us="
                                + (System.nanoTime() - startedAt) / 1_000L);
            }
            return false;
        }
        if (activeSlice.finish().getAsBoolean()) {
            if (activeSlice.state().paved()) pavedSlice = slice;
            completedRoads.add(fingerprint);
            incompleteRoads.remove(fingerprint);
            if (trace) {
                RoadFlowDiagnostics.log("construction.slice", scope,
                        "result=completed stations=" + slice.segmentCount()
                                + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
            }
        } else {
            incompleteRoads.add(fingerprint);
            completedRoads.remove(fingerprint);
            if (trace) {
                RoadFlowDiagnostics.log("construction.slice", scope,
                        "result=not_completed stations=" + slice.segmentCount()
                                + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
            }
        }
        return nextSlice(slices.size());
    }

    private boolean nextSlice(int count) {
        activeSlice = null;
        if (++nextSlice < count) return false;
        nextSlice = 0;
        sharedBridges = null;
        return true;
    }

    /** 缺口写入发布的新版本由事务重新读取，危险原因仍保留到未施工结案。 */
    private enum RefusalRepair { NO_REPLACEMENT, APPLIED, WRITE_FAILED }
    private record RefusalCommit(RefusalRepair result, RoadChunkPlan refreshed) {}

    private static RefusalRepair persistConstructionRefusalGaps(ServerLevel server,
                                                          Map<Long, RefusalAccumulator> refusals) {
        return persistRefusalReports(server, refusalReports(refusals));
    }

    /** 先冻结本轮逐站观察，后台提交不再读取仍由世界线程持有的收集器。 */
    private static Map<Long, java.util.function.UnaryOperator<RoadData>> refusalReports(
            Map<Long, RefusalAccumulator> refusals) {
        var reports = new LinkedHashMap<Long, java.util.function.UnaryOperator<RoadData>>(refusals.size());
        for (var accumulator : refusals.values()) {
            if (accumulator.stations().isEmpty()) continue;
            // 所有真实断口均写入道路，供地图与借道读取；未施工原因另由事务保留到结案。
            var gapStations = List.copyOf(accumulator.stations().keySet());
            if (!gapStations.isEmpty()) {
                var report = new ConstructionGapReport(accumulator.road(), gapStations,
                        Map.copyOf(accumulator.stations()));
                reports.put(accumulator.fingerprint(), report::mergeInto);
            }
        }
        return Collections.unmodifiableMap(reports);
    }

    private static RefusalRepair persistRefusalReports(ServerLevel server,
            Map<Long, java.util.function.UnaryOperator<RoadData>> reports) {
        if (reports.isEmpty()) return RefusalRepair.NO_REPLACEMENT;
        try {
            return switch (RoadShardStorage.mergeConstructionGaps(server, reports)) {
                case APPLIED -> RefusalRepair.APPLIED;
                case UNCHANGED -> RefusalRepair.NO_REPLACEMENT;
                case FAILED -> RefusalRepair.WRITE_FAILED;
            };
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            // 写入失败保留重试资格。版本冲突也不能把尚未保存的缺口按终态放弃。
            LOGGER.warn("【施工拒绝缺口写入失败】 区块涉及道路={}", reports.keySet(), failure);
            return RefusalRepair.WRITE_FAILED;
        }
    }

    /** 空区块施工计划每 60 秒至多输出一条聚合摘要。 */
    private static void logEmptyWorldgenPlanSummary() {
        long now = System.currentTimeMillis();
        long last = EMPTY_WORLDGEN_PLAN_SUMMARY_AT.get();
        if (now - last < EMPTY_WORLDGEN_PLAN_SUMMARY_INTERVAL_MS) return;
        if (!EMPTY_WORLDGEN_PLAN_SUMMARY_AT.compareAndSet(last, now)) return;
        LOGGER.info("【空区块施工计划累计统计，逐块细节见调试日志】 " + "RoadWeaver empty worldgen plan chunks observed: total={} (benign grazing discs or moved routes; "
                + "per-chunk detail at debug level)", EMPTY_WORLDGEN_PLAN_CHUNKS.get());
    }

    /** 未施工结案的区块事务每60秒至多输出一条累计摘要。 */
    private static void logAbandonedSummary() {
        long now = System.currentTimeMillis();
        long last = ROAD_CHUNKS_ABANDONED_SUMMARY_AT.get();
        if (now - last < ROAD_CHUNKS_ABANDONED_SUMMARY_INTERVAL_MS) return;
        if (!ROAD_CHUNKS_ABANDONED_SUMMARY_AT.compareAndSet(last, now)) return;
        LOGGER.info("【道路区块未施工结案累计】 RoadWeaver unbuilt chunk transactions={} "
                + "(已按拒建原因结案，逐块明细见对应拒建日志)", ROAD_CHUNKS_ABANDONED.get());
    }

}
