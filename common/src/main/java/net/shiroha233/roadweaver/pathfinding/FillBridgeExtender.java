/* 文件职责：填方桥跨度的补齐与延长 —— 让桥跨覆盖真正的岸到岸。 */
package net.shiroha233.roadweaver.pathfinding;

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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;

// 仍留在其它同包类里的常量与工具（包内可见）。

/**
 * 填方桥跨度的补齐与延长。
 *
 * <h2>它解决什么</h2>
 * <p>跨度提取是按「水面列」判的，但桥要落在<b>两岸</b>上。如果只按水面判，
 * 桥跨会比实际的河道窄，桥头会悬空。所以这里把跨度向外补到实岸
 * （{@code extendBridgeBank} / {@code extendExistingBridgesIntoCorridor}）。</p>
 *
 * <h2>★ 补的时候要看「走廊是否恢复」</h2>
 * <p>允许穿过少量已确认的干列继续接岸。遇到查不到的列时停止延伸，因为无法证明前方还有河岸。</p>
 *
 */
public final class FillBridgeExtender {
    public static List<RoadSpan> refineFinalFillBridgeSpans(List<RoadSpan> existing,
                                                             List<RoadSegmentPlacement> segments,
                                                             List<Integer> targetY,
                                                             ServerLevel level,
                                                             TerrainSamplingCache cache) {
        if (segments == null || targetY == null || segments.size() != targetY.size()
                || segments.size() < 3 || level == null || cache == null) {
            return existing == null ? List.of() : List.copyOf(existing);
        }
        List<BlockPos> centers = new ArrayList<>(segments.size());
        Set<Long> sampledKeys = new HashSet<>();
        List<BlockPos> positions = new ArrayList<>();
        for (RoadSegmentPlacement segment : segments) {
            if (segment == null || segment.middlePos() == null) return existing == null ? List.of() : List.copyOf(existing);
            centers.add(segment.middlePos());
            if (segment.positions() == null) continue;
            for (BlockPos position : segment.positions()) {
                if (position != null && sampledKeys.add(AccurateHeightSample.key(position.getX(), position.getZ()))) {
                    positions.add(position);
                }
            }
        }
        Map<Long, AccurateHeightSample> samples = cache.getAccurateSampler(level).samplePositions(positions);
        int[] lowest = new int[segments.size()];
        java.util.Arrays.fill(lowest, Integer.MAX_VALUE);
        AccurateHeightSampler accurate = cache.getAccurateSampler(level);
        for (int index = 0; index < segments.size(); index++) {
            List<BlockPos> footprint = segments.get(index).positions();
            if (footprint == null) continue;
            for (BlockPos position : footprint) {
                if (position == null) continue;
                AccurateHeightSample sample = samples.get(AccurateHeightSample.key(position.getX(), position.getZ()));
                if (sample != null) lowest[index] = Math.min(lowest[index], accurate.surfaceHeight(sample));
            }
        }
        return refineFinalFillBridgeSpans(existing, centers, targetY, lowest);
    }

    /** 只延伸已选中的河流桥到实际雕刻河岸；干走廊本身不能创建新桥。 */
    public static List<RoadSpan> extendExistingStreamsBridgeApproaches(List<RoadSpan> existing,
                                                                         List<RoadSegmentPlacement> segments,
                                                                         StreamsReflowingCompat.SamplingSession streams) {
        if (existing == null || existing.isEmpty() || segments == null || segments.size() < 2
                || streams == null || !streams.isAvailable()) {
            return existing == null ? List.of() : List.copyOf(existing);
        }
        // 没有桥就没有可延伸的岸；纯隧道路段无需扫描沿线河网。
        if (existing.stream().noneMatch(span -> span != null && span.type() == SpanType.BRIDGE)) {
            return List.copyOf(existing);
        }
        List<BlockPos> centers = new ArrayList<>(segments.size());
        for (RoadSegmentPlacement segment : segments) {
            if (segment == null || segment.middlePos() == null) return List.copyOf(existing);
            centers.add(segment.middlePos());
        }
        // 从每个现有桥头按需查邻站，共享会话缓存。禁用整路查询，长距离旱路不参与定岸。
        return streams.withQueryBatch(() -> extendBridgesIntoCorridor(existing, centers, index -> {
            BlockPos center = centers.get(index);
            var sample = streams.sample(center.getX(), center.getZ());
            if (sample.isUnknown()) return BankColumn.UNKNOWN;
            return sample.inCorridor() ? BankColumn.CORRIDOR : BankColumn.DRY;
        }));
    }

    private enum BankColumn { CORRIDOR, DRY, UNKNOWN }

