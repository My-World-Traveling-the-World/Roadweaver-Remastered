/* 文件职责：用保存的铺面和洞壳精采列复算陆地隧道跨度。 */
package net.shiroha233.roadweaver.pathfinding;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;

public final class SampledTunnelReplay {
    private SampledTunnelReplay() {}

    /** 从空跨度开始，按生产规则检查整幅岩盖和洞口，缺列保留为未知。 */
    public static List<RoadSpan> refine(List<RoadSegmentPlacement> segments, List<Integer> heights,
                                        Map<Long, AccurateHeightSample> samples) {
        return LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                List.of(), segments, heights, samples, offlineSampler(), false);
    }

    /** 采样器的构造器仅在采样包内可见。测试后端只允许使用回放提供的列。 */
    static AccurateHeightSampler offlineSampler() {
        try {
            var constructor = AccurateHeightSampler.class.getDeclaredConstructor(
                    ServerLevel.class, AccurateHeightBackend.class);
            constructor.setAccessible(true);
            return constructor.newInstance(null, new AccurateHeightBackend() {
                @Override
                public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
                    return Map.of();
                }

                @Override
                public String backendName() {
                    return "fixture";
                }
            });
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("无法创建隧道回放采样器", failure);
        }
    }
}
