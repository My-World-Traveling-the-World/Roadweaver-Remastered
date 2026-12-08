/* 文件职责：初始路线批次的提交与收集 —— 分步提交、增量收集、预取高度。 */
package net.shiroha233.roadweaver.generation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager.BatchGenerationResult;
import net.shiroha233.roadweaver.generation.InitialGenManager.GenResult;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.runtime.BackgroundCpuWork;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;

import static net.shiroha233.roadweaver.generation.InitialRoutePersistOps.*;
import static net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator.*;

/** 提交并收集开局单路任务，保留普通失败以外的取消语义。 */
public final class InitialRouteSubmitOps {
    public static BatchGenerationResult submitAndCollectAtStep(
            ServerLevel level, List<StructureConnection> tasks, int step) {
        return submitAndCollectAtStep(level, tasks, step, false, null);
    }

    public static BatchGenerationResult submitAndCollectAtStep(
            ServerLevel level, List<StructureConnection> tasks, int step, boolean localOnly) {
        return submitAndCollectAtStep(level, tasks, step, localOnly, null);
    }

    public static BatchGenerationResult submitAndCollectAtStep(
            ServerLevel level, List<StructureConnection> tasks, int step, boolean localOnly,
            List<BlockPos> prefetchedRoutePositions) {
        InitialGenManager.roadGenerationWorkersActive = true;
        ThreadPoolManager.setSharedRuntimeThreads(Math.max(
                ThreadPoolManager.configuredSharedWorkerThreads(),
                ThreadPoolManager.initialGenerationThreadCapacity()));
        try {
            prefetchInitialRoadHeights(level, tasks, step, prefetchedRoutePositions);
            List<Future<GenResult>> futures = new ArrayList<>();
            for (StructureConnection task : tasks) {
                futures.add(ThreadPoolManager.submit(ThreadPoolManager.TaskRole.INITIAL, () -> {
                    InitialGenManager.generating.incrementAndGet();
                    InitialGenerationProgressTracker.routePhaseWorkerStarted();
                    InitialGenerationProgressTracker.beginRoadTask("road_step_" + step, task, step);
                    InitialGenerationProgressTracker.setCurrentSamplingStep(step);
                    InitialGenerationProgressTracker.updateConnections(
                            InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
                    try {
                        long taskStartedAt = System.nanoTime();
                        RoadGenerationService.InitialGenerationResult generated =
                                RoadGenerationService.generateInitialRoadAtStep(level, task, step, localOnly);
                        RoadGenerationService.InitialTaskResult result = generated.result();
                        if (localOnly) {
                            // 0.8.325：精细重算逐路计时（纯观测）。真机该阶段
                            // 91s/7 条，只有这里能看出每条实际花了多少、谁在拖。
                            // 0.9.092：改名 fine regenerate —— 原 "local repair" 与
                            // RoadPathCalculator 里真正的冲突窗口半径采样修复同名。
                            InitialGenManager.LOGGER.info("【精细重算耗时与产物站数】 " + "RoadWeaver fine regenerate timing: step={} wallMs={} result={} "
                                            + "stations={} connection={}->{}",
                                    step, elapsedMs(taskStartedAt), result,
                                    generated.road() == null ? -1
                                            : generated.road().roadSegmentList().size(),
                                    task.from(), task.to());
                        }
                        InitialGenerationProgressTracker.updateConnections(
                                InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
                        StructureConnection effective = generated.connection() != null
                                ? generated.connection() : task;
                        // 主线程收集的结果必须带回工作线程算出的冲突证据。
                        return new GenResult(PlannedPathKey.of(task), effective, result, generated.road(),
                                generated.profileConflict());
                    } finally {
                        InitialGenerationProgressTracker.finishRoadTask();
                        InitialGenerationProgressTracker.routePhaseWorkerFinished();
                        InitialGenManager.generating.decrementAndGet();
                        InitialGenerationProgressTracker.updateConnections(
                                InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
                    }
                }));
            }

            return collectInitialRouteBatch(level, tasks, step, futures);
        } finally {
            InitialGenManager.roadGenerationWorkersActive = false;
            ThreadPoolManager.setSharedRuntimeThreads(ThreadPoolManager.configuredSharedWorkerThreads());
        }
    }

    public static BatchGenerationResult submitAndCollect(ServerLevel level,
                                                           List<StructureConnection> tasks) {
        InitialGenManager.roadGenerationWorkersActive = true;
        ThreadPoolManager.setSharedRuntimeThreads(Math.max(
                ThreadPoolManager.configuredSharedWorkerThreads(),
                ThreadPoolManager.initialGenerationThreadCapacity()));
        try {
            prefetchInitialRoadHeights(level, tasks, null, null);
            List<Future<GenResult>> futures = new ArrayList<>();
            for (StructureConnection task : tasks) {
                futures.add(ThreadPoolManager.submit(ThreadPoolManager.TaskRole.INITIAL, () -> {
                    InitialGenManager.generating.incrementAndGet();
                    InitialGenerationProgressTracker.routePhaseWorkerStarted();
                    InitialGenerationProgressTracker.beginRoadTask("road_preparing", task, -1);
                    InitialGenerationProgressTracker.updateConnections(InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
                    try {
                        RoadGenerationService.InitialGenerationResult generated =
                                RoadGenerationService.generateInitialRoad(level, task);
                        RoadGenerationService.InitialTaskResult result = generated.result();
                        // 开局道路先在内存定稿，整批形成早期路口后统一持久化。

                        if (result == RoadGenerationService.InitialTaskResult.COMPLETED) {
                            InitialGenManager.done.incrementAndGet();
                        } else {
                            InitialGenManager.failed.incrementAndGet();
                        }
                        InitialGenerationProgressTracker.updateConnections(InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
                        StructureConnection effective = generated.connection() != null ? generated.connection() : task;
                        return new GenResult(PlannedPathKey.of(task), effective, result, generated.road());
                    } finally {
                        InitialGenerationProgressTracker.finishRoadTask();
                        InitialGenerationProgressTracker.routePhaseWorkerFinished();
                        InitialGenManager.generating.decrementAndGet();
                        InitialGenerationProgressTracker.updateConnections(InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
                    }
                }));
            }

            return collectInitialRouteBatch(level, tasks, -1, futures);
        } finally {
            InitialGenManager.roadGenerationWorkersActive = false;
            ThreadPoolManager.setSharedRuntimeThreads(ThreadPoolManager.configuredSharedWorkerThreads());
        }
    }

    public static void prefetchInitialRoadHeights(
            ServerLevel level, List<StructureConnection> tasks, Integer step,
            List<BlockPos> prefetchedRoutePositions) {
        if (level == null) return;
        boolean reusePrewarm = prefetchedRoutePositions != null && !prefetchedRoutePositions.isEmpty();
        if (!reusePrewarm && (tasks == null || tasks.isEmpty())) return;
        LinkedHashSet<Long> seen = new LinkedHashSet<>();
        List<BlockPos> positions = new ArrayList<>();
        int routes = 0;
        if (reusePrewarm) {
            routes = tasks == null ? 0 : tasks.size();
            for (BlockPos position : prefetchedRoutePositions) {
                if (position == null) continue;
                long key = net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample
                        .key(position.getX(), position.getZ());
                if (seen.add(key)) positions.add(new BlockPos(position.getX(), 0, position.getZ()));
            }
        } else {
            ModConfig config = ConfigService.get();
            var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
            var pathConfig = step != null && step > 0
                    ? config.pathfindingCost().withPathGridStep(step) : config.pathfindingCost();
            for (StructureConnection task : tasks) {
                if (task == null) continue;
                List<BlockPos> path = PlannedPathCache.find(level, task, mode, pathConfig).orElse(null);
                if (path == null || path.isEmpty()) continue;
                routes++;
                for (BlockPos position : path) {
                    if (position == null) continue;
                    long key = net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample
                            .key(position.getX(), position.getZ());
                    if (seen.add(key)) positions.add(new BlockPos(position.getX(), 0, position.getZ()));
                }
            }
        }
        if (positions.isEmpty()) return;

        final int routeCount = routes;
        final List<BlockPos> prefetchPositions = List.copyOf(positions);
        final String prefetchStep = step == null ? "default" : step.toString();
        var cancelled = BackgroundCpuWork.captureCancellation();
        long startedAt = System.nanoTime();
        AccurateHeightSampler sampler = AccurateHeightSampler.create(level);
        final int batchCount = (prefetchPositions.size() + InitialGenManager.INITIAL_HEIGHT_PREFETCH_BATCH_COLUMNS - 1)
                / InitialGenManager.INITIAL_HEIGHT_PREFETCH_BATCH_COLUMNS;
        InitialGenManager.LOGGER.info("【初始精确高度预取开始】 " + "RoadWeaver initial precise height prefetch start: step={} routes={} uniqueColumns={} "
                        + "batches={} batchColumns={} reusedPrewarm={} backend={} device={}",
                prefetchStep, routeCount, prefetchPositions.size(), batchCount,
                InitialGenManager.INITIAL_HEIGHT_PREFETCH_BATCH_COLUMNS, reusePrewarm,
                sampler.backendName(), sampler.deviceName());
        List<Future<?>> prefetchFutures = new ArrayList<>(batchCount);
        for (int offset = 0, batch = 1; offset < prefetchPositions.size();
             offset += InitialGenManager.INITIAL_HEIGHT_PREFETCH_BATCH_COLUMNS, batch++) {
            final int batchNumber = batch;
            int end = Math.min(prefetchPositions.size(), offset + InitialGenManager.INITIAL_HEIGHT_PREFETCH_BATCH_COLUMNS);
            List<BlockPos> slice = prefetchPositions.subList(offset, end);
            prefetchFutures.add(ThreadPoolManager.submit(ThreadPoolManager.TaskRole.INITIAL, () -> {
                long batchStarted = System.nanoTime();
                sampler.samplePositions(slice, progress -> InitialGenManager.LOGGER.info(
                        "【初始精确高度预取批次进度】 " + "RoadWeaver initial precise height prefetch batch progress: step={} batch={}/{} columns={} "
                                + "elapsedMs={} backend={} device={}",
                        prefetchStep, batchNumber, batchCount, progress.completedColumns(),
                        (System.nanoTime() - batchStarted) / 1_000_000L,
                        sampler.backendName(), sampler.deviceName()));
                InitialGenManager.LOGGER.info("【初始精确高度预取批次完成】 " + "RoadWeaver initial precise height prefetch batch complete: step={} batch={}/{} "
                                + "batchColumns={} elapsedMs={} backend={} device={}",
                        prefetchStep, batchNumber, batchCount, slice.size(),
                        (System.nanoTime() - batchStarted) / 1_000_000L,
                        sampler.backendName(), sampler.deviceName());
            }));
        }
        int missed = awaitHeightPrefetch(prefetchFutures, future -> InitialGenManager.awaitInitialFuture(level, future),
                cancelled, prefetchStep);
        InitialGenManager.LOGGER.info("【初始精确高度预取结束】 " + "RoadWeaver initial precise height prefetch complete: step={} routes={} uniqueColumns={} elapsedMs={} backend={} device={} missedBatches={}",
                prefetchStep, routeCount, prefetchPositions.size(),
                (System.nanoTime() - startedAt) / 1_000_000L,
                sampler.backendName(), sampler.deviceName(), missed);
    }

    @FunctionalInterface
    interface PrefetchWait {
        void await(Future<?> future) throws InterruptedException, ExecutionException;
    }

    /** 高度预取只填共享缓存。单个预取失败后，逐路精采仍会采齐该路实际需要的列。 */
    static int awaitHeightPrefetch(List<? extends Future<?>> futures, PrefetchWait wait,
                                  BooleanSupplier cancelled, String step) {
        int missed = 0;
        boolean complete = false;
        try {
            for (int i = 0; i < futures.size(); i++) {
                if (cancelled.getAsBoolean()) throw new CancellationException("开局精采预取已取消");
                try {
                    wait.await(futures.get(i));
                } catch (ExecutionException | CancellationException failed) {
                    if (cancelled.getAsBoolean()) throw new CancellationException("开局精采预取已取消");
                    Throwable cause = failed instanceof ExecutionException ? failed.getCause() : failed;
                    if (cause instanceof Error fatal) throw fatal;
                    missed++;
                    InitialGenManager.LOGGER.warn("【初始精确高度预取批次失败，逐路补采】 step={} batch={}/{}",
                            step, i + 1, futures.size(), cause);
                }
            }
            if (cancelled.getAsBoolean()) throw new CancellationException("开局精采预取已取消");
            complete = true;
            return missed;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("开局精采预取等待被中断");
        } finally {
            // 整局取消时结束还在排队的批次，防止换档后继续占用采样线程。
            if (!complete) for (var future : futures) future.cancel(true);
        }
    }

    public static BatchGenerationResult collectInitialRouteBatch(
            ServerLevel level, List<StructureConnection> tasks, int step,
            List<Future<GenResult>> futures) {
        return collectInitialRouteBatch(level, tasks, step, futures, InitialRoadWait.forLevel(level));
    }

    static BatchGenerationResult collectInitialRouteBatch(
            ServerLevel level, List<StructureConnection> tasks, int step,
            List<Future<GenResult>> futures, InitialRoadWait wait) {
        Map<PlannedPathKey, GenResult> results = new HashMap<>();
        List<RoadData> roads = new ArrayList<>();
        Set<Future<GenResult>> pending = new HashSet<>(futures);
        long startedAt = System.nanoTime();
        long lastLogAt = 0L;
        try {
            while (!pending.isEmpty()) {
                boolean madeProgress = false;
                for (int i = 0; i < futures.size(); i++) {
                    Future<GenResult> future = futures.get(i);
                    if (!pending.contains(future) || !future.isDone()) continue;
                    StructureConnection task = i < tasks.size() ? tasks.get(i) : null;
                    pending.remove(future);
                    madeProgress = true;
                    try {
                        GenResult result = future.get();
                        if (result != null) {
                            results.put(result.originalKey(), result);
                            if (result.road() != null) roads.add(result.road());
                            // 按精度提交的工作线程不更新汇总计数，在收集每个完成结果时立即发布进度。

                            if (step != -1) {
                                boolean retryPhase = InitialGenerationProgressTracker.currentRoutePhase()
                                        != InitialGenerationProgressTracker.RoutePhase.ORIGINAL;
                                boolean protectedGapNeedsRetry = result.result()
                                        == RoadGenerationService.InitialTaskResult.COMPLETED
                                        && result.road() != null
                                        && result.road().hasProtectedGap()
                                        && task != null
                                        && !hasOnlyEndpointProtectedGaps(
                                        level, task, result.road());
                                if (result.result() == RoadGenerationService.InitialTaskResult.COMPLETED
                                        && result.road() != null) {
                                    if (protectedGapNeedsRetry) {
                                        // 可用保护缺口路线交给局部修复或留作回退，不能直接当作生成失败。

                                        // 修复 HUD 冻结：ORIGINAL 波里带 gap 的路
                                        // 保持"尚未完成"（要交给 local repair），
                                        // 但 LOCAL_REPAIR 波里它已经处理完毕（
                                        // 无论 retain 还是后续 handoff），实时
                                        // 递增 done，让主进度条随逐条完成前进；
                                        // 波末 settleRoutePhase 用 resolved.size()
                                        // 精确覆盖，实时近似值不会污染终值。
                                        if (retryPhase) {
                                            InitialGenManager.done.incrementAndGet();
                                            InitialGenerationProgressTracker.routePhaseRetained();
                                        }
                                    } else {
                                        InitialGenManager.done.incrementAndGet();
                                        InitialGenerationProgressTracker.routePhaseAttemptCompleted(true);
                                    }
                                } else {
                                    // 局修或候补未得到路线时仍可重试，所有候补耗尽后再计入最终失败。

                                    if (!retryPhase) InitialGenManager.failed.incrementAndGet();
                                    InitialGenerationProgressTracker.routePhaseAttemptCompleted(false);
                                }
                                InitialGenerationProgressTracker.updateConnections(
                                        InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
                            }
                        }
                    } catch (CancellationException cancelled) {
                        throw cancelled;
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new CancellationException("开局道路等待被中断");
                    } catch (ExecutionException failedTask) {
                        TaskFailures.rethrowIfCancelledOrFatal(failedTask);
                        Throwable cause = TaskFailures.unwrap(failedTask);
                        recordInitialRouteFailure(results, task, step, "worker_exception", cause);
                    }
                }

                long nowMs = System.currentTimeMillis();
                if (nowMs - lastLogAt >= InitialGenManager.INITIAL_ROUTE_WATCHDOG_LOG_MS) {
                    List<StructureConnection> pendingTasks = new ArrayList<>();
                    for (int i = 0; i < futures.size(); i++) {
                        if (pending.contains(futures.get(i)) && i < tasks.size()) pendingTasks.add(tasks.get(i));
                    }
                    InitialRouteTaskDiagnostics.logBatch(step, pendingTasks);
                    lastLogAt = nowMs;
                }

                if (!madeProgress && !pending.isEmpty()) {
                    // 结构或区块查询若回投给服务端，本轮等待不可把该任务挡在同一线程上。
                    wait.batchProgress();
                    if (Thread.currentThread().isInterrupted()) {
                        Thread.currentThread().interrupt();
                        throw new CancellationException("开局道路监控被中断");
                    }
                }
            }
        } finally {
            for (var future : pending) future.cancel(true);
        }
        return new BatchGenerationResult(Map.copyOf(results), List.copyOf(roads));
    }
}
