package net.shiroha233.roadweaver.runtime;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.config.ConfigService;

/** 实际开启预检阶段，验证游玩线程上限不会遮蔽预检预算。 */
public final class PreflightExemptionGuardTest {
    private PreflightExemptionGuardTest() {}

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var performance = ConfigService.get().performance();
        int savedCap = performance.gameplayThreadCap();
        boolean savedPreflight = RuntimeLoadPolicy.isChunkyPreflightActive();
        try {
            performance.setGameplayThreadCap(1);
            RuntimeLoadPolicy.setChunkyPreflightActive(true);
            int expectedWorkers = RuntimeLoadPolicy.currentHeapUsageRatio() >= 0.88D ? 2
                    : Math.min(8, ThreadPoolManager.maxRuntimeRoadThreads());
            require(RuntimeLoadPolicy.recommendedRoadWorkerThreads() == expectedWorkers,
                    "预检线程数不应受游玩上限一线程限制");
            double heap = RuntimeLoadPolicy.currentHeapUsageRatio();
            int expectedLanes = heap >= 0.88D ? 1 : heap >= 0.80D ? 2 : heap >= 0.70D ? 4 : 8;
            require(RuntimeLoadPolicy.recommendedCoordinatorLanes(100, 100, 1) == expectedLanes,
                    "预检协调预算须按堆占用收缩，已有供给不得阻塞剩余区域");
            require(RuntimeLoadPolicy.recommendedCoordinatorLanes(0, 0, 1) == 0, "没有待办时不应派发");
        } finally {
            RuntimeLoadPolicy.setChunkyPreflightActive(savedPreflight);
            performance.setGameplayThreadCap(savedCap);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
