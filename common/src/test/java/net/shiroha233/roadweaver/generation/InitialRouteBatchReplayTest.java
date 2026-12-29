/* 文件职责：验证开局路线批次对普通失败、任务取消和等待中断的回放语义。 */
package net.shiroha233.roadweaver.generation;

import java.util.AbstractList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class InitialRouteBatchReplayTest {
    private static final StructureConnection CONNECTION = new StructureConnection(
            BlockPos.ZERO, new BlockPos(40, 0, 0));

    @Test
    void waitingForOneSlowRouteReadsTheSubmissionListOnlyOnce() {
        var fast = new StructureConnection(BlockPos.ZERO, new BlockPos(0, 0, 40));
        var ready = new InitialGenManager.GenResult(PlannedPathKey.of(fast), fast,
                RoadGenerationService.InitialTaskResult.FAILED, null);
        var slow = new CompletableFuture<InitialGenManager.GenResult>();
        var jobs = List.of(slow, CompletableFuture.completedFuture(ready));
        var submissions = new AbstractList<Future<InitialGenManager.GenResult>>() {
            int reads;

            @Override public int size() { return jobs.size(); }
            @Override public Future<InitialGenManager.GenResult> get(int index) {
                reads++;
                return jobs.get(index);
            }
        };
        var polls = new AtomicInteger();
        var wait = new InitialRoadWait(ignored -> {
            if (polls.incrementAndGet() == 3) slow.completeExceptionally(new IllegalStateException("slow route"));
        });

        var batch = InitialRouteSubmitOps.collectInitialRouteBatch(
                null, List.of(CONNECTION, fast), -1, submissions, wait);

        assertEquals(3, polls.get());
        assertEquals(jobs.size(), submissions.reads, "等待和监控日志都只读取待办项");
        assertEquals(Set.of(PlannedPathKey.of(CONNECTION), ready.originalKey()), batch.results().keySet());
        assertSame(ready, batch.results().get(ready.originalKey()));
    }

    @Test
    void ordinaryWorkerFailureBecomesRetryableRouteResult() {
        var failed = CompletableFuture.<InitialGenManager.GenResult>failedFuture(
                new IllegalStateException("worker failed"));

        var batch = InitialRouteSubmitOps.collectInitialRouteBatch(
                null, List.of(CONNECTION), -1, List.of(failed), new InitialRoadWait(null));

        var result = batch.results().get(PlannedPathKey.of(CONNECTION));
        assertEquals(RoadGenerationService.InitialTaskResult.FAILED, result.result());
        assertNull(result.road());
        assertTrue(batch.roads().isEmpty());
    }

    @Test
    void cancellationWrappedByWorkerFailureAbortsAndCancelsSiblingTasks() {
        var cancellation = new CancellationException("worker cancelled");
        var stopped = new CompletableFuture<InitialGenManager.GenResult>();
        stopped.completeExceptionally(new CompletionException(cancellation));
        var pending = new CompletableFuture<InitialGenManager.GenResult>();

        var thrown = assertThrows(CancellationException.class, () ->
                InitialRouteSubmitOps.collectInitialRouteBatch(
                        null, List.of(CONNECTION, CONNECTION), -1, List.of(stopped, pending),
                        new InitialRoadWait(null)));

        assertSame(cancellation, thrown);
        assertTrue(pending.isCancelled());
    }

    @Test
    void interruptedBatchWaitCancelsPendingTasksAndPreservesInterrupt() {
        var pending = new CompletableFuture<InitialGenManager.GenResult>();
        var wait = new InitialRoadWait(ignored -> Thread.currentThread().interrupt());

        try {
            assertThrows(CancellationException.class, () ->
                    InitialRouteSubmitOps.collectInitialRouteBatch(
                            null, List.of(CONNECTION), -1, List.of(pending), wait));
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(pending.isCancelled());
        } finally {
            Thread.interrupted();
        }
    }
}
