/* 文件职责：验证自适应容量去抖与显式阶段调容的实际入口。 */
package net.shiroha233.roadweaver.runtime;

import org.junit.jupiter.api.Test;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

final class ThreadPoolCapacityDebounceTest {
    @Test
    void stableAdaptiveTargetIsAppliedAfterTheWindow() {
        var controller = new WorkerCapacityController();
        long start = 100;
        assertFalse(controller.settled(1, 3, start));
        assertFalse(controller.settled(1, 3, start + TimeUnit.SECONDS.toNanos(2)));
        assertTrue(controller.settled(1, 3, start + TimeUnit.SECONDS.toNanos(3)));
        assertFalse(controller.settled(3, 3, start + TimeUnit.SECONDS.toNanos(4)));
    }

    @Test
    void changingTargetsRestartTheWindowAndResetDropsPreviousIntent() {
        var controller = new WorkerCapacityController();
        assertFalse(controller.settled(1, 3, 10));
        assertFalse(controller.settled(1, 2, TimeUnit.SECONDS.toNanos(4)));
        assertFalse(controller.settled(1, 3, TimeUnit.SECONDS.toNanos(5)));
        controller.reset();
        assertFalse(controller.settled(1, 3, TimeUnit.SECONDS.toNanos(20)));
    }

    @Test
    void explicitCapacityChangesTakeEffectOnTheFirstCall() {
        boolean stopping = RoadLifecycle.isStopping();
        RoadLifecycle.beginStarting();
        int previous = ThreadPoolManager.currentSharedRuntimeThreads();
        int target = Math.min(ThreadPoolManager.maxRuntimeRoadThreads(), previous == 1 ? 2 : 1);
        try {
            ThreadPoolManager.setSharedRuntimeThreads(target);
            assertEquals(target, ThreadPoolManager.currentSharedRuntimeThreads());
        } finally {
            ThreadPoolManager.setSharedRuntimeThreads(previous);
            if (stopping) RoadLifecycle.beginStopping();
        }
    }
}
