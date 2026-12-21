/* 文件职责：执行首轮生成和局部修复，收集候选并选择保留的道路。 */
package net.shiroha233.roadweaver.generation;

import net.shiroha233.roadweaver.util.RouteFailureScope;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.BatchGenerationResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.runtime.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.ProfileConflict;

/** 一次开局批次的首轮与局部修复，世界任务完成后顺序合入结果。 */
final class InitialRouteWaves {
    private final ServerLevel level;
    private final InitialRouteBatch routes;
    private final RouteRefinementOps.UnitRetryDrafts drafts;

    InitialRouteWaves(ServerLevel level, InitialRouteBatch routes) {
        this.level = level;
        this.routes = routes;
        this.drafts = new RouteRefinementOps.UnitRetryDrafts(routes.recoveryBudgets);
    }

    /** 首轮只用玩家选定精度，统一准备路径和入口高度后提交道路生成。 */
    void runOriginal() throws Exception {
        SamplingTelemetry.updateRetryStates(0, 0);
        SamplingTelemetry.beginRoutePhase(
                SamplingTelemetry.RoutePhase.ORIGINAL, routes.remaining.size(), "sampling");
        InitialGenManager.awaitInitialFuture(level, RouteRefinementOps.refineInitialBatchAsync(
                level, routes.bounds, routes.remaining, routes.configuredStep));
        SamplingTelemetry.setRoutePhaseOperation(
                SamplingTelemetry.RoutePhase.ORIGINAL, "planning");
        RoadPlanningService.preplanUnknownEndpointHeights(level, routes.remaining);
        SamplingTelemetry.setRoutePhaseOperation(
                SamplingTelemetry.RoutePhase.ORIGINAL, "generating");
        SamplingTelemetry.setCurrentSamplingStep(routes.configuredStep);
        var batch = InitialRouteSubmitOps.submitAndCollectAtStep(level, routes.remaining, routes.configuredStep, false, routes.recoveryBudgets);
        collectOriginalResults(batch);
    }

