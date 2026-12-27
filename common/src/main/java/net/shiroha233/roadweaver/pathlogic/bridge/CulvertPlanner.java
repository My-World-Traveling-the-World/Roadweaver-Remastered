/* 文件职责：涵洞规划：在路面下方留出过水口，避免道路变成水坝。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;

import java.util.ArrayList;
import java.util.List;

/**
 * 从整幅水面和河床计算涵洞、短跨及桥梁的最低路面，按纵坡限制接回两岸。
 * 精采补跨保留已有跨度；现场水位可以修正已被淹没的桥面。候选须交回终验确认。
 */
public final class CulvertPlanner {
    /** 路面高出水面的格数：1 格过水 + 1 格路面本体。 */
    public static final int DECK_ABOVE_WATER = net.shiroha233.roadweaver.core.constants.RoadConstants.SHALLOW_WATER_DECK_CLEARANCE;

    private CulvertPlanner() {
    }

    /** 水面取首个空气格，河床取首个水格，水深等于两者之差。 */
    public record Water(boolean available, boolean water, int surfaceY, int bedY) {
        public static Water unavailable() { return new Water(false, false, Integer.MIN_VALUE, Integer.MIN_VALUE); }
        public static Water dry() { return new Water(true, false, Integer.MIN_VALUE, Integer.MIN_VALUE); }
        public static Water wet(int surfaceY, int bedY) { return new Water(true, true, surfaceY, bedY); }
        public int depth() { return water ? Math.max(0, surfaceY - bedY) : 0; }
    }

    /** 按列取水柱信息。 */
    @FunctionalInterface
    public interface Probe {
        Water at(int x, int z);

        default Water at(int x, int roadY, int z) {
            return at(x, z);
        }
    }

    /** {@code road} 为改写后的数据（没改动时就是入参本身）。 */
    public record Result(RoadData road, int runs, int stations) {
        public boolean changed() { return runs > 0; }
    }

    /**
     * 把窄水道改成涵洞。
     *
     * @param road           待改写的路
     * @param maxRunStations 一条水道最多几站（更长就该走桥，不硬塞涵洞）
     * @param maxWaterDepth  水深上限（深水涵洞要砌很厚的墙，交给桥）
     * @param probe          水柱采样
     */
    public static Result cross(RoadData road, int maxRunStations, int maxWaterDepth, Probe probe) {
        return cross(road, maxRunStations, maxWaterDepth, 1, probe);
    }

    public static Result cross(RoadData road, int maxRunStations, int maxWaterDepth, int perTwo, Probe probe) {
        return cross(road, maxRunStations, maxWaterDepth, perTwo,
                net.shiroha233.roadweaver.core.constants.RoadConstants.DEFAULT_SHORT_CROSSING_MAX_WIDTH, probe);
    }

