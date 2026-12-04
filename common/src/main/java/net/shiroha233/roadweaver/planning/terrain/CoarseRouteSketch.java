/* 文件职责：用已有粗网格确定路、桥、隧的草图，再按坡度传播窗口筛选走廊。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.pathfinding.ShortCrossingGeometry;

record CoarseRouteSketch(byte[] modes, int[] heights, double gradeDeficit) {
    static final byte ROAD = 0, CULVERT = 1, SHORT_CROSSING = 2, BRIDGE = 3, TUNNEL = 4;

    /** 跨水高程以两岸和水位为依据；覆土段允许从山下通过，不能用地表高度评价。 */
    static CoarseRouteSketch build(List<BlockPos> path, int[] ground, int[] tunnelY, int[] waterTop, int[] depth,
            int cut, int fill, int cover, double grade, int maxShort, int culvertWidth, int culvertDepth, int dryDrop,
            boolean arcGrade, int[] stationAllowances) {
        int n = ground.length;
        byte[] modes = new byte[n];
        int[] planned = tunnelY.clone();
        double[] upper = new double[n];
        int[] lower = new int[n];
        double[] distance = new double[n];
        boolean[] occupied = new boolean[n];
        for (int i = 0; i < n; i++) {
            upper[i] = ground[i] + fill;
            lower[i] = ground[i] - cut;
            if (i > 0) distance[i] = distance[i - 1] + spacing(path, i);
            if (depth[i] == 0 && ground[i] - tunnelY[i] >= cover) {
                modes[i] = TUNNEL;
                upper[i] = ground[i] - cover;
                lower[i] = tunnelY[i] - cut;
            }
            occupied[i] = depth[i] > 0 || modes[i] == TUNNEL;
        }
        for (var notch : ShortCrossingGeometry.dryNotches(path, ground, dryDrop, occupied)) {
            int left = notch.left(), right = notch.right();
            for (int i = left + 1; i < right; i++) {
                double t = (distance[i] - distance[left]) / (distance[right] - distance[left]);
                int bank = ground[left] + (int) Math.round((ground[right] - ground[left]) * t);
                modes[i] = SHORT_CROSSING;
                lower[i] = planned[i] = bank;
                upper[i] = bank + fill;
            }
        }
        for (int start = 0; start < n; ) {
            if (depth[start] == 0) { start++; continue; }
            int end = start;
            int maxDepth = depth[start], maxSurface = waterTop[start];
            while (end + 1 < n && depth[end + 1] > 0) {
                end++;
                maxDepth = Math.max(maxDepth, depth[end]);
                maxSurface = Math.max(maxSurface, waterTop[end]);
            }
            int left = Math.max(0, start - 1), right = Math.min(n - 1, end + 1);
            double wetWidth = distance[end] - distance[start] + (spacing(path, start) + spacing(path, end + 1)) * 0.5;
            byte mode = wetWidth <= culvertWidth && maxDepth <= culvertDepth ? CULVERT
                    : wetWidth <= maxShort ? SHORT_CROSSING : BRIDGE;
            int floor = maxSurface + 2;
            int bank = Math.max(ground[left], ground[right]);
            for (int i = start; i <= end; i++) {
                modes[i] = mode;
                upper[i] = Math.max(floor, bank + fill);
                double t = left == right ? 0.0 : (distance[i] - distance[left]) / (distance[right] - distance[left]);
                planned[i] = Math.max(floor, (int) Math.round(ground[left] + (ground[right] - ground[left]) * t));
                // 初筛短跨按两岸预计高度，而不是把“可以潜到水面”当成坡度可行。
                lower[i] = mode == BRIDGE ? floor : planned[i];
            }
            start = end + 1;
        }
        // 全线双向可达包络只需两扫，能发现多站接坡不够；逐边检查会放过累计高度矛盾。
        if (depth[0] == 0) upper[0] = lower[0] = ground[0];
        if (depth[n - 1] == 0) upper[n - 1] = lower[n - 1] = ground[n - 1];
        if (stationAllowances != null) {
            CoarseStationSlope.upperEnvelope(upper, 0, n, stationAllowances);
        } else {
            // 水面宽度和插值仍用实际距离；默认坡限只按八邻域铺装站数累积。
            for (int i = 1; i < n; i++) upper[i] = Math.min(upper[i], upper[i - 1]
                    + grade * (arcGrade ? distance[i] - distance[i - 1] : gradeDistance(path.get(i - 1), path.get(i), false)));
            for (int i = n - 2; i >= 0; i--) upper[i] = Math.min(upper[i], upper[i + 1]
                    + grade * (arcGrade ? distance[i + 1] - distance[i] : gradeDistance(path.get(i), path.get(i + 1), false)));
        }
        double deficit = 0;
        for (int i = 0; i < n; i++) deficit = Math.max(deficit, lower[i] - upper[i]);
        return new CoarseRouteSketch(modes, planned, deficit);
    }

    static double gradeDistance(BlockPos a, BlockPos b, boolean arcGrade) {
        double dx = Math.abs((double) b.getX() - a.getX());
        double dz = Math.abs((double) b.getZ() - a.getZ());
        return arcGrade ? Math.hypot(dx, dz) : Math.max(dx, dz);
    }

    private static double spacing(List<BlockPos> path, int i) {
        if (path.size() < 2) return 1;
        i = Math.clamp(i, 1, path.size() - 1);
        var a = path.get(i - 1);
        var b = path.get(i);
        return Math.hypot((double) b.getX() - a.getX(), (double) b.getZ() - a.getZ());
    }

    int[] stationCounts() {
        int[] counts = new int[5];
        for (byte mode : modes) counts[mode]++;
        return counts;
    }

    List<BlockPos> plannedRoute(List<BlockPos> stations) {
        if (modes.length != stations.size()) return stations;
        // 不能按端点另存模式，同一连接可能同时比较不同走廊及桥隧方案。
        var confirmedModes = new ArrayList<PlannedRoute.Mode>(modes.length);
        for (byte mode : modes) {
            confirmedModes.add(switch (mode) {
                case CULVERT -> PlannedRoute.Mode.CULVERT;
                case SHORT_CROSSING -> PlannedRoute.Mode.SHORT_CROSSING;
                case BRIDGE -> PlannedRoute.Mode.BRIDGE;
                case TUNNEL -> PlannedRoute.Mode.TUNNEL;
                default -> PlannedRoute.Mode.ROAD;
            });
        }
        return new PlannedRoute(seedCrossings(stations), confirmedModes);
    }

    /** 粗路径缓存格式不变；把已选跨越的高程草图带到下一阶段，供走廊精采和复核。 */
    List<BlockPos> seedCrossings(List<BlockPos> stations) {
        ArrayList<BlockPos> result = null;
        for (int i = 0; i < modes.length; i++) {
            if (modes[i] == ROAD || modes[i] == TUNNEL) continue;
            var point = stations.get(i);
            if (point.getY() == heights[i]) continue;
            if (result == null) result = new ArrayList<>(stations);
            result.set(i, new BlockPos(point.getX(), heights[i], point.getZ()));
        }
        return result == null ? stations : List.copyOf(result);
    }
}

