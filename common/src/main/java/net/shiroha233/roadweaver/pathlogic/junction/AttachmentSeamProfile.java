/* 文件职责：按主路共用施工列约束借道支路的短接坡。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;

public final class AttachmentSeamProfile {
    private static final int APPROACH_STATIONS = 12;
    private static final int MAX_HEIGHT_CHANGE = 2;

    private AttachmentSeamProfile() {}

    /** 主路两侧的施工站必须先满足路口终验要求，合格后才分配支路寻路名额。 */
    public static boolean donorHasFullApproach(RoadData donor, int join, ConstructionSpanMasks.Masks mask) {
        if (mask.unmatchedCount() != 0) return false;
        int radius = approachRadius(donor.width());
        for (int station = Math.max(0, join - radius); station <= Math.min(mask.size() - 1, join + radius); station++) {
            if (!ordinary(mask, station) || footprint(donor, station) == null) return false;
        }
        return true;
    }

    /** 接点是支路必铺列。主路半砖覆盖该列时，换支路方向也不能避免两路争用铺面。 */
    public static boolean donorAnchorIsStable(RoadData donor, int join) {
        if (!usesSlabs(donor)) return true;
        var stations = donor.roadSegmentList();
        var anchor = stations.get(join).middlePos().atY(0);
        int radius = approachRadius(donor.width());
        var heights = donor.targetY();
        for (int i = Math.max(0, join - radius); i <= Math.min(stations.size() - 1, join + radius); i++) {
            if (!isSlabTransition(heights, i)) continue;
            if (stations.get(i).positions().stream().anyMatch(column -> column.atY(0).equals(anchor))) return false;
        }
        return true;
    }

    /** 两条线均用施工站的全宽占地比较，拒绝跨度、窄站或不连续的接坡。 */
    public static String rejection(RoadData branch, RoadData donor, int join, BlockPos anchor) {
        var seam = read(branch, donor, join, anchor);
        if (seam == null) return "junction_approach_width_or_span";
        return seam.matches(branch.targetY()) ? null : "junction_shared_column_grade";
    }

    public static RoadData repair(RoadData branch, RoadData donor, int join, BlockPos anchor, int risePerTwo) {
        var seam = read(branch, donor, join, anchor);
        if (seam == null || seam.donorOverlap() || seam.matches(branch.targetY())) return null;
        int end = seam.branchEnd();
        int direction = seam.branchDirection();
        var mask = ConstructionSpanMasks.of(branch, 0);
        int count = 1;
        // 保留接点及上游拼接站。桥隧、缺口和已经借用的路面都不能进入修坡窗口。
        while (count <= APPROACH_STATIONS) {
            int index = end + direction * count;
            if (index < 0 || index >= mask.size() || !ordinary(mask, index)) break;
            count++;
        }
        if (count < 4) return null;

        int[] preferred = new int[count];
        int[] lower = new int[count];
        int[] upper = new int[count];
        for (int offset = 0; offset < count; offset++) {
            int index = end + direction * offset;
            int y = branch.targetY().get(index);
            // 额外保留上游两站，使新旧剖面交界也受隔站坡限约束。
            int freedom = offset == 0 || offset >= count - 2 ? 0 : MAX_HEIGHT_CHANGE;
            preferred[offset] = y;
            lower[offset] = y - freedom;
            upper[offset] = y + freedom;
            if (offset < seam.branchFootprints().size()) {
                for (long column : seam.branchFootprints().get(offset)) {
                    Integer donorY = seam.donorColumns().get(column);
                    if (donorY != null) upper[offset] = Math.min(upper[offset], donorY);
                }
            }
        }
        if (count < seam.branchFootprints().size()) return null;
        if (seam.branchUsesSlabs()) {
            // 两条路可能按不同顺序清理共用列。上坡第一块半砖必须落在支路自己负责的列。
            for (int offset = 0; offset < seam.branchFootprints().size(); offset++) {
                for (long column : seam.branchFootprints().get(offset)) {
                    Integer donorY = seam.donorColumns().get(column);
                    if (donorY == null) continue;
                    lower[offset] = Math.max(lower[offset], donorY);
                    if (offset > 0) upper[offset - 1] = Math.min(upper[offset - 1], donorY);
                    if (offset + 1 == count) return null;
                    upper[offset + 1] = Math.min(upper[offset + 1], donorY);
                }
            }
        }
        var reachable = ProfileFeasibility.upperEnvelope(upper, RoadConstants.MAX_HEIGHT_STEP, risePerTwo);
        // 每一列至少要有一站能达到主路铺面的高度。优先沿用原坡面最接近的一站。
        for (var shared : seam.donorColumns().entrySet()) {
            int nearest = -1;
            int difference = Integer.MAX_VALUE;
            int y = shared.getValue();
            for (int offset = 0; offset < seam.branchFootprints().size(); offset++) {
                if (!seam.branchFootprints().get(offset).contains(shared.getKey())) continue;
                if (nearest == -1) nearest = -2;
                int delta = Math.abs(y - preferred[offset]);
                if (reachable[offset] != y || lower[offset] > y || delta >= difference) continue;
                nearest = offset;
                difference = delta;
            }
            if (nearest == -2) return null;
            if (nearest >= 0) lower[nearest] = y;
        }
        var fixed = ProfileFeasibility.project(preferred, lower, upper, RoadConstants.MAX_HEIGHT_STEP, risePerTwo);
        if (fixed.isEmpty()) return null;
        var profile = new ArrayList<>(branch.targetY());
        for (int offset = 0; offset < count; offset++) {
            profile.set(end + direction * offset, fixed.get()[offset]);
        }
        if (!seam.matches(profile)) return null;
        return new RoadData(branch.width(), branch.roadType(), branch.materials(), branch.slabMaterials(),
                branch.roadSegmentList(), branch.spans(), profile, branch.ownerA2dKey(), branch.ownerB2dKey());
    }

    private static Seam read(RoadData branch, RoadData donor, int join, BlockPos anchor) {
        int last = branch.roadSegmentList().size() - 1;
        int end = branch.roadSegmentList().getFirst().middlePos().atY(anchor.getY()).equals(anchor) ? 0 : last;
        int direction = end == 0 ? 1 : -1;
        int radius = approachRadius(Math.max(branch.width(), donor.width()));
        var approach = footprints(branch, end, direction, radius);
        var forward = footprints(donor, join, 1, radius);
        var backward = footprints(donor, join, -1, radius);
        if (approach == null || forward == null || backward == null) return null;
        var donorColumns = new HashMap<Long, Integer>();
        addHeights(donorColumns, forward, donor.targetY(), join, 1);
        var oppositeColumns = new HashMap<Long, Integer>();
        addHeights(oppositeColumns, backward, donor.targetY(), join, -1);
        // 主路两向的坡面已经不同的列不能交给支路修正，仍须通过两向校验。
        boolean donorOverlap = approach.stream().flatMap(List::stream).anyMatch(column ->
                donorColumns.containsKey(column) && oppositeColumns.containsKey(column)
                        && !donorColumns.get(column).equals(oppositeColumns.get(column)));
        donorColumns.putAll(oppositeColumns);
        var donorTransitions = new HashSet<Long>();
        if (usesSlabs(donor)) {
            addTransitions(donorTransitions, forward, donor.targetY(), join, 1);
            addTransitions(donorTransitions, backward, donor.targetY(), join, -1);
        }
        donorOverlap |= approach.stream().flatMap(List::stream).anyMatch(donorTransitions::contains);
        return new Seam(end, direction, approach, donorColumns, donorOverlap, usesSlabs(branch));
    }

    private static List<List<Long>> footprints(RoadData road, int start, int direction, int radius) {
        var mask = ConstructionSpanMasks.of(road, 0);
        if (mask.unmatchedCount() != 0) return null;
        var footprints = new ArrayList<List<Long>>();
        for (int offset = 0; offset <= radius; offset++) {
            int index = start + direction * offset;
            if (index < 0 || index >= mask.size()) return offset >= 2 ? footprints : null;
            if (!ordinary(mask, index)) return null;
            var columns = footprint(road, index);
            if (columns == null) return null;
            footprints.add(columns);
        }
        return footprints;
    }

    private static List<Long> footprint(RoadData road, int index) {
        var station = road.roadSegmentList().get(index);
        var columns = station.positions().stream().map(pos -> pos.atY(0).asLong()).distinct().toList();
        return columns.size() >= road.width() && columns.contains(station.middlePos().atY(0).asLong()) ? columns : null;
    }

    private static boolean ordinary(ConstructionSpanMasks.Masks mask, int index) {
        return !mask.preserveGradeAt(index) && !mask.tunnelAt(index)
                && !mask.protectedGapAt(index) && !mask.networkReuseAt(index);
    }

    private static void addHeights(Map<Long, Integer> columns, List<List<Long>> footprints,
            List<Integer> heights, int start, int direction) {
        for (int offset = 0; offset < footprints.size(); offset++) {
            int y = heights.get(start + direction * offset);
            for (long column : footprints.get(offset)) columns.merge(column, y, Math::max);
        }
    }

    private static boolean usesSlabs(RoadData road) {
        return road.roadType() == 1 || !road.slabMaterials().isEmpty();
    }

    private static int approachRadius(int width) {
        return Math.max(2, (width + 1) / 2 + 1);
    }

    private static boolean isSlabTransition(List<Integer> heights, int index) {
        int y = heights.get(index);
        return (index > 0 && heights.get(index - 1) - y == 1)
                || (index + 1 < heights.size() && heights.get(index + 1) - y == 1);
    }

    private static void addTransitions(Set<Long> columns, List<List<Long>> footprints,
            List<Integer> heights, int start, int direction) {
        for (int offset = 0; offset < footprints.size(); offset++) {
            int index = start + direction * offset;
            // 复用普通铺设的低侧半砖条件。坡折落在共用列时两路可以互相覆盖。
            if (isSlabTransition(heights, index)) {
                columns.addAll(footprints.get(offset));
            }
        }
    }

    private record Seam(int branchEnd, int branchDirection, List<List<Long>> branchFootprints,
                        Map<Long, Integer> donorColumns, boolean donorOverlap, boolean branchUsesSlabs) {
        boolean matches(List<Integer> profile) {
            if (donorOverlap) return false;
            if (branchUsesSlabs) {
                var transitions = new HashSet<Long>();
                addTransitions(transitions, branchFootprints, profile, branchEnd, branchDirection);
                if (transitions.stream().anyMatch(donorColumns::containsKey)) return false;
            }
            var branchColumns = new HashMap<Long, Integer>();
            addHeights(branchColumns, branchFootprints, profile, branchEnd, branchDirection);
            for (var entry : branchColumns.entrySet()) {
                Integer donorY = donorColumns.get(entry.getKey());
                if (donorY != null && !donorY.equals(entry.getValue())) return false;
            }
            return true;
        }
    }
}
