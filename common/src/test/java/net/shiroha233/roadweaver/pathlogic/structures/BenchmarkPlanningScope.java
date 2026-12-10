/* 文件职责：为无结构合成地形基准提供有效的空结构快照作用域。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.LongSets;

import java.util.Map;
import java.util.Set;

public final class BenchmarkPlanningScope {
    private BenchmarkPlanningScope() {}

    public static StructureAvoidanceService.PlanningScope openWithoutStructures() {
        var snapshot = new PlanningSnapshot(
                Set.of(), Map.of(), Set.of(), Set.of(), Set.of(), LongSets.emptySet(), 0);
        return PlanningSnapshotActivation.activate(snapshot, 0);
    }
}
