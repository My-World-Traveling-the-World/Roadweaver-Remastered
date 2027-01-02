/* 文件职责：按全幅实际填深补齐干沟跨度，沿已确认的河道延伸桥头。 */
package net.shiroha233.roadweaver.pathfinding;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.shiroha233.roadweaver.config.ConfigService;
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
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

public final class FillBridgeExtender {
    public static List<RoadSpan> refineFinalFillBridgeSpans(List<RoadSpan> existing,
                                                             List<RoadSegmentPlacement> segments,
                                                             List<Integer> targetY,
                                                             ServerLevel level,
                                                             TerrainSamplingCache cache) {
        return refineFill(existing, segments, targetY, level, cache, false);
    }

    /** 仅给纵坡断点试铺的引道比较紧接短跨的干岸方案。 */
    public static List<RoadSpan> refineReopenedApproaches(List<RoadSpan> existing,
            List<RoadSegmentPlacement> segments, List<Integer> targetY, ServerLevel level, TerrainSamplingCache cache) {
        // 停用桥梁或以浮标替代时，新增桥标签不能作为深填站已获实体承托的证据。
        var config = ConfigService.routeSettings();
        if (!config.bridgeEnabled() || config.bridgeUseBuoysInstead()) {
            return existing == null ? List.of() : List.copyOf(existing);
        }
        return refineFill(existing, segments, targetY, level, cache, true);
    }

    private static List<RoadSpan> refineFill(List<RoadSpan> existing, List<RoadSegmentPlacement> segments,
            List<Integer> targetY, ServerLevel level, TerrainSamplingCache cache, boolean reopening) {
        if (segments == null || targetY == null || segments.size() != targetY.size()
                || segments.size() < 3 || level == null || cache == null) {
            return existing == null ? List.of() : List.copyOf(existing);
        }
        List<BlockPos> centers = new ArrayList<>(segments.size());
        var sampledKeys = new LongOpenHashSet(segments.size());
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
        AccurateHeightSampler accurate = cache.getAccurateSampler(level);
        Map<Long, AccurateHeightSample> samples = accurate.samplePositions(positions);
        List<RoadSpan> spans = existing == null ? List.of() : existing;
        var masks = ConstructionSpanMasks.forSpans(centers, spans, ConfigService.routeSettings().bridgeRampSegments());
        boolean[] special = specialSpanMask(spans, centers);
        int[] profile = targetY.stream().mapToInt(Integer::intValue).toArray();
        int[] depths = new int[segments.size()];
        for (int index = 0; index < segments.size(); index++) {
            if (special[index]) continue;
            var segment = segments.get(index);
            List<BlockPos> footprint = segment.positions();
            if (footprint == null || footprint.isEmpty() || footprint.stream().anyMatch(java.util.Objects::isNull)) continue;
            // 弯道外肩可沿用邻站高度，对角接坡也可能单独调高。填深必须在同一列上相减。
            int[] paving = RoadConstructionVolumePlanner.ordinaryRoadHeights(centers, profile, masks, segment, index);
            for (int column = 0; column < footprint.size(); column++) {
                BlockPos position = footprint.get(column);
                AccurateHeightSample sample = samples.get(AccurateHeightSample.key(position.getX(), position.getZ()));
                if (sample == null) {
                    // 路肩缺列时不把已知的半幅当作完整承托依据。
                    depths[index] = 0;
                    break;
                }
                depths[index] = Math.max(depths[index], paving[column] - accurate.surfaceHeight(sample));
            }
        }
        return refineByDepth(spans, centers, targetY, depths, special, reopening ? masks : null);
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
        List<RoadSpan> spans = existing == null ? List.of() : existing;
        return refineByDepth(spans, centers, targetY, fillDepths(targetY, lowestFootprintSurface),
                specialSpanMask(spans, centers), null);
    }

    private static int[] fillDepths(List<Integer> targetY, int[] lowestFootprintSurface) {
        int[] depths = new int[targetY.size()];
        for (int index = 0; index < depths.length; index++) {
            if (lowestFootprintSurface[index] != Integer.MAX_VALUE) {
                depths[index] = targetY.get(index) - lowestFootprintSurface[index];
            }
        }
        return depths;
    }

    private static List<RoadSpan> refineByDepth(List<RoadSpan> spans, List<BlockPos> centers,
            List<Integer> targetY, int[] depths, boolean[] special, ConstructionSpanMasks.Masks approaches) {
        int dryBridgeDepth = PathSpanExtractor.dryDepressionBridgeDepth();
        boolean[] unsafeFill = new boolean[depths.length];
        for (int index = 0; index < depths.length; index++) {
            unsafeFill[index] = !special[index] && depths[index] >= dryBridgeDepth;
        }
        List<RoadSpan> result = new ArrayList<>(spans);
        appendByDepth(result, centers, targetY, depths, unsafeFill, special, approaches);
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
        appendByDepth(spans, centers, targetY, fillDepths(targetY, lowestFootprintSurface), unsafeFill, special, null);
    }

