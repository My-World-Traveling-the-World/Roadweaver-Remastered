/* 文件职责：离线验证开局硬件策略、设备枚举失败和跨周目 OpenCL 回退。 */
package net.shiroha233.roadweaver.pathfinding.sampling.opencl;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import net.shiroha233.roadweaver.runtime.CacheManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class OpenCLRuntimeFallbackTest {
    private static final String POLICY = "plaincraft.autotune.openclAllowed";
    private String previous;

    @BeforeEach
    void start() {
        previous = System.clearProperty(POLICY);
        OpenCLAvailability.resetForTests();
    }

    @AfterEach
    void stop() {
        if (previous == null) System.clearProperty(POLICY);
        else System.setProperty(POLICY, previous);
        OpenCLAvailability.resetForTests();
        OpenCLWorldSupport.clear();
    }

    @Test
    void hardwarePolicySkipsTheDriverEvenAfterSessionReset() {
        System.setProperty(POLICY, "false");
        OpenCLAvailability.reset();
        for (var preference : OpenCLDevicePreference.values()) {
            assertNull(OpenCLRuntime.tryOpen(preference, request -> fail("已关闭时不能访问原生设备")));
        }
        System.clearProperty(POLICY);
        assertTrue(OpenCLAvailability.isAvailable());
    }

    @Test
    void noFp64DeviceProbesOnceAcrossWarmupAndGameplayAndRetriesNextWorld() {
        var probes = new AtomicInteger();
        CacheManager.onServerStarting();
        for (int tile = 0; tile < 215; tile++) {
            if (tile == 182) CacheManager.onServerStarted();
            assertNull(OpenCLRuntime.tryOpen(OpenCLDevicePreference.AUTO, request -> {
                assertTrue(request.requireFp64());
                probes.incrementAndGet();
                return null;
            }));
        }
        assertEquals(1, probes.get());
        assertTrue(OpenCLAvailability.disabledReason().contains("FP64"));
        CacheManager.onServerStarting();
        assertTrue(OpenCLAvailability.isAvailable());
        assertNull(OpenCLRuntime.tryOpen(OpenCLDevicePreference.GPU, request -> {
            assertEquals(OpenCLDevicePreference.GPU, request.preference());
            probes.incrementAndGet();
            throw new UnsatisfiedLinkError("libOpenCL.so");
        }));
        assertEquals(2, probes.get());
        assertTrue(OpenCLAvailability.disabledReason().contains("libOpenCL"));
        assertNull(OpenCLRuntime.tryOpen(OpenCLDevicePreference.GPU, request -> fail("运行库缺失后重复探测")));
    }

    @Test
    void missingWindowsDriverReportsPlatformNeutralFallback() {
        assertNull(OpenCLRuntime.tryOpen(OpenCLDevicePreference.AUTO, request -> {
            throw new UnsatisfiedLinkError("Failed to locate library: OpenCL.dll");
        }));
        assertEquals("OpenCL 运行库加载失败", OpenCLAvailability.disabledReason());
    }

    @Test
    void cancelledAndFatalAttemptsDoNotDisableOpenClButKernelBuildFailureDoes() {
        var device = OpenCLDevicePreference.AUTO;
        assertThrows(CancellationException.class, () -> OpenCLRuntime.tryOpen(device, request -> {
            throw new CancellationException();
        }));
        assertThrows(AssertionError.class, () -> OpenCLRuntime.tryOpen(device, request -> {
            throw new AssertionError();
        }));
        try {
            assertThrows(CancellationException.class, () -> OpenCLRuntime.tryOpen(device, request -> {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("设备初始化期间被中断");
            }));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertTrue(OpenCLAvailability.isAvailable());
        assertNull(OpenCLRuntime.tryOpen(device, request -> {
            throw new IllegalStateException("clBuildProgram failed: -11");
        }));
        assertEquals("OpenCL kernel 编译失败", OpenCLAvailability.disabledReason());
    }

    @Test
    void deviceAllocationLimitAndConfiguredBudgetBothConstrainScratch() {
        long mib = 1L << 20;
        assertEquals(128 * mib, OpenCLCoarseHeightBatchSampler.scratchLimitBytes(2048 * mib, 128 * mib));
        assertEquals(64 * mib, OpenCLCoarseHeightBatchSampler.scratchLimitBytes(64 * mib, 128 * mib));
        assertEquals(128 * mib, OpenCLCoarseHeightBatchSampler.scratchLimitBytes(0L, 128 * mib));
        assertEquals(64 * mib, OpenCLCoarseHeightBatchSampler.scratchLimitBytes(64 * mib, 0L));
        assertEquals(0L, OpenCLCoarseHeightBatchSampler.scratchLimitBytes(0L, 0L));
    }
}
