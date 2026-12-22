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
        var reservedTargets = new HashSet<Long>();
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
                long to = flatKey(candidate.to().getX(), candidate.to().getZ());
                var key = PlannedPathKey.of(candidate);
                long failedFrom = flatKey(failed.from().getX(), failed.from().getZ());
                long failedTo = flatKey(failed.to().getX(), failed.to().getZ());
                long target = from == failedFrom || from == failedTo ? to : from;
                if (reservedTargets.contains(target)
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
        try {
            // 新候补没有旧走廊，粗搜前也要有两端的结构证据，不能等到成路后才查建筑。
            InitialGenManager.awaitInitialFuture(level, RouteRefinementOps.prepareConnectivityCandidates(level, candidates));
            // 重试已有草稿时继续允许只修冲突窗口。
            InitialGenManager.awaitInitialFuture(level, RouteRefinementOps.refineInitialRoutesAsync(level, candidates,
                    step, step, java.util.Map.of(), new RouteRefinementOps.UnitRetryDrafts(routes.recoveryBudgets)));
            SamplingTelemetry.setRoutePhaseOperation(phase, "generating");
            var batch = InitialRouteSubmitOps.submitAndCollectAtStep(level, candidates, step, false, routes.recoveryBudgets);
            // 预热和求坡期间玩家仍可接管原边或候补边，重新读取本轮终验的归属。
            var afterGeneration = InitialNetworkAttachment.automaticEdges(level);
            for (StructureConnection candidate : candidates) {
                var key = PlannedPathKey.of(candidate);
                var result = batch.results().get(key);
                boolean suppressed = !afterGeneration.test(owners.get(key)) || !afterGeneration.test(candidate);
                if (suppressed || !usable(candidate, result)) {
                    rejected++;
                    // 用户删除、取消或关服不是高程不合格，不能记成下次永不重试的负样本。
                    if (!suppressed && provenRejection(candidate, result)) {
                        StructureFileStorage.recordFailedFallbackAttempt(level, owners.get(key), candidate);
                    }
                    continue;
                }
                if (topology.connectedAtLayer(candidate.from(), candidate.to())) continue;
                // 补边只扩展路网，保留原稿及其缺口状态，候补随本批道路一起终验落盘。
                topology.join(candidate);
                routes.generatedRoads.add(result.road());
                retained.add(candidate);
            }
            InitialGenManager.LOGGER.info("【开局补边提交终态验收】 [INITIAL-CONNECTIVITY-REPAIR] inspected={} attempted={} retained={} rejected={} step={}",
                    inspected, candidates.size(), retained.size(), rejected, step);
        } catch (ExecutionException failure) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
            rejected = candidates.size();
            InitialGenManager.LOGGER.warn("【开局补边未完成，保留既有道路计划】 [INITIAL-CONNECTIVITY-REPAIR-FAILED]", failure.getCause());
        } finally {
            SamplingTelemetry.settleRoutePhase(phase, retained.size(), rejected, 0, 0, "finished");
        }
        return List.copyOf(retained);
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
        return result != null && ((result.failureReason() == RouteFailureScope.Reason.NO_FEASIBLE
                && result.profileConflict() != null) || (result.road() != null
                && result.road().hasOwnerPair()
                && !ProtectedGapEvaluator.repairableGapMetrics(result.road()).ranges().isEmpty()
                && PlannedPathKey.of(candidate).equals(InitialPlanLifecycleOps.ownerKey(result.road()))));
    }

    /** 候选几何必须与实际提交端点相符，带缺口的候选不能用来证明接通。 */
    static boolean usable(StructureConnection candidate, GenResult result) {
        return result != null && result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                && result.road() != null && result.road().hasOwnerPair() && !result.road().hasProtectedGap()
                && PlannedPathKey.of(candidate).equals(InitialPlanLifecycleOps.ownerKey(result.road()));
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
            var effective = result.effectiveConnection() == null ? edge : result.effectiveConnection();
            settled.add(new StructureConnection(effective.from(), effective.to(),
                    result.road().hasProtectedGap() ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.COMPLETED));
        }
        return settled;
    }

    private static long flatKey(int x, int z) {
        return (long) x << 32 | z & 0xffffffffL;
    }
}
