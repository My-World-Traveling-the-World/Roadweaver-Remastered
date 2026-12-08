/* 文件职责：隧道洞口与覆盖层采样 —— 判断这一段挖得出来、覆土够不够。 */
package net.shiroha233.roadweaver.pathfinding;

import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

// 仍留在其它同包类里的常量与工具（包内可见）。

/**
 * 隧道洞口与覆盖层采样。
 *
 * <h2>为什么洞口要单独算</h2>
 * <p>隧道不能凭空出现在山体中间 —— 两端必须有<b>露天的洞口</b>，
 * 否则施工时那段路会埋在山里、玩家看不到入口。
 * {@code appendTunnelWithSurfaceMouths} 就是把跨度两端各加一段露天段。</p>
 *
 * <h2>覆盖层为什么要按 footprint 采</h2>
 * <p>只看中心线的覆土量会偏乐观：路有宽度，中心线上面有 7 格岩体时,
 * 路边缘可能已经削穿了山顶。所以按 {@code tunnelFootprintRadius} 逐列采样，
 * 取<b>最小</b>覆土（{@code maximumFootprintOverburden} 取的是需要的最严值）。</p>
 *
 */
public final class TunnelFootprintSampler {
    public static void appendTunnelWithSurfaceMouths(List<RoadSpan> result,
            List<RoadSegmentPlacement> segments,
            List<BlockPos> centers, List<Integer> targetY, boolean[] bridge,
            Map<Long, AccurateHeightSample> samples,
            AccurateHeightSampler accurate,
            int buriedStart, int buriedEnd,
            SurfaceGradeLimits limits) {
        if (buriedEnd - buriedStart + 1 < PathSpanExtractor.TUNNEL_RUN_MIN_LENGTH) return;

        // 隧道包含完整引道直到最后的地表高度站，开放洞口由施工器处理，避免只保留深覆土核心而在路面与洞身间埋下断口。

        int leftMouth = buriedStart - 1;
        while (leftMouth >= 0 && !bridge[leftMouth]
                && !fullWidthSurfaceConnected(segments, centers, targetY, samples, accurate,
                leftMouth, limits)) leftMouth--;
        int rightMouth = buriedEnd + 1;
        while (rightMouth < centers.size() && !bridge[rightMouth]
                && !fullWidthSurfaceConnected(segments, centers, targetY, samples, accurate,
                rightMouth, limits)) rightMouth++;

        if (leftMouth < 0 || rightMouth >= centers.size()
                || bridge[Math.max(0, Math.min(bridge.length - 1, leftMouth))]
                || bridge[Math.max(0, Math.min(bridge.length - 1, rightMouth))]) {
            // 持续深路堑即使未找到平整地表洞口也保留隧道分类，避免退回普通施工后被深挖限制逐站跳过。

            // 搜索已经确认中间全是无法按地表施工的引道；只留洞身±1会把这些深挖站丢回普通铺路。
            // 扫描遇桥即停，边界向内一站，不能借修复吞掉相邻桥或越过路端。
            int fallbackStart = Math.max(0, leftMouth);
            if (bridge[fallbackStart]) fallbackStart++;
            int fallbackEnd = Math.min(centers.size() - 1, rightMouth);
            if (bridge[fallbackEnd]) fallbackEnd--;
            if (fallbackEnd - fallbackStart + 1 >= PathSpanExtractor.TUNNEL_RUN_MIN_LENGTH) {
                result.add(new RoadSpan(centers.get(fallbackStart), centers.get(fallbackEnd), SpanType.TUNNEL));
                PathSpanExtractor.LOGGER.warn("【深挖段未找到稳定地表洞口，仍保留隧道】 " + "RoadWeaver retained deep-cut tunnel without stable surface mouths "
                                + "range={}..{} buried={}..{}",
                        fallbackStart, fallbackEnd, buriedStart, buriedEnd);
            }
            return;
        }
        int tunnelStart = leftMouth;
        int tunnelEnd = rightMouth;
        if (tunnelEnd - tunnelStart + 1 >= PathSpanExtractor.TUNNEL_RUN_MIN_LENGTH) {
            result.add(new RoadSpan(centers.get(tunnelStart), centers.get(tunnelEnd), SpanType.TUNNEL));
        }
    }

