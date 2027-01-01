/* 文件职责：持有单次开局道路波次的输入、候选与修复结果，由协调器顺序推进。 */
package net.shiroha233.roadweaver.generation;

import net.shiroha233.roadweaver.util.RouteFailureScope;

import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.BatchGenerationResult;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.planning.ConflictWindowOps;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;

/** 状态只属于当前开局，工作线程结果由协调器收集后再合入，候选阶段不持久化。 */
final class InitialRouteBatch {
    final List<StructureConnection> tasks;
    final int configuredStep;
    final int localRepairStep;
    final int[] bounds;
    final ConnectionRecoveryBudget.Ledger recoveryBudgets;
    final Map<PlannedPathKey, GenResult> resolved = new HashMap<>();
    final Map<PlannedPathKey, GenResult> protectedGapFallbacks = new HashMap<>();
    final Map<PlannedPathKey, ProfileConflict> profileFailures = new HashMap<>();
    final Map<PlannedPathKey, RouteFailureScope.Reason> failureReasons = new HashMap<>();
    final List<RoadData> generatedRoads = new ArrayList<>();
    List<StructureConnection> remaining;

    InitialRouteBatch(ServerLevel level, List<StructureConnection> tasks) {
        this(level, tasks, new ConnectionRecoveryBudget.Ledger());
    }

    InitialRouteBatch(ServerLevel level, List<StructureConnection> tasks,
            ConnectionRecoveryBudget.Ledger recoveryBudgets) {
        this.recoveryBudgets = recoveryBudgets;
        this.tasks = List.copyOf(tasks);
        var pathfinding = ConfigService.routeSettings().pathfindingCost();
        configuredStep = RoutePrecisionRetryPolicy.initialBatchSteps(pathfinding.effectivePathGridStep()).getFirst();
        localRepairStep = pathfinding.localRepairGridStep();
        bounds = ConflictWindowOps.initialSamplingBounds(level, tasks);
        remaining = new ArrayList<>(tasks);
    }

    /** 同一原路线保留最早的实测剖面拒绝，后续尝试和补边不能覆盖。 */
    void rememberProfileConflict(GenResult result) {
        if (result != null && result.result() == RoadGenerationService.InitialTaskResult.FAILED) {
            // 另一份局修稿失败时，原稿仍可能只差一次结构快照。保留其重试资格。
            failureReasons.merge(result.originalKey(), result.failureReason(), (previous, current) ->
                    previous == RouteFailureScope.Reason.MISSING_INPUT ? previous : current);
        }
        if (result != null && result.profileConflict() != null) {
            profileFailures.putIfAbsent(result.originalKey(), result.profileConflict());
        }
    }

    /** 暂选借道仍可能被终验撤下，原边的缺输入凭据随批次交给发布端。 */
    Set<PlannedPathKey> missingInputOriginals() {
        return failureReasons.entrySet().stream()
                .filter(entry -> entry.getValue() == RouteFailureScope.Reason.MISSING_INPUT)
                .map(Map.Entry::getKey)
                .collect(Collectors.toUnmodifiableSet());
    }

    /** 已结案失败与可用道路分别计数，仍待补边的连接继续保留待办身份。 */
    void updateResolvedProgress() {
        int failures = 0;
        for (GenResult result : resolved.values()) {
            if (result.result() == RoadGenerationService.InitialTaskResult.FAILED) failures++;
        }
        InitialGenManager.done.set(resolved.size() - failures);
        InitialGenManager.failed.set(failures);
        SamplingTelemetry.updateConnections(
                tasks.size(), 0, InitialGenManager.done.get(), failures);
    }

    /** 所有补救结束后结案原边，保留可用原稿和最早拒绝原因，再冻结供批次发布使用。 */
    BatchGenerationResult finish() {
        for (StructureConnection unresolved : remaining) {
            PlannedPathKey key = PlannedPathKey.of(unresolved);
            GenResult fallback = protectedGapFallbacks.get(key);
            if (fallback != null) {
                if (resolved.putIfAbsent(key, fallback) == null) generatedRoads.add(fallback.road());
                InitialGenManager.LOGGER.warn("【局部修复耗尽，保留原保护缺口路线】 connection={}->{}", unresolved.from(), unresolved.to());
            } else {
                resolved.putIfAbsent(key, new GenResult(key, unresolved,
                        RoadGenerationService.InitialTaskResult.FAILED, null, profileFailures.get(key),
                        failureReasons.getOrDefault(key, RouteFailureScope.Reason.SEARCH_EXHAUSTED)));
                InitialGenManager.LOGGER.info("【连接恢复结案】 [ROAD-ROUTE-FINAL] connection={}->{} stop={} conflict={}",
                        unresolved.from(), unresolved.to(), resolved.get(key).failureReason(), profileFailures.get(key));
            }
        }
        SamplingTelemetry.updateRetryStates(0, 0);
        updateResolvedProgress();
        return new BatchGenerationResult(Map.copyOf(resolved), List.copyOf(generatedRoads));
    }
}
