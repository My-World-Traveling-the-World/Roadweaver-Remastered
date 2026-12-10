/* 文件职责：验证首次校验失败释放等待者，以及校验成功后的并行采样。 */
package net.shiroha233.roadweaver.pathfinding.sampling.opencl;

import org.junit.jupiter.api.Test;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class OpenCLSessionValidationTest {
    @Test
    void cpuFallbackDoesNotValidateOrUnlockLaterGpuRequests() {
        var state = new OpenCLSessionValidation();
        assertEquals(1, state.sample(false, () -> 1, value -> fail("CPU 结果不作 GPU 对照"), () -> false));
        var validations = new AtomicInteger();
        assertEquals(2, state.sample(false, () -> 2, value -> {
            validations.incrementAndGet();
            return value;
        }, () -> true));
        assertEquals(1, validations.get());
        assertEquals(3, state.sample(true, () -> 3, value -> fail("全量模式也跳过 CPU 降级"), () -> false));
    }

    @Test
    void failedFirstSamplingReleasesTheWaiterAndRetriesValidation() throws Exception {
        var state = new OpenCLSessionValidation();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var validations = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> state.sample(false, () -> {
                started.countDown();
                await(release);
                throw new CancellationException("首次采样被取消");
            }, value -> value));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var second = pool.submit(() -> state.sample(false, () -> 42, value -> {
                validations.incrementAndGet();
                return value;
            }));
            release.countDown();
            assertInstanceOf(CancellationException.class,
                    assertThrows(ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS)).getCause());
            assertEquals(42, second.get(5, TimeUnit.SECONDS));
            assertEquals(1, validations.get());
            assertEquals(43, state.sample(false, () -> 43, value -> fail("成功后不再重复会话校验")));
        } finally {
            release.countDown();
        }
    }

    @Test
    void validatorFailureAllowsTheNextRequestToValidate() {
        var state = new OpenCLSessionValidation();
        var failure = new IllegalStateException("CPU校验采样失败");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> state.sample(false, () -> 1, value -> { throw failure; })));
        assertEquals(3, state.sample(false, () -> 2, value -> value + 1));
    }

    @Test
    void validatedSessionAllowsIndependentSamplingOperationsToOverlap() throws Exception {
        var state = new OpenCLSessionValidation();
        state.sample(false, () -> 1, value -> value);
        var both = new CountDownLatch(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> state.sample(false, () -> {
                both.countDown(); await(both); return 1;
            }, value -> value));
            var second = pool.submit(() -> state.sample(false, () -> {
                both.countDown(); await(both); return 2;
            }, value -> value));
            assertEquals(1, first.get(5, TimeUnit.SECONDS));
            assertEquals(2, second.get(5, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) throw new AssertionError("并发操作未按时进入");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("测试等待被中断");
        }
    }
}
