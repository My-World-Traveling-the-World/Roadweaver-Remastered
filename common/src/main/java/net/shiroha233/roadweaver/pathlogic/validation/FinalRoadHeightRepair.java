/* 文件职责：在固定端点和既有工程跨度之间求解末次普通路接坡，保留原跨度及缺口。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.function.ToIntFunction;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGapProjection;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.core.constants.GradeCap;

/** 先保持原端点修坡；局部无解时隔离冲突，其余路段继续交付。 */
final class FinalRoadHeightRepair {
    private FinalRoadHeightRepair() {}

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
