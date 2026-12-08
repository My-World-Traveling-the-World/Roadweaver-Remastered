/* 文件职责：在粗地形中查找靠山退让的候选，避免只按中心列挑山腰道路。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntBinaryOperator;

final class CoarseSlopeShelf {
    private CoarseSlopeShelf() {}

    static List<BlockPos> shift(CoarseTerrainProfilePlanner.CoarseProfile profile, IntBinaryOperator dryHeight,
                                int step, int radius, int fillLimit) {
        var line = profile.stations();
        var modes = profile.sketch().modes();
        if (line.size() < 5 || modes.length != line.size()) return null;
        int worst = -1;
        int deficit = fillLimit;
        for (int i = 2; i + 2 < line.size(); i++) {
            if (modes[i] != CoarseRouteSketch.ROAD) continue;
            var pos = line.get(i);
            int sideFill = sideFill(dryHeight, pos, normal(line, i), radius);
            if (sideFill > deficit && sideFill != Integer.MAX_VALUE) {
                worst = i;
                deficit = sideFill;
            }
        }
        if (worst < 0) return null;
        int begin = worst, end = worst;
        while (begin > 1 && worst - begin < 8 && modes[begin - 1] == CoarseRouteSketch.ROAD) begin--;
        while (end + 2 < line.size() && end - worst < 8 && modes[end + 1] == CoarseRouteSketch.ROAD) end++;
        if (begin == worst || end == worst) return null;
        List<BlockPos> best = null;
        int bestFill = deficit;
        for (int offset : new int[]{-step, step, -2 * step, 2 * step}) {
            var trial = new ArrayList<>(line);
            // 评分也包含未移动的接入站，防止局部绕过一个侧坡却把断点推到两端。
            int maxFill = Math.max(sideFill(dryHeight, line.get(begin), normal(line, begin), radius),
                    sideFill(dryHeight, line.get(end), normal(line, end), radius));
            for (int i = begin + 1; i < end; i++) {
                double weight = i <= worst ? (double) (i - begin) / (worst - begin)
                        : (double) (end - i) / (end - worst);
                var direction = normal(line, i);
                var pos = line.get(i).offset((int) Math.round(direction.x() * offset * weight), 0,
                        (int) Math.round(direction.z() * offset * weight));
                // 两端和物理跨度不动。侧列缺数据或见水时由原桥隧规则处理，跳过这条旱地候选。
                int fill = sideFill(dryHeight, pos, direction, radius);
                maxFill = Math.max(maxFill, fill);
                if (maxFill >= bestFill) break;
                trial.set(i, pos);
            }
            if (maxFill < bestFill) {
                bestFill = maxFill;
                best = trial;
            }
        }
        return best;
    }

    private static int sideFill(IntBinaryOperator dryHeight, BlockPos pos, Normal direction, int radius) {
        int low = Integer.MAX_VALUE;
        // 粗选只读中心和两侧最外列，真正的整幅施工检查留给定稿。
        for (int side = -radius; side <= radius; side += Math.max(1, radius)) {
            int x = pos.getX() + (int) Math.round(direction.x() * side);
            int z = pos.getZ() + (int) Math.round(direction.z() * side);
            int height = dryHeight.applyAsInt(x, z);
            if (height == Integer.MIN_VALUE) return Integer.MAX_VALUE;
            low = Math.min(low, height);
        }
        return pos.getY() - low;
    }

    private static Normal normal(List<BlockPos> line, int station) {
        var a = line.get(station - 1);
        var b = line.get(station + 1);
        double dx = b.getX() - a.getX(), dz = b.getZ() - a.getZ();
        double length = Math.max(1, Math.hypot(dx, dz));
        return new Normal(-dz / length, dx / length);
    }

    private record Normal(double x, double z) {}
}
