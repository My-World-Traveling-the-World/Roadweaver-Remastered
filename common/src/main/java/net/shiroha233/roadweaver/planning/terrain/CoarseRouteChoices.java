/* 文件职责：保留位置不同的有限粗稿候选，随入选走廊交给精采阶段。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedRoute;

/** 只交接位置确实不同的粗稿，避免为同一条走廊重复精采。 */
final class CoarseRouteChoices {
    private final List<CoarseTerrainProfilePlanner.CoarseProfile> choices = new ArrayList<>(3);

    CoarseRouteChoices(CoarseTerrainProfilePlanner.CoarseProfile initial) {
        offer(initial);
    }

    void offer(CoarseTerrainProfilePlanner.CoarseProfile candidate) {
        if (Double.isFinite(candidate.sketch().gradeDeficit())) choices.add(candidate);
    }

    List<BlockPos> publish(CoarseTerrainProfilePlanner.CoarseProfile selected, List<BlockPos> path) {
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
