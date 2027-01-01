/* 文件职责：让游玩期 CPU 精确采样复用现有预算，并在区块/列之间检查取消。 */
package net.shiroha233.roadweaver.runtime;

import java.util.concurrent.CancellationException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

public final class BackgroundCpuWork {
    private static final ThreadLocal<Scope> HOLDING = new ThreadLocal<>();

    /** 调用线程已持有粗算许可时，内部 tile 加载必须串行，避免再次排队等待同一许可。 */
    public static boolean isHoldingCoarseUnit() {
        return HOLDING.get() != null;
    }
    private BackgroundCpuWork() {}

    /** 协调线程交付整批产物时，仍按开始时捕获的服务端代次检查取消。 */
    public static BooleanSupplier captureCancellation() {
        Scope scope = scope();
        return () -> cancelled(scope);
    }

    public static <T> Task<T> submit(ExecutorService workers, Callable<T> action) {
        java.util.Objects.requireNonNull(action);
        // 在提交方捕获代次、角色与预热阶段；排队期间换世界的任务不得在新代次重新获准。
        Scope scope = scope();
        AtomicBoolean workerStarted = new AtomicBoolean();
        AtomicLong searchStarted = new AtomicLong();
        // 自有 FutureTask 将超时中断传给实际搜索线程，使该搜索尽快释放许可。
        FutureTask<T> future = new FutureTask<>(() -> {
            workerStarted.set(true);
            return callUnit(scope, () -> {
                searchStarted.set(RuntimeLoadPolicy.backgroundTimeNanos());
                return action.call();
            });
        });
        workers.execute(future);
        return new Task<>(scope, future, workerStarted, searchStarted);
    }

    public static void parallel(int count, IntConsumer action) {
        Scope scope = scope();
        if (scope.warmup()) {
            // 预热仍保留原来的并行流；普通游玩只让实际采样单元持许可，不让父任务占位等子任务。
            java.util.stream.IntStream.range(0, count).parallel().forEach(index -> runUnit(scope, index, action));
        } else {
            for (int index = 0; index < count; index++) runUnit(scope, index, action);
        }
        check(scope);
    }

    public static void sequential(int count, IntConsumer action) {
        Scope scope = scope();
        // 非噪声生成器维持原来的逐列顺序，也不能因为没有并行流而绕过保护。
        for (int index = 0; index < count; index++) runUnit(scope, index, action);
        check(scope);
    }

    private static Scope scope() {
        Scope scope = new Scope(ThreadPoolManager.currentEpoch(), Thread.currentThread(),
                RuntimeLoadPolicy.isCpuWarmup(), ThreadPoolManager.currentTaskRole());
        check(scope);
        return scope;
    }

    private static void runUnit(Scope scope, int index, IntConsumer action) {
        try {
            callUnit(scope, () -> { action.accept(index); return null; });
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Exception impossible) {
            // IntConsumer 不声明受检异常，这里只为复用 Callable 边界，不改变原始运行时故障。
            throw new IllegalStateException(impossible);
        }
    }

    private static <T> T callUnit(Scope scope, Callable<T> action) throws Exception {
        check(scope);
        boolean owner = !scope.warmup() && !isHoldingCoarseUnit();
        if (owner) acquire(scope);
        try {
            check(scope);
            T result = action.call();
            // 最后一列读取期间换世界，也必须拒绝返回成功产物。
            check(scope);
            return result;
        } finally {
            if (owner && isHoldingCoarseUnit()) release();
        }
    }

    private static void acquire(Scope scope) {
        long started = System.nanoTime();
        boolean acquired = RuntimeLoadPolicy.acquireCoarseUnit(false, () -> cancelled(scope), scope.originRole());
        SamplingWaitTime.recordAdmission(System.nanoTime() - started);
        if (!acquired) throw new CancellationException("background CPU work cancelled while waiting");
        HOLDING.set(scope);
    }

    private static void release() {
        HOLDING.remove();
        RuntimeLoadPolicy.releaseCoarseUnit(false);
    }

    /** 另一条路线已认领的瓦片可能正在等本线程占用的最后一个 CPU 名额。 */
    public static <T> T awaitShared(Future<T> shared, long timeoutNanos)
            throws InterruptedException, ExecutionException, TimeoutException {
        Scope held = HOLDING.get();
        if (held == null || shared.isDone() || timeoutNanos <= 0) {
            return shared.get(timeoutNanos, TimeUnit.NANOSECONDS);
        }
        release();
        try {
            return shared.get(timeoutNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } finally {
            if (!Thread.currentThread().isInterrupted()) acquire(held);
        }
    }

    private static boolean cancelled(Scope scope) {
        return scope.owner().isInterrupted() || Thread.currentThread().isInterrupted()
                || RoadLifecycle.isStopping() || !ThreadPoolManager.isEpoch(scope.epoch());
    }

    private static void check(Scope scope) {
        if (cancelled(scope)) throw new CancellationException("background CPU work scope expired");
    }

    private record Scope(long epoch, Thread owner, boolean warmup, ThreadPoolManager.TaskRole originRole) {}

    /** 普通 Future 限时语义保持原样；规划入口另用执行期限，主动让路不消耗搜索预算。 */
    public static final class Task<T> implements Future<T> {
        private final Scope scope;
        private final Future<T> future;
        private final AtomicBoolean workerStarted;
        private final AtomicLong searchStarted;

        private Task(Scope scope, Future<T> future, AtomicBoolean workerStarted, AtomicLong searchStarted) {
            this.scope = scope; this.future = future; this.workerStarted = workerStarted; this.searchStarted = searchStarted;
        }

        public T getForExecution(long timeout, TimeUnit unit)
                throws InterruptedException, ExecutionException, TimeoutException {
            long budget = unit.toNanos(timeout), waitingSince = RuntimeLoadPolicy.backgroundTimeNanos();
            while (true) {
                if (cancelled(scope)) {
                    future.cancel(true);
                    throw new CancellationException("background CPU task scope expired");
                }
                if (future.isDone()) return future.get();
                long slice = TimeUnit.MILLISECONDS.toNanos(25);
                if (timeout > 0) {
                    long started = searchStarted.get();
                    // 物理队列仍有原来的等待看门狗；取得 worker 后等许可则只响应取消，不超时重试。
                    long now = RuntimeLoadPolicy.backgroundTimeNanos();
                    long elapsed = started != 0 ? now - started
                            : workerStarted.get() ? 0 : now - waitingSince;
                    long remaining = budget - elapsed;
                    if (remaining <= 0) throw new TimeoutException("background CPU execution/queue timeout");
                    slice = Math.min(slice, remaining);
                }
                try { return future.get(slice, TimeUnit.NANOSECONDS); }
                catch (TimeoutException pending) { /* 短轮询保证停服或换世界能取消未执行的 Future。 */ }
            }
        }

        @Override public boolean cancel(boolean interrupt) { return future.cancel(interrupt); }
        @Override public boolean isCancelled() { return future.isCancelled(); }
        @Override public boolean isDone() { return future.isDone(); }
        @Override public T get() throws InterruptedException, ExecutionException { return future.get(); }
        @Override public T get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
            return future.get(timeout, unit);
        }
    }
}
