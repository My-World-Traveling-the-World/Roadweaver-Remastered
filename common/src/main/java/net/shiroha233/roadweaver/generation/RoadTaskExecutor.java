/* 文件职责：道路生成任务的执行骨架 —— 每 tick 推进、单任务生成、失败回退。 */
package net.shiroha233.roadweaver.generation;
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
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.ConnectionFallbackService;
import net.shiroha233.roadweaver.planning.ExistingRoadAttachment;
import net.shiroha233.roadweaver.planning.ExistingRoadEndpointReuse;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;

import static net.shiroha233.roadweaver.generation.RoadQueueOps.*;
import static net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator.*;
import static net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance.*;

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

        // ★ 任务 C（2026-09-26）：先算出「有没有手绘路线在等施工」，
        //   它决定后面是否豁免暂停、是否给足 worker。
        //
        //   用户要求：「手动道路优先级最高」。
        //   真机日志实证过：不豁免时，手绘施工会被"为性能让路"的暂停
        //   挡住 98 秒才真正开始（玩家点了施工盯着屏幕干等）。
        int playerRoutePending = RoadGenerationService.countPendingPlayerRouteConnections(level);
        net.shiroha233.roadweaver.route.PlayerRoutePriority
                .setActiveCount(level, playerRoutePending);
        final boolean playerRoutePriority = playerRoutePending > 0;
        // ★ 任务 C（2026-09-26）：**安全上限 10 分钟**（用户要求「建完为止 + 安全上限10分钟」）。
        //
        //   正常情况下"建完为止"；但若优先模式持续超过上限，说明可能出了问题
        //   （某条连接反复重试 / 后台被饿死太久）—— 此时**不再豁免暂停**，
        //   让后台规划恢复，避免"玩家施工卡住 + 后台全停"的最坏组合。
        //
        //   ⚠️ **2026-09-26 修 W-4：更正措辞**。原先注释写"施工照常继续"，
        //      这不准确 —— 超限后手绘施工**重新受让路规则约束**，
        //      若此时正好处于暂停状态（例如玩家开着地图），
        //      tick 会在 refreshQueue 前 return，连接**确实会一起被暂停**。
        //      这是**刻意的**：上限的意义正是"不再为手绘破例"，
        //      让后台有机会恢复。玩家的路不会被取消，只是回到正常优先级。
        //
        //   ★ 另：上限值现在是**配置项**
        //      （performance.playerRoutePriorityHardLimitMinutes，0=不限），
        //      真机觉得 10 分钟太短时不用改代码。
        final boolean overLimit = playerRoutePriority
                && net.shiroha233.roadweaver.route.PlayerRoutePriority.isOverHardLimit(level);
        if (overLimit) {
            net.shiroha233.roadweaver.route.PlayerRoutePriority
                    .warnIfOverLimitOnce(level, playerRoutePending);
        }

        if (playerRoutePriority && !overLimit) {
            net.shiroha233.roadweaver.route.PlayerRoutePriority
                    .notePriorityStart(level, null, playerRoutePending);
            // ★ 任务 C：长时优先模式的可观测性（用户要求「超长路线分段提交防止彻底卡死」）。
            //   不设硬上限（用户选「建完为止」），只在持续时间过长时打 warn，
            //   让日志能看出"后台被豁免了很久"。施工本身是分段的（每 tick 一条连接），
            //   所以不会出现单次不可中断的长任务。
            net.shiroha233.roadweaver.route.PlayerRoutePriority
                    .warnIfLongRunning(level, playerRoutePending);
        } else if (!playerRoutePriority) {
            // 没有手绘任务了 ⇒ 退出优先模式（记录持续时长供观察）
            net.shiroha233.roadweaver.route.PlayerRoutePriority
                    .notePriorityEnd(level, null);
        }

        // overLimit 时按普通规则走（受让路暂停约束），不再为手绘开路。
        //
        // ★ 2026-09-26 修 W-2（红线 6）：豁免**不再一刀切**，而是
        //   按**暂停原因**与**配置的豁免集合**比较 —— 协调通道全部走配置层。
        //   默认豁免 PLAYER_INTERACTION / RECOVERY / PLAYER_TRAVEL，
        //   **不含 CHUNKY**（0.8.372 真机取证换来的让路约定）、
        //   **不含 SYSTEM_PRESSURE**（真实 Tick/FPS/内存压力）。
        final boolean exemptPause = playerRoutePriority && !overLimit
                && isPauseExemptForPlayerRoute();

        if (RuntimeLoadPolicy.pauseScheduling() && !exemptPause) {
            return;
        }
        refreshQueue(level);
        RoadGenerationService.ALL_RUNNING.removeIf(f -> f == null || f.isDone() || f.isCancelled());

        ConcurrentLinkedQueue<StructureConnection> q = RoadGenerationService.QUEUE;
        if (q.isEmpty()) return;

        // 开局使用专属线程池，运行期并发按玩家负载预算调整。

        //
        // ★ 任务 C：**手绘路线优先时不受让路降级** —— 让路的本意是
        //   「别在玩家需要性能时抢资源」，而"玩家自己点了施工"恰恰是最该
        //   优先执行的操作。所以这里给足预算（仍受硬件上限约束，
        //   不会无限开线程）。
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

            StructureConnection conn = pollNearest(q, players, level);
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
                discardPlanningSnapshot(level, endpointReuse);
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
            discardPlanningSnapshot(level, connection);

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
                // ★ 2026-09-25：**必须在 updateConnectionResult 之前**取这条连接
                //   属于哪条手绘路线 —— 因为那个方法在转 COMPLETED 时会调
                //   RouteBuildRegistry.clearCompleted() 把登记项删掉。
                //   晚一步 routeFor 就返回 null，强加载分支永远走不到。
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
