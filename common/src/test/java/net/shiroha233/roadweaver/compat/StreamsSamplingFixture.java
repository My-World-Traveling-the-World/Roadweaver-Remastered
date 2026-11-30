package net.shiroha233.roadweaver.compat;

import dev.streamsreflowing.api.RiverPlanApi;
import java.util.List;
import java.util.function.BiFunction;

/** 各模块共用真的道路采样会话，只替换河流提供方，避免注册全局接口影响其他用例。 */
public final class StreamsSamplingFixture {
    public static final RiverPlanApi.Column NO_RIVER =
            new RiverPlanApi.Column(false, false, Integer.MIN_VALUE, Integer.MIN_VALUE, 0, 0);
    public static final RiverPlanApi.Lake NO_LAKE = new RiverPlanApi.Lake(false, Integer.MIN_VALUE, Integer.MIN_VALUE);

    private StreamsSamplingFixture() {}

    public static StreamsReflowingCompat.SamplingSession open(BiFunction<Integer, Integer, RiverPlanApi.Column> columns,
            BiFunction<Integer, Integer, RiverPlanApi.Lake> lakes) {
        var provider = new RiverPlanApi.Session() {
            public Object identity() { return this; }
            public RiverPlanApi.Column column(int x, int z) { return columns.apply(x, z); }
            public RiverPlanApi.Lake lake(int x, int z) { return lakes.apply(x, z); }
            public List<RiverPlanApi.Plate> platesNear(double x, double z, double radius) { return List.of(); }
            public void prewarm(RiverPlanApi.Plate plate) {}
            public RiverPlanApi.Startup startup() {
                return new RiverPlanApi.Startup(1, RiverPlanApi.Phase.COMPLETE, "");
            }
        };
        return session(new StreamsPlanContractAccess(), provider, false);
    }

    public static StreamsReflowingCompat.SamplingSession failedSession() {
        return session(null, null, true);
    }

    private static StreamsReflowingCompat.SamplingSession session(StreamsPlanAccess access, Object provider,
            boolean failed) {
        try {
            var constructor = StreamsReflowingCompat.SamplingSession.class.getDeclaredConstructor(
                    StreamsPlanAccess.class, Object.class, boolean.class);
            constructor.setAccessible(true);
            return constructor.newInstance(access, provider, failed);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("无法在测试中建立真实河流采样会话", error);
        }
    }
}
