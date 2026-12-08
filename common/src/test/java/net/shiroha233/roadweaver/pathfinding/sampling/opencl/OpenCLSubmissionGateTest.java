/* 文件职责：验证设备等待取消保留中断，后续任务仍可提交。 */
package net.shiroha233.roadweaver.pathfinding.sampling.opencl;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class OpenCLSubmissionGateTest {
    @Test
    void interruptedWaiterCancelsWithoutTakingTheDeviceOrLeavingPriorityBehind() throws Exception {
        var gate = new OpenCLSubmissionGate();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var observed = new AtomicReference<Throwable>();
        var interrupted = new AtomicBoolean();
        Thread owner = new Thread(() -> gate.submit(OpenCLSubmissionPriority.COARSE, () -> {
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            return 1;
        }));
        Thread waiter = new Thread(() -> {
            try { gate.submit(OpenCLSubmissionPriority.ACCURATE, () -> fail("取消等待者不能占设备")); }
            catch (Throwable failure) { observed.set(failure); interrupted.set(Thread.currentThread().isInterrupted()); }
        });
        try {
            owner.start();
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            waiter.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (gate.waitingAccurateSubmissions() == 0 && System.nanoTime() < deadline) Thread.yield();
            assertEquals(1, gate.waitingAccurateSubmissions());
            waiter.interrupt();
            waiter.join(3000);
            assertFalse(waiter.isAlive());
            assertInstanceOf(CancellationException.class, observed.get());
            assertTrue(interrupted.get());
            assertEquals(0, gate.waitingAccurateSubmissions());
        } finally {
            release.countDown();
            waiter.interrupt();
            owner.join(3000);
            waiter.join(3000);
        }
        assertEquals(7, gate.submit(OpenCLSubmissionPriority.COARSE, () -> 7));
    }
}
