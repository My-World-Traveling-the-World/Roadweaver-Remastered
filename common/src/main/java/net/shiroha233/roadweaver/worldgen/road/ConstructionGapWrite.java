/* 文件职责：让拒建缺口持久化在后台完成，并将真实提交结果交回施工游标。 */
package net.shiroha233.roadweaver.worldgen.road;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;

/** 单个施工游标只提交一次缺口事务，前台轮询结果，实际写入由现有会话工作池负责。 */
final class ConstructionGapWrite<T> implements AutoCloseable {
    private enum Phase { QUEUED, RUNNING, EXITED }
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.QUEUED);
    private final BooleanSupplier current;
    private final CompletableFuture<T> result;
    private final Runnable releaseLease;
    private final String context;
    private final boolean trace = RoadFlowDiagnostics.enabled();
    private final long submittedAt = System.nanoTime();
    private volatile long startedAt, finishedAt;
    private boolean waitLogged;

    ConstructionGapWrite(Function<Supplier<T>, CompletableFuture<T>> submit, BooleanSupplier current,
            Function<Runnable, T> action, Runnable releaseLease, String context) {
        this.current = current;
        this.releaseLease = Objects.requireNonNull(releaseLease);
        this.context = context;
        try {
            if (trace) RoadFlowDiagnostics.log("construction.refusal_write.submit", context, "result=queued");
            result = Objects.requireNonNull(submit.apply(() -> {
                if (!phase.compareAndSet(Phase.QUEUED, Phase.RUNNING))
                    throw new CancellationException("施工缺口事务尚未执行便已取消");
                startedAt = System.nanoTime();
                try {
                    checkCurrent();
                    T value = Objects.requireNonNull(action.apply(this::checkCurrent));
                    checkCurrent();
                    return value;
                } finally {
                    finishedAt = System.nanoTime();
                    if (phase.getAndSet(Phase.EXITED) == Phase.RUNNING) releaseLease.run();
                }
            }));
            // Future 可以先于实际工作退出进入取消态。已开始的事务只能由上面的 finally 归还租约。
            result.whenComplete((value, failure) -> releaseUnstarted());
        } catch (RuntimeException | Error failure) {
            releaseUnstarted();
            throw failure;
        }
    }

    /** 空返回只表示仍在排队或写盘，调用方保留当前阶段并让出主线程。 */
    T poll() {
        checkCurrent();
        if (!result.isDone() || phase.get() == Phase.RUNNING) {
            if (trace && !waitLogged) {
                waitLogged = true;
                RoadFlowDiagnostics.log("construction.refusal_write.wait", context, "result=pending");
            }
            return null;
        }
        try {
            T value = result.join();
            checkCurrent();
            if (trace) logResult("complete", "returned");
            return value;
        } catch (RuntimeException | Error failure) {
            if (trace) logResult("fail", "failed");
            throw failure;
        }
    }

    private void checkCurrent() {
        if (closed.get() || !current.getAsBoolean())
            throw new CancellationException("施工缺口事务的等待者已失效");
    }

    private void releaseUnstarted() {
        if (phase.compareAndSet(Phase.QUEUED, Phase.EXITED)) releaseLease.run();
    }

    private void logResult(String event, String outcome) {
        long start = startedAt, finish = finishedAt;
        RoadFlowDiagnostics.log("construction.refusal_write." + event, context,
                "result=" + outcome + " queue_us=" + (start == 0 ? -1 : (start - submittedAt) / 1_000L)
                        + " work_us=" + (finish == 0 || start == 0 ? -1 : (finish - start) / 1_000L)
                        + " elapsed_us=" + (System.nanoTime() - submittedAt) / 1_000L);
    }

    /** 取消领取资格。已经进入存储锁的写入仍由存储关闭流程等待真实退出。 */
    @Override public void close() {
        if (closed.compareAndSet(false, true)) result.cancel(false);
    }
}
