/* 文件职责：有独立过水段时，只给最吃紧的陆地段一次有界地表绕坡机会。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import net.minecraft.core.BlockPos;

record CoarseSurfaceDetour(List<BlockPos> path, int from, int to) {
    @FunctionalInterface
    interface WaterQuery { boolean wet(int x, int z); }

    static CoarseSurfaceDetour whole(List<BlockPos> path) {
        return path == null ? null : new CoarseSurfaceDetour(path, 0, path.size());
    }

    static CoarseSurfaceDetour landSection(CoarseTerrainProfilePlanner.CoarseProfile base, WaterQuery routingWater,
            WaterQuery finalWater, Function<List<BlockPos>, List<BlockPos>> findSurface) {
        var path = base.surface();
        var modes = base.sketch().modes();
        int size = path.size();
        int first = -1, last = -1;
        double best = 0.0;
        double grade = CoarseHeightAwarePlanner.maxGradeFraction();
        for (int start = 0; start < size; ) {
            if (!land(routingWater, path.get(start), modes[start])) {
                start++;
                continue;
            }
            int end = start + 1;
            while (end < size && land(routingWater, path.get(end), modes[end])) end++;
            // 跨越前后各留两个原站，避免变更进入水跨或干沟桥台的方向。
            int from = start == 0 ? start : start + 2;
            int to = end == size ? end : end - 2;
            if (to - from >= 3) {
                double score = 0.0;
                for (int i = from + 1; i < to; i++) {
                    BlockPos a = path.get(i - 1), b = path.get(i);
                    double horizontal = CoarseRouteSketch.gradeDistance(a, b, false);
                    score += Math.max(0.0, Math.abs(b.getY() - a.getY()) - horizontal * grade);
                    if (modes[i] == CoarseRouteSketch.TUNNEL) score += 1.0;
                }
                if (score > best) { best = score; first = from; last = to; }
            }
            start = end;
        }
        if (first < 0) return null;
        var slice = path.subList(first, last);
        var replacement = findSurface.apply(slice);
        if (replacement == null || !sameColumn(slice.getFirst(), replacement.getFirst())
                || !sameColumn(slice.getLast(), replacement.getLast())) return null;
        if (!dryEdges(replacement, finalWater)) return null;
        var joined = new ArrayList<BlockPos>(size - slice.size() + replacement.size());
        joined.addAll(path.subList(0, first));
        joined.addAll(replacement);
        joined.addAll(path.subList(last, size));
        return new CoarseSurfaceDetour(List.copyOf(joined), first, first + replacement.size());
    }

    boolean improves(CoarseTerrainProfilePlanner.CoarseProfile before, CoarseTerrainProfilePlanner.CoarseProfile after) {
        var a = before.sketch();
        var b = after.sketch();
        // 保留过水站的顺序与类型；单纯变矮或把既有跨越改成别的工程不算改良。
        if (!sameCrossings(before, after) || b.gradeDeficit() > a.gradeDeficit()) return false;
        int tunnelsBefore = a.stationCounts()[CoarseRouteSketch.TUNNEL];
        int tunnelsAfter = b.stationCounts()[CoarseRouteSketch.TUNNEL];
        return tunnelsAfter <= tunnelsBefore && (b.gradeDeficit() < a.gradeDeficit() || tunnelsAfter < tunnelsBefore);
    }

    private static boolean sameCrossings(CoarseTerrainProfilePlanner.CoarseProfile before, CoarseTerrainProfilePlanner.CoarseProfile after) {
        var a = before.sketch().modes();
        var b = after.sketch().modes();
        int i = 0, j = 0;
        while (true) {
            while (i < a.length && !crossing(a[i])) i++;
            while (j < b.length && !crossing(b[j])) j++;
            if (i == a.length || j == b.length) return i == a.length && j == b.length;
            if (a[i] != b[j] || !sameColumn(before.surface().get(i++), after.surface().get(j++))) return false;
        }
    }

    private static boolean crossing(byte mode) {
        return mode != CoarseRouteSketch.ROAD && mode != CoarseRouteSketch.TUNNEL;
    }

    private static boolean dryEdges(List<BlockPos> replacement, WaterQuery water) {
        for (int i = 1; i < replacement.size(); i++) {
            BlockPos a = replacement.get(i - 1), b = replacement.get(i);
            int steps = (int) CoarseRouteSketch.gradeDistance(a, b, false);
            // 检查替换的边，不只检查格点；四格粗边中间也可能夹有细河槽。
            for (int k = i == 1 ? 0 : 1; k <= steps; k++) {
                int x = a.getX() + (int)Math.round((b.getX() - a.getX()) * (double)k / steps);
                int z = a.getZ() + (int)Math.round((b.getZ() - a.getZ()) * (double)k / steps);
                if (water.wet(x, z)) return false;
            }
        }
        return true;
    }

    private static boolean land(WaterQuery water, BlockPos at, byte mode) {
        return !crossing(mode) && !water.wet(at.getX(), at.getZ());
    }

    private static boolean sameColumn(BlockPos a, BlockPos b) {
        return a.getX() == b.getX() && a.getZ() == b.getZ();
    }
}
