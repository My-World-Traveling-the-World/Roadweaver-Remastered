/* 文件职责：跨度冲突消解 —— 同段路上桥与隧道重叠、水跨重叠时如何取舍。 */
package net.shiroha233.roadweaver.pathfinding;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor.BridgeWaterSample;

import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 预求坡时按洞壳与河床的高差判断是否仍需地表水跨。
 * 规整已选跨度时按站序合并相邻桥段和相邻洞段，再让水跨避开洞身、桥梁避开涵洞。
 */
public final class SpanConflictResolver {
    public static List<RoadSpan> resolvePhysicalSpanOverlaps(
            List<RoadSpan> spans, List<BlockPos> centers) {
        return normalizeTunnelSpans(spans, centers);
    }

    public static List<RoadSpan> normalizeTunnelSpans(List<RoadSpan> spans, List<BlockPos> centers) {
        if (spans == null || spans.isEmpty() || centers == null || centers.isEmpty()) {
            return spans == null ? List.of() : List.copyOf(spans);
        }
        // 同一条路线可能在不同高度两次通过一个列。跨度合并按实际站序，只建一次索引。
        var centerIndex = RoadSpanStationIndex.firstMatch(centers);
        List<RoadSpan> result = new ArrayList<>();
        List<int[]> ranges = new ArrayList<>();
        // 同一遍收集桥段并在后续合并，避免填方、峡谷和过水判定在同一处叠出多座桥。

        List<int[]> bridgeRanges = new ArrayList<>();
        // 其它跨度类型保留原相对顺序。
        List<RoadSpan> passthrough = new ArrayList<>();
        for (RoadSpan span : spans) {
            if (span == null || (span.type() != SpanType.TUNNEL && span.type() != SpanType.BRIDGE)) {
                passthrough.add(span);
                continue;
            }
            Integer start = centerIndex.find(span.start());
            Integer end = centerIndex.find(span.end());
            if (start == null || end == null) {
                // 无法定位端点时保留桥跨度，隧道沿用丢弃规则；未定位的桥不参与后续合并。

                if (span.type() == SpanType.BRIDGE) passthrough.add(span);
                continue;
            }
            int from = Math.min(start, end);
            int to = Math.max(start, end);
            if (span.type() == SpanType.TUNNEL) ranges.add(new int[]{from, to});
            else bridgeRanges.add(new int[]{from, to});
        }
        result.addAll(passthrough);
        mergeRangesInto(result, centers, ranges, SpanType.TUNNEL);
        mergeRangesInto(result, centers, bridgeRanges, SpanType.BRIDGE);
        return resolveOverlappingWaterSpans(result, centers, centerIndex::find);
    }

    /** 按站索引合并跨度区间并写入结果列表。 */
    public static void mergeRangesInto(List<RoadSpan> result,
                                        List<BlockPos> centers,
                                        List<int[]> ranges,
                                        SpanType type) {
        if (ranges.isEmpty()) return;
        ranges.sort(java.util.Comparator.comparingInt(range -> range[0]));
        int start = -1;
        int end = -1;
        for (int[] range : ranges) {
            if (start < 0) {
                start = range[0];
                end = range[1];
            } else if (range[0] <= end + 1) {
                end = Math.max(end, range[1]);
            } else {
                result.add(new RoadSpan(centers.get(start), centers.get(end), type));
                start = range[0];
                end = range[1];
            }
        }
        if (start >= 0) result.add(new RoadSpan(centers.get(start), centers.get(end), type));
    }

    /** 按真实站序消解物理角色，水跨让出洞身，桥让出涵洞，其余区间继续保留。 */
    public static List<RoadSpan> resolveOverlappingWaterSpans(List<RoadSpan> spans,
                                                               List<BlockPos> centers) {
        return resolveOverlappingWaterSpans(spans, centers, RoadSpanStationIndex.firstMatch(centers)::find);
    }

    public static List<RoadSpan> resolveOverlappingWaterSpans(List<RoadSpan> spans,
                                                               List<BlockPos> centers,
                                                               Map<Long, Integer> centerIndex) {
        // 调用方原索引用于缺失坐标，精确匹配必须以实际站序为准。
        var actual = RoadSpanStationIndex.firstMatch(centers);
        return resolveOverlappingWaterSpans(spans, centers, point -> {
            Integer found = actual.find(point);
            return found != null || centerIndex == null || point == null ? found : centerIndex.get(PathSpanExtractor.xzKey(point));
        });
    }

