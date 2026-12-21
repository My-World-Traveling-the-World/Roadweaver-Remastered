/* 文件职责：统一山腰改线的禁行走廊、村界和实体障碍筛选。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;

public final class MountainDetourCandidateFilter {
    private MountainDetourCandidateFilter() {}

    /** 先查整条路线，越界时可以省去后续的建筑快照更新。 */
    public static boolean allowsRoute(PathfindingCostConfig route, List<BlockPos> candidate) {
        if (RawPathSearch.allowedByCorridor(route, candidate)) return true;
        return rejected("corridor", null, null);
    }

    /** 村口禁区、实体点和跨边障碍只约束本次改动的路段。 */
    public static boolean allowsChange(PathfindingCostConfig village, List<BlockPos> changed,
            Predicate<BlockPos> blocked, BiPredicate<BlockPos, BlockPos> blockedEdge) {
        if (!RawPathSearch.allowedByCorridor(village, changed)) return false;
        BlockPos previous = changed.getFirst();
        for (var point : changed) {
            if (blocked.test(point) || blockedEdge.test(previous, point)) return false;
            previous = point;
        }
        return true;
    }

    /** 已栅格化的候选按真实铺装列检查建筑，不能再给每列叠加一个整路半径。 */
    public static boolean allowsFootprintChange(PathfindingCostConfig village, List<RoadSegmentPlacement> changed,
            Predicate<BlockPos> blockedColumn, BiPredicate<BlockPos, BlockPos> blockedEdge) {
        var centers = changed.stream().map(RoadSegmentPlacement::middlePos).toList();
        if (!RawPathSearch.allowedByCorridor(village, centers)) return rejected("village_corridor", null, null);
        BlockPos previous = centers.getFirst();
        for (var station : changed) {
            var center = station.middlePos();
            for (var column : station.positions()) {
                var point = column.atY(center.getY());
                if (blockedColumn.test(point)) return rejected("protected_column", center, point);
            }
            if (blockedEdge.test(previous, center)) return rejected("blocked_edge", previous, center);
            previous = center;
        }
        return true;
    }

    private static boolean rejected(String reason, BlockPos from, BlockPos to) {
        if (LocalSearchTrace.enabled()) {
            AccurateGradeRepairPlanner.LOGGER.info("【山腰改线保护复核】 [ROAD-MOUNTAIN-PROFILE] result={} from={} to={}",
                    reason, from, to);
        }
        return false;
    }
}
