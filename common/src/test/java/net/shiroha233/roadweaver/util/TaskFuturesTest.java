/* 文件职责：验证异步阶段的取消归属、失败传播及阶段切换。 */
package net.shiroha233.roadweaver.util;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TaskFuturesTest {
    @Test void cancellationBeforeTheFirstStageCompletesCancelsOwnedWork() {
        var first = new CompletableFuture<Integer>();
        var calls = new AtomicInteger();
        var result = TaskFutures.compose(first, value -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(value + 1);
        });
        assertTrue(result.cancel(true));
        assertTrue(first.isCancelled());
        first.complete(1);
        assertEquals(0, calls.get());
    }

    @Test void cancellationAfterTheTransitionCancelsTheCurrentStage() {
        var second = new CompletableFuture<Integer>();
        var result = TaskFutures.compose(CompletableFuture.completedFuture(1), value -> second);
        result.cancel(true);
        assertTrue(second.isCancelled());
    }

    @Test void successfulStagesReturnTheirActualResult() {
        assertEquals(7, TaskFutures.compose(CompletableFuture.completedFuture(3),
                value -> CompletableFuture.completedFuture(value + 4)).join());
    }

    @Test void stageFailuresRetainTheOriginalCause() {
        var failure = new IllegalStateException("结构预测失败");
        var result = TaskFutures.compose(CompletableFuture.<Integer>failedFuture(failure),
                value -> fail("失败阶段不得启动后续工作"));
        assertSame(failure, assertThrows(java.util.concurrent.CompletionException.class, result::join).getCause());
    }

    @Test void cancellationDuringContinuationCreationCancelsTheLateStage() {
        var first = new CompletableFuture<Integer>();
        var next = new CompletableFuture<Integer>();
        var result = new java.util.concurrent.atomic.AtomicReference<CompletableFuture<Integer>>();
        result.set(TaskFutures.compose(first, value -> {
            result.get().cancel(true);
            return next;
        }));
        first.complete(1);
        assertTrue(next.isCancelled());
        assertTrue(result.get().isCancelled());
    }
}
