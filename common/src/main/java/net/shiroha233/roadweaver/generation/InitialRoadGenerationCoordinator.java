/* 文件职责：协调开局道路的预热、生成、修复与最终发布。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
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
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.planning.ConflictWindowOps;
import net.shiroha233.roadweaver.planning.RoadPlanningService;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.util.TaskFailures;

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
                InitialPlanLifecycleOps.flushAndFinish(level, List.of());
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
            // 汇总持久数据复用情况，便于区分恢复已有成果和重新计算。
            InitialGenManager.logPersistedReuse(level, roadTasks.size());

            InitialGenerationProgressTracker.enterStage(InitialGenerationStage.ROAD_GENERATION, "generating_roads");
            InitialGenerationProgressTracker.updateRetryStates(0, 0);
            InitialGenerationProgressTracker.updateConnections(InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
            // 0.8.355：进入道路生成阶段即落一次断点，重启后能定位到该阶段。
            InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION, 0, roadTasks.size());
            InitialGenManager.LOGGER.info("【开始初始道路生成阶段，逐路记录检查点】 " + "RoadWeaver initial road generation phase starting: plannedRoutes={} (alreadyCompleted={} "
                            + "failed={} filtered={} protectedGap={}) - a checkpoint is written after every route "
                            + "for stage diagnostics; road data is committed after batch finalization.",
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

                var routes = new InitialRouteBatch(level, roadTasks, prewarmedRoutePositions);

                runOriginalWave(level, routes);

                InitialGenerationProgressTracker.settleRoutePhase(
                        InitialGenerationProgressTracker.RoutePhase.ORIGINAL,
                        routes.resolved.size(), 0, 0, routes.remaining.size(),
                        routes.remaining.isEmpty() ? "finished" : "handed_to_local");
                int waveClean = 0;
                int waveProtectedGap = 0;
                for (GenResult waveResult : routes.resolved.values()) {
                    if (waveResult.road() == null) continue;
                    if (waveResult.road().hasProtectedGap()) waveProtectedGap++;
                    else waveClean++;
                }
                InitialGenManager.LOGGER.info("【初始道路波次结果与耗时】 " + "RoadWeaver initial route wave summary: step={} requested={} resolved={} clean={} "
                                + "protectedGap={} handedToLocalRepair={} filtered={} wallMs={}",
                        routes.configuredStep, routes.tasks.size(), routes.resolved.size(), waveClean, waveProtectedGap,
                        routes.remaining.size(), filteredRouteCount, InitialRoutePersistOps.elapsedMs(detailedGenerationStartedAt));

                // 已成路的这一批在内存里就能供借道挑选，先试接入再为失败线做精修。
                Map<PlannedPathKey, InitialNetworkAttachment.Candidate> attachments;
                try {
                    attachments = InitialNetworkAttachment.run(level, routes.remaining, routes.tasks, list, routes.generatedRoads, routes.resolved,
                            routes.configuredStep, ConfigService.get().planning().attachToExistingRoadRadiusBlocks());
                } catch (ExecutionException failure) {
                    TaskFailures.rethrowIfCancelledOrFatal(failure);
                    if (failure.getCause() instanceof CancellationException cancelled) throw cancelled;
                    InitialGenManager.LOGGER.warn("【借道批次未完成，未解决连接继续局部规划】 [ROAD-ATTACH-FAILED]", failure.getCause());
                    attachments = Map.of();
                }
                // 借道尚待最终主路校验，原失败边继续保留局修和连通补救机会。

                // 首轮未解决路线先进入独立局修阶段，再考虑拓扑候补，阶段计数对应实际修复工作。

                if (!routes.remaining.isEmpty() && routes.tiers.size() == 1) {
                    runLocalRepairWave(level, routes);
                }

                // 原边仍报告真实失败；只有能连接已确认分量的补边才另行提交终态验收。
                List<StructureConnection> supplementalConnections = InitialConnectivityRepair.run(
                        level, provider.getStructureConnections(level), routes.remaining, routes.resolved, routes.profileFailures,
                        routes.configuredStep, ConfigService.get().planning().planMaxEdgeLenBlocks(), routes.generatedRoads);

                for (StructureConnection unresolved : routes.remaining) {
                    PlannedPathKey key = PlannedPathKey.of(unresolved);
                    GenResult protectedFallback = routes.protectedGapFallbacks.get(key);
                    if (protectedFallback != null) {
                        routes.resolved.putIfAbsent(key, protectedFallback);
                        routes.generatedRoads.add(protectedFallback.road());
                        InitialGenManager.LOGGER.warn("【局部修复耗尽，保留原保护缺口路线】 " + "RoadWeaver retained original protected-gap route after local repair exhausted connection={}->{}",
                                unresolved.from(), unresolved.to());
                    } else {
                        routes.resolved.putIfAbsent(key,
                                new GenResult(key, unresolved,
                                        RoadGenerationService.InitialTaskResult.FAILED, null, routes.profileFailures.get(key)));
                    }
                }
                InitialGenerationProgressTracker.updateRetryStates(0, 0);
                int terminalFailures = 0;
                for (GenResult result : routes.resolved.values()) {
                    if (result.result() == RoadGenerationService.InitialTaskResult.FAILED) {
                        terminalFailures++;
                    }
                }
                InitialGenManager.done.set(Math.max(0, routes.resolved.size() - terminalFailures));
                InitialGenManager.failed.set(terminalFailures);
                InitialGenerationProgressTracker.updateConnections(
                        routes.tasks.size(), 0, InitialGenManager.done.get(), InitialGenManager.failed.get());
                BatchGenerationResult finalBatch = new BatchGenerationResult(
                        Map.copyOf(routes.resolved), List.copyOf(routes.generatedRoads));
                DetailedRoadGenerationStats.logSummary(System.nanoTime() - detailedGenerationStartedAt);
                PersistedBatch persisted = InitialRoutePersistOps.persistInitialRoadBatch(level, finalBatch, attachments.values());
                initialConstructionChunks = persisted.chunkKeys();
                InitialPlanLifecycleOps.batchUpdateConnectionStatus(provider, level, finalBatch.results(), persisted,
                        supplementalConnections, attachments);
                publishedJunctions = InitialNetworkAttachment.publishedJunctions(attachments.values(), persisted);
            }
            InitialPlanLifecycleOps.ensureInitialConnectionsTerminal(provider, level);
            // 规划完成后把全部影响区块加入延迟施工队列，已加载区块才能真正落块，隧道块也须保留后续补建入口。

            DeferredInitialRoadConstructionService.enqueue(level, initialConstructionChunks);
            // 世界进入以规划、拓扑协调、校验和持久化为界，实际区块加载及施工由Chunky和玩家加载驱动。

            InitialGenManager.LOGGER.info("【初始规划就绪，方块施工等待区块实际加载】 " + "RoadWeaver initial planning ready; physical construction deferred to Chunky/player-loaded chunks: chunks={}",
                    initialConstructionChunks.size());
            InitialPlanLifecycleOps.flushAndFinish(level, publishedJunctions);
        } catch (Throwable failure) {
            InitialPlanLifecycleOps.abort("blockUntilDone", failure);
            TaskFailures.rethrowIfCancelledOrFatal(failure);
        } finally {
            // 无任务或提前终止也结束这次交接，避免下一次开局拿到上一批路径。
            TerrainSamplingSessions.forLevel(level).clearInitialBand();
        }
    }

    /** 首轮精修和生成只合入本批内存结果，保留失败边进入局修的资格。 */
    private static void runOriginalWave(ServerLevel level, InitialRouteBatch routes) throws Exception {
        for (int tierIndex = 0; tierIndex < routes.tiers.size() && !routes.remaining.isEmpty(); tierIndex++) {
            int step = routes.tiers.get(tierIndex);
            // 启动局部精度重试前先发布阶段状态，避免两波之间看起来没有工作。

            // 初始精度只有一档，局部修复在后面的独立波次执行。

            InitialGenerationProgressTracker.updateRetryStates(
                    tierIndex == 0 ? 0 : routes.remaining.size(), 0);
            if (tierIndex == 0) {
                InitialGenerationProgressTracker.beginRoutePhase(
                        InitialGenerationProgressTracker.RoutePhase.ORIGINAL, routes.remaining.size(),
                        "sampling");
            }
            // 本轮所有路线的地形与路径规划完成后再提交生成，减少采样器争用和初始进度长时间停滞。

            if (tierIndex == 0) {
                InitialPlanLifecycleOps.await(level, RouteRefinementOps.refineInitialBatchAsync(
                        level, routes.bounds, routes.remaining, step));
                InitialGenerationProgressTracker.setRoutePhaseOperation(
                InitialGenerationProgressTracker.RoutePhase.ORIGINAL,
                "planning");
            }
            // 道路生成前汇总未知节点的所有来路，统一预协商入口高度。

            if (tierIndex == 0) {
                RoadPlanningService.preplanUnknownEndpointHeights(level, routes.remaining);
            }
            InitialGenerationProgressTracker.setRoutePhaseOperation(
                    tierIndex == 0
                            ? InitialGenerationProgressTracker.RoutePhase.ORIGINAL
                            : InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR,
                    "generating");
            InitialGenerationProgressTracker.setCurrentSamplingStep(step);
            BatchGenerationResult batch = InitialRouteSubmitOps.submitAndCollectAtStep(level, routes.remaining, step, tierIndex > 0,
                    tierIndex == 0 ? routes.prewarmedPositions : null);
            routes.generatedRoads.addAll(batch.roads());
            List<StructureConnection> next = new ArrayList<>();
            // 逐连接记录结果与进度检查点，道路数据在本批终验后统一持久化。
            int processedInRound = 0;
            for (StructureConnection task : routes.remaining) {
                GenResult result = batch.results().get(PlannedPathKey.of(task));
                rememberProfileConflict(routes.profileFailures, result);
                processedInRound++;
                String outcome;
                if (result != null && result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                        && result.road() != null) {
                    boolean endpointOnlyGap = ProtectedGapEvaluator.hasOnlyEndpointProtectedGaps(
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

                                routes.resolved.put(result.originalKey(), result);
                                InitialGenerationProgressTracker.routePhaseRetained();
                                InitialGenManager.LOGGER.info("【按配置保留保护缺口，不执行局部修复】 " + "RoadWeaver retained protected-gap route without "
                                                + "local repair (localRepairOnlyOnUnavoidable=false) "
                                                + "connection={}->{}",
                                        task.from(), task.to());
                            } else {
                                int gapRuns = InitialRoutePersistOps.protectedGapRuns(result.road());
                                if (gapRuns < InitialGenManager.MIN_LOCAL_REPAIR_GAP_RUNS) {
                                    // 只有 1 个断口的短缺口不值得再跑一次 step=2 局部修复
                                    // （真机数据：这种路修完断口反而从 1 变 4/7）。
                                    routes.resolved.put(result.originalKey(), result);
                                    InitialGenerationProgressTracker.routePhaseRetained();
                                    InitialGenManager.LOGGER.info("【保护缺口较小，保留路线并跳过局部修复】 " + "RoadWeaver kept small protected-gap route without local repair "
                                                    + "gapRuns={} connection={}->{}",
                                            gapRuns, task.from(), task.to());
                                } else {
                                    RoadPlanningService.rememberProtectedGapHints(level, task, result.road());
                                    RoadPlanningService.rebindGeneratedRouteForRetry(level, task, result.road(),
                                            routes.localRepairStep);
                                    routes.protectedGapFallbacks.put(result.originalKey(), result);
                                    InitialPlanLifecycleOps.removeGeneratedRoad(routes.generatedRoads, result.road());
                                    next.add(task);
                                    outcome = "PROTECTED_GAP(h" + gapRuns + " runs -> fine regenerate)";
                                    InitialGenerationProgressTracker.routePhaseRetained();
                                    InitialGenManager.LOGGER.info("【保护缺口路线已交给精细重算】 " + "RoadWeaver initial protected-gap route handed to fine regenerate connection={}->{}",
                                            task.from(), task.to());
                                }
                            }
                        } else {
                            routes.resolved.put(result.originalKey(), result);
                            outcome = "PROTECTED_GAP(retained after local repair)";
                            InitialGenManager.LOGGER.info("【局部修复后仍有可用路线，保留保护缺口】 " + "RoadWeaver local repair retained usable protected-gap route connection={}->{}",
                                    task.from(), task.to());
                        }
                    } else {
                        if (endpointOnlyGap) {
                            InitialGenManager.LOGGER.info("【仅端点存在保护缺口，保留原拓扑连接】 " + "RoadWeaver retained endpoint-only protected gap without topology replacement connection={}->{}",
                                    task.from(), task.to());
                        }
                        routes.resolved.put(result.originalKey(), result);
                    }
                } else {
                    next.add(task);
                    outcome = result == null ? "PENDING(no result)" : "PENDING(retry)";
                }
                // 每条连接一行：序号 / 端点 / 结果 / 累计进度。
                InitialGenManager.LOGGER.info("【初始道路当前连接处理进度】 " + "RoadWeaver initial connection [{}/{}] step={} {} -> {} : {} (totalDone={} pending={})",
                        processedInRound, routes.remaining.size(), step,
                        task.from(), task.to(), outcome,
                        routes.resolved.size(), next.size());
                // 更新定稿进度检查点，实际道路仍在批次终验后统一落盘。
                InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION,
                        routes.resolved.size(), routes.tasks.size());
            }
            routes.remaining = next;
            InitialGenManager.done.set(routes.resolved.size());
            // 剩余路线仍在等待重试，尚不计为最终失败。
            InitialGenManager.failed.set(0);
            InitialGenerationProgressTracker.updateRetryStates(
                    tierIndex + 1 < routes.tiers.size() ? routes.remaining.size() : 0, 0);
            InitialGenerationProgressTracker.updateConnections(
                    routes.tasks.size(), 0, InitialGenManager.done.get(), 0);
            InitialGenManager.LOGGER.info("【本轮初始道路请求和完成数量】 " + "RoadWeaver initial generation round: step={} requested={} completed={} remaining={}",
                    step, batch.results().size(), routes.resolved.size(), routes.remaining.size());
        }
    }

    /** 对首轮未解决的边先做局部拼接，再重生成有实际绑定草稿的路线。 */
    private static void runLocalRepairWave(ServerLevel level, InitialRouteBatch routes) throws Exception {
        int localRetained = 0;
        int localCompleted = 0;
        Set<PlannedPathKey> buildingConflictRoutes = new HashSet<>();
        for (StructureConnection task : routes.remaining) {
            PlannedPathKey key = PlannedPathKey.of(task);
            if (routes.protectedGapFallbacks.containsKey(key)
                    || RoadPlanningService.hasBuildingConflict(level, task, routes.localRepairStep)) {
                buildingConflictRoutes.add(key);
            }
        }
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
        long regenerateStartedAt = System.nanoTime();
        // 0.8.325：局部 splice 没产出 rebound 路径的路，重生成必然立刻失败
        // （旧代码会照排一次任务再在 worker 里拒收）。这里提交前就剔掉，
        // 并把"剔了几条 / 实际重生成几条"写进拆分日志，省掉纯白跑的调度。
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
        routes.generatedRoads.addAll(batch.roads());
        List<StructureConnection> next = new ArrayList<>();
        int localProcessed = 0;
        for (StructureConnection task : routes.remaining) {
            PlannedPathKey taskKey = PlannedPathKey.of(task);
            GenResult result = batch.results().get(PlannedPathKey.of(task));
            rememberProfileConflict(routes.profileFailures, result);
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

                    GenResult fallback = routes.protectedGapFallbacks.get(taskKey);
                    GenResult chosen = result;
                    if (fallback != null && fallback.road() != null
                            && InitialRoutePersistOps.leavesFewerGaps(fallback.road(), result.road())) {
                        chosen = fallback;
                        InitialPlanLifecycleOps.removeGeneratedRoad(routes.generatedRoads, result.road());
                        routes.generatedRoads.add(fallback.road());
                        InitialGenManager.LOGGER.info("【修复结果未更优，保留首轮保护缺口路线】 " + "RoadWeaver kept first-wave gap route over local repair result "
                                        + "firstRuns={} firstBlocks={} repairedRuns={} repairedBlocks={} connection={}->{}",
                                InitialRoutePersistOps.protectedGapRuns(fallback.road()),
                                Math.round(InitialRoutePersistOps.protectedGapBlocks(fallback.road())),
                                InitialRoutePersistOps.protectedGapRuns(result.road()),
                                Math.round(InitialRoutePersistOps.protectedGapBlocks(result.road())),
                                task.from(), task.to());
                    }
                    routes.resolved.put(taskKey, chosen);
                    InitialGenerationProgressTracker.routePhaseRetained();
                    localRetained++;
                    InitialGenManager.LOGGER.info("【建筑局部修复已得到可保留路线，停止候补替换】 " + "RoadWeaver local building repair succeeded with retained gap; candidate handoff skipped connection={}->{}",
                            task.from(), task.to());
                } else {
                    routes.resolved.put(result.originalKey(), result);
                    localCompleted++;
                }
            } else {
                GenResult protectedFallback = routes.protectedGapFallbacks.get(taskKey);
                if (protectedFallback != null && protectedFallback.road() != null) {
                    // 建筑绕行失败时保留原路线及其明确缺口，按该分支的既定规则结束本次修复。

                    routes.generatedRoads.add(protectedFallback.road());
                    routes.resolved.put(taskKey, protectedFallback);
                    InitialGenerationProgressTracker.routePhaseRetained();
                    localRetained++;
                    InitialGenManager.LOGGER.warn("【建筑局部修复失败，保留保护缺口并跳过候补】 " + "RoadWeaver building local repair failed; retained protected gap and skipped candidates connection={}->{} reason=see_previous_local_repair_diagnostics",
                            task.from(), task.to());
                } else if (!buildingConflictRoutes.contains(taskKey)) {
                    next.add(task);
                } else {
                    InitialGenManager.LOGGER.error("【建筑局部修复失败且无可保留路线，跳过候补】 " + "RoadWeaver building local repair failed without retainable route; candidates skipped connection={}->{}",
                            task.from(), task.to());
                    routes.resolved.putIfAbsent(taskKey, new GenResult(taskKey, task,
                            RoadGenerationService.InitialTaskResult.FAILED, null));
                }
            }
            // 0.8.355：精细重算波次同样逐条打日志 + 落断点。
            InitialGenManager.LOGGER.info("【精细重算连接处理进度】 " + "RoadWeaver fine regenerate connection [{}/{}] step={} {} -> {} : {} "
                            + "(totalDone={} remaining={})",
                    localProcessed, routes.remaining.size(), routes.localRepairStep,
                    task.from(), task.to(), localOutcome,
                    routes.resolved.size(), next.size());
            InitialGenManager.recordCheckpoint(level, InitialGenerationStage.ROAD_GENERATION,
                    routes.resolved.size(), routes.tasks.size());
        }
        routes.remaining = next;
        InitialGenerationProgressTracker.setRoutePhaseOperation(
                InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR,
                "finished");
        InitialGenManager.done.set(routes.resolved.size());
        InitialGenManager.failed.set(routes.remaining.size());
        InitialGenerationProgressTracker.updateRetryStates(0, 0);
        InitialGenerationProgressTracker.updateConnections(
                routes.tasks.size(), 0, InitialGenManager.done.get(), 0);
        InitialGenManager.LOGGER.info("【局部修复波次结束】 " + "RoadWeaver local repair wave finished: completed={} remaining={} wallMs={}",
                routes.resolved.size(), routes.remaining.size(),
                (System.nanoTime() - localRepairWaveStartedAt) / 1_000_000L);
        InitialGenerationProgressTracker.settleRoutePhase(
                InitialGenerationProgressTracker.RoutePhase.LOCAL_REPAIR,
                localCompleted,
                routes.remaining.size(), localRetained, 0,
                "finished");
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