    /** 站数与实际水平里程分别约束，稀疏站点不能把宽河误作涵洞。 */
    public static Result cross(RoadData road, int maxRunStations, int maxWaterDepth, int perTwo,
                                int maxWidthBlocks, Probe probe) {
        if (road == null || probe == null || road.roadSegmentList() == null
                || road.targetY() == null
                || road.roadSegmentList().size() != road.targetY().size()
                || road.roadSegmentList().isEmpty()) {
            return new Result(road, 0, 0);
        }
        int size = road.roadSegmentList().size();
        var masks = ConstructionSpanMasks.of(road, 0);
        boolean[] blocked = new boolean[size];
        int[] heights = new int[size];
        for (int i = 0; i < size; i++) {
            heights[i] = road.targetY().get(i);
            blocked[i] = masks.fixedGradeAt(i);
        }
        int[] required = heights.clone();
        int pair = Math.clamp(perTwo, 1, 2);
        var approach = new Approach(road, masks, heights, required, blocked, pair);
        List<RoadSpan> spans = new ArrayList<>(road.spans() == null ? List.of() : road.spans());

        int runs = 0;
        int stations = 0;
        int index = 0;
        while (index < size) {
            int start = index;
            int deck = Integer.MIN_VALUE;
            boolean allQualify = true;
            // 每站只查一次全幅水柱。遇到深水仍走到对岸，避免把两侧浅水误拆成两个涵洞。
            while (index < size && !blocked[index]) {
                var water = stationWater(road.roadSegmentList().get(index), probe);
                if (!water.available() || !water.water()) break;
                int requiredDeck = water.surfaceY() + DECK_ABOVE_WATER;
                if (water.depth() > maxWaterDepth || heights[index] >= requiredDeck) allQualify = false;
                deck = Math.max(deck, requiredDeck);
                index++;
            }
            int end = index - 1;
            int length = index - start;
            // 刚读过的干岸、缺样站或固定跨度只作分界，下一段从其后开始。
            index++;
            if (length == 0 || !allQualify || length > maxRunStations) continue;
            // 跨度至少包含两个不同站点，必要时覆盖随桥面抬升的接坡；单站道路无法构成跨度。

            int spanStart = start > 0 && !blocked[start - 1] ? start - 1 : start;
            int spanEnd = end + 1 < size && !blocked[end + 1] ? end + 1 : end;
            if (spanStart == spanEnd) continue;
            if (horizontalLength(road, spanStart, spanEnd) > maxWidthBlocks) continue;
            // 涵洞不能改动已固定的路线端点；上升空间不足时继续交给后续修复。
            if (start == 0 || end == size - 1) continue;
            int rise = 0;
            for (int i = start; i <= end; i++) {
                required[i] = Math.max(heights[i], deck);
                rise = Math.max(rise, required[i] - heights[i]);
            }
            if (!approach.raise(start, end, rise, 0)) continue;
            BlockPos from = road.roadSegmentList().get(spanStart).middlePos();
            BlockPos to = road.roadSegmentList().get(spanEnd).middlePos();
            if (from != null && to != null) {
                spans.add(new RoadSpan(from, to, SpanType.CULVERT));
            }
            runs++;
            stations += length;
        }
        if (runs == 0) return new Result(road, 0, 0);

        List<Integer> targetY = new ArrayList<>(size);
        for (int i = 0; i < size; i++) targetY.add(heights[i]);
        RoadData rewritten = new RoadData(road.width(), road.roadType(), road.materials(),
                road.slabMaterials(), road.roadSegmentList(), List.copyOf(spans),
                targetY, road.ownerA2dKey(), road.ownerB2dKey());
        return new Result(rewritten, runs, stations);
    }

    /** 将确认淹没的连续路幅作为一段规划。宽水面用桥，窄水面用按两岸接坡的短跨。 */
    public static Result crossObserved(RoadData road, int maxShortWidth, int perTwo, int bridgeRamp, Probe probe) {
        return crossObserved(road, maxShortWidth, perTwo, bridgeRamp,
                net.shiroha233.roadweaver.core.constants.RoadConstants.DEFAULT_BRIDGE_DECK_CLEARANCE, probe);
    }

    /** 长水段遵守本轮桥面配置，短跨继续使用过水断面的固定净空。 */
    public static Result crossObserved(RoadData road, int maxShortWidth, int perTwo, int bridgeRamp,
                                       int bridgeClearance, Probe probe) {
        return crossObserved(road, new CrossingLimits(maxShortWidth, 0, bridgeClearance), perTwo, bridgeRamp, probe);
    }

    /** 水带修复只消费本轮冻结的短跨宽度、桥限长和桥面净空。零桥限长表示不限。 */
    public record CrossingLimits(int shortWidth, int bridgeLength, int bridgeClearance) {}

    public static Result crossObserved(RoadData road, CrossingLimits limits, int perTwo, int bridgeRamp, Probe probe) {
        return crossWater(road, limits, perTwo, bridgeRamp, probe, true);
    }

    /** 空白水带补跨，既有短跨和涵洞只修复确实入水的路面，桥面不按预测水位重定。 */
    public static Result crossSampled(RoadData road, CrossingLimits limits, int perTwo, int bridgeRamp, Probe probe) {
        return crossWater(road, limits, perTwo, bridgeRamp, probe, false);
    }

