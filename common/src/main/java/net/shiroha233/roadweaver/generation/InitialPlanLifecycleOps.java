/* 文件职责：初始规划的收尾与生命周期 —— 连接状态归一、收尾、日志汇总、中止。 */
package net.shiroha233.roadweaver.generation;
import net.shiroha233.roadweaver.pathlogic.structures.PreparedStartResolver;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.ConnectionChange;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.PersistedBatch;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.persistence.RoadPositionQuery;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.InitialGenerationCheckpointStore;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.RouteFailureScope;

/** 收尾开局结果、连接状态与就绪检查点。 */
public final class InitialPlanLifecycleOps {
    /** 过滤、候补和生成结果共用一次读写。连接表成功落盘后再发布地图变化。 */
    static void batchUpdateConnectionStatus(WorldDataProvider provider, ServerLevel level,
                                            InitialRoadGenerationCoordinator.PublishedBatch batch) {
        if (batch.filtered().isEmpty() && batch.results().isEmpty() && batch.supplements().isEmpty()) return;
        var snapshot = provider.connectionSnapshot(level);
        if (snapshot.active().isEmpty() && batch.supplements().isEmpty()) return;
        var updated = new ArrayList<>(snapshot.all());
        var changes = applyBatch(level, updated, batch);
        if (changes.isEmpty()) return;
        var missingInput = new HashSet<PlannedPathKey>();
        for (var entry : batch.results().entrySet()) {
            var result = entry.getValue();
            if (result.result() == RoadGenerationService.InitialTaskResult.FAILED
                    && result.failureReason() == RouteFailureScope.Reason.MISSING_INPUT) missingInput.add(entry.getKey());
            var effective = result.effectiveConnection();
            if (effective != null && batch.persisted().missingInputEdges().contains(InitialNetworkAttachment.flatKey(effective)))
                missingInput.add(entry.getKey());
        }
        StructureFileStorage.setStructureConnectionResults(level, updated, missingInput);
        for (var change : changes) {
            SamplingTelemetry.recordNetworkResult(change.original(), change.updated().status());
        }
        // 批次在服务端线程提交，当前维度无人时后续开图直接读取已保存结果。
        if (level.players().isEmpty()) return;
        var patches = new MapPatchService.ConnectionBatch();
        boolean rerouted = false;
        for (var change : changes) {
            if (change.original() != null && !PlanningUtils.sameEdge(change.original(), change.updated())) {
                patches.remove(change.original());
                rerouted = true;
            }
            patches.add(change.updated());
        }
        if (rerouted) patches.reconcile(provider.connectionSnapshot(level).all());
        patches.publish(level, true);
    }

    /** 发布时重新核对玩家归属，保留异步计算期间接管的原边和支路。 */
    static List<ConnectionChange> applyBatch(ServerLevel level, List<StructureConnection> updated,
                                              InitialRoadGenerationCoordinator.PublishedBatch batch) {
        var changes = new ArrayList<ConnectionChange>();
        var persisted = batch.persisted();
        var automatic = InitialGenManager.active ? null : InitialNetworkAttachment.automaticEdges(level);
        var filtered = new HashSet<PlannedPathKey>();
        for (var edge : batch.filtered()) filtered.add(PlannedPathKey.of(edge));
        for (var supplemental : batch.supplements()) {
            var key = PlannedPathKey.of(supplemental);
            if (!persisted.edges().contains(key) || (automatic != null && !automatic.test(supplemental))) continue;
            if (updated.stream().anyMatch(existing -> PlannedPathKey.of(existing).equals(key))) continue;
            var completed = new StructureConnection(supplemental.from(), supplemental.to(), terminalStatus(true, key, persisted));
            updated.add(completed);
            changes.add(new ConnectionChange(null, completed));
            InitialGenManager.LOGGER.info("【已加入保留的候补路网边】 RoadWeaver added retained candidate network edge {} -> {}",
                    completed.from(), completed.to());
        }
        for (int i = 0; i < updated.size(); i++) {
            var original = updated.get(i);
            if (original.status() != ConnectionStatus.PLANNED) continue;
            var key = PlannedPathKey.of(original);
            var result = batch.results().get(key);
            boolean skipped = filtered.contains(key);
            if (!skipped && result == null) continue;
            if (automatic != null && !automatic.test(original)) continue;
            var changedConnection = skipped
                    ? new StructureConnection(original.from(), original.to(), ConnectionStatus.FILTERED)
                    : settledConnection(original, result, batch.attachments().get(key), persisted);
            if (automatic != null && !PlanningUtils.sameEdge(original, changedConnection)
                    && !automatic.test(changedConnection)) continue;
            updated.set(i, changedConnection);
            changes.add(new ConnectionChange(original, changedConnection));
            if (skipped) continue;
            var newStatus = changedConnection.status();
            if (newStatus == ConnectionStatus.FAILED) {
                if (result.road() == null) {
                    InitialGenManager.LOGGER.warn("【初始连接失败，精度层级和局部修复均未得到可用路线】 " + "RoadWeaver initial connection FAILED (no usable route): {} -> {} "
                                    + "[all precision tiers, local repair and fallbacks were exhausted] profileConflict={}",
                            original.from(), original.to(),
                            result.profileConflict() == null ? "-" : result.profileConflict());
                } else {
                    InitialGenManager.LOGGER.warn("【已算出路线但未持久化，连接标记失败】 " + "RoadWeaver initial connection FAILED (route computed but not persisted, "
                                    + "likely failed a final validator): {} -> {}",
                            original.from(), original.to());
                }
            } else {
                InitialGenManager.LOGGER.info("【初始道路连接处理结果】 " + "RoadWeaver initial connection {} : {} -> {} (stations={})",
                        newStatus, changedConnection.from(), changedConnection.to(),
                        result.road() == null ? -1 : InitialGenManager.roadStationCount(result.road()));
            }
        }
        return changes;
    }