    public static Map<Long, AccurateHeightSample> sampleTunnelFootprints(
            List<RoadSegmentPlacement> segments,
            List<BlockPos> centers,
            List<Integer> targetY,
            ServerLevel level,
            TerrainSamplingCache cache) {
        if (segments == null || level == null || cache == null) return Map.of();
        List<BlockPos> positions = new ArrayList<>();
        int[] profile = targetY.stream().mapToInt(Integer::intValue).toArray();
        for (int i = 0; i < segments.size(); i++) {
            var segment = segments.get(i);
            if (segment == null) continue;
            // 0.9.063：中心站列**必须**被采到 —— 突起度判据吃的是中心站的地形高度，
            // 而 footprint 不保证包含中心列（见 RoadSnapService 的 footprint 构造）。
            // 漏采会退回 center.getY()（那是**规划路面**高度），突起度就会恒为 0。
            if (segment.middlePos() != null) positions.add(segment.middlePos());
            if (segment.positions() == null) continue;
            positions.addAll(segment.positions());
            // 新低位洞身按施工净空和侧壁验覆土，不能只采铺面后凭中心列推断整幅岩顶。
            var section = PlannedSectionBuilder.plannedSection(segment, i, centers, profile, i);
            if (section != null) positions.addAll(section.shell());
        }
        return positions.isEmpty() ? Map.of() : cache.getAccurateSampler(level).samplePositions(positions);
    }

    /** 固定走廊的低位剖面可以形成宽山洞身，独立包络没有突起时仍按已有列验证候选。 */
    static void appendLowProfileTunnels(List<RoadSpan> result, List<RoadSegmentPlacement> segments,
            List<BlockPos> centers, List<Integer> targetY, boolean[] crossing,
            Map<Long, AccurateHeightSample> samples, AccurateHeightSampler accurate, SurfaceGradeLimits limits) {
        int[] profile = targetY.stream().mapToInt(Integer::intValue).toArray();
        int cover = Math.max(limits.tunnelCoreOverburden(), RoadTunnelBuilder.minOverburden());
        long[] minimum = new long[segments.size()];
        boolean[] blocked = crossing.clone();
        for (int i = 0; i < minimum.length; i++) {
            minimum[i] = minimumSealedOverburden(segments.get(i), centers, profile, samples, accurate, i);
            // 缺样和湿列不能被洞口外扩吞入；浅覆土仍可由原规则选择开放洞口。
            blocked[i] |= minimum[i] == Long.MIN_VALUE;
        }
        int start = -1;
        long runCover = Long.MAX_VALUE;
        for (int i = 0; i <= minimum.length; i++) {
            boolean core = i < minimum.length && !blocked[i] && minimum[i] >= cover;
            if (core) {
                if (start < 0) start = i;
                runCover = Math.min(runCover, minimum[i]);
            } else if (start >= 0) {
                if (i - start >= PathSpanExtractor.TUNNEL_RUN_MIN_LENGTH) {
                    PathSpanExtractor.LOGGER.info("【低位剖面形成全幅采样覆土洞身候选】 [ROAD-TUNNEL-CORE] source=low_profile seg={}..{} stations={} minimumCover={} requiredCover={}",
                            start, i - 1, i - start, runCover, cover);
                    appendTunnelWithSurfaceMouths(result, segments, centers, targetY, blocked,
                            samples, accurate, start, i - 1, limits);
                }
                start = -1;
                runCover = Long.MAX_VALUE;
            }
        }
    }