/** 只交接位置确实不同的粗稿，避免为同一条走廊重复精采。 */
final class CoarseRouteChoices {
    private final List<RawPathSearch.CoarseProfile> choices = new ArrayList<>(3);

    CoarseRouteChoices(RawPathSearch.CoarseProfile initial) {
        offer(initial);
    }

    void offer(RawPathSearch.CoarseProfile candidate) {
        if (Double.isFinite(candidate.sketch().gradeDeficit())) choices.add(candidate);
    }

    List<BlockPos> publish(RawPathSearch.CoarseProfile selected, List<BlockPos> path) {
        if (!(path instanceof PlannedRoute planned)) return path;
        // 同一中心线只改标高时仍共用同一份精采。留出名额给确实不同的走廊。
        var alternatives = new ArrayList<PlannedRoute>(2);
        choices.sort(Comparator.comparingDouble(value -> value.sketch().gradeDeficit()));
        for (var choice : choices) {
            if (!materiallyDifferent(selected.stations(), choice.stations())
                    || alternatives.stream().anyMatch(other -> !materiallyDifferent(other, choice.stations()))) continue;
            if (choice.sketch().plannedRoute(choice.stations()) instanceof PlannedRoute next) {
                alternatives.add(next);
                if (alternatives.size() == 2) break;
            }
        }
        return planned.withAlternatives(alternatives);
    }

    static boolean materiallyDifferent(List<BlockPos> first, List<BlockPos> second) {
        if (first.size() == second.size()) {
            // 山腰只挪短段，稀疏检查整条长路容易正好跳过冲突窗口。
            for (int i = 0; i < first.size(); i++) {
                var a = first.get(i);
                var b = second.get(i);
                if (Math.hypot((double) a.getX() - b.getX(), (double) a.getZ() - b.getZ()) >= 4) return true;
            }
            return false;
        }
        // 对比少量内点到另一条折线的距离，避免把采样站距变化算成新的绕行。
        return hasSeparateMiddle(first, second) || hasSeparateMiddle(second, first);
    }

    private static boolean hasSeparateMiddle(List<BlockPos> probe, List<BlockPos> other) {
        if (probe.size() < 2 || other.size() < 2) return false;
        for (int i = 1; i <= 7; i++) {
            var point = probe.get(i * probe.size() / 8);
            boolean close = false;
            for (int k = 1; k < other.size(); k++) {
                var a = other.get(k - 1);
                var b = other.get(k);
                double dx = b.getX() - a.getX(), dz = b.getZ() - a.getZ();
                double x = point.getX() - a.getX(), z = point.getZ() - a.getZ();
                double square = dx * dx + dz * dz;
                double t = square == 0 ? 0 : Math.clamp((x * dx + z * dz) / square, 0, 1);
                if (Math.hypot(x - t * dx, z - t * dz) <= 4) {
                    close = true;
                    break;
                }
            }
            if (!close) return true;
        }
        return false;
    }
}
