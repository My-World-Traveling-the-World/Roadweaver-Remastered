/* 文件职责：验证严格预热超时和取消的实际等待入口。 */
package net.shiroha233.roadweaver.compat;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StreamsPrewarmWaitTest {
    @Test
    void strictTimeoutFailsAndOrdinaryPrewarmCanContinue() {
        var waiting = new CompletableFuture<Void>();
        var failure = assertThrows(CompletionException.class,
                () -> StreamsReflowingCompat.awaitPrewarm(waiting, true, 0));
        assertInstanceOf(TimeoutException.class, failure.getCause());
        assertDoesNotThrow(() -> StreamsReflowingCompat.awaitPrewarm(waiting, false, 0));
        assertFalse(waiting.isCancelled(), "超时的共享预热仍可被其他道路复用");
    }

    @Test
    void cancellationDoesNotConsumeTheRealFailureLogSlot() throws Exception {
        var field = StreamsReflowingCompat.class.getDeclaredField("FAILURE_LOGGED");
        field.setAccessible(true);
        var logged = (AtomicBoolean) field.get(null);
        boolean previous = logged.getAndSet(false);
        try {
            assertThrows(CancellationException.class, () -> StreamsReflowingCompat.awaitPrewarm(
                    CompletableFuture.failedFuture(new CancellationException()), false, 10));
            assertFalse(logged.get());
            StreamsReflowingCompat.awaitPrewarm(CompletableFuture.failedFuture(new IllegalStateException("真实失败")), false, 10);
            assertTrue(logged.get());
        } finally {
            logged.set(previous);
        }
    }

    @Test
    void interruptedCompletedWaitStillCancelsAndKeepsTheInterrupt() {
        try {
            Thread.currentThread().interrupt();
            assertThrows(CancellationException.class, () -> StreamsReflowingCompat.awaitPrewarm(
                    CompletableFuture.completedFuture(null), true, 10));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
