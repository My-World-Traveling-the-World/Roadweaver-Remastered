/* 文件职责：协调开局道路的预热、生成、修复与最终发布。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.BatchGenerationResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.PersistedBatch;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationStage;
import net.shiroha233.roadweaver.pathlogic.structures.EndpointFilterOutcome;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.planning.ConflictWindowOps;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.util.TaskFailures;

import static net.shiroha233.roadweaver.generation.InitialPlanLifecycleOps.*;
import static net.shiroha233.roadweaver.generation.InitialRoutePersistOps.*;
import static net.shiroha233.roadweaver.generation.InitialRouteSubmitOps.*;
import static net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator.*;

/** 编排开局预热、逐路生成、局部修复、候补与最终发布，并同步等待进度和生命周期。 */
final class InitialRoadGenerationCoordinator {
    public static void blockUntilDoneInternal(ServerLevel level) {
        if (!InitialGenManager.active || level == null || !Level.OVERWORLD.equals(level.dimension())) return;
        try {
            WorldDataProvider provider = WorldDataProvider.getInstance();

            List<StructureConnection> list = provider.getStructureConnections(level);
            if (list == null) throw new IllegalStateException("初始连接列表不可用");
            if (list.isEmpty()) {
                InitialGenManager.total.set(0);
                flushAndFinish(level, List.of());
                return;
            }
            List<StructureConnection> roadTasks = InitialGenManager.filterPlanned(list);
            // B 阶段：规划快照已就绪（planRectAsync 已为 incoming 连接准备），在规划波次
            // 开始之前过滤"村庄 V ↔ V 结构盒内的未知端点"连接。被过滤的连接不进规划、
            // 不进施工、不进局部修复；安全阀触发时整体放弃并只打告警。
            EndpointFilterOutcome endpointFilter =
                    StructureAvoidanceService.filterUnknownEndpointInsideVillage(level, roadTasks);
            if (endpointFilter.filteredCount() > 0) {
                roadTasks = endpointFilter.kept();
                InitialGenManager.markFilteredConnections(provider, level, endpointFilter.filtered());
            }
            final int filteredRouteCount = endpointFilter.filteredCount();
            if (filteredRouteCount > 0) {
                InitialGenManager.LOGGER.info("【初始路线过滤与保留数量】 " + "RoadWeaver initial route filter summary: filtered={} kept={}",
                        filteredRouteCount, roadTasks.size());
            }
            InitialGenManager.total.set(roadTasks.size());
            // 0.8.355：把「哪些阶段靠持久化数据跳过了」明确打出来。玩家跑 1024 区块时
            // 单是粗采样就 40 分钟、河流预热 30 分钟，必须能一眼确认没有重算。
            InitialGenManager.logPersistedReuse(level, roadTasks.size());

            InitialGenerationProgressTracker.enterStage(InitialGenerationStage.ROAD_GENERATION, "generating_roads");
            InitialGenerationProgressTracker.updateRetryStates(0, 0);
            InitialGenerationProgressTracker.updateConnections(InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
            // 0.8.355：进入道路生成阶段即落一次断点，重启后能定位到该阶段。
            InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION, 0, roadTasks.size());
            InitialGenManager.LOGGER.info("【开始初始道路生成阶段，逐路记录检查点】 " + "RoadWeaver initial road generation phase starting: plannedRoutes={} (alreadyCompleted={} "
                            + "failed={} filtered={} protectedGap={}) - a checkpoint is written after every route "
                            + "so an unclean shutdown can resume instead of restarting.",
                    roadTasks.size(), InitialGenManager.countByStatus(list, ConnectionStatus.COMPLETED),
                    InitialGenManager.countByStatus(list, ConnectionStatus.FAILED), InitialGenManager.countByStatus(list, ConnectionStatus.FILTERED),
                    InitialGenManager.countByStatus(list, ConnectionStatus.PROTECTED_GAP));

            Set<Long> initialConstructionChunks = Set.of();
            List<StructureConnection> publishedJunctions = List.of();
            if (!roadTasks.isEmpty()) {
                // 河流和高度预热之前先发布原路线阶段，避免HUD只有汇总总数而阶段行仍为零。

                InitialGenerationProgressTracker.beginRoutePhase(
                        InitialGenerationProgressTracker.RoutePhase.ORIGINAL, roadTasks.size(),
                        "waiting_for_initial_routes");
                // 长城就绪等待先于道路自身预热，避免双方精采和结构加载同时争用资源。

                InitialGenManager.awaitGreatWallPrewarm(level);
                List<BlockPos> prewarmedRoutePositions = InitialGenManager.prewarmInitialRiverPlates(level, roadTasks);
                // 河流预热完成后通过公开生命周期通知关联模组。
                net.shiroha233.roadweaver.apiimpl.ApiBackendImpl.fireRiversPrewarmed();
                DetailedRoadGenerationStats.reset();
                long detailedGenerationStartedAt = System.nanoTime();
                InitialGenerationProgressTracker.setRoutePhaseOperation(
                        InitialGenerationProgressTracker.RoutePhase.ORIGINAL, "generating_original_routes");

                Map<PlannedPathKey, GenResult> resolved = new HashMap<>();
                // 保护缺口作为最后回退保留，候补结构仍有一次改善连通性的机会。

                Map<PlannedPathKey, GenResult> protectedGapFallbacks = new HashMap<>();
                // 后续没有可用局部路径时不以空失败覆盖先前的可重放证据。
                Map<PlannedPathKey, ProfileConflict> profileFailures =
                        new HashMap<>();
                List<RoadData> generatedRoads = new ArrayList<>();
                List<StructureConnection> remaining = new ArrayList<>(roadTasks);
                var pathfinding = ConfigService.get().pathfindingCost();
                int configuredStep = pathfinding.effectivePathGridStep();
                // 原走廊按来源档位读取；局部预取、拼接、重新提交共用精修档位。
                int localRepairStep = pathfinding.localRepairGridStep();
                int[] startupBounds = ConflictWindowOps.initialSamplingBounds(level, roadTasks);
                List<Integer> tiers = RoutePrecisionRetryPolicy.initialBatchSteps(configuredStep);
                int candidateRetained = 0;

                for (int tierIndex = 0; tierIndex < tiers.size() && !remaining.isEmpty(); tierIndex++) {
                    int step = tiers.get(tierIndex);
                    // 启动局部精度重试前先发布阶段状态，避免两波之间看起来没有工作。

                    // 初始精度只有一档，局部修复在后面的独立波次执行。

                    InitialGenerationProgressTracker.updateRetryStates(
                            tierIndex == 0 ? 0 : remaining.size(), 0);
                    if (tierIndex == 0) {
                        InitialGenerationProgressTracker.beginRoutePhase(
                                InitialGenerationProgressTracker.RoutePhase.ORIGINAL, remaining.size(),
                                "sampling");
                    }
                    // 本轮所有路线的地形与路径规划完成后再提交生成，减少采样器争用和初始进度长时间停滞。

                    if (tierIndex == 0) {
                        await(level, RouteRefinementOps.refineInitialBatchAsync(
                                level, startupBounds, remaining, step));
                        InitialGenerationProgressTracker.setRoutePhaseOperation(
                        InitialGenerationProgressTracker.RoutePhase.ORIGINAL,
                        "planning");
                    }
                    // 道路生成前汇总未知节点的所有来路，统一预协商入口高度。

                    if (tierIndex == 0) {
                        RoadPlanningService.preplanUnknownEndpointHeights(level, remaining);
                    }
                    InitialGenerationProgressTracker.setRoutePhaseOperation(
                            tierIndex == 0
                                    ? InitialGenerationProgressTracker.RoutePhase.ORIGINAL
                                    : InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR,
                            "generating");
                    InitialGenerationProgressTracker.setCurrentSamplingStep(step);
                    BatchGenerationResult batch = submitAndCollectAtStep(level, remaining, step, tierIndex > 0,
                            tierIndex == 0 ? prewarmedRoutePositions : null);
                    generatedRoads.addAll(batch.roads());
                    List<StructureConnection> next = new ArrayList<>();
                    // 0.8.355：逐连接细粒度日志 + 断点。玩家跑 1024 区块时道路阶段以小时计，
                    // 需要能一眼看出「现在做到第几条、每条成没成、失败原因是什么」，
                    // 并且每条处理完立刻落盘，崩溃最多丢最后一条。
                    int processedInRound = 0;
                    for (StructureConnection task : remaining) {
                        GenResult result = batch.results().get(PlannedPathKey.of(task));
                        rememberProfileConflict(profileFailures, result);
                        processedInRound++;
                        String outcome;
                        if (result != null && result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                                && result.road() != null) {
                            boolean endpointOnlyGap = hasOnlyEndpointProtectedGaps(
                                    level, task, result.road());
                            if (!result.road().hasProtectedGap() || endpointOnlyGap) {
                                outcome = "COMPLETED" + (endpointOnlyGap ? "(endpoint-only gap)" : "");
                            } else {
                                outcome = "COMPLETED(protected gap, handed to local repair)";
                            }
                            if (result.road().hasProtectedGap() && !endpointOnlyGap) {
                                if (tierIndex == 0) {
                                    if (!ConfigService.get().planning().localRepairOnlyOnUnavoidable()) {
                                        // 配置允许直接保留保护缺口时跳过局部修复，重新启用配置后恢复修复交接。

                                        resolved.put(result.originalKey(), result);
                                        InitialGenerationProgressTracker.routePhaseRetained();
                                        InitialGenManager.LOGGER.info("【按配置保留保护缺口，不执行局部修复】 " + "RoadWeaver retained protected-gap route without "
                                                        + "local repair (localRepairOnlyOnUnavoidable=false) "
                                                        + "connection={}->{}",
                                                task.from(), task.to());
                                    } else {
                                        int gapRuns = protectedGapRuns(result.road());
                                        if (gapRuns < InitialGenManager.MIN_LOCAL_REPAIR_GAP_RUNS) {
                                            // 只有 1 个断口的短缺口不值得再跑一次 step=2 局部修复
                                            // （真机数据：这种路修完断口反而从 1 变 4/7）。
                                            resolved.put(result.originalKey(), result);
                                            InitialGenerationProgressTracker.routePhaseRetained();
                                            InitialGenManager.LOGGER.info("【保护缺口较小，保留路线并跳过局部修复】 " + "RoadWeaver kept small protected-gap route without local repair "
                                                            + "gapRuns={} connection={}->{}",
                                                    gapRuns, task.from(), task.to());
                                        } else {
                                            RoadPlanningService.rememberProtectedGapHints(level, task, result.road());
                                            RoadPlanningService.rebindGeneratedRouteForRetry(level, task, result.road(),
                                                    localRepairStep);
                                            protectedGapFallbacks.put(result.originalKey(), result);
                                            removeGeneratedRoad(generatedRoads, result.road());
                                            next.add(task);
                                            outcome = "PROTECTED_GAP(h" + gapRuns + " runs -> fine regenerate)";
                                            InitialGenerationProgressTracker.routePhaseRetained();
                                            InitialGenManager.LOGGER.info("【保护缺口路线已交给精细重算】 " + "RoadWeaver initial protected-gap route handed to fine regenerate connection={}->{}",
                                                    task.from(), task.to());
                                        }
                                    }
                                } else {
                                    resolved.put(result.originalKey(), result);
                                    outcome = "PROTECTED_GAP(retained after local repair)";
                                    InitialGenManager.LOGGER.info("【局部修复后仍有可用路线，保留保护缺口】 " + "RoadWeaver local repair retained usable protected-gap route connection={}->{}",
                                            task.from(), task.to());
                                }
                            } else {
                                if (endpointOnlyGap) {
                                    InitialGenManager.LOGGER.info("【仅端点存在保护缺口，保留原拓扑连接】 " + "RoadWeaver retained endpoint-only protected gap without topology replacement connection={}->{}",
                                            task.from(), task.to());
                                }
                                resolved.put(result.originalKey(), result);
                            }
                        } else {
                            next.add(task);
                            outcome = result == null ? "PENDING(no result)" : "PENDING(retry)";
                        }
                        // 每条连接一行：序号 / 端点 / 结果 / 累计进度。
                        InitialGenManager.LOGGER.info("【初始道路当前连接处理进度】 " + "RoadWeaver initial connection [{}/{}] step={} {} -> {} : {} (totalDone={} pending={})",
                                processedInRound, remaining.size(), step,
                                task.from(), task.to(), outcome,
                                resolved.size(), next.size());
                        // 每条都更新断点：崩溃最多丢“最后一条”。
                        InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION,
                                resolved.size(), roadTasks.size());
                    }
                    remaining = next;
                    InitialGenManager.done.set(resolved.size());
                    // 剩余路线仍在等待重试，尚不计为最终失败。
                    InitialGenManager.failed.set(0);
                    InitialGenerationProgressTracker.updateRetryStates(
                            tierIndex + 1 < tiers.size() ? remaining.size() : 0, 0);
                    InitialGenerationProgressTracker.updateConnections(
                            roadTasks.size(), 0, InitialGenManager.done.get(), 0);
                    InitialGenManager.LOGGER.info("【本轮初始道路请求和完成数量】 " + "RoadWeaver initial generation round: step={} requested={} completed={} remaining={}",
                            step, batch.results().size(), resolved.size(), remaining.size());
                }

                InitialGenerationProgressTracker.settleRoutePhase(
                        InitialGenerationProgressTracker.RoutePhase.ORIGINAL,
                        resolved.size(), 0, 0, remaining.size(),
                        remaining.isEmpty() ? "finished" : "handed_to_local");
                int waveClean = 0;
                int waveProtectedGap = 0;
                for (GenResult waveResult : resolved.values()) {
                    if (waveResult.road() == null) continue;
                    if (waveResult.road().hasProtectedGap()) waveProtectedGap++;
                    else waveClean++;
                }
                InitialGenManager.LOGGER.info("【初始道路波次结果与耗时】 " + "RoadWeaver initial route wave summary: step={} requested={} resolved={} clean={} "
                                + "protectedGap={} handedToLocalRepair={} filtered={} wallMs={}",
                        configuredStep, roadTasks.size(), resolved.size(), waveClean, waveProtectedGap,
                        remaining.size(), filteredRouteCount, elapsedMs(detailedGenerationStartedAt));

                // 已成路的这一批在内存里就能供借道挑选，先试接入再为失败线做精修。
                Map<PlannedPathKey, InitialNetworkAttachment.Candidate> attachments;
                try {
                    attachments = InitialNetworkAttachment.run(level, remaining, roadTasks, list, generatedRoads, resolved,
                            configuredStep, ConfigService.get().planning().attachToExistingRoadRadiusBlocks());
                } catch (ExecutionException failure) {
                    TaskFailures.rethrowIfCancelledOrFatal(failure);
                    if (failure.getCause() instanceof CancellationException cancelled) throw cancelled;
                    InitialGenManager.LOGGER.warn("【借道批次未完成，未解决连接继续局部规划】 [ROAD-ATTACH-FAILED]", failure.getCause());
                    attachments = Map.of();
                }
                // 借道尚待最终主路校验，原失败边继续保留局修和连通补救机会。

                // 首轮未解决路线先进入独立局修阶段，再考虑拓扑候补，阶段计数对应实际修复工作。

                if (!remaining.isEmpty() && tiers.size() == 1) {
                    int localInput = remaining.size();
                    int localResolvedBefore = resolved.size();
                    int[] localRetained = {0};
                    int[] localCompleted = {0};
                    Set<PlannedPathKey> buildingConflictRoutes = new HashSet<>();
                    for (StructureConnection task : remaining) {
                        PlannedPathKey key = PlannedPathKey.of(task);
                        if (protectedGapFallbacks.containsKey(key)
                                || RoadPlanningService.hasBuildingConflict(level, task, localRepairStep)) {
                            buildingConflictRoutes.add(key);
                        }
                    }
                    InitialGenerationProgressTracker.setRoutePhaseOperation(
                            InitialGenerationProgressTracker.RoutePhase.ORIGINAL, "finished");
                    InitialGenerationProgressTracker.beginRoutePhase(
                            InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR, remaining.size(),
                            "sampling");
                    InitialGenerationProgressTracker.updateRetryStates(remaining.size(), 0);
                    long localRepairWaveStartedAt = System.nanoTime();
                    InitialGenerationProgressTracker.setCurrentSamplingStep(localRepairStep);
                    // 0.8.318：把局部修复波次拆成"splice 阶段"与"整条重生成阶段"两段计时。
                    // 真机该波次 wallMs=224621，但 24 次 splice 本身只花 14s、统一预取 21s，
                    // 剩余约 190s 都在按 step=2 重生成被交接的路。纯观测。
                    long splicePhaseStartedAt = System.nanoTime();
                    await(level, RouteRefinementOps.refineInitialRoutesAsync(
                            level, remaining, configuredStep, localRepairStep, profileFailures));
                    long splicePhaseMs = elapsedMs(splicePhaseStartedAt);
                    InitialGenerationProgressTracker.setRoutePhaseOperation(
                            InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR, "planning");
                    InitialGenerationProgressTracker.enterStage(
                            InitialGenerationStage.ROAD_GENERATION,
                            "local_repair_step_" + localRepairStep);
                    InitialGenerationProgressTracker.setRoutePhaseOperation(
                            InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR, "generating");
                    long regenerateStartedAt = System.nanoTime();
                    // 0.8.325：局部 splice 没产出 rebound 路径的路，重生成必然立刻失败
                    // （旧代码会照排一次任务再在 worker 里拒收）。这里提交前就剔掉，
                    // 并把"剔了几条 / 实际重生成几条"写进拆分日志，省掉纯白跑的调度。
                    List<StructureConnection> regenerable = new ArrayList<>(remaining.size());
                    int skippedNoRebound = 0;
                    for (StructureConnection task : remaining) {
                        if (RoadGenerationService.hasLocalRepairReboundPath(level, task, localRepairStep)) {
                            regenerable.add(task);
                        } else {
                            skippedNoRebound++;
                            InitialGenManager.LOGGER.info("【缺少绑定路径，跳过局部修复重算】 " + "RoadWeaver local repair regenerate skipped: no rebound path "
                                            + "step={} connection={}->{}", localRepairStep, task.from(), task.to());
                        }
                    }
                    BatchGenerationResult batch = regenerable.isEmpty()
                            ? new BatchGenerationResult(Map.of(), List.of())
                            : submitAndCollectAtStep(level, regenerable, localRepairStep, true);
                    long regenerateMs = elapsedMs(regenerateStartedAt);
                    InitialGenManager.LOGGER.info("【局部修复拼接和重算耗时】 " + "RoadWeaver local repair step split: step={} routes={} regenerated={} "
                                    + "skippedNoRebound={} spliceMs={} regenerateMs={}",
                            localRepairStep, remaining.size(), regenerable.size(), skippedNoRebound,
                            splicePhaseMs, regenerateMs);
                    generatedRoads.addAll(batch.roads());
                    List<StructureConnection> next = new ArrayList<>();
                    int localProcessed = 0;
                    for (StructureConnection task : remaining) {
                        PlannedPathKey taskKey = PlannedPathKey.of(task);
                        GenResult result = batch.results().get(PlannedPathKey.of(task));
                        rememberProfileConflict(profileFailures, result);
                        localProcessed++;
                        String localOutcome;
                        if (result != null && result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                                && result.road() != null) {
                            localOutcome = result.road().hasProtectedGap()
                                    ? "COMPLETED(protected gap retained)" : "COMPLETED";
                        } else {
                            localOutcome = "PENDING(after local repair)";
                        }
                        if (result != null && result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                                && result.road() != null) {
                            if (result.road().hasProtectedGap()) {
                                // 局部修复得到带缺口的可用路线时，与首稿比较缺口数量，避免更细网格反而增加断口。

                                GenResult fallback = protectedGapFallbacks.get(taskKey);
                                GenResult chosen = result;
                                if (fallback != null && fallback.road() != null
                                        && leavesFewerGaps(fallback.road(), result.road())) {
                                    chosen = fallback;
                                    removeGeneratedRoad(generatedRoads, result.road());
                                    generatedRoads.add(fallback.road());
                                    InitialGenManager.LOGGER.info("【修复结果未更优，保留首轮保护缺口路线】 " + "RoadWeaver kept first-wave gap route over local repair result "
                                                    + "firstRuns={} firstBlocks={} repairedRuns={} repairedBlocks={} connection={}->{}",
                                            protectedGapRuns(fallback.road()),
                                            Math.round(protectedGapBlocks(fallback.road())),
                                            protectedGapRuns(result.road()),
                                            Math.round(protectedGapBlocks(result.road())),
                                            task.from(), task.to());
                                }
                                resolved.put(taskKey, chosen);
                                InitialGenerationProgressTracker.routePhaseRetained();
                                localRetained[0]++;
                                InitialGenManager.LOGGER.info("【建筑局部修复已得到可保留路线，停止候补替换】 " + "RoadWeaver local building repair succeeded with retained gap; candidate handoff skipped connection={}->{}",
                                        task.from(), task.to());
                            } else {
                                resolved.put(result.originalKey(), result);
                                localCompleted[0]++;
                            }
                        } else {
                            GenResult protectedFallback = protectedGapFallbacks.get(taskKey);
                            if (protectedFallback != null && protectedFallback.road() != null) {
                                // 建筑绕行失败时保留原路线及其明确缺口，按该分支的既定规则结束本次修复。

                                generatedRoads.add(protectedFallback.road());
                                resolved.put(taskKey, protectedFallback);
                                InitialGenerationProgressTracker.routePhaseRetained();
                                localRetained[0]++;
                                InitialGenManager.LOGGER.warn("【建筑局部修复失败，保留保护缺口并跳过候补】 " + "RoadWeaver building local repair failed; retained protected gap and skipped candidates connection={}->{} reason=see_previous_local_repair_diagnostics",
                                        task.from(), task.to());
                            } else if (!buildingConflictRoutes.contains(taskKey)) {
                                next.add(task);
                            } else {
                                InitialGenManager.LOGGER.error("【建筑局部修复失败且无可保留路线，跳过候补】 " + "RoadWeaver building local repair failed without retainable route; candidates skipped connection={}->{}",
                                        task.from(), task.to());
                                resolved.put(taskKey, new GenResult(taskKey, task,
                                        RoadGenerationService.InitialTaskResult.FAILED, null));
                            }
                        }
                        // 0.8.355：精细重算波次同样逐条打日志 + 落断点。
                        InitialGenManager.LOGGER.info("【精细重算连接处理进度】 " + "RoadWeaver fine regenerate connection [{}/{}] step={} {} -> {} : {} "
                                        + "(totalDone={} remaining={})",
                                localProcessed, remaining.size(), localRepairStep,
                                task.from(), task.to(), localOutcome,
                                resolved.size(), next.size());
                        InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION,
                                resolved.size(), roadTasks.size());
                    }
                    remaining = next;
                    InitialGenerationProgressTracker.setRoutePhaseOperation(
                            InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR,
                            "finished");
                    InitialGenManager.done.set(resolved.size());
                    InitialGenManager.failed.set(remaining.size());
                    InitialGenerationProgressTracker.updateRetryStates(0, 0);
                    InitialGenerationProgressTracker.updateConnections(
                            roadTasks.size(), 0, InitialGenManager.done.get(), 0);
                    InitialGenManager.LOGGER.info("【局部修复波次结束】 " + "RoadWeaver local repair wave finished: completed={} remaining={} wallMs={}",
                            resolved.size(), remaining.size(),
                            (System.nanoTime() - localRepairWaveStartedAt) / 1_000_000L);
                    InitialGenerationProgressTracker.settleRoutePhase(
                            InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR,
                            localCompleted[0],
                            remaining.size(), localRetained[0], 0,
                            "finished");
                }

                // 原边仍报告真实失败；只有能连接已确认分量的补边才另行提交终态验收。
                List<StructureConnection> supplementalConnections = InitialConnectivityRepair.run(
                        level, provider.getStructureConnections(level), remaining, resolved, profileFailures,
                        configuredStep, ConfigService.get().planning().planMaxEdgeLenBlocks(), generatedRoads);

                for (StructureConnection unresolved : remaining) {
                    PlannedPathKey key = PlannedPathKey.of(unresolved);
                    GenResult protectedFallback = protectedGapFallbacks.get(key);
                    if (protectedFallback != null) {
                        resolved.putIfAbsent(key, protectedFallback);
                        generatedRoads.add(protectedFallback.road());
                        InitialGenManager.LOGGER.warn("【局部修复耗尽，保留原保护缺口路线】 " + "RoadWeaver retained original protected-gap route after local repair exhausted connection={}->{}",
                                unresolved.from(), unresolved.to());
                    } else {
                        resolved.putIfAbsent(key,
                                new GenResult(key, unresolved,
                                        RoadGenerationService.InitialTaskResult.FAILED, null, profileFailures.get(key)));
                    }
                }
                InitialGenerationProgressTracker.updateRetryStates(0, 0);
                int terminalFailures = 0;
                for (GenResult result : resolved.values()) {
                    if (result.result() == RoadGenerationService.InitialTaskResult.FAILED) {
                        terminalFailures++;
                    }
                }
                InitialGenManager.done.set(Math.max(0, resolved.size() - terminalFailures));
                InitialGenManager.failed.set(terminalFailures);
                InitialGenerationProgressTracker.updateConnections(
                        roadTasks.size(), 0, InitialGenManager.done.get(), InitialGenManager.failed.get());
                BatchGenerationResult finalBatch = new BatchGenerationResult(
                        Map.copyOf(resolved), List.copyOf(generatedRoads));
                DetailedRoadGenerationStats.logSummary(System.nanoTime() - detailedGenerationStartedAt);
                PersistedBatch persisted = persistInitialRoadBatch(level, finalBatch, attachments.values());
                initialConstructionChunks = persisted.chunkKeys();
                batchUpdateConnectionStatus(provider, level, finalBatch.results(), persisted,
                        supplementalConnections, attachments);
                publishedJunctions = InitialNetworkAttachment.publishedJunctions(attachments.values(), persisted);
            }
            ensureInitialConnectionsTerminal(provider, level);
            // 规划完成后把全部影响区块加入延迟施工队列，已加载区块才能真正落块，隧道块也须保留后续补建入口。

            DeferredInitialRoadConstructionService.enqueue(level, initialConstructionChunks);
            // 世界进入以规划、拓扑协调、校验和持久化为界，实际区块加载及施工由Chunky和玩家加载驱动。

            InitialGenManager.LOGGER.info("【初始规划就绪，方块施工等待区块实际加载】 " + "RoadWeaver initial planning ready; physical construction deferred to Chunky/player-loaded chunks: chunks={}",
                    initialConstructionChunks.size());
            flushAndFinish(level, publishedJunctions);
        } catch (Throwable failure) {
            abort("blockUntilDone", failure);
            TaskFailures.rethrowIfCancelledOrFatal(failure);
        } finally {
            // 无任务或提前终止也结束这次交接，避免下一次开局拿到上一批路径。
            TerrainSamplingSessions.forLevel(level).clearInitialBand();
        }
    }

    /** 同一原路线有多次尝试，保留最早的实测拒绝；候补边不能覆盖它。 */
    private static void rememberProfileConflict(
            Map<PlannedPathKey, ProfileConflict> failures,
            GenResult result) {
        if (result != null && result.profileConflict() != null) {
            failures.putIfAbsent(result.originalKey(), result.profileConflict());
        }
    }
}