    private static List<RoadSpan> resolveOverlappingWaterSpans(List<RoadSpan> spans,
                                                               List<BlockPos> centers,
                                                               Function<BlockPos, Integer> centerIndex) {
        int n = centers.size();
        boolean[] tunnel = new boolean[n];
        boolean[] culvert = new boolean[n];
        boolean anyExclusiveSpan = false;
        for (RoadSpan span : spans) {
            if (span == null || (span.type() != SpanType.TUNNEL && span.type() != SpanType.CULVERT)) continue;
            Integer start = centerIndex.apply(span.start());
            Integer end = centerIndex.apply(span.end());
            if (start == null || end == null) continue;
            boolean[] mask = span.type() == SpanType.TUNNEL ? tunnel : culvert;
            for (int i = Math.min(start, end); i <= Math.max(start, end); i++) {
                mask[i] = true;
                anyExclusiveSpan = true;
            }
        }
        if (!anyExclusiveSpan) return spans;
        List<RoadSpan> result = new ArrayList<>(spans.size());
        for (RoadSpan span : spans) {
            if (span == null || (span.type() != SpanType.BRIDGE
                    && span.type() != SpanType.ROAD_CROSSING && span.type() != SpanType.CULVERT)) {
                result.add(span);
                continue;
            }
            Integer start = centerIndex.apply(span.start());
            Integer end = centerIndex.apply(span.end());
            if (start == null || end == null) {
                result.add(span);
                continue;
            }
            int from = Math.min(start, end);
            int to = Math.max(start, end);
            List<int[]> freeRuns = new ArrayList<>();
            int runStart = -1;
            for (int i = from; i <= to; i++) {
                if (!tunnel[i] && !(span.type() == SpanType.BRIDGE && culvert[i])) {
                    if (runStart < 0) runStart = i;
                } else if (runStart >= 0) {
                    freeRuns.add(new int[]{runStart, i - 1});
                    runStart = -1;
                }
            }
            if (runStart >= 0) freeRuns.add(new int[]{runStart, to});
            if (freeRuns.size() == 1 && freeRuns.get(0)[0] == from
                    && freeRuns.get(0)[1] == to) {
                result.add(span);
                continue;
            }
            PathSpanExtractor.LOGGER.info("【物理跨度重叠已消解，保留其余片段】 " + "RoadWeaver resolved physical span overlap: {} range={}..{} "
                            + "kept as {} remainder run(s)",
                    span.type(), from, to, freeRuns.size());
            for (int[] run : freeRuns) {
                // 单站桥或涵洞余段仍是水跨，转为短跨继续铺设，避免退回普通填方。
                SpanType remainderType = run[0] == run[1]
                        ? SpanType.ROAD_CROSSING : span.type();
                result.add(new RoadSpan(centers.get(run[0]), centers.get(run[1]), remainderType));
            }
        }
        return result;
    }

    /** 公开兼容入口。是否移除水跨按全部湿列判断，架桥深度只用于提取跨度。 */
    public static List<RoadSpan> retainVerticallyRelevantCrossings(
            List<RoadSpan> existing,
            List<RoadSpan> provisionalTunnels,
            List<RoadSegmentPlacement> segments,
            List<Integer> provisionalTargetY,
            ServerLevel level,
            TerrainSamplingCache cache,
            PathTerrainField terrain,
            StreamsReflowingCompat.SamplingSession streams,
            int tunnelClearHeight,
            int bridgeMinWaterDepth) {
        return retainVerticallyRelevantCrossings(existing,
                new TunnelPreview(provisionalTunnels, segments, provisionalTargetY, tunnelClearHeight),
                level, cache, terrain, streams);
    }

