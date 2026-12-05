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
        boolean before = eligibleLongEdge(station - 1, centers, profile, masks, tunnel);
        boolean after = eligibleLongEdge(station, centers, profile, masks, tunnel);
        if (!portal && !before && !after) return null;
        // 后一站也可能重铺同一列。干洞口共列时跟随整数铺面的投影边，避免把前站的半砖盖回整砖。
        IntPredicate eligibleEdge = edge -> (edge == station && after) || (edge == station - 1 && before)
                || (portal && unitPortalEdge(edge, centers, profile, masks));
        int[] heights = new int[columns.size()];
        for (int i = 0; i < heights.length; i++) {
            heights[i] = RoadHeightInterpolator.getDiagonalTransitionHalfY(columns.get(i), station,
                    centers, profile, eligibleEdge);
        }
        return heights;
    }

    private static boolean eligibleLongEdge(int edge, List<BlockPos> centers, int[] profile,
            ConstructionSpanMasks.Masks masks, boolean tunnel) {
        if (edge < 0 || edge + 1 >= centers.size() || !allowsTransition(masks, edge)
                || !allowsTransition(masks, edge + 1)) return false;
        var first = centers.get(edge);
        var second = centers.get(edge + 1);
        int dx = Math.abs(first.getX() - second.getX());
        int dz = Math.abs(first.getZ() - second.getZ());
        long rise = Math.abs((long) profile[edge + 1] - profile[edge]);
        // 稀疏的斜向定稿可能在一轴走一格、另一轴走两格。逐列投影可在两站之间铺出中间高度。
        if (tunnel && masks.tunnelAt(edge) && masks.tunnelAt(edge + 1)) return false;
        return Math.max(dx, dz) == 2 && Math.min(dx, dz) >= 1 && rise == 2;
    }

    private static boolean unitPortalEdge(int edge, List<BlockPos> centers, int[] profile,
            ConstructionSpanMasks.Masks masks) {
        // 一格斜升的正交拐点落于中点，底半砖用原铺面格即可接平，不改整数断面。
        if (!allowsTransition(masks, edge) || !allowsTransition(masks, edge + 1)) return false;
        var first = centers.get(edge);
        var next = centers.get(edge + 1);
        return Math.abs(first.getX() - next.getX()) == 1 && Math.abs(first.getZ() - next.getZ()) == 1
                && Math.abs((long) profile[edge + 1] - profile[edge]) == 1;
    }

    private static boolean allowsTransition(ConstructionSpanMasks.Masks masks, int station) {
        return !masks.preserveGradeAt(station) && !masks.protectedGapAt(station) && !masks.networkReuseAt(station);
    }

    /** 半砖和整砖都占原铺面格。负高度下也须向上取整，避免把半砖掉到下一层。 */
    static int pavingHeight(int halfY) {
        return Math.floorDiv(halfY + 1, 2);
    }
}
