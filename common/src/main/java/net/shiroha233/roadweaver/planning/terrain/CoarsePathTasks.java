/* 文件职责：隔离两轮粗路径子任务的提交边界，保留独立工作池和原 Future 等待契约。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.runtime.BackgroundCpuWork;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;

final class CoarsePathTasks {
    // INITIAL 父任务等待独立粗搜池，避免超时打断精采并行流所用的公共线程。
    static final CoarsePathTasks DEFAULT = new CoarsePathTasks(
            ThreadPoolManager.roleExecutor(ThreadPoolManager.TaskRole.INITIAL),
            ThreadPoolManager.roleExecutor(ThreadPoolManager.TaskRole.COARSE));
    private final ExecutorService workers;
    private final ExecutorService nestedWorkers;

    CoarsePathTasks(ExecutorService workers) {
        this(workers, workers);
    }

    private CoarsePathTasks(ExecutorService workers, ExecutorService nestedWorkers) {
        this.workers = java.util.Objects.requireNonNull(workers);
        this.nestedWorkers = java.util.Objects.requireNonNull(nestedWorkers);
    }

    /** 父批次与子任务沿用同一个取消口径，交接窗口不能越过一次换档。 */
    static BooleanSupplier captureCancellation() {
        return BackgroundCpuWork.captureCancellation();
    }

    <T> Future<T> submit(Callable<T> action) {
        // INITIAL 只决定物理执行池；游玩阶段的两轮搜索仍共用实际工作许可。
        ExecutorService executor = ThreadPoolManager.currentTaskRole() == ThreadPoolManager.TaskRole.INITIAL
                ? nestedWorkers : workers;
        // 首轮与共桥重搜都继承提交批次，排队期间的菜单改动留给下一批。
        var settings = ConfigService.captureRouteSettings();
        return BackgroundCpuWork.submit(executor, ConnectionRecoveryBudget.propagateChecked(() -> {
            try (var scope = ConfigService.useRouteSettings(settings)) {
                return action.call();
            }
        }));
    }

    static <T> T await(Future<T> future, long timeoutMs)
            throws InterruptedException, ExecutionException, TimeoutException {
        if (future instanceof BackgroundCpuWork.Task<T> task) {
            return task.getForExecution(timeoutMs, TimeUnit.MILLISECONDS);
        }
        return timeoutMs <= 0 ? future.get() : future.get(timeoutMs, TimeUnit.MILLISECONDS);
    }

    record Batch<K, T>(Map<K, T> finished, Set<K> timedOut, Set<K> failed) {}

    /** 首轮保留已完成草稿，复核也可以接着算首轮没完成的拓扑边。 */
    static <K, T> Batch<K, T> collectInitialPass(Map<K, Future<T>> futures, long timeoutMs,
            RoadTerrainPlanningPort.InitialSolvePass pass, boolean parallelWait, Consumer<K> onTimeout) {
        return collect(futures, timeoutMs, pass != RoadTerrainPlanningPort.InitialSolvePass.NONE,
                parallelWait, onTimeout);
    }

    /** 开局和共桥优化的超时只丢本次候选。Future 的返回值才可以进入定稿，避免迟到的草稿写回。 */
    static <K, T> Batch<K, T> collect(Map<K, Future<T>> futures, long timeoutMs,
                                     boolean keepCompletedOnTimeout, boolean parallelWait, Consumer<K> onTimeout) {
        long epoch = ThreadPoolManager.currentEpoch();
        var finished = new LinkedHashMap<K, T>();
        var timedOut = new LinkedHashSet<K>();
        var failed = new LinkedHashSet<K>();
        try {
            for (var entry : futures.entrySet()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                try {
                    finished.put(entry.getKey(), await(entry.getValue(), timeoutMs));
                } catch (TimeoutException timeout) {
                    if (!keepCompletedOnTimeout) {
                        throw new RoadTerrainPlanningPort.CoarsePathTimeout(timeoutMs,
                                () -> ThreadPoolManager.requireCurrentEpoch(epoch));
                    }
                    entry.getValue().cancel(true);
                    timedOut.add(entry.getKey());
                    onTimeout.accept(entry.getKey());
                } catch (CancellationException cancelled) {
                    // 保留旧并行等待入口的中断标记。停服和换世界始终结束全批。
                    if (parallelWait) Thread.currentThread().interrupt();
                    throw cancelled;
                } catch (ExecutionException failure) {
                    TaskFailures.rethrowIfCancelledOrFatal(failure);
                    failed.add(entry.getKey());
                    org.slf4j.LoggerFactory.getLogger("roadweaver").warn(
                            "【单条粗路径搜索失败，继续收集其它路线】 connection={}",
                            entry.getKey(), TaskFailures.unwrap(failure));
                }
            }
        } catch (InterruptedException interrupted) {
            cancelAll(futures);
            Thread.currentThread().interrupt();
            throw new CancellationException("coarse planning interrupted");
        } catch (CancellationException | Error cancelled) {
            cancelAll(futures);
            throw cancelled;
        }
        return new Batch<>(finished, timedOut, failed);
    }

    static void cancelAll(Map<?, ? extends Future<?>> futures) {
        for (var future : futures.values()) future.cancel(true);
    }
}