    /** 原线和暂选支路分别终验。恢复原线时取回请求中的完整端点，保留原来的高度与方向。 */
    static StructureConnection settledConnection(StructureConnection original, GenResult result,
            InitialNetworkAttachment.Candidate attachment, PersistedBatch persisted) {
        var effective = result.effectiveConnection() == null ? original : result.effectiveConnection();
        if (attachment != null) {
            var branchKey = InitialNetworkAttachment.flatKey(attachment.branch());
            if (persisted.edges().contains(branchKey) && !persisted.protectedEdges().contains(branchKey)) {
                effective = attachment.branch();
            } else {
                effective = original;
            }
        }
        var status = terminalStatus(result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                || attachment != null, InitialNetworkAttachment.flatKey(effective), persisted);
        if (status == ConnectionStatus.FAILED) effective = original;
        return new StructureConnection(effective.from(), effective.to(), status);
    }

    /** 计算成功只是一票；后处理拒绝、或终态新增保护缺口，必须反映在最终路网状态。 */
    static ConnectionStatus terminalStatus(boolean calculated, PlannedPathKey key, PersistedBatch persisted) {
        if (!calculated || !persisted.edges().contains(key)) return ConnectionStatus.FAILED;
        return persisted.protectedEdges().contains(key) ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.COMPLETED;
    }

    /** 只结束进服等待。整网覆盖和完成标记要等所有远端批次提交。 */
    static void releaseSpawn(ServerLevel level, int processed, int total) {
        RoadShardStorage.flushAll(level);
        DeferredInitialRoadConstructionService.enqueueAllStoredRoadChunks(level);
        RoadPositionQuery.clearCache(level);
        InitialGenerationCheckpointStore.recordProgress(level, InitialGenerationStage.ROAD_GENERATION.name(), processed, total);
        InitialGenManager.active = false;
        SamplingTelemetry.finish();
        update(level);
        InitialGenManager.logWarmup("spawn_ready");
        InitialGenManager.LOGGER.info("【出生点通往首村，余路转入后台】 [INITIAL-SPAWN-READY] processed={} remaining={}",
                processed, total - processed);
    }

    public static PlannedPathKey ownerKey(RoadData road) {
        return PlannedPathKey.of(
                net.shiroha233.roadweaver.planning.PlanningUtils.posFrom2dKey(road.ownerA2dKey()),
                net.shiroha233.roadweaver.planning.PlanningUtils.posFrom2dKey(road.ownerB2dKey()));
    }

