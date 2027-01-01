/* 文件职责：开局道路仍有断连时，按有限预算补充候选连接。 */
package net.shiroha233.roadweaver.generation;

import net.shiroha233.roadweaver.util.RouteFailureScope;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.planning.ConnectionFallbackService;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;

final class InitialConnectivityRepair {
    private static final int MAX_FAILURES_INSPECTED = 8;
    private static final int MAX_CANDIDATES = 4;

    private InitialConnectivityRepair() {}

    static List<StructureConnection> run(ServerLevel level, List<StructureConnection> current,
            InitialRouteBatch routes, int edgeLengthLimit) throws InterruptedException {
        var targets = supplementTargets(level, routes);
        if (targets.isEmpty()) return List.of();
        var settled = knownConnections(PublishedPavement.planningView(level, current), routes.remaining, routes.resolved);
        var automatic = InitialNetworkAttachment.automaticEdges(level);
        var topology = InitialNetworkConnectivity.from(settled);
        var candidates = new ArrayList<StructureConnection>();
        var owners = new HashMap<PlannedPathKey, StructureConnection>();
        var reservedTargets = new HashSet<BlockPos>();
        int inspected = 0;
        for (StructureConnection failed : targets) {
            // 失败和缺口共享八次检查、四条候补。已接通、手绘和删除的原边均免占预算。
            if (inspected >= MAX_FAILURES_INSPECTED || candidates.size() >= MAX_CANDIDATES) break;
            if (!needsSupplement(failed, topology)) continue;
            if (!automatic.test(failed)) continue;
            inspected++;
            for (StructureConnection candidate : ConnectionFallbackService.startupCandidates(
                    level, failed, settled, edgeLengthLimit)) {
                if (!automatic.test(candidate)) continue;
                long from = flatKey(candidate.from().getX(), candidate.from().getZ());
                var key = PlannedPathKey.of(candidate);
                long failedFrom = flatKey(failed.from().getX(), failed.from().getZ());
                long failedTo = flatKey(failed.to().getX(), failed.to().getZ());
                var target = from == failedFrom || from == failedTo ? candidate.to() : candidate.from();
                if (reservedTargets.stream().anyMatch(endpoint -> InitialNetworkConnectivity.sameLayer(endpoint, target))
                        || topology.connectedAtLayer(candidate.from(), candidate.to())
                        || owners.putIfAbsent(key, failed) != null) continue;
                // 同一失败边允许共享游离端点，才能在第一条替代路线失败后继续尝试其它方向。
                // 只锁定替代目标，避免不同失败边争抢同一接入点。
                reservedTargets.add(target);
                candidates.add(candidate);
                if (candidates.size() >= MAX_CANDIDATES) break;
            }
        }
        if (candidates.isEmpty()) return List.of();

        var phase = SamplingTelemetry.RoutePhase.CANDIDATE;
        int step = RoutePrecisionRetryPolicy.candidateBatchSteps(routes.configuredStep).getFirst();
        SamplingTelemetry.beginRoutePhase(phase, candidates.size(), "sampling");
        SamplingTelemetry.enterStage(InitialGenerationStage.ROAD_GENERATION, "candidate_refinement_step_" + step);
        var retained = new ArrayList<StructureConnection>();
        int rejected = 0;
        int attempted = 0;
        int skipped = 0;
        try {
            for (StructureConnection candidate : candidates) {
                var key = PlannedPathKey.of(candidate);
                var owner = owners.get(key);
                var active = InitialNetworkAttachment.automaticEdges(level);
                if (!active.test(owner) || !active.test(candidate) || !needsCandidate(owner, candidate, topology)) {
                    skipped++;
                    continue;
                }
                attempted++;
                GenResult result;
                try {
                    result = generateCandidate(level, candidate, routes, step);
                } catch (ExecutionException failure) {
                    net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
                    rejected++;
                    InitialGenManager.LOGGER.warn("【开局补边候选执行失败，继续余下候选】 [INITIAL-CONNECTIVITY-CANDIDATE-FAILED] from={} to={}",
                            candidate.from(), candidate.to(), failure.getCause());
                    continue;
                }
                // 预热和求坡期间玩家仍可接管原边或候补边，提交前重新读取归属。
                var afterGeneration = InitialNetworkAttachment.automaticEdges(level);
                boolean suppressed = !afterGeneration.test(owner) || !afterGeneration.test(candidate);
                if (suppressed || !usable(candidate, result)) {
                    rejected++;
                    // 用户删除、取消或关服不是高程不合格，不能记成下次永不重试的负样本。
                    if (!suppressed && provenRejection(candidate, result)) {
                        StructureFileStorage.recordFailedFallbackAttempt(level, owner, candidate);
                    }
                    continue;
                }
                var completed = PublishedPavement.atRoadHeight(candidate, result.road());
                if (topology.connectedAtLayer(completed.from(), completed.to())) continue;
                // 补边只扩展路网，保留原稿及其缺口状态，候补随本批道路一起终验落盘。
                topology.join(completed);
                routes.generatedRoads.add(result.road());
                retained.add(completed);
            }
            InitialGenManager.LOGGER.info("【开局补边提交终态验收】 [INITIAL-CONNECTIVITY-REPAIR] inspected={} attempted={} retained={} rejected={} skipped={} step={}",
                    inspected, attempted, retained.size(), rejected, skipped, step);
        } finally {
            SamplingTelemetry.settleRoutePhase(phase, retained.size(), rejected, 0, 0, "finished");
        }
        return List.copyOf(retained);
    }

