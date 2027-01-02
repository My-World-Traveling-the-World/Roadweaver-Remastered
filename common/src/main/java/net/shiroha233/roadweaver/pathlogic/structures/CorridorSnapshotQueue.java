/* 文件职责：同时推进两条运行期结构走廊，排队与取消不占用工作线程。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 走廊从实际启动到异步终态占用名额，排队取消直接跳过。 */
final class CorridorSnapshotQueue {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final long REPORTED_QUEUE_WAIT_NANOS = 50_000_000L;
    private final LinkedHashMap<CompletableFuture<Void>, Pending> queue = new LinkedHashMap<>();
    private final Set<CompletableFuture<Void>> active = new HashSet<>();
    private boolean draining;

    private record Pending(Supplier<CompletableFuture<Void>> operation, long submittedAtNanos) {}

    CompletableFuture<Void> submit(Supplier<CompletableFuture<Void>> operation) {
        var result = new CompletableFuture<Void>();
        synchronized (this) { queue.put(result, new Pending(operation, System.nanoTime())); }
        // 两个在途请求可能都已向 Chunky 让路，撤销的排队请求应立即释放路径和世界引用。
        result.whenComplete((ignored, failure) -> {
            if (result.isCancelled()) {
                synchronized (this) { queue.remove(result); }
            }
        });
        drain();
        return result;
    }

    private void drain() {
        synchronized (this) {
            if (draining) return;
            draining = true;
        }
        while (true) {
            Pending pending;
            CompletableFuture<Void> result;
            int activeCount;
            int queuedCount;
            synchronized (this) {
                if (active.size() >= 2 || queue.isEmpty()) {
                    draining = false;
                    return;
                }
                var entry = queue.pollFirstEntry();
                result = entry.getKey();
                if (result.isDone()) continue;
                pending = entry.getValue();
                active.add(result);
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
                source.whenComplete((ignored, failure) -> finish(result, failure));
                result.whenComplete((ignored, failure) -> {
                    if (result.isCancelled()) source.cancel(true);
                });
            } catch (Throwable failure) {
                finish(result, failure);
            }
        }
    }

    private void finish(CompletableFuture<Void> result, Throwable failure) {
        synchronized (this) { active.remove(result); }
        if (failure == null) result.complete(null);
        else result.completeExceptionally(failure);
        drain();
    }

    void cancelAll() {
        Set<CompletableFuture<Void>> pending;
        synchronized (this) {
            pending = new HashSet<>(active);
            pending.addAll(queue.keySet());
            queue.clear();
        }
        pending.forEach(task -> task.cancel(true));
    }
}
