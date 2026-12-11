/* 文件职责：为无结构合成地形基准提供有效的空结构快照作用域。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.LongSets;

import java.util.Map;
import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.PlanningUtils;

public final class BenchmarkPlanningScope {
    private BenchmarkPlanningScope() {}

    public static StructureAvoidanceService.PlanningScope openWithoutStructures() {
        var snapshot = new PlanningSnapshot(
                Set.of(), Map.of(), Set.of(), Set.of(), Set.of(), LongSets.emptySet(), 0);
        return PlanningSnapshotActivation.activate(snapshot, 0);
    }

    /** 离线整路定稿按真实端点身份查询空障碍输入，关闭后恢复本次绑定前的状态。 */
    public static AutoCloseable bindWithoutStructures(ServerLevel level, RoadData road) {
        if (!road.hasOwnerPair()) throw new IllegalArgumentException("离线道路需要端点身份");
        var key = StructureAvoidanceService.routeKey(level, road);
        var connection = new StructureConnection(PlanningUtils.posFrom2dKey(road.ownerA2dKey()),
                PlanningUtils.posFrom2dKey(road.ownerB2dKey()));
        var snapshot = PlanningSnapshot.forRoute(connection, java.util.List.of());
        var previous = StructureAvoidanceCache.PLANNING_SNAPSHOTS.put(key, snapshot);
        return () -> {
            if (previous == null) StructureAvoidanceCache.PLANNING_SNAPSHOTS.remove(key, snapshot);
            else StructureAvoidanceCache.PLANNING_SNAPSHOTS.replace(key, snapshot, previous);
        };
    }
}