    private static List<RoadSpan> extendBridgesIntoCorridor(List<RoadSpan> existing,
            List<BlockPos> centers, IntFunction<BankColumn> lookup) {
        List<int[]> ranges = new ArrayList<>();
        List<RoadSpan> result = new ArrayList<>();
        boolean changed = false;
        RoadSpanStationIndex centerIndex = null;
        for (RoadSpan span : existing) {
            if (span == null || span.type() != SpanType.BRIDGE) {
                if (span != null) result.add(span);
                continue;
            }
            // 同一轮接岸共用站序索引，没有桥时不为整路分配映射。
            if (centerIndex == null) {
                centerIndex = RoadSpanStationIndex.firstMatch(centers);
            }
            Integer start = centerIndex.find(span.start());
            Integer end = centerIndex.find(span.end());
            if (start == null || end == null) {
                result.add(span);
                continue;
            }
            int lower = Math.min(start, end);
            int upper = Math.max(start, end);
            int extendedLower = extendBridgeBank(centers.size(), lookup, lower, -1);
            int extendedUpper = extendBridgeBank(centers.size(), lookup, upper, 1);
            changed |= extendedLower != lower || extendedUpper != upper;
            ranges.add(new int[]{extendedLower, extendedUpper});
        }
        if (ranges.isEmpty() || !changed) return List.copyOf(existing);

        ranges.sort(java.util.Comparator.comparingInt(range -> range[0]));
        List<int[]> merged = new ArrayList<>();
        for (int[] range : ranges) {
            if (merged.isEmpty() || range[0] > merged.getLast()[1] + 1) {
                merged.add(range);
            } else {
                merged.getLast()[1] = Math.max(merged.getLast()[1], range[1]);
            }
        }
        for (int[] range : merged) {
            result.add(new RoadSpan(centers.get(range[0]), centers.get(range[1]), SpanType.BRIDGE));
        }
        return List.copyOf(result);
    }

    private static int extendBridgeBank(int size, IntFunction<BankColumn> lookup, int bridgeEdge, int direction) {
        int index = bridgeEdge;
        for (int candidate = bridgeEdge + direction;
             candidate >= 0 && candidate < size;
             candidate += direction) {
            BankColumn column = lookup.apply(candidate);
            if (column == BankColumn.UNKNOWN) break;
            if (column == BankColumn.CORRIDOR || corridorResumes(size, lookup, candidate, direction)) {
                index = candidate;
                continue;
            }
            // 包含一站稳定岸地，使桥模板与普通路共用接岸列，然后在陆地停止延伸。

            if (index != bridgeEdge) index = candidate;
            break;
        }
        return index;
    }

    private static boolean corridorResumes(int size, IntFunction<BankColumn> lookup, int from, int direction) {
        for (int step = 1; step <= PathSpanExtractor.STREAMS_BRIDGE_CORRIDOR_GAP_SEGMENTS; step++) {
            int candidate = from + direction * step;
            if (candidate < 0 || candidate >= size) return false;
            BankColumn column = lookup.apply(candidate);
            if (column == BankColumn.UNKNOWN) return false;
            if (column == BankColumn.CORRIDOR) return true;
        }
        return false;
    }

    public static List<RoadSpan> refineFinalFillBridgeSpans(List<RoadSpan> existing,
                                                      List<BlockPos> centers,
                                                      List<Integer> targetY,
                                                      int[] lowestFootprintSurface) {
        if (centers == null || targetY == null || lowestFootprintSurface == null
                || centers.size() != targetY.size() || centers.size() != lowestFootprintSurface.length
                || centers.size() < 3) {
            return existing == null ? List.of() : List.copyOf(existing);
        }
        List<RoadSpan> result = new ArrayList<>(existing == null ? List.of() : existing);
        boolean[] special = specialSpanMask(result, centers);
        // 干洼地成桥有独立阈值，普通填方上限继续读取统一坡度预算。

        int dryBridgeDepth = PathSpanExtractor.dryDepressionBridgeDepth();
        boolean[] unsafeFill = new boolean[targetY.size()];
        for (int index = 0; index < targetY.size(); index++) {
            if (special[index] || lowestFootprintSurface[index] == Integer.MAX_VALUE) continue;
            unsafeFill[index] = targetY.get(index) - lowestFootprintSurface[index] >= dryBridgeDepth;
        }
        appendFinalFillBridgeSpans(result, centers, targetY, lowestFootprintSurface, unsafeFill, special);
        return List.copyOf(result);
    }

