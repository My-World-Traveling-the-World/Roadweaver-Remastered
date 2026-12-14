/* 文件职责：在限制高端接坡的水段附近比较正交桥位，保留两岸原路和原桥备选。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.IntPredicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;

final class MountainCrossing {
    record Approach(List<BlockPos> line, int first) {}

    private MountainCrossing() {}

    /** 限制站常在干岸上，从两侧各找一个路宽，避免挪动远处无关的桥。 */
    static List<Approach> approaches(List<BlockPos> line, int limiter, PinnedMountainDetour.Terrain terrain) {
        int width = terrain.width();
        int lo = Math.max(0, limiter - terrain.radius());
        int hi = Math.min(line.size() - 1, limiter + terrain.radius());
        var columns = terrain.sample().apply(line.subList(lo, hi + 1));
        IntPredicate wet = i -> {
            var p = line.get(i);
            var column = columns.get(AccurateHeightSample.key(p.getX(), p.getZ()));
            return column != null && column.worldSurfaceWg() > column.oceanFloorWg();
        };
        int first = limiter;
        for (int d = 1; d <= width && !wet.test(first); d++) {
            if (limiter - d >= lo && wet.test(limiter - d)) first = limiter - d;
            else if (limiter + d <= hi && wet.test(limiter + d)) first = limiter + d;
        }
        if (!wet.test(first)) return List.of();
        int last = first;
        while (first > lo && wet.test(first - 1)) first--;
        while (last < hi && wet.test(last + 1)) last++;
        if (first == lo || last == hi || last - first < width) return List.of();

        var a = line.get(first);
        var b = line.get(last);
        boolean alongX = Math.abs(b.getX() - a.getX()) > Math.abs(b.getZ() - a.getZ());
        int sign = Integer.compare(coord(b, alongX), coord(a, alongX));
        if (sign == 0) return List.of();
        // 在干岸上继续保持两个路宽的直线，让桥头与外侧接坡都有落脚处。
        int enter = coord(a, alongX) - sign * 2 * width;
        int exit = coord(b, alongX) + sign * 2 * width;
        while (first > lo && sign * (coord(line.get(first), alongX) - enter) > 0) first--;
        while (last < hi && sign * (coord(line.get(last), alongX) - exit) < 0) last++;
        first -= width;
        last += width;
        if (first <= lo || last >= hi) return List.of();

        int middle = (int) Math.floorDiv((long) coord(a, !alongX) + coord(b, !alongX) + 1, 2L);
        var choices = new ArrayList<Approach>();
        // 两岸接线长度有限，先减小需要急转的那一端的横移量，同分优先原跨水中线。
        int nearBank = coord(line.get(first), !alongX), farBank = coord(line.get(last), !alongX);
        var sides = new ArrayList<>(List.of(middle, middle - width / 2, middle + width / 2));
        sides.sort(Comparator.comparingInt(side -> Math.max(Math.abs(nearBank - side), Math.abs(farBank - side))));
        for (int side : sides) {
            var near = alongX ? new BlockPos(enter, a.getY(), side) : new BlockPos(side, a.getY(), enter);
            var far = alongX ? new BlockPos(exit, b.getY(), side) : new BlockPos(side, b.getY(), exit);
            var path = new ArrayList<>(line.subList(0, first));
            path.addAll(PathPostProcessor.densifyStationGaps(List.of(line.get(first), near, far, line.get(last)), 1));
            path.addAll(line.subList(last + 1, line.size()));
            choices.add(new Approach(path, first));
        }
        return choices;
    }

    private static int coord(BlockPos point, boolean x) {
        return x ? point.getX() : point.getZ();
    }
}
