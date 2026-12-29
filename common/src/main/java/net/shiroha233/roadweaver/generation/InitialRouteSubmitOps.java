/* 文件职责：初始路线批次的提交与收集 —— 分步提交、增量收集、预取高度。 */
package net.shiroha233.roadweaver.generation;

import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.runtime.progress.InitialRouteTaskDiagnostics;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.runtime.BackgroundCpuWork;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 提交并收集开局单路任务，保留普通失败以外的取消语义。 */
public final class InitialRouteSubmitOps {
    public static BatchGenerationResult submitAndCollectAtStep(
            ServerLevel level, List<StructureConnection> tasks, int step) {
        return submitAndCollectAtStep(level, tasks, step, false);
    }

    public static BatchGenerationResult submitAndCollectAtStep(
            ServerLevel level, List<StructureConnection> tasks, int step, boolean localOnly) {
        return submitAndCollectAtStep(level, tasks, step, localOnly,
                new ConnectionRecoveryBudget.Ledger());
    }

    static BatchGenerationResult submitAndCollectAtStep(ServerLevel level, List<StructureConnection> tasks,
            int step, boolean localOnly, ConnectionRecoveryBudget.Ledger recoveryBudgets) {
        boolean startup = InitialGenManager.active;
        InitialGenManager.roadGenerationWorkersActive = startup;
        if (startup) ThreadPoolManager.setSharedRuntimeThreads(Math.max(
                ThreadPoolManager.configuredSharedWorkerThreads(),
                ThreadPoolManager.initialGenerationThreadCapacity()));
        var settings = ConfigService.captureRouteSettings();
        try (var scope = ConfigService.useRouteSettings(settings)) {
            prefetchInitialRoadHeights(level, tasks, step);
            List<Future<GenResult>> futures = InitialTaskSubmissions.submit(tasks.size(), index -> {
                StructureConnection task = tasks.get(index);
                return ThreadPoolManager.submit(ThreadPoolManager.TaskRole.INITIAL, () -> {
                    InitialGenManager.generating.incrementAndGet();
                    SamplingTelemetry.routePhaseWorkerStarted();
                    SamplingTelemetry.beginRoadTask("road_step_" + step, task, step);
                    SamplingTelemetry.setCurrentSamplingStep(step);
                    SamplingTelemetry.updateConnections(
                            InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
                    try (var worker = ConfigService.useRouteSettings(settings);
                         var recovery = localOnly ? recoveryBudgets.open(task) : recoveryBudgets.openOriginal(task)) {
                        long taskStartedAt = System.nanoTime();
                        RoadGenerationService.InitialGenerationResult generated =
                                RoadGenerationService.generateInitialRoadAtStep(level, task, step, localOnly);
                        RoadGenerationService.InitialTaskResult result = generated.result();
                        if (localOnly) {
                            // 精细重算逐路计时（纯观测）。真机该阶段
                            // 91s/7 条，只有这里能看出每条实际花了多少、谁在拖。
                            // 改名 fine regenerate —— 原 "local repair" 与
                            // RoadPathCalculator 里真正的冲突窗口半径采样修复同名。
                            InitialGenManager.LOGGER.info("【精细重算耗时与产物站数】 " + "RoadWeaver fine regenerate timing: step={} wallMs={} result={} "
                                            + "stations={} connection={}->{}",
                                    step, InitialRoutePersistOps.elapsedMs(taskStartedAt), result,
                                    generated.road() == null ? -1
                                            : generated.road().roadSegmentList().size(),
                                    task.from(), task.to());
                        }
                        SamplingTelemetry.updateConnections(
                                InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
                        StructureConnection effective = generated.connection() != null
                                ? generated.connection() : task;
                        // 主线程收集的结果必须带回工作线程算出的冲突证据。
                        return new GenResult(PlannedPathKey.of(task), effective, result, generated.road(),
                                generated.profileConflict(), generated.failureReason());
                    } finally {
                        SamplingTelemetry.finishRoadTask();
                        SamplingTelemetry.routePhaseWorkerFinished();
                        InitialGenManager.generating.decrementAndGet();
                        SamplingTelemetry.updateConnections(
                                InitialGenManager.total.get(), InitialGenManager.generating.get(), InitialGenManager.done.get(), InitialGenManager.failed.get());
                    }
                });
            });

            return collectInitialRouteBatch(level, tasks, step, futures);
        } finally {
            InitialGenManager.roadGenerationWorkersActive = false;
            if (startup) ThreadPoolManager.setSharedRuntimeThreads(ThreadPoolManager.configuredSharedWorkerThreads());
        }
    }

    private static void prefetchInitialRoadHeights(ServerLevel level, List<StructureConnection> tasks, int step) {
        if (level == null || tasks.isEmpty()) return;
        var seen = new LongOpenHashSet();
        var prefetchPositions = new ArrayList<BlockPos>();
        ModConfig config = ConfigService.captureRouteSettings();
        var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
        var pathConfig = step > 0 ? config.pathfindingCost().withPathGridStep(step) : config.pathfindingCost();
        var readDraft = PlannedPathCache.batchReader(level, mode, pathConfig);
        int routeCount = 0;
        for (StructureConnection task : tasks) {
            var path = readDraft.apply(task);
            if (path.isEmpty()) continue;
            routeCount++;
            addColumns(path, seen, prefetchPositions);
        }
        if (prefetchPositions.isEmpty()) return;

        String prefetchStep = Integer.toString(step);
        var cancelled = BackgroundCpuWork.captureCancellation();
        long startedAt = System.nanoTime();
        AccurateHeightSampler sampler = AccurateHeightSampler.create(level);
        final int batchCount = Math.ceilDiv(prefetchPositions.size(), InitialGenManager.INITIAL_HEIGHT_PREFETCH_BATCH_COLUMNS);
        InitialGenManager.LOGGER.info("【初始精确高度预取开始】 " + "RoadWeaver initial precise height prefetch start: step={} routes={} uniqueColumns={} "
                        + "batches={} batchColumns={} backend={} device={}",
                prefetchStep, routeCount, prefetchPositions.size(), batchCount,
                Math.ceilDiv(prefetchPositions.size(), batchCount),
                sampler.backendName(), sampler.deviceName());
        List<Future<?>> prefetchFutures = InitialTaskSubmissions.submit(batchCount, batch -> {
            int batchNumber = batch + 1;
            List<BlockPos> slice = prefetchSlice(prefetchPositions, batch, batchCount);
            return ThreadPoolManager.submit(ThreadPoolManager.TaskRole.INITIAL, () -> {
                try (var worker = ConfigService.useRouteSettings(config)) {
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
                }
            });
        });
        int missed = awaitHeightPrefetch(prefetchFutures, future -> InitialGenManager.awaitInitialFuture(level, future),
                cancelled, prefetchStep);
        InitialGenManager.LOGGER.info("【初始精确高度预取结束】 " + "RoadWeaver initial precise height prefetch complete: step={} routes={} uniqueColumns={} elapsedMs={} backend={} device={} missedBatches={}",
                prefetchStep, routeCount, prefetchPositions.size(),
                (System.nanoTime() - startedAt) / 1_000_000L,
                sampler.backendName(), sampler.deviceName(), missed);
    }

    private static void addColumns(List<BlockPos> path, LongOpenHashSet seen, List<BlockPos> positions) {
        for (BlockPos position : path) {
            if (position == null) continue;
            int x = position.getX();
            int z = position.getZ();
            if (seen.add(AccurateHeightSample.key(x, z))) positions.add(new BlockPos(x, 0, z));
        }
    }

    /** 按首次遇到的列序均分，批次数和每批上限沿用开局预算。 */
    static List<BlockPos> prefetchSlice(List<BlockPos> positions, int batch, int batchCount) {
        long size = positions.size();
        return positions.subList((int) (size * batch / batchCount), (int) (size * (batch + 1) / batchCount));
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
                    Throwable cause = TaskFailures.unwrap(failed);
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
        // 只在提交顺序上配对一次。慢路等待期间，每轮只遍历仍未结案的任务。
        Map<Future<GenResult>, StructureConnection> pending = LinkedHashMap.newLinkedHashMap(futures.size());
        var connections = tasks.iterator();
        for (var future : futures) {
            pending.putIfAbsent(future, connections.hasNext() ? connections.next() : null);
        }
        long lastLogAt = 0L;
        try {
            while (!pending.isEmpty()) {
                boolean madeProgress = false;
                for (var iterator = pending.entrySet().iterator(); iterator.hasNext();) {
                    var entry = iterator.next();
                    var future = entry.getKey();
                    if (!future.isDone()) continue;
                    StructureConnection task = entry.getValue();
                    iterator.remove();
                    madeProgress = true;
                    try {
                        GenResult result = future.get();
                        // 原边完成首轮即算已处理。局修若还要加密到逐格，留到最后一次再记。
                        if (step != -1 && InitialGenManager.active
                                && (SamplingTelemetry.currentRoutePhase() != SamplingTelemetry.RoutePhase.LOCAL_REPAIR
                                || !InitialRouteWaves.needsUnitGrid(result, step))) {
                            SamplingTelemetry.recordRouteProcessed(task);
                        }
                        if (result != null) {
                            results.put(result.originalKey(), result);
                            if (result.road() != null) roads.add(result.road());
                            if (step != -1 && InitialGenManager.active) updateRouteBatchProgress(level, task, result);
                        }
                    } catch (CancellationException cancelled) {
                        throw cancelled;
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new CancellationException("开局道路等待被中断");
                    } catch (ExecutionException failedTask) {
                        TaskFailures.rethrowIfCancelledOrFatal(failedTask);
                        Throwable cause = TaskFailures.unwrap(failedTask);
                        InitialRoutePersistOps.recordInitialRouteFailure(results, task, step, "worker_exception", cause);
                    }
                }

                long nowMs = System.currentTimeMillis();
                if (nowMs - lastLogAt >= InitialGenManager.INITIAL_ROUTE_WATCHDOG_LOG_MS) {
                    var pendingTasks = pending.values().stream().filter(Objects::nonNull).toList();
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
            for (var future : pending.keySet()) future.cancel(true);
        }
        return new BatchGenerationResult(Map.copyOf(results), List.copyOf(roads));
    }

    private static void updateRouteBatchProgress(ServerLevel level,
                                                 StructureConnection task,
                                                 GenResult result) {
        boolean retryPhase = SamplingTelemetry.currentRoutePhase()
                != SamplingTelemetry.RoutePhase.ORIGINAL;
        boolean protectedGapNeedsRetry = result.result()
                == RoadGenerationService.InitialTaskResult.COMPLETED
                && result.road() != null
                && result.road().hasProtectedGap()
                && task != null
                && !ProtectedGapEvaluator.hasOnlyEndpointProtectedGaps(level, task, result.road());
        if (result.result() == RoadGenerationService.InitialTaskResult.COMPLETED && result.road() != null) {
            if (protectedGapNeedsRetry) {
                // 可用保护缺口路线交给局部修复或留作回退，不能直接当作生成失败。
                if (retryPhase) {
                    InitialGenManager.done.incrementAndGet();
                    SamplingTelemetry.routePhaseRetained();
                }
            } else {
                InitialGenManager.done.incrementAndGet();
                SamplingTelemetry.routePhaseAttemptCompleted(true);
            }
        } else {
            // 局修或候补未得到路线时仍可重试，所有候补耗尽后再计入最终失败。
            if (!retryPhase) InitialGenManager.failed.incrementAndGet();
            SamplingTelemetry.routePhaseAttemptCompleted(false);
        }
        SamplingTelemetry.updateConnections(
                InitialGenManager.total.get(), InitialGenManager.generating.get(),
                InitialGenManager.done.get(), InitialGenManager.failed.get());
    }
}
