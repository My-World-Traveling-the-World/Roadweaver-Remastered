/* 文件职责：记录单次已存规划路径预热的异步时序和读取数量。 */
package net.shiroha233.roadweaver.generation;

import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import net.shiroha233.roadweaver.util.TaskFailures;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** 每次提交独立持有统计，旧世界的取消回调不能覆盖新世界的数据。 */
final class PlannedPathPrewarmTiming {
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private final String scope;
    private final LongSupplier clock;
    private final Consumer<Event> listener;
    private final boolean enabled;
    private final long submittedAt;
    private long startedAt;
    private boolean started;
    private boolean finished;
    private int connections = -1;
    private int attempted;
    private int loaded;
    private int missing;
    private int reserved;

    PlannedPathPrewarmTiming(long epoch, String world) {
        this(epoch, world, System::nanoTime, null);
    }

    PlannedPathPrewarmTiming(long epoch, String world, LongSupplier clock, Consumer<Event> listener) {
        this.scope = world + "/epoch-" + epoch + "/prewarm-" + NEXT_ID.incrementAndGet();
        this.clock = clock;
        this.listener = listener;
        this.enabled = listener != null || RoadFlowDiagnostics.enabled();
        this.submittedAt = enabled ? clock.getAsLong() : 0;
        emit("submitted", submittedAt, "");
    }

    synchronized void start() {
        if (!enabled || finished) return;
        started = true;
        startedAt = clock.getAsLong();
        emit("start", startedAt, "");
    }

    synchronized void connections(int count) {
        if (enabled && !finished) connections = count;
    }

    synchronized void reserved() {
        if (enabled && !finished) reserved++;
    }

    synchronized void reading() {
        if (enabled && !finished) attempted++;
    }

    synchronized void read(List<?> path) {
        if (!enabled || finished) return;
        if (path != null && !path.isEmpty()) loaded++;
        else missing++;
    }

    /** Future 可能在排队时取消，且取消回调与工作线程退出可以并发，只发布一次终态。 */
    synchronized void finish(Throwable failure, boolean currentEpoch) {
        if (!enabled || finished) return;
        finished = true;
        Throwable cause = failure == null ? null : TaskFailures.unwrap(failure);
        if (cause == null && !currentEpoch) cause = new CancellationException("道路预热所属代次已失效");
        String stage = cause == null ? "complete"
                : cause instanceof CancellationException || cause instanceof InterruptedException ? "cancel" : "error";
        emit(stage, clock.getAsLong(), cause == null ? "" : cause.getClass().getSimpleName());
    }

    private void emit(String stage, long now, String failure) {
        if (!enabled) return;
        // 未开跑的取消只产生排队等待，执行耗时用 -1 表示尚无执行阶段。
        long queueNanos = Math.max(0, (started ? startedAt : now) - submittedAt);
        long executionNanos = started ? Math.max(0, now - startedAt) : -1;
        var event = new Event(scope, stage, now, queueNanos, executionNanos,
                new Counts(connections, attempted, loaded, missing, reserved), failure);
        if (listener != null) listener.accept(event);
        else RoadFlowDiagnostics.log("planned-path-prewarm", scope,
                "event=" + stage + " atNanos=" + now + " started=" + started
                        + " queueUs=" + queueNanos / 1_000L
                        + " executionUs=" + (executionNanos < 0 ? -1 : executionNanos / 1_000L)
                        + " connections=" + connections + " attempted=" + attempted
                        + " loaded=" + loaded + " missing=" + missing + " reserved=" + reserved
                        + " failure=" + failure);
    }

    record Counts(int connections, int attempted, int loaded, int missing, int reserved) {}
    record Event(String scope, String stage, long atNanos, long queueNanos, long executionNanos,
                 Counts counts, String failure) {}
}
