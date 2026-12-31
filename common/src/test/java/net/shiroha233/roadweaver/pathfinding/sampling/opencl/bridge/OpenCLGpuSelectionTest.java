/* 文件职责：离线验证多平台显卡枚举顺序和自动模式的设备限制。 */
package net.shiroha233.roadweaver.pathfinding.sampling.opencl.bridge;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class OpenCLGpuSelectionTest {
    private final OpenCLBridge.GpuCandidate integrated = new OpenCLBridge.GpuCandidate(1, 1, 16L << 30, true);
    private final OpenCLBridge.GpuCandidate discrete = new OpenCLBridge.GpuCandidate(2, 2, 8L << 30, false);

    @Test
    void automaticSelectionFallsBackWhenOnlyALimitedDeviceCanRunTheKernel() {
        assertFalse(integrated.preferredOver(null, true));
        assertTrue(integrated.preferredOver(null, false));
        assertTrue(discrete.preferredOver(null, true));
    }

    @Test
    void dedicatedGpuWinsOverLargerSharedMemoryInEitherOrder() {
        assertTrue(discrete.preferredOver(integrated, false));
        assertFalse(integrated.preferredOver(discrete, false));
        var larger = new OpenCLBridge.GpuCandidate(3, 3, 12L << 30, false);
        assertTrue(larger.preferredOver(discrete, true));
        assertFalse(discrete.preferredOver(larger, true));
        assertFalse(discrete.preferredOver(discrete, true));
    }
}
