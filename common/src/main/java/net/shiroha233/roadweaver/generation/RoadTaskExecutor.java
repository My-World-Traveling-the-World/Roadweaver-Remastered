/* 文件职责：运行期道路调度、单次生成与主线程结果发布。 */
package net.shiroha233.roadweaver.generation;
import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.PathFeatureConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.RoadGenerationService.GenerationAttempt;
import net.shiroha233.roadweaver.generation.RoadGenerationService.GenerationOutcome;
import net.shiroha233.roadweaver.generation.RoadGenerationService.RunningTask;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.pathlogic.core.Road;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.ExistingRoadAttachment;
import net.shiroha233.roadweaver.planning.ExistingRoadEndpointReuse;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 按运行期预算生成道路并尝试候补，将实际结果交回服务端更新连接状态。 */
public final class RoadTaskExecutor {
    public static void tick(ServerLevel level) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension()) || RoadLifecycle.isStopping()) return;
        // 主世界无人时撤销在途票据、保留续跑状态；地图暂停自动规划时仍推进手绘。
        try {
            net.shiroha233.roadweaver.route.RouteChunkPreloader.drainPending(level, RoadGenerationService.runtimePausedForDimension);
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            RoadGenerationService.LOGGER.warn("RoadWeaver 手绘预加载异常（不影响施工调度）", failure);
        }
        if (RoadGenerationService.runtimePausedForDimension) return;
        RoadGenerationService.CURRENT_TICK++;
        if (RoadGenerationService.PLANNED_PATH_PREWARM_STARTED.compareAndSet(false, true)) {
            ThreadPoolManager.submit(ThreadPoolManager.TaskRole.MAP_READ, () -> RoadGenerationService.prewarmPlannedPaths(level));
        }

        // 从连接表计数手绘任务，排队暂停时也能确定是否启用优先预算。
        int playerRoutePending = RoadGenerationService.countPendingPlayerRouteConnections(level);
        net.shiroha233.roadweaver.route.PlayerRoutePriority
                .setActiveCount(level, playerRoutePending);
        final boolean playerRoutePriority = playerRoutePending > 0;
        // 配置时限到达后恢复普通调度规则；配置0表示持续优先到任务结算。
        final boolean overLimit = playerRoutePriority
                && net.shiroha233.roadweaver.route.PlayerRoutePriority.isOverHardLimit(level);
        if (overLimit) {
            net.shiroha233.roadweaver.route.PlayerRoutePriority
                    .warnIfOverLimitOnce(level, playerRoutePending);
        }

        if (playerRoutePriority && !overLimit) {
            net.shiroha233.roadweaver.route.PlayerRoutePriority
                    .notePriorityStart(level, null, playerRoutePending);
            // 持续优先时限频记录等待时间，便于定位尚未结算的连接。
            net.shiroha233.roadweaver.route.PlayerRoutePriority
                    .warnIfLongRunning(level, playerRoutePending);
        } else if (!playerRoutePriority) {
            // 没有手绘任务了 ⇒ 退出优先模式（记录持续时长供观察）
            net.shiroha233.roadweaver.route.PlayerRoutePriority
                    .notePriorityEnd(level, null);
        }

        // 只有配置允许的暂停原因可被手绘优先豁免。
        final boolean exemptPause = playerRoutePriority && !overLimit
                && RoadQueueOps.isPauseExemptForPlayerRoute();

        if (RuntimeLoadPolicy.pauseScheduling() && !exemptPause) {
            return;
        }
        RoadQueueOps.refreshQueue(level);
        RoadGenerationService.ALL_RUNNING.removeIf(f -> f == null || f.isDone() || f.isCancelled());

        ConcurrentLinkedQueue<StructureConnection> q = RoadGenerationService.QUEUE;
        if (q.isEmpty()) return;

        // 手绘豁免生效时使用优先预算，其余任务服从运行期资源建议。
        int limit = (playerRoutePriority && !overLimit && exemptPause)
                ? RoadGenerationService.playerRoutePriorityLimit()
                : Math.min(RoadGenerationService.runtimeGenerationLimit(),
                        Math.max(1, RuntimeLoadPolicy.recommendedRoadWorkerThreads()));
        AtomicInteger cnt = RoadGenerationService.RUNNING_COUNT;

        List<ServerPlayer> players = RoadGenerationService.getCachedPlayers(level);
        if (players == null) return;

        while (cnt.get() < limit) {
            if (q.isEmpty()) break;
            if (!RoadGenerationService.tryAcquireRuntimeSlot()) break;

            StructureConnection conn = RoadQueueOps.pollNearest(q, players, level);
            if (conn == null) {
                RoadGenerationService.releaseRuntimeSlot();
                continue;
            }
            if (RoadPlanningReadinessIndex.shouldReserveForCoordinator(level, conn)) {
                RoadGenerationService.PROCESSED.remove(PlannedPathKey.of(conn));
                RoadGenerationService.releaseRuntimeSlot();
                continue;
            }

            RoadGenerationService.updateConnectionStatus(level, conn, ConnectionStatus.GENERATING);

            final StructureConnection task = conn;
            final PlannedPathKey taskKey = PlannedPathKey.of(task);
            final RunningTask runningTask = new RunningTask();
            cnt.incrementAndGet();
            long epoch = ThreadPoolManager.currentEpoch();

            try {
                Future<?> fut = ThreadPoolManager.submit(ThreadPoolManager.TaskRole.GENERATION, () -> {
                    try {
                        safeGenerate(level, task, epoch);
                    } finally {
                        RoadGenerationService.finishRunningTask(taskKey, runningTask);
                    }
                });
                runningTask.future = fut;
                RoadGenerationService.RUNNING_TASKS.put(taskKey, runningTask);
                if (runningTask.released.get()) RoadGenerationService.RUNNING_TASKS.remove(taskKey, runningTask);
                if (ConnectionDeletionService.shouldAbort(level, task)) {
                    fut.cancel(true);
                    RoadGenerationService.finishRunningTask(taskKey, runningTask);
                }
                RoadGenerationService.ALL_RUNNING.add(fut);
            } catch (Throwable submitFailure) {
                cnt.decrementAndGet();
                RoadGenerationService.releaseRuntimeSlot();
                RoadGenerationService.PROCESSED.remove(PlannedPathKey.of(task));
                RoadGenerationService.updateConnectionStatus(level, task, ConnectionStatus.PLANNED);
                throw submitFailure;
            }
        }
    }

    public static GenerationAttempt tryAttachAndRegenerate(ServerLevel level, StructureConnection conn,
                                                            boolean persistImmediately) {
        if (level == null || conn == null || conn.from() == null || conn.to() == null) return null;
        int radius = ConfigService.get().planning().attachToExistingRoadRadiusBlocks();
        if (radius <= 0) return null;
        StructureConnection attached;
        try {
            attached = ExistingRoadAttachment.find(level, conn, radius);
        } catch (RuntimeException couldNotAttach) {
            TaskFailures.rethrowIfCancelledOrFatal(couldNotAttach);
            RoadGenerationService.LOGGER.debug("【既有道路挂接查询失败】 " + "RoadWeaver attachment lookup failed", couldNotAttach);
            return null;
        }
        if (attached == null) return null;
        GenerationAttempt retry = generateConfiguredAttempt(level, attached, persistImmediately);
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
        try (ConnectionDeletionService.TaskScope ignored = ConnectionDeletionService.beginTask(level, connection)) {
            if (ConnectionDeletionService.shouldAbort(level, connection)) {
                return new GenerationAttempt(connection, GenerationOutcome.failed());
            }
            int configuredStep = ConfigService.get().pathfindingCost().effectivePathGridStep();
            boolean playerRoute = net.shiroha233.roadweaver.route.RouteBuildRegistry.isPlayerRoute(level, connection);
            // 手绘沿玩家预置路径施工，只有自动道路查询可替代端点。
            StructureConnection endpointReuse = playerRoute ? null : ExistingRoadEndpointReuse.findCandidate(level, connection);

            if (endpointReuse != null) {
                RoadGenerationService.LOGGER.info("【生成前尝试复用既有道路端点】 " + "RoadWeaver trying existing-road endpoint reuse before original generation: "
                                + "{} -> {} replaced by {} -> {}",
                        connection.from(), connection.to(), endpointReuse.from(), endpointReuse.to());
                GenerationOutcome reused = generateTaskInternal(
                        level, endpointReuse, persistImmediately, configuredStep);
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

    public static GenerationOutcome generateTaskInternal(
            ServerLevel level, StructureConnection conn, boolean persistImmediately) {
        return generateTaskInternal(level, conn, persistImmediately, null);
    }

    public static void safeGenerate(ServerLevel level, StructureConnection conn, long epoch) {
        try {
            if (RoadGenerationService.runtimePausedForDimension || Thread.currentThread().isInterrupted()
                    || !ThreadPoolManager.isEpoch(epoch)) {
                RoadGenerationService.removeProcessed(level, conn);
                return;
            }

            GenerationAttempt attempt = generateConfiguredAttempt(level, conn, true);
            if (!ThreadPoolManager.isEpoch(epoch) || RoadGenerationService.runtimePausedForDimension) {
                if (attempt.outcome().success() && attempt.outcome().road() != null) {
                    RoadShardStorage.deleteRoad(level, RoadShardStorage.computeFingerprint(attempt.outcome().road()));
                }
                RoadGenerationService.removeProcessed(level, conn);
                return;
            }
            if (ConnectionDeletionService.shouldAbort(level, conn)) {
                if (attempt.outcome().success() && attempt.outcome().road() != null)
                    RoadShardStorage.deleteRoad(level, RoadShardStorage.computeFingerprint(attempt.outcome().road()));
                RoadGenerationService.removeProcessed(level, conn);
                return;
            }
            ConnectionStatus st = attempt.result().finalStatus();
            // 阶段计时有变化时最多每10分钟汇总一次运行期统计。

            DetailedRoadGenerationStats.logSummaryIfDue();

            RoadGenerationService.executeOnMainThread(level, epoch, () -> {
                if (ConnectionDeletionService.shouldAbort(level, conn)) {
                    RoadGenerationService.removeProcessed(level, conn);
                    return;
                }
                // 完成状态更新会移除手绘登记，先保留路线以便随后强制加载与补建。
                final net.shiroha233.roadweaver.route.PlayerRoute playerRouteForConn =
                        net.shiroha233.roadweaver.route.RouteBuildRegistry
                                .routeFor(level, conn);
                RoadGenerationService.updateConnectionResult(level, conn, attempt.connection(), st);
                if (attempt.supplementalConnection() != null) {
                    RoadGenerationService.addCompletedSupplementalConnection(level, attempt.supplementalConnection());
                }
                if (st == ConnectionStatus.COMPLETED || st == ConnectionStatus.PROTECTED_GAP) {
                    RoadGenerationService.reconcileSavedRoadsAndBackfill(level, attempt, epoch, playerRouteForConn);
                }
                RoadGenerationService.removeProcessed(level, conn);
            });
        } catch (Throwable t) {
            RoadGenerationService.removeProcessed(level, conn);
            TaskFailures.rethrowIfCancelledOrFatal(t);
            if (ConnectionDeletionService.shouldAbort(level, conn)) {
                RoadGenerationService.removeProcessed(level, conn);
                return;
            }
            RoadGenerationService.LOGGER.error("【异步道路连接生成失败】 " + "Asynchronous road generation failed for connection {} -> {}", conn.from(), conn.to(), t);
            RoadGenerationService.executeOnMainThread(level, epoch, () -> {
                if (ConnectionDeletionService.shouldAbort(level, conn)) {
                    RoadGenerationService.removeProcessed(level, conn);
                    return;
                }
                RoadGenerationService.updateConnectionStatus(level, conn, ConnectionStatus.FAILED);
                RoadGenerationService.removeProcessed(level, conn);
            });
        }
    }

    public static GenerationOutcome generateTaskInternal(
            ServerLevel level, StructureConnection conn, boolean persistImmediately, Integer precisionStep) {
        int effectiveSamplingStep = precisionStep == null
                ? ConfigService.get().pathfindingCost().effectivePathGridStep()
                : precisionStep;
        InitialGenerationProgressTracker.setCurrentSamplingStep(effectiveSamplingStep);
        if (level == null || conn == null || !Level.OVERWORLD.equals(level.dimension())) {
            return GenerationOutcome.failed();
        }
        try {
            if (ConnectionDeletionService.shouldAbort(level, conn)) return GenerationOutcome.failed();

            var reg = level.registryAccess()
                    .registryOrThrow(net.minecraft.core.registries.Registries.CONFIGURED_FEATURE);
            ConfiguredFeature<?, ?> cf = reg.get(RoadGenerationService.ROAD_CF_ID);
            PathFeatureConfig cfg = (cf != null && cf.config() instanceof PathFeatureConfig rfc) ? rfc : new PathFeatureConfig();

            if (ConnectionDeletionService.shouldAbort(level, conn)) return GenerationOutcome.failed();
            ModConfig modCfg = ConfigService.get();
            if (!modCfg.roadAppearance().roadsEnabled()) {
                PlannedPathCache.discard(level, conn);
                return GenerationOutcome.completedWithoutRoad();
            }

            RoadGenerationConfig genCfg = RoadGenerationConfig.from(modCfg);
            if (precisionStep != null) {
                genCfg.pathfinding().setPathGridStep(precisionStep);
                genCfg.pathfinding().sanitize();
            }
            RoadData generated = new Road(level, conn, cfg, genCfg,
                    net.shiroha233.roadweaver.route.PlayerRouteBuildIntent.forConnection(level, conn))
                    .generateRoad(persistImmediately);

            return generated == null ? GenerationOutcome.failed() : GenerationOutcome.completed(generated);
        } catch (Throwable t) {
            RoadGenerationService.removeProcessed(level, conn);
            TaskFailures.rethrowIfCancelledOrFatal(t);
            if (ConnectionDeletionService.shouldAbort(level, conn)
                    || Thread.currentThread().isInterrupted()
                    || t instanceof java.util.concurrent.CancellationException) {
                return GenerationOutcome.failed();
            }
            RoadGenerationService.LOGGER.error("【道路连接生成失败】 " + "Road generation failed for connection {} -> {}", conn.from(), conn.to(), t);
            // 只向上带可重放的高程冲突，不在批次中保留异常堆栈或世界引用。
            return GenerationOutcome.failed(
                    t instanceof ProfileConflict.Rejected rejected
                            ? rejected.conflict() : null);
        }
    }
}
