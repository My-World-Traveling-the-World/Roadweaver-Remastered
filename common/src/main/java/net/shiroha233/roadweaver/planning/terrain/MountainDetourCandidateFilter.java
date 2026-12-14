/* 文件职责：统一山腰改线的禁行走廊、村界和实体障碍筛选。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;

public final class MountainDetourCandidateFilter {
    private MountainDetourCandidateFilter() {}

    /** 先查整条路线，越界时可以省去后续的建筑快照更新。 */
    public static boolean allowsRoute(PathfindingCostConfig route, List<BlockPos> candidate) {
        return RawPathSearch.allowedByCorridor(route, candidate);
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
}