    public static boolean[] specialSpanMask(List<RoadSpan> spans, List<BlockPos> centers) {
        boolean[] special = new boolean[centers.size()];
        if (spans == null) return special;
        RoadSpanStationIndex centerIndex = null;
        for (RoadSpan span : spans) {
            if (span == null || (span.type() != SpanType.BRIDGE
                    && span.type() != SpanType.ROAD_CROSSING
                    && span.type() != SpanType.TUNNEL
                    && span.type() != SpanType.TUNNEL_JUNCTION
                    && span.type() != SpanType.NETWORK_REUSE
                    && span.type() != SpanType.CULVERT
                    && span.type() != SpanType.PROTECTED_GAP)) continue;
            // 桥、洞和保护区间共享一次定位，不能逐端点重复建立全路索引。
            if (centerIndex == null) {
                centerIndex = RoadSpanStationIndex.firstMatch(centers);
            }
            Integer start = centerIndex.find(span.start());
            Integer end = centerIndex.find(span.end());
            if (start == null || end == null) continue;
            for (int index = Math.min(start, end); index <= Math.max(start, end); index++) special[index] = true;
        }
        return special;
    }

    public static void appendFinalFillBridgeSpans(List<RoadSpan> spans,
                                                   List<BlockPos> centers,
                                                   List<Integer> targetY,
                                                   int[] lowestFootprintSurface,
                                                   boolean[] unsafeFill,
                                                   boolean[] special) {
        for (int index = 0; index < unsafeFill.length; ) {
            while (index < unsafeFill.length && !unsafeFill[index]) index++;
            if (index >= unsafeFill.length) return;
            int unsafeStart = index;
            while (index + 1 < unsafeFill.length && unsafeFill[index + 1]) index++;
            int unsafeEnd = index++;

            int bridgeStart = findDryDepressionBank(
                    unsafeStart, -1, unsafeFill, special);
            int bridgeEnd = findDryDepressionBank(
                    unsafeEnd, 1, unsafeFill, special);
            // 深填方延伸到路线边界时以端点本身接岸，避免缺少一侧普通岸地而漏掉整段分类。

            if (bridgeStart < 0 && unsafeStart == 0 && !special[0]) bridgeStart = 0;
            if (bridgeEnd < 0 && unsafeEnd == unsafeFill.length - 1
                    && !special[unsafeFill.length - 1]) bridgeEnd = unsafeFill.length - 1;
            if (bridgeStart < 0 || bridgeEnd < 0 || bridgeStart >= bridgeEnd) continue;
            int maximumDepth = 0;
            for (int candidate = unsafeStart; candidate <= unsafeEnd; candidate++) {
                maximumDepth = Math.max(maximumDepth,
                        targetY.get(candidate) - lowestFootprintSurface[candidate]);
            }
            int widthBlocks = PathSpanExtractor.crossingWidthBlocks(centers, bridgeStart, bridgeEnd);
            int bankHeightDelta = Math.abs(targetY.get(bridgeStart) - targetY.get(bridgeEnd));
            SpanType type = PathSpanExtractor.crossingTypeForWidth(widthBlocks);
            // 深洼地或两岸高差过大时，即使水平跨度短也按桥处理，避免作为普通高填方反复被下游拒绝。

            if (maximumDepth >= PathSpanExtractor.DRY_DEPRESSION_FORCE_BRIDGE_DEPTH
                    || bankHeightDelta > PathSpanExtractor.MAX_DRY_CROSSING_ENDPOINT_DELTA) {
                type = SpanType.BRIDGE;
            }
            PathSpanExtractor.appendNormalizedWaterSpan(spans, centers, bridgeStart, bridgeEnd, type);
            PathSpanExtractor.LOGGER.info("【最终纵断面的干谷跨越方案】 " + "RoadWeaver final-grade dry depression plan type={} widthBlocks={} "
                            + "unsafeFillRange={}..{} stableRange={}..{} depth={} bankHeightDelta={}",
                    type, widthBlocks, unsafeStart, unsafeEnd, bridgeStart, bridgeEnd,
                    maximumDepth, bankHeightDelta);
        }
    }

    public static int findDryDepressionBank(int start,
                                             int direction,
                                             boolean[] unsafeFill,
                                             boolean[] special) {
        if (unsafeFill == null || special == null || unsafeFill.length != special.length) return -1;
        for (int distance = 1; distance <= PathSpanExtractor.DRY_DEPRESSION_BANK_SEARCH_STATIONS; distance++) {
            int index = start + direction * distance;
            if (index < 0 || index >= unsafeFill.length) return -1;
            if (!unsafeFill[index] && !special[index]) return index;
        }
        return -1;
    }
}
