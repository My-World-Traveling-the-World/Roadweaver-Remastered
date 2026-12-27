/* 文件职责：验证开局批量提交失败的取消收尾，以及精采预取的致命异常传播。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.core.BlockPos;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class InitialTaskSubmissionsTest {
    @Test
    void entireWaveRunsWhileTheFirstRouteIsStillWaiting() throws Exception {
        var started = new java.util.concurrent.CountDownLatch(4);
        var releaseFirst = new java.util.concurrent.CountDownLatch(1);
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            try {
                var results = InitialTaskSubmissions.submit(4, index -> workers.submit(() -> {
                    started.countDown();
                    if (index == 0) releaseFirst.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    return index;
                }));
                assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
                for (int i = 1; i < results.size(); i++) {
                    assertEquals(i, results.get(i).get(5, java.util.concurrent.TimeUnit.SECONDS));
                }
                assertFalse(results.getFirst().isDone());
                releaseFirst.countDown();
                assertEquals(0, results.getFirst().get());
            } finally {
                releaseFirst.countDown();
            }
        }
    }

    @Test
    void failedRouteStillAllowsIndependentWorkInTheSameWave() {
        var results = InitialTaskSubmissions.submit(3, index -> index == 1
                ? CompletableFuture.<Integer>failedFuture(new IllegalArgumentException("单路失败"))
                : CompletableFuture.completedFuture(index));
        assertEquals(0, results.getFirst().join());
        assertTrue(results.get(1).isCompletedExceptionally());
        assertEquals(2, results.getLast().join());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4096, 4363, 8193, 20000})
    void prefetchSlicesPreserveColumnOrderAndBalanceTheTail(int size) {
        var positions = new ArrayList<BlockPos>();
        for (int x = 0; x < size; x++) positions.add(new BlockPos(x, 0, -x));
        int limit = InitialGenManager.INITIAL_HEIGHT_PREFETCH_BATCH_COLUMNS;
        int batches = Math.ceilDiv(size, limit);
        var visited = new ArrayList<BlockPos>();
        for (int batch = 0; batch < batches; batch++) {
            var slice = InitialRouteSubmitOps.prefetchSlice(positions, batch, batches);
            assertTrue(slice.size() <= limit);
            assertTrue(slice.size() == size / batches || slice.size() == Math.ceilDiv(size, batches));
            visited.addAll(slice);
        }
        assertEquals(positions, visited);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void partialSubmissionFailureCancelsPendingButPreservesCompletedTasks(boolean fatal) {
        var completed = CompletableFuture.completedFuture("已完成");
        var pending = new CompletableFuture<String>();
        Throwable failure = fatal ? new AssertionError("提交失败") : new RejectedExecutionException("线程池拒绝");
        Throwable thrown = assertThrows(failure.getClass(), () -> InitialTaskSubmissions.submit(3, index -> {
            if (index == 0) return completed;
            if (index == 1) return pending;
            if (failure instanceof Error error) throw error;
            throw (RuntimeException) failure;
        }));
        assertSame(failure, thrown);
        assertTrue(pending.isCancelled(), "提交中途失败不能留下无人收集的已提交任务");
        assertEquals("已完成", completed.join());
    }

    @Test
    void successfulSubmissionKeepsOrderAndLeavesPendingTasksForTheCollector() {
        var first = new CompletableFuture<String>();
        var second = new CompletableFuture<String>();
        var result = InitialTaskSubmissions.submit(2, index -> index == 0 ? first : second);
        assertEquals(List.of(first, second), result);
        assertFalse(first.isCancelled());
        assertFalse(second.isCancelled());
    }

    @Test
    void wrappedFatalPrefetchFailureStopsTheBatchAndCancelsRemainingWork() {
        var fatal = new AssertionError("精采内核致命失败");
        Future<?> failed = CompletableFuture.failedFuture(new CompletionException(fatal));
        var pending = new CompletableFuture<Void>();
        assertSame(fatal, assertThrows(AssertionError.class, () -> InitialRouteSubmitOps.awaitHeightPrefetch(
                List.of(failed, pending), future -> {
                    if (future == failed) throw new ExecutionException(new CompletionException(fatal));
                    fail("致命错误后不得继续等待其余预取任务");
                }, () -> false, "8")));
        assertTrue(pending.isCancelled());
    }
}
