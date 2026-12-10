/* 文件职责：确定端点缺坡窗口，将局部接坡拼回整线并复查相邻路幅净空。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;

/** 只替换包络指出的缺坡段，保留有水路段与其余已经选好的施工站。 */
final class CoarseClimbSplice {
    private CoarseClimbSplice() {}

    static Window findWindow(CoarseTerrainProfilePlanner.CoarseProfile profile) {
        var witness = profile.sketch().climb();
        if (witness == null || witness.missingHeight() < 12) return null;
        var line = profile.stations();
        int first = Math.min(witness.end(), witness.limiting());
        int last = Math.max(witness.end(), witness.limiting());
        for (int i = first; i <= last; i++) {
            byte mode = profile.sketch().modes()[i];
            if (mode != CoarseRouteSketch.ROAD && mode != CoarseRouteSketch.TUNNEL) return null;
        }
        var high = line.get(witness.end());
        var low = line.get(witness.limiting());
        if (low.getY() >= high.getY()) return null;
        return new Window(witness, low, high, first, last);
    }

    /** 找到可单独搜索的干陆窗口后，才从整线预算扣除接坡搜索的份额。 */
    record Window(CoarseRouteSketch.EndpointClimb witness, BlockPos low, BlockPos high, int first, int last) {
        List<BlockPos> splice(List<BlockPos> line, List<BlockPos> replacement, int width, int clearance) {
            if (replacement.size() < 2
                    || !low.equals(replacement.getFirst()) || !high.equals(replacement.getLast())) return null;
            if (witness.end() == first) replacement = replacement.reversed();
            var result = new ArrayList<BlockPos>(line.size() - (last - first + 1) + replacement.size());
            result.addAll(line.subList(0, first));
            result.addAll(replacement);
            result.addAll(line.subList(last + 1, line.size()));
            int end = first + replacement.size() - 1;
            // 短坡搜索看不到保留线。拼回时对两个路幅的标高包络复查净空及岩层。
            if (overlapsRetainedRoad(result, first, end, width, clearance)) return null;
            return result;
        }
    }

    private static boolean overlapsRetainedRoad(List<BlockPos> road, int first, int last, int width, int clearance) {
        double[] distance = new double[road.size()];
        for (int i = 1; i < road.size(); i++) {
            distance[i] = distance[i - 1] + CoarseRouteSketch.gradeDistance(road.get(i - 1), road.get(i), true);
        }
        for (int i = first; i < last; i++) {
            for (int j = 0; j < road.size() - 1; j++) {
                if (j == first) j = last;
                if (j >= road.size() - 1) break;
                if (crossesAtSimilarHeight(road, distance, i, j, width, clearance)) return true;
            }
        }
        return false;
    }

    private static boolean crossesAtSimilarHeight(List<BlockPos> road, double[] distance, int i, int j,
            int width, int clearance) {
        var a = road.get(i);
        var b = road.get(i + 1);
        var c = road.get(j);
        var d = road.get(j + 1);
        if (!CoarseHeightAwarePlanner.overlappingFoldHeights(
                Math.min(a.getY(), b.getY()), Math.max(a.getY(), b.getY()),
                Math.min(c.getY(), d.getY()), Math.max(c.getY(), d.getY()), clearance)) return false;
        var firstEdge = edge(a, b);
        var secondEdge = edge(c, d);
        if (sameColumn(a, c) || sameColumn(a, d) && i != j + 1
                || sameColumn(b, c) && i + 1 != j || sameColumn(b, d)
                || CoarseRouteGeometry.crosses(firstEdge, secondEdge)) return true;
        // 接合处的连续路面会重叠，只有绕出一个路幅后另一路腿才须完全错层。
        var earlier = i < j ? a : c;
        var later = i < j ? d : b;
        double run = distance[Math.max(i, j) + 1] - distance[Math.min(i, j)];
        return run > CoarseRouteSketch.gradeDistance(earlier, later, true) + 2.0 * width
                && CoarseRouteGeometry.withinWidth(firstEdge, secondEdge, width);
    }

    private static CoarseRouteGeometry.Segment edge(BlockPos from, BlockPos to) {
        return new CoarseRouteGeometry.Segment(from.getX(), from.getZ(), to.getX(), to.getZ());
    }

    private static boolean sameColumn(BlockPos a, BlockPos b) {
        return a.getX() == b.getX() && a.getZ() == b.getZ();
    }
}