    private static Result crossWater(RoadData road, CrossingLimits limits, int perTwo, int bridgeRamp,
                                     Probe probe, boolean observed) {
        if (road == null || probe == null || road.targetY() == null || road.roadSegmentList() == null
                || road.targetY().size() != road.roadSegmentList().size() || road.targetY().size() < 3) {
            return new Result(road, 0, 0);
        }
        int size = road.targetY().size();
        int[] heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        int[] required = new int[size];
        int[] waterSurface = new int[size];
        java.util.Arrays.fill(waterSurface, Integer.MIN_VALUE);
        boolean[] bridge = new boolean[size];
        var indices = net.shiroha233.roadweaver.core.model.RoadSpanStationIndex.firstMatch(
                road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
        for (var span : road.spans()) {
            if (span.type() != SpanType.BRIDGE) continue;
            Integer start = indices.find(span.start()), end = indices.find(span.end());
            if (start != null && end != null)
                java.util.Arrays.fill(bridge, Math.min(start, end), Math.max(start, end) + 1, true);
        }
        boolean[] hardLocked = new boolean[size];
        boolean[] rampLocks = new boolean[size];
        var masks = ConstructionSpanMasks.of(road, 0);
        for (int i = 0; i < size; i++) {
            rampLocks[i] = i == 0 || i == size - 1 || masks.tunnelAt(i) || masks.protectedGapAt(i)
                    || masks.junctionAt(i) || masks.networkReuseAt(i);
            hardLocked[i] = rampLocks[i] || (!observed && masks.preserveGradeAt(i));
            required[i] = heights[i];
            if (rampLocks[i] || !observed && bridge[i]) continue;
            for (var column : road.roadSegmentList().get(i).positions()) {
                var water = probe.at(column.getX(), heights[i], column.getZ());
                if (water.water()) waterSurface[i] = Math.max(waterSurface[i], water.surfaceY());
            }
            if (waterSurface[i] != Integer.MIN_VALUE)
                required[i] = Math.max(required[i], waterSurface[i]
                        + (bridge[i] ? Math.max(1, limits.bridgeClearance()) : DECK_ABOVE_WATER));
        }
        var spans = new ArrayList<>(road.spans());
        int runs = 0, stations = 0;
        int pair = Math.clamp(perTwo, 1, 2);
        // 整路求坡后既有涵洞可能重新贴水。只抬必要的接坡，不在原涵洞上叠一座桥。
        // 允许高差向相邻桥头平滑传递，隧道、借道、路口、端点及既有缺口仍是固定边界。
        var ramp = new Approach(road, masks, heights, required, rampLocks, pair);
        for (int i = 1; i < size - 1; i++) {
            if (!masks.directCrossingAt(i) || bridge[i] || required[i] <= heights[i]) continue;
            int start = i;
            int rise = required[i] - heights[i];
            while (i + 1 < size - 1 && masks.directCrossingAt(i + 1) && !bridge[i + 1]
                    && required[i + 1] > heights[i + 1]) {
                i++;
                rise = Math.max(rise, required[i] - heights[i]);
            }
            if (ramp.raise(start, i, rise, bridgeRamp)) {
                runs++;
                stations += i - start + 1;
            }
            for (int j = start; j <= i; j++) required[j] = heights[j];
        }
        var approach = new Approach(road, masks, heights, required, hardLocked, pair);
        for (int first = 1; first < size - 1; ) {
            if (required[first] <= heights[first]) {
                first++;
                continue;
            }
            int last = first, rise = required[first] - heights[first];
            while (last + 1 < size - 1 && required[last + 1] > heights[last + 1]) {
                last++;
                rise = Math.max(rise, required[last] - heights[last]);
            }
            int start = first, end = last;
            first = last + 1;
            if (start == end) {
                if (!hardLocked[end + 1]) end++;
                else if (!hardLocked[start - 1]) start--;
                else continue;
            }
            var a = road.roadSegmentList().get(start).middlePos();
            var b = road.roadSegmentList().get(end).middlePos();
            boolean existingBridge = false;
            for (int i = start; i <= end; i++) existingBridge |= bridge[i];
            double length = horizontalLength(road, start, end);
            var type = existingBridge || length > limits.shortWidth()
                    ? SpanType.BRIDGE : SpanType.ROAD_CROSSING;
            if (type == SpanType.BRIDGE) {
                if (limits.bridgeLength() > 0 && length > limits.bridgeLength()) continue;
                rise = 0;
                for (int i = start; i <= end; i++) {
                    required[i] = waterSurface[i] == Integer.MIN_VALUE ? heights[i]
                            : Math.max(heights[i], waterSurface[i] + Math.max(1, limits.bridgeClearance()));
                    rise = Math.max(rise, required[i] - heights[i]);
                }
            }
            // 山溪水面沿坡变化，逐站设下界，避免把整条斜向水带压成最高处的水平桥。
            if (!approach.raise(start, end, rise, bridgeRamp)) {
                org.slf4j.LoggerFactory.getLogger("roadweaver").info(
                        "【地表水带接坡空间不足】 [ROAD-SURFACE-WATER] owners={}->{} run={}..{} rise={} perTwo={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), start, end, rise, pair);
                continue;
            }
            spans.add(new RoadSpan(a, b, type));
            runs++;
            stations += end - start + 1;
        }
        if (runs == 0) return new Result(road, 0, 0);
        var candidate = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), spans, java.util.Arrays.stream(heights).boxed().toList(),
                road.ownerA2dKey(), road.ownerB2dKey());
        return new Result(candidate, runs, stations);
    }