    private static long minimumSealedOverburden(RoadSegmentPlacement segment, List<BlockPos> centers,
            int[] profile, Map<Long, AccurateHeightSample> samples, AccurateHeightSampler accurate, int index) {
        if (accurate == null && (samples == null || samples.isEmpty())) {
            // 离线旧用例用中心Y提供地形夹具；实服缺任一断面列时不允许退回这个分支。
            return (long) centers.get(index).getY() - profile[index];
        }
        if (accurate == null || samples == null) return Long.MIN_VALUE;
        var section = PlannedSectionBuilder.plannedSection(segment, index, centers, profile, index);
        if (section == null || section.shell().isEmpty()) return Long.MIN_VALUE;
        long minimum = Long.MAX_VALUE;
        for (var column : section.shell()) {
            var sample = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
            if (sample == null || sample.worldSurfaceWg() > sample.oceanFloorWg()) return Long.MIN_VALUE;
            // 采样地表与海床共同提供保守覆土证据，逐列使用施工插值高度，不把水面算作岩顶。
            int surface = Math.min(accurate.surfaceHeight(sample), sample.oceanFloorWg());
            minimum = Math.min(minimum, (long) surface - column.getY());
        }
        return minimum;
    }

    public static boolean fullWidthSurfaceConnected(List<RoadSegmentPlacement> segments,
                                                     List<BlockPos> centers,
                                                     List<Integer> targetY,
                                                     Map<Long, AccurateHeightSample> samples,
                                                     AccurateHeightSampler accurate,
                                                     int index,
                                                     SurfaceGradeLimits limits) {
        // 洞口选址读取与求坡相同的地形模式和挖填预算。

        int cutLimit = limits.cut(false);
        int fillLimit = limits.fill(false);
        if (accurate == null || samples == null || samples.isEmpty()) {
            int fallbackOverburden = overburden(centers, targetY, index);
            return fallbackOverburden <= cutLimit
                    && fallbackOverburden >= -fillLimit;
        }
        RoadSegmentPlacement segment = segments.get(index);
        if (segment == null || segment.positions() == null || segment.positions().isEmpty()) return false;
        int roadY = targetY.get(index);
        for (BlockPos position : segment.positions()) {
            AccurateHeightSample sample = samples.get(AccurateHeightSample.key(position.getX(), position.getZ()));
            int terrainY = sample != null ? accurate.surfaceHeight(sample) : centers.get(index).getY();
            // 隧道可以紧接合法明挖路堑，无须先有近乎平坦的两格高差站。

            if (terrainY - roadY > cutLimit
                    || roadY - terrainY > fillLimit) return false;
        }
        return true;
    }

    public static int maximumFootprintOverburden(List<RoadSegmentPlacement> segments,
                                                   List<BlockPos> centers,
                                                   List<Integer> targetY,
                                                   Map<Long, AccurateHeightSample> samples,
                                                   AccurateHeightSampler accurate,
                                                   int index) {
        if (index < 0 || index >= segments.size() || index >= targetY.size()) return Integer.MAX_VALUE;
        int roadY = targetY.get(index);
        RoadSegmentPlacement segment = segments.get(index);
        if (accurate == null || samples == null || samples.isEmpty()
                || segment == null || segment.positions() == null || segment.positions().isEmpty()) {
            return overburden(centers, targetY, index);
        }
        int maximum = Integer.MIN_VALUE;
        for (BlockPos position : segment.positions()) {
            if (position == null) continue;
            AccurateHeightSample sample = samples.get(AccurateHeightSample.key(position.getX(), position.getZ()));
            int terrainY = sample != null ? accurate.surfaceHeight(sample) : centers.get(index).getY();
            maximum = Math.max(maximum, terrainY - roadY);
        }
        return maximum == Integer.MIN_VALUE ? overburden(centers, targetY, index) : maximum;
    }

    public static int overburden(List<BlockPos> centers, List<Integer> targetY, int index) {
        BlockPos center = centers.get(index);
        Integer target = targetY.get(index);
        return center == null || target == null ? Integer.MAX_VALUE : center.getY() - target;
    }
}