    private static void appendByDepth(List<RoadSpan> spans, List<BlockPos> centers, List<Integer> targetY,
            int[] depths, boolean[] unsafeFill, boolean[] special, ConstructionSpanMasks.Masks approaches) {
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
            // 路线边界本身可接岸，邻接的既有跨度则由各自的施工段接续。
            if (bridgeStart < 0 && unsafeStart == 0 && !special[0]) bridgeStart = 0;
            if (bridgeEnd < 0 && unsafeEnd == unsafeFill.length - 1
                    && !special[unsafeFill.length - 1]) bridgeEnd = unsafeFill.length - 1;
            if (bridgeStart < 0 || bridgeEnd < 0 || bridgeStart > bridgeEnd) continue;
            // 两段短跨夹住一站时，左右找岸都会停在本站。只补这一站，不改两侧既有工法。
            if (bridgeStart == bridgeEnd && !canJoinCrossings(spans, centers, targetY, bridgeStart, depths[bridgeStart])) {
                continue;
            }
            int maximumDepth = 0;
            for (int candidate = unsafeStart; candidate <= unsafeEnd; candidate++) {
                maximumDepth = Math.max(maximumDepth, depths[candidate]);
            }
            int widthBlocks = PathSpanExtractor.crossingWidthBlocks(centers, bridgeStart, bridgeEnd);
            int bankHeightDelta = Math.abs(targetY.get(bridgeStart) - targetY.get(bridgeEnd));
            SpanType type = drySpanType(widthBlocks, maximumDepth, bankHeightDelta);
            // 紧邻已有短跨时，另一侧深度合规的岸站可继续铺普通路基。全部深填列仍须有承托，
            // 跨度缩短后复核宽度、最大深度和端高差，岸上的接缝还要通过整幅施工终验。
            if (type == SpanType.BRIDGE && approaches != null && unsafeStart < unsafeEnd
                    && (unsafeStart > 0 && approaches.directCrossingAt(unsafeStart - 1)
                    || unsafeEnd + 1 < centers.size() && approaches.directCrossingAt(unsafeEnd + 1))) {
                int width = PathSpanExtractor.crossingWidthBlocks(centers, unsafeStart, unsafeEnd);
                int delta = Math.abs(targetY.get(unsafeStart) - targetY.get(unsafeEnd));
                if (drySpanType(width, maximumDepth, delta) == SpanType.ROAD_CROSSING) {
                    bridgeStart = unsafeStart;
                    bridgeEnd = unsafeEnd;
                    widthBlocks = width;
                    bankHeightDelta = delta;
                    type = SpanType.ROAD_CROSSING;
                }
            }
            PathSpanExtractor.appendNormalizedWaterSpan(spans, centers, bridgeStart, bridgeEnd, type);
            PathSpanExtractor.LOGGER.info("【最终纵断面的干谷跨越方案】 " + "RoadWeaver final-grade dry depression plan type={} widthBlocks={} "
                            + "unsafeFillRange={}..{} stableRange={}..{} depth={} bankHeightDelta={}",
                    type, widthBlocks, unsafeStart, unsafeEnd, bridgeStart, bridgeEnd,
                    maximumDepth, bankHeightDelta);
        }
    }

    private static SpanType drySpanType(int width, int depth, int bankHeightDelta) {
        return depth > dryCrossingDepthLimit(bankHeightDelta)
                ? SpanType.BRIDGE : PathSpanExtractor.crossingTypeForWidth(width);
    }

    /** 定稿和现场复核共用干沟的深度限制。两岸高差超限时，任何深度都要按桥处理。 */
    public static int dryCrossingDepthLimit(int bankHeightDelta) {
        return bankHeightDelta > PathSpanExtractor.MAX_DRY_CROSSING_ENDPOINT_DELTA
                ? -1 : PathSpanExtractor.DRY_DEPRESSION_FORCE_BRIDGE_DEPTH - 1;
    }

    private static boolean canJoinCrossings(List<RoadSpan> spans, List<BlockPos> centers,
            List<Integer> targetY, int station, int depth) {
        if (station <= 0 || station + 1 >= centers.size() || depth <= 0
                || depth >= PathSpanExtractor.DRY_DEPRESSION_FORCE_BRIDGE_DEPTH) return false;
        int y = targetY.get(station);
        if (Math.abs(y - targetY.get(station - 1)) > 1 || Math.abs(y - targetY.get(station + 1)) > 1) return false;
        var indices = RoadSpanStationIndex.firstMatch(centers);
        boolean left = false, right = false;
        for (var span : spans) {
            Integer a = indices.findExact(span.start()), b = indices.findExact(span.end());
            if (a == null || b == null) continue;
            int start = Math.min(a, b), end = Math.max(a, b);
            if (start > station + 1 || end < station - 1) continue;
            // 涵洞和短跨同用定稿铺面，两者之间的一站也能接成同高短跨。
            if (span.type() != SpanType.ROAD_CROSSING && span.type() != SpanType.CULVERT) return false;
            left |= end == station - 1;
            right |= start == station + 1;
        }
        return left && right;
    }

    public static int findDryDepressionBank(int start,
                                             int direction,
                                             boolean[] unsafeFill,
                                             boolean[] special) {
        if (unsafeFill == null || special == null || unsafeFill.length != special.length) return -1;
        for (int distance = 1; distance <= PathSpanExtractor.DRY_DEPRESSION_BANK_SEARCH_STATIONS; distance++) {
            int index = start + direction * distance;
            if (index < 0 || index >= unsafeFill.length) return -1;
            // 紧邻洞口等既有跨度时，短跨止于最后一站普通路。越过洞口找岸会漏跨或覆盖洞身。
            if (special[index]) return start;
            if (!unsafeFill[index]) return index;
        }
        return -1;
    }
}
