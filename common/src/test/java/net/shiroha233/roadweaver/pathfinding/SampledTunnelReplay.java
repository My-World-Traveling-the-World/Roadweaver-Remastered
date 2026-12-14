/* 文件职责：用保存的铺面和洞壳精采列复算桥涵水位与陆地隧道跨度。 */
package net.shiroha233.roadweaver.pathfinding;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

public final class SampledTunnelReplay {
    private SampledTunnelReplay() {}

    public static int waterSurface(RoadSegmentPlacement segment, Map<Long, AccurateHeightSample> samples) {
        return PathSpanExtractor.footprintWaterSurfaceY(segment, null, null, new Columns(samples), null, samples, null);
    }

    /** 改线后按实际铺面重新选桥、涵洞和干沟，不能搬用旧站号。 */
    public static List<RoadSpan> crossings(List<RoadSegmentPlacement> segments,
                                           Map<Long, AccurateHeightSample> samples, int depth) {
        var water = new PathSpanExtractor.WaterSamples(null, null, new Columns(samples), null, samples, null);
        var spans = new ArrayList<RoadSpan>();
        PathSpanExtractor.collectBridgeSpans(spans, segments,
                segments.stream().map(RoadSegmentPlacement::middlePos).toList(), water,
                PathSpanExtractor.InputSettings.capture(depth));
        return spans;
    }

    private record Columns(Map<Long, AccurateHeightSample> samples) implements PathTerrainField {
        private AccurateHeightSample sample(int x, int z) {
            var sample = samples.get(AccurateHeightSample.key(x, z));
            if (sample == null) throw new AssertionError("桥涵回放缺列 " + x + "," + z);
            return sample;
        }
        public int seaLevel() { return 63; }
        public int height(int x, int z) { return sample(x, z).worldSurfaceWg(); }
        public int oceanFloor(int x, int z) { return sample(x, z).oceanFloorWg(); }
        public boolean isColumnWater(int x, int z) { return height(x, z) > oceanFloor(x, z); }
        public boolean isNearWater(int x, int z, int distance) { throw new UnsupportedOperationException(); }
        public Holder<Biome> biome(int x, int z) { return null; }
        public boolean contains(int x, int z) { return samples.containsKey(AccurateHeightSample.key(x, z)); }
        public int step() { return 1; }
        public boolean hasAccurateSample(int x, int z) { return true; }
    }

    /** 从空跨度开始，按生产规则检查整幅岩盖和洞口，缺列保留为未知。 */
    public static List<RoadSpan> refine(List<RoadSegmentPlacement> segments, List<Integer> heights,
                                        Map<Long, AccurateHeightSample> samples) {
        return refine(List.of(), segments, heights, samples);
    }

    /** 真实水域已经选桥时，洞身选择也必须识别这些站的占地。 */
    public static List<RoadSpan> refine(List<RoadSpan> spans, List<RoadSegmentPlacement> segments,
                                        List<Integer> heights, Map<Long, AccurateHeightSample> samples) {
        return LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                spans, segments, heights, samples, offlineSampler(), false);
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
