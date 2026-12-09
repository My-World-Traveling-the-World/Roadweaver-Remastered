/* 文件职责：执行首轮生成和局部修复，收集候选并选择保留的道路。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.BatchGenerationResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;

/** 一次开局批次的首轮与局部修复，世界任务完成后顺序合入结果。 */
final class InitialRouteWaves {
    private final ServerLevel level;
    private final InitialRouteBatch routes;

    InitialRouteWaves(ServerLevel level, InitialRouteBatch routes) {
        this.level = level;
        this.routes = routes;
    }

    /** 首轮只用玩家选定精度，统一准备路径和入口高度后提交道路生成。 */
    void runOriginal() throws Exception {
        InitialGenerationProgressTracker.updateRetryStates(0, 0);
        InitialGenerationProgressTracker.beginRoutePhase(
                InitialGenerationProgressTracker.RoutePhase.ORIGINAL, routes.remaining.size(), "sampling");
        InitialPlanLifecycleOps.await(level, RouteRefinementOps.refineInitialBatchAsync(
                level, routes.bounds, routes.remaining, routes.configuredStep));
        InitialGenerationProgressTracker.setRoutePhaseOperation(
                InitialGenerationProgressTracker.RoutePhase.ORIGINAL, "planning");
        RoadPlanningService.preplanUnknownEndpointHeights(level, routes.remaining);
        InitialGenerationProgressTracker.setRoutePhaseOperation(
                InitialGenerationProgressTracker.RoutePhase.ORIGINAL, "generating");
        InitialGenerationProgressTracker.setCurrentSamplingStep(routes.configuredStep);
        var batch = InitialRouteSubmitOps.submitAndCollectAtStep(
                level, routes.remaining, routes.configuredStep, false, routes.prewarmedPositions);
        collectOriginalResults(batch);
    }