    /** 只合入本轮内存结果，待修复道路保留原稿供后续选择。 */
    void collectOriginalResults(BatchGenerationResult batch) {
        routes.generatedRoads.addAll(batch.roads());
        List<StructureConnection> next = new ArrayList<>();
        var automatic = InitialNetworkAttachment.automaticEdges(level);
        int processed = 0;
        for (StructureConnection task : routes.remaining) {
            GenResult result = batch.results().get(PlannedPathKey.of(task));
            routes.rememberProfileConflict(result);
            String outcome = acceptOriginal(task, result, next, automatic);
            InitialGenManager.LOGGER.info("【初始道路当前连接处理进度】 " + "RoadWeaver initial connection [{}/{}] step={} {} -> {} : {} (totalDone={} pending={})",
                    ++processed, routes.remaining.size(), routes.configuredStep,
                    task.from(), task.to(), outcome, routes.resolved.size(), next.size());
            InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION,
                    routes.resolved.size(), routes.tasks.size());
        }
        routes.remaining = next;
        routes.updateResolvedProgress();
        SamplingTelemetry.updateRetryStates(0, 0);
        InitialGenManager.LOGGER.info("【本轮初始道路请求和完成数量】 " + "RoadWeaver initial generation round: step={} requested={} completed={} remaining={}",
                routes.configuredStep, batch.results().size(), routes.resolved.size(), routes.remaining.size());
    }

    private String acceptOriginal(StructureConnection task, GenResult result, List<StructureConnection> next,
                                  Predicate<StructureConnection> automatic) {
        if (!usable(result)) {
            next.add(task);
            return result == null ? "PENDING(no result)" : "PENDING(retry)";
        }
        var gaps = ProtectedGapEvaluator.repairableGapMetrics(result.road());
        if (gaps.internalRuns() == 0) {
            routes.resolved.put(result.originalKey(), result);
            return gaps.ranges().isEmpty() ? "COMPLETED" : "COMPLETED(endpoint-only gap)";
        }
        SamplingTelemetry.routePhaseRetained();
        // 限制局修时只跳过单个短于路宽的内部缺口，长缺口即使只有一段也可能断路。
        boolean skipSmallGap = ConfigService.routeSettings().planning().localRepairOnlyOnUnavoidable()
                && gaps.internalRuns() == 1 && gaps.longestInternal() < result.road().width();
        if (skipSmallGap || (level != null && !automatic.test(task))) {
            routes.resolved.put(result.originalKey(), result);
            return "PROTECTED_GAP(retained)";
        }
        RoadPlanningService.rememberProtectedGapHints(level, task, result.road(), gaps);
        RoadPlanningService.rebindGeneratedRouteForRetry(level, task, result.road(), routes.localRepairStep);
        routes.protectedGapFallbacks.put(result.originalKey(), result);
        InitialPlanLifecycleOps.removeGeneratedRoad(routes.generatedRoads, result.road());
        next.add(task);
        InitialGenManager.LOGGER.info("【保护缺口路线已交给精细重算】 gapRuns={} connection={}->{}", gaps.internalRuns(), task.from(), task.to());
        return "PROTECTED_GAP(handed to local repair)";
    }

    /** 对首轮未解决的边先做局部拼接，再重生成有实际绑定草稿的路线。 */
    void runLocalRepair() throws Exception {
        Set<PlannedPathKey> buildingConflictRoutes = buildingConflicts();
        SamplingTelemetry.setRoutePhaseOperation(
                SamplingTelemetry.RoutePhase.ORIGINAL, "finished");
        SamplingTelemetry.beginRoutePhase(
                SamplingTelemetry.RoutePhase.LOCAL_REPAIR, routes.remaining.size(),
                "sampling");
        SamplingTelemetry.updateRetryStates(routes.remaining.size(), 0);
        long localRepairWaveStartedAt = System.nanoTime();
        var batch = repairAtStep(routes.remaining, routes.configuredStep, routes.localRepairStep, routes.profileFailures);
        var retry = new ArrayList<StructureConnection>();
        var conflicts = new HashMap<PlannedPathKey, ProfileConflict>();
        for (var task : routes.remaining) {
            var key = PlannedPathKey.of(task);
            boolean hasDraft = drafts.contains(key);
            var conflict = unitRetryConflict(key, batch.results().get(key), hasDraft);
            if (conflict != null || hasDraft) {
                retry.add(task);
                if (conflict != null) conflicts.put(key, conflict);
            }
        }
        if (!retry.isEmpty()) {
            var fine = repairAtStep(retry, routes.localRepairStep, 1, conflicts);
            var results = new HashMap<>(batch.results());
            results.putAll(fine.results());
            var roads = new ArrayList<>(batch.roads());
            roads.addAll(fine.roads());
            batch = new BatchGenerationResult(results, roads);
        }
        collectLocalResults(batch, buildingConflictRoutes);
        InitialGenManager.LOGGER.info("【局部修复波次结束】 completed={} remaining={} unitRetries={} wallMs={}",
                routes.resolved.size(), routes.remaining.size(), retry.size(),
                InitialRoutePersistOps.elapsedMs(localRepairWaveStartedAt));
    }

    /** 未拼成时沿用原冲突；已有新稿时只按本次定稿的实测冲突选窗。 */
    ProfileConflict unitRetryConflict(PlannedPathKey key, GenResult result, boolean retainedDraft) {
        if (routes.localRepairStep <= 1) return null;
        if (result == null) {
            var first = routes.profileFailures.get(key);
            return retainedDraft && first != null && first.allowsUnitRepair() ? first : null;
        }
        return needsUnitGrid(result, routes.localRepairStep) ? result.profileConflict() : null;
    }

    static boolean needsUnitGrid(GenResult result, int step) {
        if (step <= 1 || result == null || result.road() != null
                || result.result() != RoadGenerationService.InitialTaskResult.FAILED) return false;
        var conflict = result.profileConflict();
        return conflict != null && conflict.allowsUnitRepair();
    }

    private BatchGenerationResult repairAtStep(List<StructureConnection> tasks, int sourceStep, int step,
                                                Map<PlannedPathKey, ProfileConflict> conflicts) throws Exception {
        SamplingTelemetry.setCurrentSamplingStep(step);
        SamplingTelemetry.setRoutePhaseOperation(SamplingTelemetry.RoutePhase.LOCAL_REPAIR, "sampling");
        // 分别记录局部拼接和重生成耗时，定位局修成本。
        long splicePhaseStartedAt = System.nanoTime();
        InitialGenManager.awaitInitialFuture(level, RouteRefinementOps.refineInitialRoutesAsync(
                level, tasks, sourceStep, step, conflicts, drafts));
        long splicePhaseMs = InitialRoutePersistOps.elapsedMs(splicePhaseStartedAt);
        SamplingTelemetry.setRoutePhaseOperation(
                SamplingTelemetry.RoutePhase.LOCAL_REPAIR, "planning");
        SamplingTelemetry.enterStage(
                InitialGenerationStage.ROAD_GENERATION,
                "local_repair_step_" + step);
        SamplingTelemetry.setRoutePhaseOperation(
                SamplingTelemetry.RoutePhase.LOCAL_REPAIR, "generating");
        return regenerateLocal(tasks, step, splicePhaseMs);
    }

    private Set<PlannedPathKey> buildingConflicts() {
        Set<PlannedPathKey> buildingConflictRoutes = new HashSet<>();
        for (StructureConnection task : routes.remaining) {
            PlannedPathKey key = PlannedPathKey.of(task);
            if (routes.protectedGapFallbacks.containsKey(key)
                    || RoadPlanningService.hasBuildingConflict(level, task, routes.localRepairStep)) {
                buildingConflictRoutes.add(key);
            }
        }
        return buildingConflictRoutes;
    }

    private BatchGenerationResult regenerateLocal(List<StructureConnection> tasks, int step, long splicePhaseMs) {
        long regenerateStartedAt = System.nanoTime();
        // 原档与局修档可能相同。留待逐格重试的底稿即使命中缓存也不能当作已拼成的新稿。
        List<StructureConnection> regenerable = new ArrayList<>(tasks.size());
        int skippedNoRebound = 0;
        for (StructureConnection task : tasks) {
            if (drafts.contains(PlannedPathKey.of(task))) continue;
            if (RoadGenerationService.hasLocalRepairReboundPath(level, task, step)) {
                regenerable.add(task);
            } else {
                skippedNoRebound++;
                InitialGenManager.LOGGER.info("【缺少绑定路径，跳过局部修复重算】 " + "RoadWeaver local repair regenerate skipped: no rebound path "
                                + "step={} connection={}->{}", step, task.from(), task.to());
            }
        }
        BatchGenerationResult batch = regenerable.isEmpty()
                ? new BatchGenerationResult(Map.of(), List.of())
                : InitialRouteSubmitOps.submitAndCollectAtStep(level, regenerable, step, true, routes.recoveryBudgets);
        long regenerateMs = InitialRoutePersistOps.elapsedMs(regenerateStartedAt);
        InitialGenManager.LOGGER.info("【局部修复拼接和重算耗时】 " + "RoadWeaver local repair step split: step={} routes={} regenerated={} "
                        + "skippedNoRebound={} spliceMs={} regenerateMs={}",
                step, tasks.size(), regenerable.size(), skippedNoRebound,
                splicePhaseMs, regenerateMs);
        return batch;
    }

    /** 根据实际选择后的道路更新状态和进度，候选仍留在本批内存中。 */
    void collectLocalResults(BatchGenerationResult batch, Set<PlannedPathKey> buildingConflictRoutes) {
        List<StructureConnection> attempted = routes.remaining;
        routes.generatedRoads.addAll(batch.roads());
        List<StructureConnection> next = new ArrayList<>();
        int processed = 0;
        int retained = 0;
        int completed = 0;
        int failed = 0;
        for (StructureConnection task : attempted) {
            PlannedPathKey key = PlannedPathKey.of(task);
            GenResult result = batch.results().get(key);
            routes.rememberProfileConflict(result);
            String outcome = acceptLocal(task, result, buildingConflictRoutes.contains(key), next);
            GenResult accepted = routes.resolved.get(key);
            if (usable(accepted)) {
                if (accepted.road().hasProtectedGap()) retained++;
                else completed++;
            } else failed++;
            InitialGenManager.LOGGER.info("【精细重算连接处理进度】 RoadWeaver fine regenerate connection [{}/{}] {} -> {} : {} "
                            + "(totalDone={} remaining={})",
                    ++processed, attempted.size(),
                    task.from(), task.to(), outcome, routes.resolved.size(), next.size());
            InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION,
                    routes.resolved.size(), routes.tasks.size());
        }
        routes.remaining = next;
        SamplingTelemetry.setRoutePhaseOperation(
                SamplingTelemetry.RoutePhase.LOCAL_REPAIR, "finished");
        routes.updateResolvedProgress();
        SamplingTelemetry.updateRetryStates(0, 0);
        SamplingTelemetry.settleRoutePhase(SamplingTelemetry.RoutePhase.LOCAL_REPAIR,
                completed, failed, retained, 0, "finished");
    }

    private String acceptLocal(StructureConnection task, GenResult result, boolean buildingConflict,
            List<StructureConnection> next) {
        PlannedPathKey key = PlannedPathKey.of(task);
        GenResult previous = routes.resolved.get(key);
        // 借道支路还要核对供路终稿。原边也保留一份最优稿，发布时才在两者间取舍。
        GenResult direct = result;
        if (!usable(result)) {
            direct = routes.protectedGapFallbacks.get(key);
            if (direct != null) routes.generatedRoads.add(direct.road());
        } else if (result.road().hasProtectedGap()) {
            direct = preferOriginalGap(task, result);
        }
        if (usable(previous)) {
            return previous.road().hasProtectedGap() ? "COMPLETED(protected gap retained)" : "COMPLETED";
        }
        if (direct != null) {
            routes.resolved.put(key, direct);
            if (!direct.road().hasProtectedGap()) return "COMPLETED";
            SamplingTelemetry.routePhaseRetained();
            InitialGenManager.LOGGER.info("【保留带缺口路线，继续检查路网连通】 connection={}->{}", task.from(), task.to());
            return "COMPLETED(protected gap retained)";
        }
        next.add(task);
        if (!buildingConflict) return "PENDING(after local repair)";
        InitialGenManager.LOGGER.warn("【建筑局修无可用原稿，交给路网补边检查】 connection={}->{}", task.from(), task.to());
        routes.resolved.putIfAbsent(key, new GenResult(key, task,
                RoadGenerationService.InitialTaskResult.FAILED, null, routes.profileFailures.get(key),
                result == null ? RouteFailureScope.Reason.SEARCH_EXHAUSTED : result.failureReason()));
        return "FAILED(building conflict)";
    }

    /** 修复稿仍带缺口时比较原稿，只有确实更少的缺口才恢复原稿。 */
    private GenResult preferOriginalGap(StructureConnection task, GenResult repaired) {
        GenResult original = routes.protectedGapFallbacks.get(PlannedPathKey.of(task));
        if (original == null) return repaired;
        var first = ProtectedGapEvaluator.repairableGapMetrics(original.road());
        var second = ProtectedGapEvaluator.repairableGapMetrics(repaired.road());
        if (!first.leavesFewerGapsThan(second)) return repaired;
        InitialPlanLifecycleOps.removeGeneratedRoad(routes.generatedRoads, repaired.road());
        routes.generatedRoads.add(original.road());
        InitialGenManager.LOGGER.info("【修复结果未更优，保留首轮保护缺口路线】 firstRuns={} firstBlocks={} repairedRuns={} repairedBlocks={} connection={}->{}",
                first.ranges().size(), Math.round(first.totalBlocks()),
                second.ranges().size(), Math.round(second.totalBlocks()),
                task.from(), task.to());
        return original;
    }

    private static boolean usable(GenResult result) {
        return result != null && result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                && result.road() != null;
    }
}