    private static double horizontalLength(RoadData road, int start, int end) {
        double length = 0;
        for (int i = start + 1; i <= end; i++) {
            var previous = road.roadSegmentList().get(i - 1).middlePos();
            var current = road.roadSegmentList().get(i).middlePos();
            length += Math.hypot((double) current.getX() - previous.getX(), (double) current.getZ() - previous.getZ());
        }
        return length;
    }

    private record FootprintWater(boolean available, boolean water, int surfaceY, int depth) {}

    /** 全幅最大水深决定涵洞资格，最高水面决定甲板，两者可以来自不同列。 */
    private static FootprintWater stationWater(RoadSegmentPlacement segment, Probe probe) {
        if (segment == null || segment.middlePos() == null)
            return new FootprintWater(false, false, Integer.MIN_VALUE, 0);
        Water center = probe.at(segment.middlePos().getX(), segment.middlePos().getZ());
        boolean available = center.available();
        boolean wet = center.water();
        int surface = wet ? center.surfaceY() : Integer.MIN_VALUE;
        int depth = center.depth();
        if (segment.positions() != null) for (BlockPos position : segment.positions()) {
            if (position == null || position.equals(segment.middlePos())) continue;
            Water other = probe.at(position.getX(), position.getZ());
            if (!other.available()) continue;
            available = true;
            if (!other.water()) continue;
            wet = true;
            surface = Math.max(surface, other.surfaceY());
            depth = Math.max(depth, other.depth());
        }
        return new FootprintWater(available, wet, surface, depth);
    }

    /** 涵洞和实测水带共用接坡窗口。外沿保留一整段坡窗，避免把高差推到窗口外。 */
    private record Approach(RoadData road, ConstructionSpanMasks.Masks masks,
                            int[] heights, int[] required, boolean[] fixed, int pair) {
        boolean raise(int start, int end, int rise, int bridgeRamp) {
            int run = GradeCap.riseStations(GradeCap.current());
            int padding = Math.max(16, bridgeRamp + (rise + 1) * run);
            // 缺口两侧各自接坡。跨过缺口取窗会把对岸的断崖高差当成本岸必须消化的坡度。
            int from = start, to = end;
            while (from > 0 && start - from < padding && !masks.protectedGapAt(from - 1)) from--;
            while (to + 1 < heights.length && to - end < padding && !masks.protectedGapAt(to + 1)) to++;
            int first = from + (from == 0 || masks.protectedGapAt(from - 1) ? 1 : run);
            int last = to - (to + 1 == heights.length || masks.protectedGapAt(to + 1) ? 1 : run);
            if (start < first || end > last) return false;
            int[] preferred = java.util.Arrays.copyOfRange(heights, from, to + 1);
            int[] lower = preferred.clone(), upper = preferred.clone();
            int ceiling = java.util.Arrays.stream(required, start, end + 1).max().orElseThrow();
            for (int i = first; i <= last; i++) {
                int slot = i - from;
                if (fixed[i]) continue;
                upper[slot] = Math.max(preferred[slot], ceiling);
                if (i >= start && i <= end) lower[slot] = Math.max(lower[slot], required[i]);
            }
            var centers = road.roadSegmentList().subList(from, to + 1).stream()
                    .map(RoadSegmentPlacement::middlePos).toList();
            var solved = ProfileFeasibility.projectRepair(centers, preferred, lower, upper, 1, pair);
            if (solved.isEmpty()) return false;
            System.arraycopy(solved.get(), 0, heights, from, preferred.length);
            return true;
        }
    }
}