    /** 只合入本轮内存结果，待修复道路保留原稿供后续选择。 */
    void collectOriginalResults(BatchGenerationResult batch) {
        routes.generatedRoads.addAll(batch.roads());
        List<StructureConnection> next = new ArrayList<>();
        int processed = 0;
        for (StructureConnection task : routes.remaining) {
            GenResult result = batch.results().get(PlannedPathKey.of(task));
            routes.rememberProfileConflict(result);
            String outcome = acceptOriginal(task, result, next);
            InitialGenManager.LOGGER.info("【初始道路当前连接处理进度】 " + "RoadWeaver initial connection [{}/{}] step={} {} -> {} : {} (totalDone={} pending={})",
                    ++processed, routes.remaining.size(), routes.configuredStep,
                    task.from(), task.to(), outcome, routes.resolved.size(), next.size());
            InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION,
                    routes.resolved.size(), routes.tasks.size());
        }
        routes.remaining = next;
        routes.updateResolvedProgress();
        InitialGenerationProgressTracker.updateRetryStates(0, 0);
        InitialGenManager.LOGGER.info("【本轮初始道路请求和完成数量】 " + "RoadWeaver initial generation round: step={} requested={} completed={} remaining={}",
                routes.configuredStep, batch.results().size(), routes.resolved.size(), routes.remaining.size());
    }

    private String acceptOriginal(StructureConnection task, GenResult result, List<StructureConnection> next) {
        if (!usable(result)) {
            next.add(task);
            return result == null ? "PENDING(no result)" : "PENDING(retry)";
        }
        boolean endpointOnly = ProtectedGapEvaluator.hasOnlyEndpointProtectedGaps(level, task, result.road());
        if (!result.road().hasProtectedGap() || endpointOnly) {
            routes.resolved.put(result.originalKey(), result);
            return endpointOnly ? "COMPLETED(endpoint-only gap)" : "COMPLETED";
        }
        InitialGenerationProgressTracker.routePhaseRetained();
        int gapRuns = InitialRoutePersistOps.protectedGapRuns(result.road());
        if (!ConfigService.get().planning().localRepairOnlyOnUnavoidable()
                || gapRuns < InitialGenManager.MIN_LOCAL_REPAIR_GAP_RUNS) {
            routes.resolved.put(result.originalKey(), result);
            InitialGenManager.LOGGER.info("【按缺口修复策略保留首轮路线】 gapRuns={} localRepairOnlyOnUnavoidable={} connection={}->{}",
                    gapRuns, ConfigService.get().planning().localRepairOnlyOnUnavoidable(), task.from(), task.to());
            return "PROTECTED_GAP(retained)";
        }
        RoadPlanningService.rememberProtectedGapHints(level, task, result.road());
        RoadPlanningService.rebindGeneratedRouteForRetry(level, task, result.road(), routes.localRepairStep);
        routes.protectedGapFallbacks.put(result.originalKey(), result);
        InitialPlanLifecycleOps.removeGeneratedRoad(routes.generatedRoads, result.road());
        next.add(task);
        InitialGenManager.LOGGER.info("【保护缺口路线已交给精细重算】 gapRuns={} connection={}->{}", gapRuns, task.from(), task.to());
        return "PROTECTED_GAP(handed to local repair)";
    }

    /** 对首轮未解决的边先做局部拼接，再重生成有实际绑定草稿的路线。 */
    void runLocalRepair() throws Exception {
        Set<PlannedPathKey> buildingConflictRoutes = buildingConflicts();
        InitialGenerationProgressTracker.setRoutePhaseOperation(
                InitialGenerationProgressTracker.RoutePhase.ORIGINAL, "finished");
        InitialGenerationProgressTracker.beginRoutePhase(
                InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR, routes.remaining.size(),
                "sampling");
        InitialGenerationProgressTracker.updateRetryStates(routes.remaining.size(), 0);
        long localRepairWaveStartedAt = System.nanoTime();
        InitialGenerationProgressTracker.setCurrentSamplingStep(routes.localRepairStep);
        // 分别记录局部拼接和重生成耗时，定位局修成本。
        long splicePhaseStartedAt = System.nanoTime();
        InitialPlanLifecycleOps.await(level, RouteRefinementOps.refineInitialRoutesAsync(
                level, routes.remaining, routes.configuredStep, routes.localRepairStep, routes.profileFailures));
        long splicePhaseMs = InitialRoutePersistOps.elapsedMs(splicePhaseStartedAt);
        InitialGenerationProgressTracker.setRoutePhaseOperation(
                InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR, "planning");
        InitialGenerationProgressTracker.enterStage(
                InitialGenerationStage.ROAD_GENERATION,
                "local_repair_step_" + routes.localRepairStep);
        InitialGenerationProgressTracker.setRoutePhaseOperation(
                InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR, "generating");
        BatchGenerationResult batch = regenerateLocal(splicePhaseMs);
        collectLocalResults(batch, buildingConflictRoutes);
        InitialGenManager.LOGGER.info("【局部修复波次结束】 " + "RoadWeaver local repair wave finished: completed={} remaining={} wallMs={}",
                routes.resolved.size(), routes.remaining.size(),
                InitialRoutePersistOps.elapsedMs(localRepairWaveStartedAt));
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

    private BatchGenerationResult regenerateLocal(long splicePhaseMs) {
        long regenerateStartedAt = System.nanoTime();
        // 局部拼接没有绑定草稿的道路无法重生成，直接交给结果收集阶段保留原稿或记失败。
        List<StructureConnection> regenerable = new ArrayList<>(routes.remaining.size());
        int skippedNoRebound = 0;
        for (StructureConnection task : routes.remaining) {
            if (RoadGenerationService.hasLocalRepairReboundPath(level, task, routes.localRepairStep)) {
                regenerable.add(task);
            } else {
                skippedNoRebound++;
                InitialGenManager.LOGGER.info("【缺少绑定路径，跳过局部修复重算】 " + "RoadWeaver local repair regenerate skipped: no rebound path "
                                + "step={} connection={}->{}", routes.localRepairStep, task.from(), task.to());
            }
        }
        BatchGenerationResult batch = regenerable.isEmpty()
                ? new BatchGenerationResult(Map.of(), List.of())
                : InitialRouteSubmitOps.submitAndCollectAtStep(level, regenerable, routes.localRepairStep, true);
        long regenerateMs = InitialRoutePersistOps.elapsedMs(regenerateStartedAt);
        InitialGenManager.LOGGER.info("【局部修复拼接和重算耗时】 " + "RoadWeaver local repair step split: step={} routes={} regenerated={} "
                        + "skippedNoRebound={} spliceMs={} regenerateMs={}",
                routes.localRepairStep, routes.remaining.size(), regenerable.size(), skippedNoRebound,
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
            InitialGenManager.LOGGER.info("【精细重算连接处理进度】 " + "RoadWeaver fine regenerate connection [{}/{}] step={} {} -> {} : {} "
                            + "(totalDone={} remaining={})",
                    ++processed, attempted.size(), routes.localRepairStep,
                    task.from(), task.to(), outcome, routes.resolved.size(), next.size());
            InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION,
                    routes.resolved.size(), routes.tasks.size());
        }
        routes.remaining = next;
        InitialGenerationProgressTracker.setRoutePhaseOperation(
                InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR, "finished");
        routes.updateResolvedProgress();
        InitialGenerationProgressTracker.updateRetryStates(0, 0);
        InitialGenerationProgressTracker.settleRoutePhase(InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR,
                completed, failed, retained, 0, "finished");
    }

    private String acceptLocal(StructureConnection task, GenResult result, boolean buildingConflict,
            List<StructureConnection> next) {
        PlannedPathKey key = PlannedPathKey.of(task);
        if (usable(result)) {
            GenResult chosen = result.road().hasProtectedGap() ? preferOriginalGap(task, result) : result;
            routes.resolved.put(key, chosen);
            if (!chosen.road().hasProtectedGap()) return "COMPLETED";
            InitialGenerationProgressTracker.routePhaseRetained();
            InitialGenManager.LOGGER.info("【局部修复已有可保留路线，停止候补替换】 connection={}->{}", task.from(), task.to());
            return "COMPLETED(protected gap retained)";
        }
        GenResult fallback = routes.protectedGapFallbacks.get(key);
        if (fallback != null) {
            routes.generatedRoads.add(fallback.road());
            routes.resolved.put(key, fallback);
            InitialGenerationProgressTracker.routePhaseRetained();
            InitialGenManager.LOGGER.warn("【局部修复失败，保留原保护缺口路线】 connection={}->{}", task.from(), task.to());
            return "COMPLETED(protected gap retained)";
        }
        if (!buildingConflict) {
            next.add(task);
            return "PENDING(after local repair)";
        }
        InitialGenManager.LOGGER.error("【建筑局部修复失败且无可保留路线，跳过候补】 connection={}->{}", task.from(), task.to());
        routes.resolved.putIfAbsent(key, new GenResult(key, task,
                RoadGenerationService.InitialTaskResult.FAILED, null, routes.profileFailures.get(key)));
        return "FAILED(building conflict)";
    }

    /** 修复稿仍带缺口时比较原稿，只有确实更少的缺口才恢复原稿。 */
    private GenResult preferOriginalGap(StructureConnection task, GenResult repaired) {
        GenResult original = routes.protectedGapFallbacks.get(PlannedPathKey.of(task));
        if (original == null || !InitialRoutePersistOps.leavesFewerGaps(original.road(), repaired.road())) return repaired;
        InitialPlanLifecycleOps.removeGeneratedRoad(routes.generatedRoads, repaired.road());
        routes.generatedRoads.add(original.road());
        InitialGenManager.LOGGER.info("【修复结果未更优，保留首轮保护缺口路线】 firstRuns={} firstBlocks={} repairedRuns={} repairedBlocks={} connection={}->{}",
                InitialRoutePersistOps.protectedGapRuns(original.road()), Math.round(InitialRoutePersistOps.protectedGapBlocks(original.road())),
                InitialRoutePersistOps.protectedGapRuns(repaired.road()), Math.round(InitialRoutePersistOps.protectedGapBlocks(repaired.road())),
                task.from(), task.to());
        return original;
    }

    private static boolean usable(GenResult result) {
        return result != null && result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                && result.road() != null;
    }
}
