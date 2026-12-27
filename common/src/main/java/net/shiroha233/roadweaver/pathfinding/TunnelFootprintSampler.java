/* 文件职责：以全路幅样本计算洞身覆土，沿可施工的引道寻找地表洞口。 */
package net.shiroha233.roadweaver.pathfinding;

import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 同一次提取的包络候选和低位洞身共用站序、路面高程、采样列与挖填限制。 */
public record TunnelFootprintSampler(List<RoadSegmentPlacement> segments, List<BlockPos> centers,
                                     List<Integer> targetY, Map<Long, AccurateHeightSample> samples,
                                     AccurateHeightSampler accurate, SurfaceGradeLimits limits) {
    /** 两端都保留扫描过的深挖引道，遇到禁入站就退回洞身一侧。 */
    public void appendTunnelWithSurfaceMouths(List<RoadSpan> result, boolean[] blocked,
                                              int buriedStart, int buriedEnd) {
        if (buriedEnd - buriedStart + 1 < limits.tunnelMinRun()) return;
        extendToMouths(result, blocked, buriedStart, buriedEnd);
    }

    private void extendToMouths(List<RoadSpan> result, boolean[] blocked, int buriedStart, int buriedEnd) {
        int leftMouth = buriedStart - 1;
        while (leftMouth >= 0 && !blocked[leftMouth] && !fullWidthSurfaceConnected(leftMouth)) leftMouth--;
        int rightMouth = buriedEnd + 1;
        while (rightMouth < centers.size() && !blocked[rightMouth] && !fullWidthSurfaceConnected(rightMouth)) rightMouth++;

        // 扫描到路端或跨越时仍保留整个深路堑，避免普通施工因挖方超限跳过这些站。
        int start = leftMouth < 0 || blocked[leftMouth] ? leftMouth + 1 : leftMouth;
        int end = rightMouth >= centers.size() || blocked[rightMouth] ? rightMouth - 1 : rightMouth;
        result.add(new RoadSpan(centers.get(start), centers.get(end), SpanType.TUNNEL));
        if (start != leftMouth || end != rightMouth) {
            PathSpanExtractor.LOGGER.warn("【深挖段未找到稳定地表洞口，仍保留隧道】 RoadWeaver retained deep-cut tunnel without stable surface mouths "
                            + "range={}..{} buried={}..{}",
                    start, end, buriedStart, buriedEnd);
        }
    }

    public static Map<Long, AccurateHeightSample> sampleTunnelFootprints(
            List<RoadSegmentPlacement> segments,
            List<BlockPos> centers,
            List<Integer> targetY,
            ServerLevel level,
            TerrainSamplingCache cache) {
        if (segments == null || level == null || cache == null) return Map.of();
        List<BlockPos> positions = footprintSamplePositions(segments, centers, targetY);
        if (positions.isEmpty()) return Map.of();
        // 只复用天然列。现场地面随施工变化，仍在本次选洞按新高程重新取证。
        var samples = cache.sampleValidationColumns(level, positions, ignored -> {}).samples();
        var loaded = net.shiroha233.roadweaver.pathlogic.construction.LoadedRoadFluids
                .captureGround(level, positions, targetY);
        var result = new Long2ObjectOpenHashMap<AccurateHeightSample>(samples);
        for (var position : positions) {
            long key = AccurateHeightSample.key(position.getX(), position.getZ());
            var sample = result.get(key);
            int actual = loaded.ground(position.getX(), position.getZ());
            // 已加载的建筑基础和地表改造会改变切深，不能仍按生成前的噪声高度取消洞身。
            // 湿列继续保留原有水面、海床语义，不能把建筑顶面伪装成干地。
            if (sample != null && sample.worldSurfaceWg() <= sample.oceanFloorWg()
                    && actual > sample.motionBlockingNoLeaves()) {
                result.put(key, new AccurateHeightSample(actual, actual, actual));
            }
        }
        return result;
    }

    /** 一次采齐铺面投影与洞壳两组列，避免后续验断面时出现未请求列。 */
    static List<BlockPos> footprintSamplePositions(List<RoadSegmentPlacement> segments, List<BlockPos> centers,
                                                   List<Integer> targetY) {
        if (segments == null || centers == null || targetY == null) return List.of();
        var columns = new Long2ObjectLinkedOpenHashMap<BlockPos>();
        int[] profile = targetY.stream().mapToInt(Integer::intValue).toArray();
        for (int i = 0; i < segments.size(); i++) {
            var segment = segments.get(i);
            if (segment == null) continue;
            if (segment.middlePos() != null) addColumn(columns, segment.middlePos());
            if (segment.positions() != null) for (var column : segment.positions()) addColumn(columns, column);
            var section = PlannedSectionBuilder.plannedSection(segment, i, centers, profile, i);
            if (section == null) continue;
            for (var column : section.road()) addColumn(columns, column);
            for (var column : section.shell()) addColumn(columns, column);
        }
        return new ArrayList<>(columns.values());
    }

    private static void addColumn(Long2ObjectLinkedOpenHashMap<BlockPos> columns, BlockPos position) {
        columns.putIfAbsent(AccurateHeightSample.key(position.getX(), position.getZ()), position);
    }

    /** 有采样时读取中心地表，缺列时沿用中心高程估计山体包络。 */
    int[] centerTerrainHeights() {
        int[] heights = new int[centers.size()];
        for (int i = 0; i < centers.size(); i++) {
            BlockPos center = centers.get(i);
            var sample = centerSample(i);
            heights[i] = accurate != null && sample != null ? accurate.surfaceHeight(sample)
                    : center == null ? Integer.MIN_VALUE : center.getY();
        }
        return heights;
    }

    boolean isWetStation(int index) {
        var sample = centerSample(index);
        return sample != null && sample.worldSurfaceWg() > sample.oceanFloorWg();
    }

    private AccurateHeightSample centerSample(int index) {
        var center = centers.get(index);
        if (center == null || samples == null || samples.isEmpty()) return null;
        return samples.get(AccurateHeightSample.key(center.getX(), center.getZ()));
    }

    /** 固定走廊的低位剖面可以形成宽山洞身，独立包络没有突起时仍按已有列验证候选。 */
    void appendLowProfileTunnels(List<RoadSpan> result, boolean[] crossing, int[] terrainHeight) {
        int[] profile = targetY.stream().mapToInt(Integer::intValue).toArray();
        int cover = Math.max(limits.tunnelCoreOverburden(), RoadTunnelBuilder.minOverburden());
        Cover[] sections = new Cover[segments.size()];
        boolean[] blocked = crossing.clone();
        for (int i = 0; i < sections.length; i++) {
            if (blocked[i]) continue;
            sections[i] = sectionCover(profile, i, (long) terrainHeight[i] - profile[i]);
            // 缺样和湿列不能被洞口外扩吞入；浅覆土仍可由原规则选择开放洞口。
            blocked[i] = sections[i] == null;
        }
        int start = -1;
        long runCover = Long.MAX_VALUE;
        boolean mandatory = false;
        for (int i = 0; i <= sections.length; i++) {
            var section = i < sections.length ? sections[i] : null;
            // 一两站的深切方也要保留原缓坡，并向两侧补洞口。侧壁浅覆土交给定稿判断半洞。
            if (section != null && (section.deepCut() || section.minimum() >= cover)) {
                if (start < 0) start = i;
                mandatory |= section.deepCut();
                runCover = Math.min(runCover, section.minimum());
            } else if (start >= 0) {
                if (mandatory || i - start >= limits.tunnelMinRun()) {
                    PathSpanExtractor.LOGGER.info("【低位剖面形成洞身候选】 [ROAD-TUNNEL-CORE] source=low_profile seg={}..{} stations={} minimumCover={} requiredCover={} deepCut={}",
                            start, i - 1, i - start, runCover, cover, mandatory);
                    extendToMouths(result, blocked, start, i - 1);
                }
                start = -1;
                runCover = Long.MAX_VALUE;
                mandatory = false;
            }
        }
    }

    /** 洞顶覆土检查整个外壳，普通路面明挖只检查中心和实际铺面，不计洞身外侧墙。 */
    private record Cover(long minimum, boolean deepCut) {}

    private Cover sectionCover(int[] profile, int index, long centerCut) {
        boolean deepCut = centerCut > RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH;
        if (accurate == null && (samples == null || samples.isEmpty())) {
            // 离线旧用例用中心Y提供地形夹具；实服缺任一断面列时不允许退回这个分支。
            return new Cover(centerCut, deepCut);
        }
        if (accurate == null || samples == null) return null;
        var section = PlannedSectionBuilder.plannedSection(segments.get(index), index, centers, profile, index);
        if (section == null || section.shell().isEmpty()) return null;
        long minimum = Long.MAX_VALUE;
        for (var column : section.shell()) {
            var sample = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
            if (sample == null || sample.worldSurfaceWg() > sample.oceanFloorWg()) return null;
            // 采样地表与海床共同提供保守覆土证据，逐列使用施工插值高度，不把水面算作岩顶。
            int surface = Math.min(accurate.surfaceHeight(sample), sample.oceanFloorWg());
            minimum = Math.min(minimum, (long) surface - column.getY());
        }
        // 弯道和斜坡的路肩高度按施工插值，与中心站高可能相差一格。
        if (!deepCut) {
            for (var column : section.road()) {
                var sample = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
                long cut = (long) accurate.surfaceHeight(sample) - column.getY();
                if (cut > RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH) {
                    deepCut = true;
                    break;
                }
            }
        }
        return new Cover(minimum, deepCut);
    }

    /** 洞口逐列沿用施工投影核对挖填，缺采和湿列保留给后续补采或水体规划。 */
    boolean fullWidthSurfaceConnected(int index) {
        int cutLimit = limits.cut(false);
        int fillLimit = limits.fill(false);
        if (accurate == null && (samples == null || samples.isEmpty())) {
            int fallbackOverburden = overburden(index);
            return fallbackOverburden <= cutLimit
                    && fallbackOverburden >= -fillLimit;
        }
        if (accurate == null || samples == null) return false;
        RoadSegmentPlacement segment = segments.get(index);
        if (segment == null || segment.positions() == null || segment.positions().isEmpty()) return false;
        // 洞口沿用洞身施工的逐列插值，弯道路肩不能用本站中心高度代替。
        for (BlockPos position : segment.positions()) {
            AccurateHeightSample sample = samples.get(AccurateHeightSample.key(position.getX(), position.getZ()));
            if (sample == null || sample.worldSurfaceWg() > sample.oceanFloorWg()) return false;
            var projection = RoadHeightInterpolator.pavingProjection(position, index, centers);
            int firstY = targetY.get(projection.segmentIndex());
            int roadY = (int) Math.round(firstY + projection.t()
                    * (targetY.get(projection.segmentIndex() + 1) - firstY));
            int terrainY = accurate.surfaceHeight(sample);
            if (terrainY - roadY > cutLimit
                    || roadY - terrainY > fillLimit) return false;
        }
        return true;
    }

    /** 路幅最深挖方用于对照历史覆土判据。 */
    int maximumFootprintOverburden(int index) {
        int roadY = targetY.get(index);
        RoadSegmentPlacement segment = segments.get(index);
        if (accurate == null || samples == null || samples.isEmpty()
                || segment == null || segment.positions() == null || segment.positions().isEmpty()) {
            return overburden(index);
        }
        int maximum = Integer.MIN_VALUE;
        for (BlockPos position : segment.positions()) {
            if (position == null) continue;
            AccurateHeightSample sample = samples.get(AccurateHeightSample.key(position.getX(), position.getZ()));
            int terrainY = sample != null ? accurate.surfaceHeight(sample) : centers.get(index).getY();
            maximum = Math.max(maximum, terrainY - roadY);
        }
        return maximum == Integer.MIN_VALUE ? overburden(index) : maximum;
    }

    private int overburden(int index) {
        BlockPos center = centers.get(index);
        Integer target = targetY.get(index);
        return center == null || target == null ? Integer.MAX_VALUE : center.getY() - target;
    }
}
