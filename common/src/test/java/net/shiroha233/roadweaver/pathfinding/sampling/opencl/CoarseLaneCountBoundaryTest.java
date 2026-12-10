package net.shiroha233.roadweaver.pathfinding.sampling.opencl;

import net.shiroha233.roadweaver.pathfinding.sampling.opencl.bridge.OpenCLBridge;

/** 直接调用生产通道决策，覆盖驱动保留显存、取整边界和非显卡设备。 */
public final class CoarseLaneCountBoundaryTest {
    private CoarseLaneCountBoundaryTest() {}

    public static void main(String[] args) {
        assertLanes(null, 1);
        assertLanes(new OpenCLBridge.DeviceInfo("处理器", false, true, 16L << 30, 0, 0), 1);
        long[][] cases = {{-1, 2}, {0, 2}, {1L << 20, 1}, {4L << 30, 1},
                {(6L << 30) - 1, 1}, {6L << 30, 2}, {8188L << 20, 2},
                {8L << 30, 2}, {12L << 30, 3}, {16L << 30, 4}, {Long.MAX_VALUE, 4}};
        for (long[] sample : cases) {
            assertLanes(new OpenCLBridge.DeviceInfo("离线显卡", true, true, sample[0], 0, 0), (int) sample[1]);
        }
    }

    private static void assertLanes(OpenCLBridge.DeviceInfo device, int expected) {
        int actual = OpenCLCoarseHeightBatchSampler.recommendedCoarseLaneCount(device);
        if (actual != expected) throw new AssertionError("设备=" + device + " 预期=" + expected + " 实际=" + actual);
    }
}
