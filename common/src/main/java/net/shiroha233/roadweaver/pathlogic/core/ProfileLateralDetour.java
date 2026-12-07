/* 文件职责：从真实共列见证生成有界侧移草案，保留定稿层高并交原规划入口重验。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.FootprintClash;

/** 只生成几何控制点，不读取世界、分配重试额度或宣称候选可施工。 */
final class ProfileLateralDetour {
    private ProfileLateralDetour() {}

    private record Direction(double x, double z) {}
    private record Extent(double min, double max) {
        double width() { return max - min; }
    }

    static List<List<BlockPos>> candidates(RoadProfileRecovery.Profile before, int width, FootprintClash clash) {
        if (before == null || clash == null || clash.column() == null || width <= 0) return List.of();
        int size = before.segments().size();
        if (size < 3 || before.heights().size() != size) return List.of();
        int a = clash.earlier(), b = clash.later();
        if (a < 0 || b < 0 || a >= size || b >= size || a == b) return List.of();
        var source = new ArrayList<BlockPos>(size);
        for (int i = 0; i < size; i++) {
            var center = before.segments().get(i).middlePos();
            if (center == null || before.heights().get(i) == null) return List.of();
            // 原中心可能仍带旧地形高度；局部搜索须沿用交付给它的定稿层高。
            source.add(center.atY(before.heights().get(i)));
        }
        boolean[] fixed = RetainedProfileConstraints.retainedAnchors(before);
        boolean[] retained = RoadProfileRecovery.retainedTrialStations(before.segments());
        for (int i = 0; i < size; i++) fixed[i] |= retained[i];
        if (fixed[a] && fixed[b]) return List.of();
        boolean[] tunnel = RoadSpanProfileOps.excavationMask(
                before.segments().stream().map(station -> station.middlePos()).toList(), before.spans());
        int[] heights = before.heights().stream().mapToInt(Integer::intValue).toArray();
        var firstFootprint = footprint(before, source, heights, tunnel, a);
        var secondFootprint = footprint(before, source, heights, tunnel, b);
        if (firstFootprint.isEmpty() || secondFootprint.isEmpty()) return List.of();
        var result = new ArrayList<List<BlockPos>>(4);
        addLeg(result, source, fixed, a, b, firstFootprint, secondFootprint, clash.column());
        addLeg(result, source, fixed, b, a, secondFootprint, firstFootprint, clash.column());
        return List.copyOf(result);
    }

    private static List<BlockPos> footprint(RoadProfileRecovery.Profile before, List<BlockPos> centers,
            int[] heights, boolean[] tunnel, int station) {
        var segment = before.segments().get(station);
        if (!tunnel[station]) return segment.positions() == null ? List.of() : segment.positions();
        var section = PlannedSectionBuilder.plannedSection(segment, station, centers, heights, station);
        return section == null ? List.of() : section.shell();
    }

    private static void addLeg(List<List<BlockPos>> result, List<BlockPos> source, boolean[] fixed,
            int station, int other, List<BlockPos> own, List<BlockPos> opposite, BlockPos column) {
        if (fixed[station]) return;
        var normal = normal(source, station);
        if (normal == null) return;
        var ownExtent = extent(own, normal);
        var oppositeExtent = extent(opposite, normal);
        int limit = (int) Math.ceil(ownExtent.width() + oppositeExtent.width() + 2.0);
        int reach = Math.max(4, limit);
        int edge = RoadHeightInterpolator.nearestProjectionEdgeNear(column.getX(), column.getZ(), source, station, 2);
        int coreFirst = Math.max(0, Math.min(station - 1, edge));
        int coreLast = Math.min(source.size() - 1, Math.max(station + 1, edge + 1));
        // 共列另一腿保持原位；核心及其方向支撑一旦触及固定站，就拒绝这条腿。
        if (other >= coreFirst && other <= coreLast) return;
        for (int i = coreFirst; i <= coreLast; i++) if (fixed[i]) return;
        int first = (int) Math.max(0L, (long) coreFirst - reach);
        int last = (int) Math.min(source.size() - 1L, (long) coreLast + reach);
        if (other < coreFirst) first = Math.max(first, other);
        if (other > coreLast) last = Math.min(last, other);
        for (int i = coreFirst - 1; i >= first; i--) if (fixed[i]) { first = i; break; }
        for (int i = coreLast + 1; i <= last; i++) if (fixed[i]) { last = i; break; }
        if (first >= coreFirst || last <= coreLast) return;
        for (int sign : new int[] {1, -1}) {
            // 投影间距两格留出一列间隙，取整误差不能重新把两侧洞壁压到同列。
            double required = sign > 0 ? oppositeExtent.max() - ownExtent.min() + 2.0
                    : ownExtent.max() - oppositeExtent.min() + 2.0;
            int distance = Math.max(1, (int) Math.ceil(required));
            if (distance > limit) continue;
            int dx = (int) Math.round(normal.x() * distance * sign);
            int dz = (int) Math.round(normal.z() * distance * sign);
            double moved = dx * normal.x() + dz * normal.z();
            if (sign > 0 ? ownExtent.min() + moved <= oppositeExtent.max()
                    : ownExtent.max() + moved >= oppositeExtent.min()) continue;
            var candidate = shift(source, first, last, coreFirst, coreLast, dx, dz);
            if (candidate != null && !result.contains(candidate)) result.add(candidate);
        }
    }

    private static Direction normal(List<BlockPos> source, int station) {
        var from = source.get(Math.max(0, station - 2));
        var to = source.get(Math.min(source.size() - 1, station + 2));
        double dx = (long) to.getX() - from.getX(), dz = (long) to.getZ() - from.getZ();
        if (dx == 0 && dz == 0) {
            from = source.get(station - 1);
            to = source.get(station + 1);
            dx = (long) to.getX() - from.getX();
            dz = (long) to.getZ() - from.getZ();
        }
        double length = Math.hypot(dx, dz);
        return length == 0 ? null : new Direction(-dz / length, dx / length);
    }

    private static Extent extent(List<BlockPos> footprint, Direction normal) {
        double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;
        for (var point : footprint) {
            double projection = point.getX() * normal.x() + point.getZ() * normal.z();
            min = Math.min(min, projection);
            max = Math.max(max, projection);
        }
        return new Extent(min, max);
    }

    private static List<BlockPos> shift(List<BlockPos> source, int first, int last,
            int coreFirst, int coreLast, int dx, int dz) {
        var result = new ArrayList<>(source);
        for (int i = first + 1; i < last; i++) {
            double ratio = i < coreFirst ? (double) (i - first) / (coreFirst - first)
                    : i > coreLast ? (double) (last - i) / (last - coreLast) : 1.0;
            double weight = ratio * ratio * (3.0 - 2.0 * ratio);
            var point = source.get(i);
            long x = (long) point.getX() + Math.round(dx * weight);
            long z = (long) point.getZ() + Math.round(dz * weight);
            if (x < Integer.MIN_VALUE || x > Integer.MAX_VALUE || z < Integer.MIN_VALUE || z > Integer.MAX_VALUE)
                return null;
            result.set(i, new BlockPos((int) x, point.getY(), (int) z));
        }
        return List.copyOf(result);
    }
}
