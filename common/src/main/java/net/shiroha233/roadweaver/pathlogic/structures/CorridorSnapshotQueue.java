/* 文件职责：同时推进两条运行期结构走廊，排队与取消不占用工作线程。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 走廊从实际启动到异步终态占用名额，排队取消直接跳过。 */
final class CorridorSnapshotQueue {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final long REPORTED_QUEUE_WAIT_NANOS = 50_000_000L;
    private final ArrayDeque<Pending> queue = new ArrayDeque<>();
    private final Set<Pending> active = new HashSet<>();
    private boolean draining;

    private record Pending(Supplier<CompletableFuture<Void>> operation,
            CompletableFuture<Void> result, long submittedAtNanos) {}

    CompletableFuture<Void> submit(Supplier<CompletableFuture<Void>> operation) {
        var pending = new Pending(operation, new CompletableFuture<>(), System.nanoTime());
        synchronized (this) { queue.addLast(pending); }
        drain();
        return pending.result();
    }

    private void drain() {
        synchronized (this) {
            if (draining) return;
            draining = true;
        }
        while (true) {
            Pending pending;
            int activeCount;
            int queuedCount;
            synchronized (this) {
                if (active.size() >= 2 || queue.isEmpty()) {
                    draining = false;
                    return;
                }
                pending = queue.removeFirst();
                if (pending.result().isDone()) continue;
                active.add(pending);
                activeCount = active.size();
                queuedCount = queue.size();
            }
            long waited = System.nanoTime() - pending.submittedAtNanos();
            if (waited >= REPORTED_QUEUE_WAIT_NANOS) {
                LOGGER.info("【结构走廊并发名额排队耗时】 [ROAD-SNAPSHOT-QUEUE] waitMs={} active={} queued={}",
                        waited / 1_000_000L, activeCount, queuedCount);
            }
            try {
                var source = pending.operation().get();
                source.whenComplete((ignored, failure) -> finish(pending, failure));
                pending.result().whenComplete((ignored, failure) -> {
                    if (pending.result().isCancelled()) source.cancel(true);
                });
            } catch (Throwable failure) {
                finish(pending, failure);
            }
        }
    }

    private void finish(Pending pending, Throwable failure) {
        synchronized (this) { active.remove(pending); }
        if (failure == null) pending.result().complete(null);
        else pending.result().completeExceptionally(failure);
        drain();
    }

    void cancelAll() {
        Set<Pending> pending;
        synchronized (this) {
            pending = new HashSet<>(active);
            pending.addAll(queue);
            queue.clear();
        }
        pending.forEach(task -> task.result().cancel(true));
    }
}
