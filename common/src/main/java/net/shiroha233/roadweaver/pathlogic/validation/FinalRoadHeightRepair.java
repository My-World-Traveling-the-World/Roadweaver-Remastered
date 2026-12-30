/* 文件职责：在固定端点和既有工程跨度之间求解末次普通路接坡，保留原跨度及缺口。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGapProjection;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;
import net.shiroha233.roadweaver.core.constants.GradeCap;

/** 先保持原端点修坡；局部无解时隔离冲突，其余路段继续交付。 */
final class FinalRoadHeightRepair {
    private FinalRoadHeightRepair() {}

    /** 先在原跨度内接坡。只有原路基无法承托时，才用全幅填深选取补跨并重算普通长坡。 */
    static RoadData raiseCrossings(RoadData road, List<BlockPos> centers, List<RoadSpan> crossings, BitSet targets,
            UnaryOperator<RoadData> supported, Predicate<RoadData> verify) {
        var selected = new HashSet<>(crossings);
        var fixed = ConstructionSpanMasks.forSpans(centers, road.spans().stream()
                .filter(span -> !selected.contains(span)).toList(), 0);
        if (fixed.unmatchedCount() != 0) return null;
        var mode = GradeCap.current();
        int radius = GradeCap.riseStations(mode) * RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH;
        var windows = new ArrayList<Approach>();
        for (int from = targets.nextSetBit(0); from >= 0;) {
            int to = targets.nextClearBit(from) - 1;
            for (int i = Math.max(0, from - 1); i <= Math.min(centers.size() - 1, to + 1); i++) {
                if (fixed.fixedGradeAt(i)) return null;
            }
            int left = from, right = to;
            while (left > 0 && left > from - radius && !fixed.fixedGradeAt(left)) left--;
            while (right + 1 < centers.size() && right < to + radius && !fixed.fixedGradeAt(right)) right++;
            int peak = road.targetY().subList(from, to + 1).stream().mapToInt(Integer::intValue).max().orElseThrow();
            if (!windows.isEmpty() && windows.getLast().last() > left) {
                var previous = windows.removeLast();
                left = previous.first();
                peak = Math.max(peak, previous.peak());
            }
            // 普通路两端保留跨出窗口的完整长坡边；桥涵边界只需固定隔站高差涉及的两站。
            int leftGuard = left == 0 || fixed.preserveGradeAt(left) ? 2 : GradeCap.riseStations(mode);
            int rightGuard = right + 1 == centers.size() || fixed.preserveGradeAt(right) ? 2 : GradeCap.riseStations(mode);
            windows.add(new Approach(left, right, peak, leftGuard, rightGuard));
            from = targets.nextSetBit(to + 1);
        }
        var ordinary = fitApproaches(road, centers, windows, mode, ConstructionSpanMasks.of(road, 0));
        if (ordinary != null && verify.test(ordinary)) return ordinary;
        var trial = fitApproaches(road, centers, windows, mode, null);
        if (trial == null) return null;
        var preview = supported.apply(trial);
        if (preview == trial) return null;
        var mask = ConstructionSpanMasks.of(preview, 0);
        var fit = fitApproaches(trial, centers, windows, mode, mask);
        if (fit == null) return null;
        // 只带入原跨度，按新路幅重新选短跨或桥，避免沿用试算时的落脚点。
        var result = fit == trial ? preview : supported.apply(fit);
        var actual = ConstructionSpanMasks.of(result, 0);
        for (int i = 0; i < centers.size(); i++) {
            if (mask.preserveGradeAt(i) && !actual.preserveGradeAt(i)) return null;
        }
        return verify.test(result) ? result : null;
    }

    private record Approach(int first, int last, int peak, int leftGuard, int rightGuard) {}

