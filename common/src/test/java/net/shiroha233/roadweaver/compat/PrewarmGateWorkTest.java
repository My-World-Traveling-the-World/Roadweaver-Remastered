/* 文件职责：直接运行生产预热门，防止空等、调度失效和取消后继续轮询。 */
package net.shiroha233.roadweaver.compat;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import net.shiroha233.roadweaver.api.outgoing.GreatWallReadiness;
import net.shiroha233.roadweaver.api.outgoing.GreatWallReadinessRegistry;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PrewarmGateWorkTest {
    @Test void publicEntryWithoutInstalledWallReturnsAlreadyCompletedFuture() {
        assertFalse(GreatWallPrewarmCompat.wallPresent(), "离线环境必须确认没有安装长城");
        assertFalse(GreatWallPrewarmCompat.isAvailable());
        var gate = GreatWallPrewarmCompat.awaitPrewarmAsync();
        assertTrue(gate.isDone(), "生产入口不能仍先提交五秒宽限再返回");
        assertFalse(gate.isCompletedExceptionally());
    }

    @Test void registeredProviderStillRequiresWaitingWithoutFabricModInventory() {
        GreatWallReadinessRegistry.register(new GreatWallReadiness() {
            @Override public String ownerId() { return "prewarm-gate-test"; }
            @Override public boolean isReady() { return false; }
            @Override public boolean awaitReady(long timeoutMillis) { throw new AssertionError("只能非阻塞查询"); }
            @Override public String progressSignature() { return null; }
        });
        CompletableFuture<Void> gate = null;
        try {
            gate = GreatWallPrewarmCompat.awaitPrewarmAsync();
            assertFalse(gate.isDone(), "注册的 API 提供方也不能被无模组清单的快路径跳过");
        } finally {
            if (gate != null) gate.cancel(false);
            GreatWallReadinessRegistry.unregister("prewarm-gate-test");
        }
    }

    /** 手动推进一次轮询而不睡眠，确保断言真的跨过生产的时间边界。 */
    private static final class Fixture implements PrewarmGateWork.Probe, PrewarmGateWork.Scheduler {
        boolean required = true;
        boolean ready;
        boolean failed;
        boolean committed;
        String signature = "working";
        boolean reject;
        boolean throwOnSchedule;
        int queries;
        long millis;
        final ArrayDeque<Runnable> queue = new ArrayDeque<>();
        final List<PrewarmGateWork.Resolution> resolutions = new ArrayList<>();
        @Override public boolean required() { return required; }
        @Override public boolean ready() { queries++; return ready; }
        @Override public boolean terminalFailure() { return failed; }
        @Override public String signature() { return signature; }
        @Override public boolean startupCommitted() { return committed; }
        @Override public boolean schedule(Runnable task, long delayMillis) {
            if (throwOnSchedule) throw new RejectedExecutionException("stopped");
            if (reject) return false;
            queue.add(task);
            return true;
        }
        CompletableFuture<Void> start(long timeout) {
            return GreatWallPrewarmCompat.awaitPrewarmAsync(timeout, this, this,
                    () -> TimeUnit.MILLISECONDS.toNanos(millis), resolutions::add);
        }
        void pollAt(long time) {
            millis = time;
            assertFalse(queue.isEmpty(), "必须真正运行已提交的生产轮询");
            queue.remove().run();
        }
        void assertResolved(CompletableFuture<Void> gate, PrewarmGateWork.Resolution reason) {
            assertTrue(gate.isDone(), "门必须结案，不能只打印警告");
            assertFalse(gate.isCompletedExceptionally());
            assertEquals(List.of(reason), resolutions);
            assertTrue(queue.isEmpty(), "结案后不能继续安排查询");
        }
    }

    @Test void absentWallPassesWithoutSchedulingOrGrace() {
        Fixture f = new Fixture();
        f.required = false;
        f.assertResolved(f.start(0), PrewarmGateWork.Resolution.ABSENT);
        assertEquals(0, f.queries);
    }

    @Test void committedCurrentStartupSkipsGraceButFailureAndUnreadyStillWin() {
        Fixture published = new Fixture();
        published.ready = published.committed = true;
        var ready = published.start(0);
        published.pollAt(0);
        published.assertResolved(ready, PrewarmGateWork.Resolution.READY);
        Fixture pending = new Fixture();
        pending.committed = true;
        var waiting = pending.start(0);
        pending.pollAt(0);
        assertFalse(waiting.isDone(), "提交信号不能代替实时就绪复核");
        waiting.cancel(false);
        Fixture failed = new Fixture();
        failed.ready = failed.committed = failed.failed = true;
        var stopped = failed.start(0);
        failed.pollAt(0);
        assertTrue(stopped.isCompletedExceptionally());
        assertEquals(List.of(PrewarmGateWork.Resolution.WALL_FAILED), failed.resolutions);
    }
    @Test void confirmedWallFailureStopsTheStartupChainOnTheNextPoll() {
        Fixture f = new Fixture();
        var gate = RoadStartupGate.await(() -> true, () -> f.ready, () -> f.start(10_000),
                (task, delay) -> fail("河流就绪后应只轮询长城"));
        f.pollAt(0);
        assertFalse(gate.isDone());
        // 同时送入矛盾的就绪信号和不变的进度签名，防止失败被宽限、ready 或停滞规则遮住。
        f.ready = true;
        f.failed = true;
        f.pollAt(250);
        assertTrue(gate.isCompletedExceptionally(), "本次查询就必须结束，不能等停滞窗口");
        assertInstanceOf(GreatWallPrewarmCompat.WallPrewarmFailedException.class,
                assertThrows(CompletionException.class, gate::join).getCause());
        assertEquals(List.of(PrewarmGateWork.Resolution.WALL_FAILED), f.resolutions);
        assertTrue(f.queue.isEmpty(), "终态不能排下一次查询");
    }

    @Test void registeredFailureCannotPassTheRealReadyFastPath() {
        GreatWallReadinessRegistry.register(new GreatWallReadiness() {
            @Override public String ownerId() { return "prewarm-failure-test"; }
            @Override public boolean isReady() { return true; }
            @Override public boolean isTerminalFailure() { return true; }
            @Override public boolean awaitReady(long timeoutMillis) { throw new AssertionError("不能阻塞"); }
            @Override public String progressSignature() { return null; }
        });
        try {
            // 假提供方故意矛盾，生产快路径也必须让失败优先。
            assertFalse(GreatWallPrewarmCompat.isPrewarmComplete());
            var gate = GreatWallPrewarmCompat.awaitPrewarmAsync().orTimeout(5, TimeUnit.SECONDS);
            assertInstanceOf(GreatWallPrewarmCompat.WallPrewarmFailedException.class,
                    assertThrows(CompletionException.class, gate::join).getCause());
        } finally {
            GreatWallReadinessRegistry.unregister("prewarm-failure-test");
        }
    }

    @Test void installedWallKeepsStartupGraceAndWaitsForRealCompletion() {
        Fixture f = new Fixture();
        f.ready = true;
        var gate = f.start(0);
        f.pollAt(0);
        f.pollAt(4999);
        assertFalse(gate.isDone(), "过早 ready 不能绕开长城 request 的启动窗口");
        f.ready = false;
        f.pollAt(5000);
        assertFalse(gate.isDone());
        f.ready = true;
        f.pollAt(5250);
        f.assertResolved(gate, PrewarmGateWork.Resolution.READY);
    }

    @Test void firstSubmissionFailureAlwaysCompletesReturnedFuture() {
        for (boolean throwing : List.of(false, true)) {
            Fixture f = new Fixture();
            f.reject = true;
            f.throwOnSchedule = throwing;
            f.assertResolved(f.start(0), PrewarmGateWork.Resolution.POLLER_UNAVAILABLE);
            assertEquals(0, f.queries);
        }
    }

    @Test void laterSubmissionFailureAlsoCompletesTheGate() {
        Fixture f = new Fixture();
        var gate = f.start(0);
        f.reject = true;
        f.pollAt(0);
        f.assertResolved(gate, PrewarmGateWork.Resolution.POLLER_UNAVAILABLE);
    }

    @Test void cancelStopsQueuedPollBeforeQueryingOrRearming() {
        Fixture f = new Fixture();
        var gate = f.start(0);
        f.pollAt(0);
        assertTrue(gate.cancel(false));
        f.pollAt(250);
        assertEquals(1, f.queries);
        assertTrue(f.queue.isEmpty());
        assertTrue(f.resolutions.isEmpty(), "取消不能伪装成成功就绪");
    }

    @Test void explicitTimeoutHasItsOwnObservableResolution() {
        Fixture f = new Fixture();
        var gate = f.start(1000);
        f.pollAt(999);
        assertFalse(gate.isDone());
        f.pollAt(1000);
        f.assertResolved(gate, PrewarmGateWork.Resolution.TIMEOUT);
    }

    @Test void actualProgressResetsDefaultTenMinuteStallWindow() {
        Fixture f = new Fixture();
        var gate = f.start(0);
        f.pollAt(0);
        f.signature = "next-stage";
        f.pollAt(599999);
        f.pollAt(600000);
        assertFalse(gate.isDone(), "有真实进展不能仍按起点判停滞");
        f.pollAt(1199999);
        f.assertResolved(gate, PrewarmGateWork.Resolution.STALLED);
    }

    @Test void missingProgressSignalUsesAbsoluteCapInsteadOfStall() {
        Fixture f = new Fixture();
        f.signature = null;
        var gate = f.start(0);
        f.pollAt(0);
        f.pollAt(600000);
        f.pollAt(1799999);
        assertFalse(gate.isDone());
        f.pollAt(1800000);
        f.assertResolved(gate, PrewarmGateWork.Resolution.ABSOLUTE_CAP);
    }

    @Test void disabledStallWindowStillEndsADeadProvider() {
        var f = new Fixture();
        var gate = PrewarmGateWork.await(f, f, () -> TimeUnit.MILLISECONDS.toNanos(f.millis), f.resolutions::add,
                new PrewarmGateWork.Limits(250, 0, 0, 1000), 0);
        f.pollAt(0);
        f.pollAt(1000);
        f.assertResolved(gate, PrewarmGateWork.Resolution.ABSOLUTE_CAP);
    }

    @Test void progressingWallCanFinishAfterThirtyMinutes() {
        Fixture f = new Fixture();
        var gate = f.start(0);
        f.pollAt(0);
        f.signature = "new-progress";
        f.pollAt(1800000);
        assertFalse(gate.isDone());
        f.ready = true;
        f.pollAt(1800250);
        f.assertResolved(gate, PrewarmGateWork.Resolution.READY);
    }
}