    public static void flushAndFinish(ServerLevel level, List<StructureConnection> publishedJunctions) {
        StructureFileStorage.requireReadableConnections(level);
        long epoch = ThreadPoolManager.currentEpoch();
        ThreadPoolManager.requireCurrentEpoch(epoch);
        SamplingTelemetry.enterStage(InitialGenerationStage.POST_PROCESSING, "finalizing_network");
        long startedAt = System.nanoTime();
        RoadShardStorage.flushAll(level);
        DeferredInitialRoadConstructionService.enqueueAllStoredRoadChunks(level);
        long flushMs = InitialRoutePersistOps.elapsedMs(startedAt);
        RoadPositionQuery.clearCache(level);
        RoadPlanningReadinessIndex.markInitialCoverageReady(level);
        PreparedStartResolver.compactPreparedStartCacheAfterInitialGeneration();
        ThreadPoolManager.requireCurrentEpoch(epoch);
        InitialGenerationCheckpointStore.markCompleted(level);
        InitialGenManager.logWarmup("network_saved");
        InitialGenManager.LOGGER.info("【初始生成收尾持久化耗时】 " + "RoadWeaver initial finalizing timing: flushAllMs={} totalMs={}",
                flushMs, InitialRoutePersistOps.elapsedMs(startedAt));
        // 收尾汇总 —— 明确写出「本轮一共做了什么、哪些是复用的」，
        // 这是玩家判断「这次有没有白跑」的唯一依据。
        logCompletionSummary(level, publishedJunctions);
        InitialGenManager.active = false;
        update(level);
        SamplingTelemetry.updateConnections(InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
        SamplingTelemetry.finish();
    }

    private static void logCompletionSummary(ServerLevel level, List<StructureConnection> publishedJunctions) {
        try {
            var snapshot = WorldDataProvider.getInstance().connectionSnapshot(level);
            var all = snapshot.all();
            int completed = InitialGenManager.countByStatus(all, ConnectionStatus.COMPLETED);
            int protectedGap = InitialGenManager.countByStatus(all, ConnectionStatus.PROTECTED_GAP);
            int failed = InitialGenManager.countByStatus(all, ConnectionStatus.FAILED);
            int filtered = InitialGenManager.countByStatus(all, ConnectionStatus.FILTERED);
            int stillPending = snapshot.active().size();
            InitialGenManager.LOGGER.info("【初始规划流程结束，连接状态已保存；不等同于全部方块竣工】 " + "RoadWeaver initial generation COMPLETED. Network status: total={} completed={} "
                            + "protectedGap={} failed={} filtered={} pending={}. "
                            + "checkpoint.txt is now state=COMPLETED, so the next world load skips initial "
                            + "generation entirely; only failed routes stay eligible for later repair waves.",
                    completed + protectedGap + failed + filtered + stillPending,
                    completed, protectedGap, failed, filtered, stillPending);
            var connectivity = InitialNetworkConnectivity.summarize(all, publishedJunctions, level.getSharedSpawnPos());
            InitialGenManager.LOGGER.info("【已发布可连接路网，含已终验的借道路口】 [INITIAL-REALIZED-TOPOLOGY] "
                            + "endpoints={} components={} largest={} spawnComponent={} junctions={}",
                    connectivity.endpoints(), connectivity.components(), connectivity.largest(),
                    connectivity.spawnComponent(), publishedJunctions.size());
        } catch (Throwable ignored) {
            // 汇总日志失败不能影响收尾。
        }
    }

    public static void abort(String phase, Throwable failure) {
        InitialGenManager.logWarmup("aborted");
        InitialGenManager.LOGGER.error("【初始道路生成阶段异常中止】 " + "Initial RoadWeaver generation aborted during {}", phase, failure);
        // 保留检查点中的阶段和进度计数供显示。重进时根据连接表、提交回执和已落盘分片恢复待建工作。
        InitialGenManager.LOGGER.warn("【保留最近检查点，下次加载继续未完成阶段】 " + "RoadWeaver initial generation aborted; checkpoint kept at the last recorded progress "
                + "so the next world load can resume instead of restarting. phase={} done={}/{}",
                phase, InitialGenManager.done.get(), InitialGenManager.total.get());
        InitialGenManager.roadGenerationWorkersActive = false;
        PreparedStartResolver.compactPreparedStartCacheAfterInitialGeneration();
        InitialGenManager.active = false;
        InitialGenManager.generating.set(0);
        InitialGenManager.failed.incrementAndGet();
        SamplingTelemetry.updateRetryStates(0, 0);
        SamplingTelemetry.updateConnections(InitialGenManager.total.get(), 0, InitialGenManager.done.get(), InitialGenManager.failed.get());
        SamplingTelemetry.finish();
    }

    public static void update(ServerLevel level) {
        if (InitialGenManager.active) return;

        var conns = WorldDataProvider.getInstance().connectionSnapshot(level).all();
        int g = 0, c = 0, f = 0;
        for (StructureConnection sc : conns) {
            ConnectionStatus s = sc.status();
            if (s == ConnectionStatus.GENERATING) g++;
            else if (s == ConnectionStatus.COMPLETED || s == ConnectionStatus.PROTECTED_GAP) c++;
            else if (s == ConnectionStatus.FAILED) f++;
        }
        InitialGenManager.total.set(conns.size());
        InitialGenManager.generating.set(g);
        InitialGenManager.done.set(c);
        InitialGenManager.failed.set(f);
    }

    public static void removeGeneratedRoad(List<RoadData> roads, RoadData target) {
        if (roads == null || target == null || !target.hasOwnerPair()) return;
        roads.removeIf(road -> road != null
                && road.hasOwnerPair()
                && road.ownerA2dKey() == target.ownerA2dKey()
                && road.ownerB2dKey() == target.ownerB2dKey());
    }

}
