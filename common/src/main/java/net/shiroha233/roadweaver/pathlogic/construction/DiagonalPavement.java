/* 文件职责：统一对角接坡的真实铺面格和终验体积，不改最终站高。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;

import java.util.List;
import java.util.function.IntPredicate;

final class DiagonalPavement {
    static final int UNCHANGED = Integer.MIN_VALUE;

    private DiagonalPavement() {}

    static int[] transition(List<BlockPos> columns, int station, List<BlockPos> centers, int[] profile,
            ConstructionSpanMasks.Masks masks, boolean tunnel, boolean portal) {
        if (profile == null || profile.length != centers.size() || tunnel && !portal
                || !allowsTransition(masks, station)) return null;
        boolean before = eligible(station - 1, centers, profile, masks, tunnel);
        boolean after = eligible(station, centers, profile, masks, tunnel);
        if (!before && !after) return null;
        IntPredicate eligibleEdge = edge -> edge == station ? after : before;
        int[] heights = new int[columns.size()];
        for (int i = 0; i < heights.length; i++) {
            heights[i] = RoadHeightInterpolator.getDiagonalTransitionHalfY(columns.get(i), station,
                    centers, profile, eligibleEdge);
        }
        return heights;
    }

    private static boolean eligible(int edge, List<BlockPos> centers, int[] profile,
            ConstructionSpanMasks.Masks masks, boolean tunnel) {
        if (edge < 0 || edge + 1 >= centers.size() || !allowsTransition(masks, edge)
                || !allowsTransition(masks, edge + 1)) return false;
        // 两格对角的四邻步正好走出半格坡度。洞口只修改朝地表出去的边。
        if (tunnel && masks.tunnelAt(edge) && masks.tunnelAt(edge + 1)) return false;
        var first = centers.get(edge);
        var second = centers.get(edge + 1);
        return Math.abs((long) profile[edge + 1] - profile[edge]) == 2
                && Math.abs(first.getX() - second.getX()) == 2
                && Math.abs(first.getZ() - second.getZ()) == 2;
    }

    private static boolean allowsTransition(ConstructionSpanMasks.Masks masks, int station) {
        return !masks.preserveGradeAt(station) && !masks.protectedGapAt(station) && !masks.networkReuseAt(station);
    }

    /** 半砖和整砖都占原铺面格。负高度下也须向上取整，避免把半砖掉到下一层。 */
    static int pavingHeight(int halfY) {
        return Math.floorDiv(halfY + 1, 2);
    }
}
