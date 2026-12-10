/* 文件职责：验证开局路线批次对普通失败、任务取消和等待中断的回放语义。 */
package net.shiroha233.roadweaver.generation;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class InitialRouteBatchReplayTest {
    private static final StructureConnection CONNECTION = new StructureConnection(
            BlockPos.ZERO, new BlockPos(40, 0, 0));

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