    /** 路面全程作下界，锁住两端及其他工程跨度。承托试算只用半格坡，定稿还须核实路基长坡。 */
    private static RoadData fitApproaches(RoadData road, List<BlockPos> centers, List<Approach> windows,
            GradeCap.Mode mode, ConstructionSpanMasks.Masks support) {
        var heights = new ArrayList<>(road.targetY());
        for (var range : windows) {
            int first = range.first(), end = range.last() + 1;
            var floor = heights.subList(first, end).stream().mapToInt(Integer::intValue).toArray();
            var upper = floor.clone();
            for (int i = range.leftGuard(); i < upper.length - range.rightGuard(); i++) {
                var segment = road.roadSegmentList().get(first + i);
                if (!segment.steepGrade() && segment.openTunnelSide() == 0) upper[i] = Math.max(floor[i], range.peak());
            }
            ProfileGradeWindow ordinary = null;
            if (support != null) {
                var mask = new boolean[floor.length];
                for (int i = 0; i < mask.length; i++) mask[i] = support.preserveGradeAt(first + i);
                var grade = ProfileGradeWindow.from(centers.subList(first, end), mask, null, mode);
                // 跨越本体已有隔站约束，不能再按可选的桥头长坡扩大承托范围。
                ordinary = new ProfileGradeWindow(grade.endStations(), grade.maxRises(), grade.extraEdges());
            }
            var slopes = new ProfileSlopeLimits(floor.length, RoadConstants.MAX_HEIGHT_STEP, 1, null, ordinary);
            var fit = slopes.project(floor, floor, upper);
            if (fit.isEmpty()) return null;
            for (int i = 0; i < floor.length; i++) heights.set(first + i, fit.get()[i]);
        }
        if (heights.equals(road.targetY())) return road;
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), road.spans(), heights, road.ownerA2dKey(), road.ownerB2dKey());
    }

    static RoadData repair(RoadData road, ToIntFunction<BlockPos> terrainHeight) {
        var validation = RoadDataValidator.validateFinalRoad(road);
        if (!RoadDataValidator.isRepairableHeightStep(validation)) return road;

        int size = road.targetY().size();
        boolean[] fixed = new boolean[size];
        boolean[] gaps = new boolean[size];
        fixed[0] = true;
        fixed[size - 1] = true;
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var indices = RoadSpanStationIndex.firstMatch(centers);
        try {
            for (var span : road.spans()) {
                Integer first = indices.find(span.start());
                Integer last = indices.find(span.end());
                if (first == null || last == null) return road;
                int from = Math.min(first, last), to = Math.max(first, last) + 1;
                Arrays.fill(fixed, from, to, true);
                if (span.type() == SpanType.PROTECTED_GAP) Arrays.fill(gaps, from, to, true);
            }
        } catch (ProfileConflict.Rejected ambiguousSpan) {
            // 折返端点无法唯一定位时交回选线恢复，不能冒用另一条路腿的固定高程。
            return road;
        }

        int minimum = road.targetY().stream().mapToInt(Integer::intValue).min().orElseThrow();
        int maximum = road.targetY().stream().mapToInt(Integer::intValue).max().orElseThrow();
        var heights = new ArrayList<>(road.targetY());
        for (int from = 0; from < size; ) {
            if (fixed[from]) { from++; continue; }
            int to = from;
            while (to + 1 < size && !fixed[to + 1]) to++;
            // 已存在的保护缺口没有连续施工约束，其两侧各自接坡。
            int start = from > 0 && !gaps[from - 1] ? from - 1 : from;
            int end = to + 1 < size && !gaps[to + 1] ? to + 1 : to;
            int length = end - start + 1;
            int[] preferred = new int[length], lower = new int[length], upper = new int[length];
            for (int i = 0; i < length; i++) {
                int station = start + i;
                preferred[i] = road.targetY().get(station);
                lower[i] = fixed[station] ? preferred[i] : minimum;
                upper[i] = fixed[station] ? preferred[i] : maximum;
                if (!fixed[station] && terrainHeight != null) {
                    // 中心点可能已改写为规划高程，挖填边界必须来自独立地形样本。
                    int terrainY = terrainHeight.applyAsInt(centers.get(station));
                    lower[i] = Math.max(lower[i], terrainY - RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH);
                    upper[i] = Math.min(upper[i], terrainY + RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH);
                }
            }
            var repaired = ProfileFeasibility.projectRepair(centers.subList(start, end + 1),
                    preferred, lower, upper, RoadConstants.MAX_HEIGHT_STEP, -1);
            // 仅稀疏站之间还可能插入中间台阶，逐格铺面上的断阶由终验交回选线。
            int[] profile = repaired.orElseGet(() -> straightProfile(preferred));
            for (int i = 0; i < length; i++) {
                if (profile[i] < lower[i] || profile[i] > upper[i]) return retainGaps(road, terrainHeight, fixed, gaps);
            }
            for (int i = 0; i < length; i++) heights.set(start + i, profile[i]);
            from = to + 1;
        }
        if (heights.equals(road.targetY())) return retainGaps(road, terrainHeight, fixed, gaps);
        var repaired = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), road.spans(), heights, road.ownerA2dKey(), road.ownerB2dKey());
        return RoadDataValidator.isValidFinalRoad(repaired) ? repaired : retainGaps(road, terrainHeight, fixed, gaps);
    }

    /** 桥隧与两端的锁高继续生效，无法连接的站只阻断自身及相邻跨边。 */
    private static RoadData retainGaps(RoadData road, ToIntFunction<BlockPos> terrainHeight,
            boolean[] fixed, boolean[] gaps) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] preferred = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        int[] lower = preferred.clone(), upper = preferred.clone();
        int minimum = Arrays.stream(preferred).min().orElseThrow(), maximum = Arrays.stream(preferred).max().orElseThrow();
        for (int i = 0; i < preferred.length; i++) {
            if (fixed[i]) continue;
            lower[i] = minimum;
            upper[i] = maximum;
            if (terrainHeight != null) {
                int terrain = terrainHeight.applyAsInt(centers.get(i));
                lower[i] = Math.max(lower[i], terrain - RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH);
                upper[i] = Math.min(upper[i], terrain + RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH);
            }
        }
        var partition = ProfileGapProjection.project(preferred, lower, upper, RoadConstants.MAX_HEIGHT_STEP, -1,
                ProfileGradeWindow.from(centers, null, null, GradeCap.Mode.LOOSE), gaps);
        var spans = new ArrayList<>(road.spans());
        int usable = 0;
        for (int i = 0; i < preferred.length; i++) {
            if (!partition.gaps()[i]) usable++;
            else if (!gaps[i]) spans.add(new RoadSpan(centers.get(i), centers.get(i),
                    SpanType.PROTECTED_GAP, "profile-conflict"));
        }
        if (usable == 0) return road;
        var result = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), spans, Arrays.stream(partition.heights()).boxed().toList(), road.ownerA2dKey(), road.ownerB2dKey());
        return RoadDataValidator.isValidFinalRoad(result) ? result : road;
    }

    private static int[] straightProfile(int[] preferred) {
        // 单站没有可插值的间隔，保留原值交回上下界检查。
        if (preferred.length == 1) return preferred.clone();
        var profile = new int[preferred.length];
        long rise = (long) preferred[preferred.length - 1] - preferred[0];
        for (int i = 0; i < profile.length; i++) {
            profile[i] = (int) (preferred[0] + Math.floorDiv(rise * i, profile.length - 1));
        }
        return profile;
    }
}
