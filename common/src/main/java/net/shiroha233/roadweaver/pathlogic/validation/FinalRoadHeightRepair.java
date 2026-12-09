/* 文件职责：在固定端点和既有工程跨度之间求解末次普通路接坡，保留原跨度及缺口。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.ArrayList;
import java.util.Arrays;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;

/** 高度不足以接通固定站时保留原候选，由调用方继续选线或回退。 */
final class FinalRoadHeightRepair {
    private FinalRoadHeightRepair() {}

    static RoadData repair(RoadData road) {
        var validation = RoadDataValidator.validateFinalRoad(road);
        if (!"invalid-height-step".equals(validation.reason())
                && !"height-step-over-hard-limit".equals(validation.reason())) return road;

        int size = road.targetY().size();
        boolean[] fixed = new boolean[size];
        boolean[] gaps = new boolean[size];
        fixed[0] = true;
        fixed[size - 1] = true;
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var indices = RoadSpanStationIndex.firstMatch(centers);
        for (var span : road.spans()) {
            Integer first = indices.find(span.start());
            Integer last = indices.find(span.end());
            if (first == null || last == null) return road;
            int from = Math.min(first, last), to = Math.max(first, last) + 1;
            Arrays.fill(fixed, from, to, true);
            if (span.type() == SpanType.PROTECTED_GAP) Arrays.fill(gaps, from, to, true);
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
            }
            var repaired = ProfileFeasibility.project(preferred, lower, upper, RoadConstants.MAX_HEIGHT_STEP, -1);
            // 固定两端确需少量两格过渡时，线性分配最少跳变，仍由终验限制例外总数。
            int[] profile = repaired.orElseGet(() -> straightProfile(preferred));
            for (int i = 0; i < length; i++) heights.set(start + i, profile[i]);
            from = to + 1;
        }
        if (heights.equals(road.targetY())) return road;
        var repaired = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), road.spans(), heights, road.ownerA2dKey(), road.ownerB2dKey());
        return RoadDataValidator.isValidFinalRoad(repaired) ? repaired : road;
    }

    private static int[] straightProfile(int[] preferred) {
        var profile = new int[preferred.length];
        long rise = (long) preferred[preferred.length - 1] - preferred[0];
        for (int i = 0; i < profile.length; i++) {
            profile[i] = (int) (preferred[0] + Math.floorDiv(rise * i, profile.length - 1));
        }
        return profile;
    }
}
