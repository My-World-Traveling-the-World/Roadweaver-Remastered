/* 文件职责：验证实际异步轮次和发布入口把任务换代与中断作为取消处理。 */
package net.shiroha233.roadweaver.planning;

import java.util.List;
import java.util.concurrent.CancellationException;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.pathlogic.structures.PrepareTiming;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlanningCancellationTest {
    @Test
    void staleAsyncTopologyRoundFailsBeforeReadingTheWorld() {
        var future = AsyncPlanningOps.planRectRound(null, ThreadPoolManager.currentEpoch() - 1,
                new int[]{0, 0, 16, 16}, ThreadPoolManager.TaskRole.PLANNING, false, List.of(),
                new RoadPlanningService.AsyncPlanningTiming(), false,
                new RoadPlanningService.AdaptivePlanState(512, 512), new PrepareTiming());
        var failure = assertThrows(RuntimeException.class, future::join);
        assertInstanceOf(CancellationException.class, net.shiroha233.roadweaver.util.TaskFailures.unwrap(failure));
    }

    @Test
    void interruptedPublicationCannotReturnAnEmptySuccess() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> PlanningBoundsOps.publishIncomingConnectionsAsync(
                    null, ThreadPoolManager.currentEpoch(), List.of()));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