    /** 每条候补独立准备与提交，上一条接通后不再为同一断口预热其它走廊。 */
    private static GenResult generateCandidate(ServerLevel level, StructureConnection candidate,
            InitialRouteBatch routes, int step) throws ExecutionException, InterruptedException {
        var single = List.of(candidate);
        SamplingTelemetry.setRoutePhaseOperation(SamplingTelemetry.RoutePhase.CANDIDATE, "sampling");
        InitialGenManager.awaitInitialFuture(level, RouteRefinementOps.prepareConnectivityCandidates(level, single));
        InitialGenManager.awaitInitialFuture(level, RouteRefinementOps.refineInitialRoutesAsync(level, single,
                step, step, Map.of(), new RouteRefinementOps.UnitRetryDrafts(routes.recoveryBudgets)));
        SamplingTelemetry.setRoutePhaseOperation(SamplingTelemetry.RoutePhase.CANDIDATE, "generating");
        var batch = InitialRouteSubmitOps.submitAndCollectAtStep(level, single, step, false, routes.recoveryBudgets);
        return batch.results().get(PlannedPathKey.of(candidate));
    }

    /** 原断口仍未接通，且本候补确实能扩展当前铺面分量时才继续消耗恢复预算。 */
    static boolean needsCandidate(StructureConnection owner, StructureConnection candidate,
            InitialNetworkConnectivity topology) {
        return needsSupplement(owner, topology) && needsSupplement(candidate, topology);
    }

    /** 先补未成路的连接，再按原任务顺序检查内部缺口。以当前选中的成果为准，借道成功时原稿只供回退。 */
    static List<StructureConnection> supplementTargets(ServerLevel level, InitialRouteBatch routes) {
        var targets = new LinkedHashMap<PlannedPathKey, StructureConnection>();
        for (var edge : routes.remaining) {
            var key = PlannedPathKey.of(edge);
            if (!completed(routes.resolved.get(key))) targets.putIfAbsent(key, edge);
        }
        for (var edge : routes.tasks) {
            var key = PlannedPathKey.of(edge);
            var result = routes.resolved.get(key);
            if (completed(result) && result.road().hasProtectedGap()
                    && !ProtectedGapEvaluator.hasOnlyEndpointProtectedGaps(level, edge, result.road())) {
                targets.putIfAbsent(key, edge);
            }
        }
        return List.copyOf(targets.values());
    }

    private static boolean completed(GenResult result) {
        return result != null && result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                && result.road() != null;
    }

    static boolean needsSupplement(StructureConnection failed, InitialNetworkConnectivity topology) {
        return failed != null && failed.from() != null && failed.to() != null
                && !topology.connectedAtLayer(failed.from(), failed.to());
    }

    /** 求坡冲突与可修复建筑缺口才影响后续选边，长城停铺单独保留。 */
    static boolean provenRejection(StructureConnection candidate, GenResult result) {
        if (result == null || !PlannedPathKey.of(candidate).equals(result.originalKey())) return false;
        if (result.failureReason() == RouteFailureScope.Reason.NO_FEASIBLE && result.profileConflict() != null) return true;
        return matchesCandidate(candidate, result)
                && !ProtectedGapEvaluator.repairableGapMetrics(result.road()).ranges().isEmpty();
    }

    /** 候选几何必须与实际提交端点相符，带缺口的候选不能用来证明接通。 */
    static boolean usable(StructureConnection candidate, GenResult result) {
        return completed(result) && PlannedPathKey.of(candidate).equals(result.originalKey())
                && !result.road().hasProtectedGap() && matchesCandidate(candidate, result);
    }

    /** 请求按三维端点认领，分片所有者只记录平面坐标。 */
    private static boolean matchesCandidate(StructureConnection candidate, GenResult result) {
        return result.road() != null && result.road().hasOwnerPair()
                && InitialNetworkAttachment.flatKey(candidate).equals(InitialPlanLifecycleOps.ownerKey(result.road()))
                && (result.effectiveConnection() == null || result.originalKey().equals(PlannedPathKey.of(result.effectiveConnection())));
    }

    /** 使用本轮已跑过的结果覆盖待办状态，禁止用还没完成的边做连通证据。 */
    private static List<StructureConnection> knownConnections(List<StructureConnection> current,
            List<StructureConnection> unresolved, Map<PlannedPathKey, GenResult> resolved) {
        var settled = new ArrayList<StructureConnection>();
        if (current == null) return settled;
        Set<PlannedPathKey> failed = new HashSet<>();
        for (StructureConnection edge : unresolved) failed.add(PlannedPathKey.of(edge));
        for (StructureConnection edge : current) {
            if (edge == null) continue;
            var key = PlannedPathKey.of(edge);
            var result = resolved.get(key);
            if (!completed(result)) {
                settled.add(failed.contains(key)
                        ? new StructureConnection(edge.from(), edge.to(), ConnectionStatus.FAILED) : edge);
                continue;
            }
            var effective = PublishedPavement.atRoadHeight(
                    result.effectiveConnection() == null ? edge : result.effectiveConnection(), result.road());
            settled.add(new StructureConnection(effective.from(), effective.to(),
                    result.road().hasProtectedGap() ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.COMPLETED));
        }
        return settled;
    }

    private static long flatKey(int x, int z) {
        return (long) x << 32 | z & 0xffffffffL;
    }
}
