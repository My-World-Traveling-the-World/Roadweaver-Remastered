/* 文件职责：运行期道路调度、单次生成与主线程结果发布。 */
package net.shiroha233.roadweaver.generation;
import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.PathFeatureConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.generation.RoadGenerationService.GenerationAttempt;
import net.shiroha233.roadweaver.generation.RoadGenerationService.GenerationOutcome;
import net.shiroha233.roadweaver.generation.RoadGenerationService.RunningTask;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.pathlogic.core.Road;
import net.shiroha233.roadweaver.pathlogic.junction.RoadPavementConnectivity;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.ExistingRoadAttachment;
import net.shiroha233.roadweaver.planning.ExistingRoadEndpointReuse;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.route.PlayerRoutePriority;

/** 按运行期预算生成道路并尝试候补，将实际结果交回服务端更新连接状态。 */
public final class RoadTaskExecutor {
    public static void tick(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension()) || RoadLifecycle.isStopping()) return;
        boolean paused = RoadGenerationService.runtimePausedForDimension
                || !RoadGenerationService.runtimeGenerationEnabled(level);
        // 主世界无人或道路总开关关闭时撤销在途票据，保留队列和草稿。
        try {
            net.shiroha233.roadweaver.route.RouteChunkPreloader.drainPending(level, paused);
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            RoadGenerationService.LOGGER.warn("RoadWeaver 手绘预加载异常（不影响施工调度）", failure);
        }
        if (paused) {
            PlayerRoutePriority.setActiveCount(level, 0);
            return;
        }
        RoadGenerationService.CURRENT_TICK++;
        if (RoadGenerationService.PLANNED_PATH_PREWARM_STARTED.compareAndSet(false, true)) {
            RoadGenerationService.submitPlannedPathPrewarm(level);
        }

        boolean exemptPause = updatePlayerRoutePriority(level);

        if (RuntimeLoadPolicy.pauseScheduling() && !exemptPause) {
            return;
        }
        RoadGenerationService.ALL_RUNNING.removeIf(f -> f == null || f.isDone() || f.isCancelled());

        // 手绘豁免生效时使用优先预算，其余任务服从运行期资源建议。
        int sharedLimit = exemptPause
                ? RoadGenerationService.playerRoutePriorityLimit()
                : RoadGenerationService.runtimeGenerationLimit();
        int limit = exemptPause ? sharedLimit
                : Math.min(sharedLimit, Math.max(1, RuntimeLoadPolicy.recommendedRoadWorkerThreads()));
        AtomicInteger cnt = RoadGenerationService.RUNNING_COUNT;
        // 工作槽已满时只处理到期的输入恢复，避免每刻重复遍历整批待建路线。
        if (cnt.get() >= limit) {
            RuntimeConnectionUpdates.reactivateMissingInput(level);
            return;
        }
        RoadQueueOps.refreshQueue(level);
        ConcurrentLinkedQueue<StructureConnection> q = RoadGenerationService.QUEUE;
        if (q.isEmpty()) return;

        List<ServerPlayer> players = RoadGenerationService.getCachedPlayers(level);
        if (players == null) return;

        while (cnt.get() < limit) {
            if (q.isEmpty()) break;
            var permit = RoadGenerationService.tryAcquireRuntimeSlot(sharedLimit);
            if (permit == null) break;

            boolean submitted = false;
            try {
                StructureConnection conn = RoadQueueOps.pollNearest(q, players, level);
                if (conn == null) {
                    continue;
                }
                if (RoadPlanningReadinessIndex.shouldReserveForCoordinator(level, conn)
                        || IdleRoadGenerationService.isManagedByIdle(level, conn)
                        || IdleRoadGenerationService.shouldReserveForIdle(level, conn)
                        || conn.status() != ConnectionStatus.PLANNED) {
                    RoadGenerationService.PROCESSED.remove(PlannedPathKey.of(conn));
                    continue;
                }

                submitted = true;
                submitGeneration(level, conn, permit);
            } finally {
                if (!submitted) permit.close();
            }
        }
    }

    /** 更新手绘活动数和计时，返回当前暂停原因是否允许手绘优先派发。 */
    private static boolean updatePlayerRoutePriority(ServerLevel level) {
        // 从连接表计数手绘任务，排队暂停时也能确定是否启用优先预算。
        int playerRoutePending = RoadGenerationService.countPendingPlayerRouteConnections(level);
        PlayerRoutePriority.setActiveCount(level, playerRoutePending);
        final boolean playerRoutePriority = playerRoutePending > 0;
        // 配置时限到达后恢复普通调度规则；配置0表示持续优先到任务结算。
        final boolean overLimit = playerRoutePriority
                && PlayerRoutePriority.isOverHardLimit(level);
        if (overLimit) {
            PlayerRoutePriority.warnIfOverLimitOnce(level, playerRoutePending);
        }

        if (playerRoutePriority && !overLimit) {
            PlayerRoutePriority.notePriorityStart(level, null, playerRoutePending);
            // 持续优先时限频记录等待时间，便于定位尚未结算的连接。
            PlayerRoutePriority.warnIfLongRunning(level, playerRoutePending);
        } else if (!playerRoutePriority) {
            // 活动连接归零时结束本轮优先计时。
            PlayerRoutePriority.notePriorityEnd(level, null);
        }

        return playerRoutePriority && !overLimit && RoadQueueOps.isPauseExemptForPlayerRoute();
    }

    /** 已取得共享许可后登记生成任务，提交失败恢复待建状态，完成或取消统一释放登记。 */
    private static void submitGeneration(ServerLevel level, StructureConnection task, RuntimeGenerationBudget.Permit permit) {
        final PlannedPathKey taskKey = PlannedPathKey.of(task);
        final RunningTask runningTask = new RunningTask(permit);
        long epoch = ThreadPoolManager.currentEpoch();

        try {
            if (!RuntimeConnectionUpdates.status(level, task, ConnectionStatus.GENERATING, ConnectionStatus.PLANNED)) {
                RoadGenerationService.finishRunningTask(taskKey, runningTask);
                RoadGenerationService.PROCESSED.remove(PlannedPathKey.of(task));
                return;
            }
            var settings = ConfigService.captureRouteSettings();
            var future = ThreadPoolManager.runAsync(ThreadPoolManager.TaskRole.GENERATION, () -> {
                try (var ignored = ConfigService.useRouteSettings(settings)) {
                    safeGenerate(level, task, epoch);
                }
            });
            RoadGenerationService.registerRunningTask(taskKey, runningTask, future);
            if (ConnectionDeletionService.shouldAbort(level, task)) {
                future.cancel(true);
            }
        } catch (Throwable submitFailure) {
            RoadGenerationService.finishRunningTask(taskKey, runningTask);
            RoadGenerationService.PROCESSED.remove(PlannedPathKey.of(task));
            RuntimeConnectionUpdates.status(level, task, ConnectionStatus.PLANNED, ConnectionStatus.GENERATING);
            throw submitFailure;
        }
    }

    public static GenerationAttempt tryAttachAndRegenerate(ServerLevel level, StructureConnection conn,
                                                            boolean persistImmediately) {
        if (level == null || conn == null || conn.from() == null || conn.to() == null) return null;
        if (!InitialNetworkAttachment.allowsAutomaticReplacement(level, conn)) return null;
        int radius = ConfigService.routeSettings().planning().attachToExistingRoadRadiusBlocks();
        if (radius <= 0) return null;
        StructureConnection attached;
        try {
            attached = ExistingRoadAttachment.find(level, conn, radius);
        } catch (RuntimeException couldNotAttach) {
            TaskFailures.rethrowIfCancelledOrFatal(couldNotAttach);
            RoadGenerationService.LOGGER.debug("【既有道路挂接查询失败】 " + "RoadWeaver attachment lookup failed", couldNotAttach);
            return null;
        }
        if (attached == null || !InitialNetworkAttachment.allowsAutomaticReplacement(level, attached)) return null;
        // 接点已经选定，再做一次端点复用可能把唯一保留的原端点也换掉。
        GenerationAttempt retry = new GenerationAttempt(attached, generateReplacement(level, conn, attached, persistImmediately));
        if (!retry.outcome().success()) {
            RoadGenerationService.LOGGER.info("【挂接既有道路后的重试仍失败】 " + "RoadWeaver attachment retry also failed: {} -> {} (original {} -> {})",
                    attached.from(), attached.to(), conn.from(), conn.to());
            return null;
        }
        RoadGenerationService.LOGGER.info("【已挂接既有道路并生成连接】 " + "RoadWeaver attached to existing road and generated: {} -> {} (original {} -> {}, stations={})",
                attached.from(), attached.to(), conn.from(), conn.to(),
                retry.outcome().road() == null ? -1 : retry.outcome().road().roadSegmentList().size());
        return retry;
    }

    public static GenerationAttempt generateConfiguredAttempt(
            ServerLevel level, StructureConnection connection, boolean persistImmediately) {
        try (ConnectionDeletionService.TaskScope ignored = ConnectionDeletionService.beginTask(level, connection);
             var settings = ConfigService.useRouteSettings(ConfigService.captureRouteSettings());
             var recovery = ConnectionRecoveryBudget.begin()) {
            if (ConnectionDeletionService.shouldAbort(level, connection)) {
                return new GenerationAttempt(connection, GenerationOutcome.failed());
            }
            int configuredStep = ConfigService.routeSettings().pathfindingCost().effectivePathGridStep();
            boolean playerRoute = net.shiroha233.roadweaver.route.RouteBuildRegistry.isPlayerRoute(level, connection);
            // 手绘沿玩家预置路径施工，只有自动道路查询可替代端点。
            StructureConnection endpointReuse = !InitialNetworkAttachment.allowsAutomaticReplacement(level, connection)
                    ? null : ExistingRoadEndpointReuse.findCandidate(level, connection);

            if (endpointReuse != null && InitialNetworkAttachment.allowsAutomaticReplacement(level, endpointReuse)) {
                RoadGenerationService.LOGGER.info("【生成前尝试复用既有道路端点】 " + "RoadWeaver trying existing-road endpoint reuse before original generation: "
                                + "{} -> {} replaced by {} -> {}",
                        connection.from(), connection.to(), endpointReuse.from(), endpointReuse.to());
                GenerationOutcome reused = generateReplacement(level, connection, endpointReuse, persistImmediately);
                if (reused.success()) {
                    PlannedPathCache.discard(level, connection);
                    RoadGenerationService.LOGGER.info("【已接受既有道路端点复用】 " + "RoadWeaver accepted existing-road endpoint reuse: {} -> {} replaced by {} -> {}",
                            connection.from(), connection.to(), endpointReuse.from(), endpointReuse.to());
                    return new GenerationAttempt(endpointReuse, reused);
                }
                PlannedPathCache.discard(level, endpointReuse);
                WorldgenAvoidance.discardPlanningSnapshot(level, endpointReuse);
                RoadGenerationService.LOGGER.warn("【既有道路端点复用失败，保留原连接】 " + "RoadWeaver existing-road endpoint reuse failed; retaining original connection: "
                                + "{} -> {}",
                        connection.from(), connection.to());
            }
            GenerationOutcome primary = generateTaskInternal(level, connection, persistImmediately, configuredStep);
            if (primary.success() || ConnectionDeletionService.shouldAbort(level, connection)) {
                return new GenerationAttempt(connection, primary);
            }
            // 手绘失败保留玩家草稿，供之后重新提交施工。
            if (playerRoute) {
                RoadGenerationService.LOGGER.warn("【手绘路线失败，保留玩家路径且不转用旧寻路】 " + "RoadWeaver player-drawn route failed at step={}; "
                                + "keeping player path instead of falling back to A*: {} -> {}",
                        configuredStep, connection.from(), connection.to());
                return new GenerationAttempt(connection, primary);
            }
            PlannedPathCache.discard(level, connection);
            WorldgenAvoidance.discardPlanningSnapshot(level, connection);

            RoadGenerationService.LOGGER.warn("【原连接在配置精度下失败，保留当前结果】 connection={}->{} step={}",
                    connection.from(), connection.to(), configuredStep);
            return new GenerationAttempt(connection, primary);
        }
    }

    /** 同端点重算直接验收成路，旧缺口不退回待建态。验收通过才允许存储层替换自动路。 */
    static CompletableFuture<Boolean> repairCorridorGap(ServerLevel level, StructureConnection gap,
            long epoch, BooleanSupplier current) {
        var request = new StructureConnection(gap.from(), gap.to());
        BooleanSupplier eligible = () -> ThreadPoolManager.isEpoch(epoch) && current.getAsBoolean()
                && InitialNetworkAttachment.allowsAutomaticReplacement(level, gap);
        return ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.COORDINATOR, () -> {
            try (var ignored = ConnectionDeletionService.beginTask(level, request)) {
                if (gap.status() != ConnectionStatus.PROTECTED_GAP || !eligible.getAsBoolean())
                    return GenerationOutcome.failed();
                int step = ConfigService.routeSettings().pathfindingCost().effectivePathGridStep();
                return generateTaskInternal(level, request, true, step, road -> !road.hasProtectedGap()
                        && reachesOriginalEndpoints(level, request, road, List.of()) && eligible.getAsBoolean());
            } finally {
                if (ThreadPoolManager.isEpoch(epoch)) RoadGenerationService.discardPlannedPath(level, request);
            }
        }).thenApplyAsync(result -> {
            if (!result.success() || result.road() == null || !ThreadPoolManager.isEpoch(epoch)) return false;
            RoadShardStorage.acceptJunction(level, result.road());
            if (!RuntimeConnectionUpdates.status(level, gap, ConnectionStatus.COMPLETED, ConnectionStatus.PROTECTED_GAP))
                return false;
            RoadGenerationService.reconcileSavedRoadsAndBackfill(level, new GenerationAttempt(request, result), epoch);
            return true;
        }, level.getServer());
    }

    /** 端点复用与失败挂接都须兑现原请求；尚未落盘的相邻草稿不能替代被换掉的一端。 */
    private static GenerationOutcome generateReplacement(ServerLevel level, StructureConnection original,
            StructureConnection replacement, boolean persistImmediately) {
        int step = ConfigService.routeSettings().pathfindingCost().effectivePathGridStep();
        return generateTaskInternal(level, replacement, persistImmediately, step, road -> {
            var automatic = InitialNetworkAttachment.automaticEdges(level);
            return automatic.test(original) && automatic.test(replacement) && reachesOriginalEndpoints(level, original, road);
        });
    }

    static boolean reachesOriginalEndpoints(ServerLevel level, StructureConnection original, RoadData candidate) {
        if (candidate == null || candidate.hasProtectedGap()) return false;
        var from = original.from();
        var to = original.to();
        int radius = ConfigService.routeSettings().planning().attachToExistingRoadRadiusBlocks();
        var nearby = RoadShardStorage.queryRect(level,
                Math.min(from.getX(), to.getX()) - radius, Math.min(from.getZ(), to.getZ()) - radius,
                Math.max(from.getX(), to.getX()) + radius, Math.max(from.getZ(), to.getZ()) + radius)
                .stream().filter(road -> !InitialNetworkAttachment.suppressed(level, road)).toList();
        return reachesOriginalEndpoints(level, original, candidate, nearby);
    }

    /** 开局终验只使用已选主路，防止本批稍后撤销的直达稿替支路证明可达。 */
    static boolean reachesOriginalEndpoints(ServerLevel level, StructureConnection original,
            RoadData candidate, List<RoadData> nearby) {
        var spawn = level.getSharedSpawnPos();
        var pavement = new RoadPavementConnectivity();
        pavement.add(candidate);
        for (var road : nearby) pavement.add(road);
        var starts = entrances(level, original.from(), spawn, candidate, nearby);
        var ends = entrances(level, original.to(), spawn, candidate, nearby);
        for (var start : starts) {
            for (var end : ends) if (pavement.connects(start, end)) return true;
        }
        return false;
    }

    /** 出生点核对实际标高。村庄按村界裁线，只有归属该村的实际入口可代替中心坐标。 */
    private static List<BlockPos> entrances(ServerLevel level, BlockPos endpoint, BlockPos spawn,
            RoadData candidate, List<RoadData> nearby) {
        if (spawn != null && endpoint.atY(0).equals(spawn.atY(0))) return List.of(spawn);
        int x = endpoint.getX(), z = endpoint.getZ();
        if (StructureFileStorage.queryRect(level, x, z, x, z).stream()
                .noneMatch(info -> StructureInfo.isVillageId(info.structureId()))) return List.of(endpoint);
        var entries = new java.util.ArrayList<BlockPos>();
        entries.add(endpoint);
        for (var road : candidate.containsOwner(PlanningUtils.pos2dKey(endpoint)) ? List.of(candidate) : nearby) {
            if (!road.containsOwner(PlanningUtils.pos2dKey(endpoint)) || road.hasProtectedGap()) continue;
            PublishedPavement.addVillageEntrance(entries, endpoint, road);
        }
        return entries;
    }

    /** 按水平距离从道路两端选取最近的定稿站，兼容反向保存和裁到村界的道路。 */
    static BlockPos nearestEnd(BlockPos endpoint, RoadData road) {
        var stations = road.roadSegmentList();
        if (stations.size() < 2 || road.targetY().size() != stations.size()) return null;
        var first = stations.getFirst().middlePos().atY(0);
        var last = stations.getLast().middlePos().atY(0);
        int i = first.distSqr(endpoint) <= last.distSqr(endpoint) ? 0 : stations.size() - 1;
        return stations.get(i).middlePos().atY(road.targetY().get(i));
    }

    public static GenerationOutcome generateTaskInternal(
            ServerLevel level, StructureConnection conn, boolean persistImmediately) {
        return generateTaskInternal(level, conn, persistImmediately, null);
    }

    public static void safeGenerate(ServerLevel level, StructureConnection conn, long epoch) {
        boolean trace = RoadFlowDiagnostics.enabled();
        long startedAt = System.nanoTime();
        String scope = trace ? conn.from() + "->" + conn.to() : "";
        if (trace) {
            RoadFlowDiagnostics.log("runtime.generate.begin", scope,
                    "dimension=" + level.dimension().location() + " epoch=" + epoch);
        }
        try {
            if (RoadGenerationService.runtimePausedForDimension || Thread.currentThread().isInterrupted()
                    || !ThreadPoolManager.isEpoch(epoch)) {
                if (trace) {
                    RoadFlowDiagnostics.log("runtime.generate.end", scope,
                            "outcome=cancelled_before_generation duration_us="
                                    + (System.nanoTime() - startedAt) / 1_000L);
                }
                RoadGenerationService.removeProcessed(level, conn);
                return;
            }

            GenerationAttempt attempt = RoadGenerationService.generateRuntimeAttempt(level, conn);
            if (!ThreadPoolManager.isEpoch(epoch) || RoadGenerationService.runtimePausedForDimension) {
                if (trace) {
                    RoadFlowDiagnostics.log("runtime.generate.end", scope,
                            "outcome=discarded_after_generation epoch_current=" + ThreadPoolManager.isEpoch(epoch)
                                    + " paused=" + RoadGenerationService.runtimePausedForDimension
                                    + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
                }
                if (attempt.outcome().success() && attempt.outcome().road() != null) {
                    RuntimeConnectionUpdates.discard(level, attempt);
                }
                RoadGenerationService.removeProcessed(level, conn);
                return;
            }
            if (ConnectionDeletionService.shouldAbort(level, conn)) {
                if (trace) {
                    RoadFlowDiagnostics.log("runtime.generate.end", scope,
                            "outcome=discarded_deleted_connection duration_us="
                                    + (System.nanoTime() - startedAt) / 1_000L);
                }
                if (attempt.outcome().success() && attempt.outcome().road() != null)
                    RuntimeConnectionUpdates.discard(level, attempt);
                RoadGenerationService.removeProcessed(level, conn);
                return;
            }
            ConnectionStatus st = attempt.result().finalStatus();
            if (trace) {
                RoadFlowDiagnostics.log("runtime.generate.result", scope,
                        "generation_success=" + attempt.outcome().success()
                                + " final_status=" + st
                                + " road_stations=" + (attempt.outcome().road() == null
                                        ? 0 : attempt.outcome().road().roadSegmentList().size())
                                + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
            }
            // 阶段计时有变化时最多每10分钟汇总一次运行期统计。

            DetailedRoadGenerationStats.logSummaryIfDue();

            RuntimeConnectionUpdates.publish(level, epoch, conn, attempt, playerRoute -> {
                if (st == ConnectionStatus.COMPLETED || st == ConnectionStatus.PROTECTED_GAP) {
                    RoadGenerationService.reconcileSavedRoadsAndBackfill(level, attempt, epoch, playerRoute);
                }
            }, () -> RoadGenerationService.removeProcessed(level, conn));
        } catch (Throwable t) {
            RoadGenerationService.removeProcessed(level, conn);
            var reason = RouteFailureScope.classify(t);
            if (ConnectionDeletionService.shouldAbort(level, conn)) return;
            if (trace) {
                RoadFlowDiagnostics.log("runtime.generate.exception", scope,
                        "type=" + t.getClass().getSimpleName()
                                + " duration_us=" + (System.nanoTime() - startedAt) / 1_000L);
            }
            RoadGenerationService.LOGGER.error("【异步道路连接生成失败】 " + "Asynchronous road generation failed for connection {} -> {}", conn.from(), conn.to(), t);
            RoadGenerationService.executeOnMainThread(level, epoch, () -> {
                if (ConnectionDeletionService.shouldAbort(level, conn)) {
                    RoadGenerationService.removeProcessed(level, conn);
                    return;
                }
                RuntimeConnectionUpdates.fail(level, conn, reason);
                RoadGenerationService.removeProcessed(level, conn);
            });
        }
    }

    public static GenerationOutcome generateTaskInternal(
            ServerLevel level, StructureConnection conn, boolean persistImmediately, Integer precisionStep) {
        return generateTaskInternal(level, conn, persistImmediately, precisionStep, road -> true);
    }

    private static GenerationOutcome generateTaskInternal(ServerLevel level, StructureConnection conn,
            boolean persistImmediately, Integer precisionStep, java.util.function.Predicate<RoadData> accept) {
        try (var failureScope = RouteFailureScope.open()) {
            long started = System.nanoTime();
            var outcome = generateTaskAttempt(level, conn, persistImmediately, precisionStep, accept);
            if (!outcome.success()) RoadGenerationService.LOGGER.info(
                    "【道路单次尝试结案】 [ROAD-ROUTE-ATTEMPT] connection={} stop={} conflict={} elapsedMs={}",
                    conn, outcome.failureReason(), outcome.profileConflict(), (System.nanoTime() - started) / 1_000_000L);
            return outcome;
        }
    }

    private static GenerationOutcome generateTaskAttempt(ServerLevel level, StructureConnection conn,
            boolean persistImmediately, Integer precisionStep, java.util.function.Predicate<RoadData> accept) {
        ModConfig modCfg = ConfigService.captureRouteSettings();
        int effectiveSamplingStep = precisionStep == null
                ? modCfg.pathfindingCost().effectivePathGridStep()
                : precisionStep;
        SamplingTelemetry.setCurrentSamplingStep(effectiveSamplingStep);
        if (level == null || conn == null || !Level.OVERWORLD.equals(level.dimension())) {
            return GenerationOutcome.failed();
        }
        try (var scope = ConfigService.useRouteSettings(modCfg)) {
            if (!modCfg.roadAppearance().roadsEnabled() || ConnectionDeletionService.shouldAbort(level, conn)) {
                return GenerationOutcome.failed();
            }

            var reg = level.registryAccess()
                    .registryOrThrow(net.minecraft.core.registries.Registries.CONFIGURED_FEATURE);
            ConfiguredFeature<?, ?> cf = reg.get(RoadGenerationService.ROAD_CF_ID);
            PathFeatureConfig cfg = (cf != null && cf.config() instanceof PathFeatureConfig rfc) ? rfc : new PathFeatureConfig();

            if (ConnectionDeletionService.shouldAbort(level, conn)) return GenerationOutcome.failed();
            RoadGenerationConfig genCfg = RoadGenerationConfig.from(modCfg);
            if (precisionStep != null) {
                genCfg.pathfinding().setPathGridStep(precisionStep);
                genCfg.pathfinding().sanitize();
            }
            RoadData generated = createRoad(level, conn, cfg, genCfg).generateRoad(persistImmediately, accept);

            return generated == null ? GenerationOutcome.failed() : GenerationOutcome.completed(generated);
        } catch (Throwable t) {
            RoadGenerationService.removeProcessed(level, conn);
            TaskFailures.rethrowIfCancelledOrFatal(t);
            RouteFailureScope.note(RouteFailureScope.classify(t));
            if (ConnectionDeletionService.shouldAbort(level, conn)) {
                return GenerationOutcome.failed();
            }
            RoadGenerationService.LOGGER.error("【道路连接生成失败】 Road generation failed for connection {} -> {} stop={}",
                    conn.from(), conn.to(), RouteFailureScope.reason(null), t);
            // 只向上带可重放的高程冲突，不在批次中保留异常堆栈或世界引用。
            return GenerationOutcome.failed(
                    t instanceof ProfileConflict.Rejected rejected
                            ? rejected.conflict() : null);
        }
    }

    /** 并排重算与正式施工都要带上登记的手绘路径和锁高。 */
    static Road createRoad(ServerLevel level, StructureConnection conn, PathFeatureConfig cfg, RoadGenerationConfig genCfg) {
        var drawing = net.shiroha233.roadweaver.route.PlayerRouteBuildIntent.snapshot(level, conn);
        return new Road(level, conn, cfg, genCfg, drawing.intent(), drawing.path());
    }
}
