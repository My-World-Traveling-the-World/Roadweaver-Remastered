/* 文件职责：验证走廊排队取消不泄漏名额，清理与同步完成不会卡死队列。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CorridorSnapshotQueueTest {
    @Test
    void cancellingWaitingCorridorsDoesNotConsumeTheTwoActiveSlots() throws ReflectiveOperationException {
        var queue = new CorridorSnapshotQueue();
        var a = new CompletableFuture<Void>();
        var b = new CompletableFuture<Void>();
        queue.submit(() -> a);
        queue.submit(() -> b);
        var calls = new AtomicInteger();
        for (int i = 0; i < 10; i++) queue.submit(() -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }).cancel(true);
        var waiting = CorridorSnapshotQueue.class.getDeclaredField("queue");
        waiting.setAccessible(true);
        assertTrue(((java.util.Map<?, ?>) waiting.get(queue)).isEmpty(), "在途任务仍暂停时立即释放排队路径");
        var next = queue.submit(() -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });
        assertFalse(next.isDone());
        a.complete(null);
        assertTrue(next.isDone());
        assertEquals(1, calls.get());
        b.complete(null);
        assertTrue(queue.submit(() -> CompletableFuture.completedFuture(null)).isDone());
    }

    @Test
    void cancelledActiveWorkAndWorldCleanupReleaseTheQueue() {
        var queue = new CorridorSnapshotQueue();
        var source = new CompletableFuture<Void>();
        var active = queue.submit(() -> source);
        active.cancel(true);
        assertTrue(source.isCancelled());
        var later = new CompletableFuture<Void>();
        queue.submit(() -> later);
        queue.cancelAll();
        assertTrue(later.isCancelled());
        assertTrue(queue.submit(() -> CompletableFuture.completedFuture(null)).isDone());
    }

    @Test
    void queuedImmediateCompletionsDrainWithoutRecursiveStackGrowth() {
        var queue = new CorridorSnapshotQueue();
        var a = new CompletableFuture<Void>();
        var b = new CompletableFuture<Void>();
        queue.submit(() -> a);
        queue.submit(() -> b);
        List<CompletableFuture<Void>> pending = new ArrayList<>();
        for (int i = 0; i < 10000; i++) pending.add(queue.submit(() -> CompletableFuture.completedFuture(null)));
        a.complete(null);
        assertTrue(pending.stream().allMatch(CompletableFuture::isDone));
        b.complete(null);
    }
}
