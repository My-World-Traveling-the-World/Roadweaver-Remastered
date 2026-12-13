/* 文件职责：离线回放生产切片顺序、接点锁高和拼接，记录首次找到局部路径的站号。 */
package net.shiroha233.roadweaver.planning;

import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.terrain.SavedRepairWindow;

/** 站号属于初始粗稿，拼回后的路线需重新定稿。 */
public record SavedRouteSplice(int start, int end, List<BlockPos> merged) {
    public static Optional<SavedRouteSplice> firstAvailable(List<BlockPos> path, SavedRepairWindow window) {
        var owner = new StructureConnection(path.getFirst(), path.getLast());
        var config = RouteRefinementOps.localSearchConfig(new PathfindingCostConfig(), window.step(), window.conflict(), owner);
        var slices = RoadPlanningService.localRouteSlices(path, window.center(), window.radius(), true);
        for (var slice : slices) {
            var local = window.search(owner, new StructureConnection(slice.start(), slice.end()), config);
            if (local == null || local.size() < 2) continue;
            var merged = RoadPlanningService.spliceRouteSlice(path, slice.startIndex(), slice.endIndex(), local);
            return Optional.of(new SavedRouteSplice(slice.startIndex(), slice.endIndex(), merged));
        }
        return Optional.empty();
    }
}