    /** 候选洞段、剖面和壳体必须取自同一次预求坡，站号以该次道路中心线为准。 */
    public record TunnelPreview(List<RoadSpan> spans, List<RoadSegmentPlacement> segments,
                                List<Integer> targetY, int clearHeight) {
        private boolean[] tunnelMask(RoadSpanStationIndex indices) {
            boolean[] tunnel = new boolean[segments.size()];
            if (spans == null) return tunnel;
            for (RoadSpan span : spans) {
                if (span == null || span.type() != SpanType.TUNNEL) continue;
                Integer start = indices.find(span.start());
                Integer end = indices.find(span.end());
                if (start == null || end == null) continue;
                java.util.Arrays.fill(tunnel, Math.min(start, end), Math.max(start, end) + 1, true);
            }
            return tunnel;
        }

        private List<List<BlockPos>> shellColumns(List<BlockPos> centers) {
            int[] profile = targetY.stream().mapToInt(Integer::intValue).toArray();
            List<List<BlockPos>> columns = new ArrayList<>(segments.size());
            for (int i = 0; i < segments.size(); i++) {
                var section = net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder.plannedSection(
                        segments.get(i), i, centers, profile, 0);
                columns.add(section == null ? segments.get(i).positions() : section.shell());
            }
            return columns;
        }
    }

    /** 只有全部湿列都能由覆土充足的隧道穿过时才移除原水跨。 */
    public static List<RoadSpan> retainVerticallyRelevantCrossings(List<RoadSpan> existing,
            TunnelPreview preview, ServerLevel level, TerrainSamplingCache cache, PathTerrainField terrain,
            StreamsReflowingCompat.SamplingSession streams) {
        if (existing == null || existing.isEmpty() || preview.segments() == null
                || preview.targetY() == null || preview.segments().size() != preview.targetY().size()) {
            return existing == null ? List.of() : List.copyOf(existing);
        }

        var centers = preview.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
        var indices = RoadSpanStationIndex.firstMatch(centers);
        boolean[] tunnel = preview.tunnelMask(indices);
        var shellColumns = preview.shellColumns(centers);
        AccurateHeightSampler accurate = cache.getAccurateSampler(level);
        Map<Long, AccurateHeightSample> samples = accurate.samplePositions(
                shellColumns.stream().flatMap(List::stream).toList());
        var waterSamples = new PathSpanExtractor.WaterSamples(level, cache, terrain, accurate, samples, streams);
        List<RoadSpan> retained = new ArrayList<>(existing.size());
        int clearHeight = Math.clamp(preview.clearHeight(), 2, 16);
        for (RoadSpan span : existing) {
            if (span == null || (span.type() != SpanType.BRIDGE
                    && span.type() != SpanType.ROAD_CROSSING && span.type() != SpanType.CULVERT)) {
                retained.add(span);
                continue;
            }
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start == null || end == null || !tunnelPassesUnderWater(span.type(),
                    Math.min(start, end), Math.max(start, end), tunnel, shellColumns, waterSamples, clearHeight)) {
                retained.add(span);
            }
        }
        return retained;
    }

    /** 每列使用断面插值后的路面高度。干沟也可能被判为短跨，须有实际水列才可撤销。 */
    static boolean tunnelPassesUnderWater(SpanType type, int from, int to, boolean[] tunnel,
            List<List<BlockPos>> shellColumns, PathSpanExtractor.WaterSamples samples, int clearHeight) {
        boolean foundWater = false;
        int maximumTunnelCeiling = Integer.MIN_VALUE;
        int minimumBed = Integer.MAX_VALUE;
        for (int i = from; i <= to; i++) {
            for (BlockPos column : shellColumns.get(i)) {
                BridgeWaterSample water = samples.column(column, 1);
                if (!water.water()) continue;
                if (!tunnel[i] || !tunnelFitsBelowWaterBed(column.getY(), clearHeight, water.bedY())) return false;
                foundWater = true;
                maximumTunnelCeiling = Math.max(maximumTunnelCeiling, column.getY() + clearHeight + 1);
                minimumBed = Math.min(minimumBed, water.bedY());
            }
        }
        if (!foundWater) return false;
        PathSpanExtractor.LOGGER.info("【水面下仍有足够覆土，保留地下隧道】 RoadWeaver retained underground tunnel below surface water type={} range={}..{} "
                        + "maximumTunnelCeilingY={} minimumRiverBedY={}",
                type, from, to, maximumTunnelCeiling, minimumBed);
        return true;
    }

    public static boolean tunnelFitsBelowWaterBed(int roadY, int clearHeight, int bedY) {
        if (bedY == Integer.MIN_VALUE) return false;
        int safeClearHeight = Math.clamp(clearHeight, 1, 16);
        long ceilingY = (long) roadY + safeClearHeight + 1L
                + net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder.ROCKS_ABOVE_ROOF;
        return ceilingY < bedY;
    }
}
