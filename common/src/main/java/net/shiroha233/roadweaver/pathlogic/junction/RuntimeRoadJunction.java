/* 文件职责：持有一次运行期合并候选，并在新路定稿后原子提交主次路。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps;
import net.shiroha233.roadweaver.pathlogic.postprocess.JunctionConnector;

/** 每次候选生成独占一份状态，失败时由道路入口重新定稿原路。 */
public final class RuntimeRoadJunction {
    private ExistingRoadJunctionService.RuntimeMerge merge;
    private RoadData original;

    public RoadData connect(ServerLevel level, RoadData road, TerrainSamplingCache cache) {
        original = road;
        merge = ExistingRoadJunctionService.prepareRuntimeMerge(level, road, cache);
        return merge.road();
    }

    public boolean changed() {
        return merge != null && merge.donor() != null;
    }

    /** 存储中的主路已被并发改写时拒绝本次候选，由调用方恢复独立原路。 */
    public boolean publish(ServerLevel level, RoadData road,
            java.util.function.BiPredicate<StructureConnection, RoadData> validateDonor, boolean automatic) {
        if (!changed()) {
            return (automatic ? RoadShardStorage.addConnectionRoads(level, java.util.List.of(road), java.util.Map.of())
                    : RoadShardStorage.addRoadsDetailed(level, java.util.List.of(road))).acceptedRoads()
                    .contains(RoadShardStorage.computeFingerprint(road));
        }
        RoadData lowered = JunctionConnector.lowerPrimaryTunnelGradeAtJunction(merge.donor(), road);
        if (!NetworkJunctionDependencies.supports(lowered, road)
                || !RoadPavementConnectivity.retainsAccess(original, road, lowered)) return false;
        if (lowered != merge.donor()) {
            var donorConnection = ParallelOverlapResolver.connectionOf(lowered);
            if (donorConnection == null) return false;
            // 重进存档后可能只有道路数据，按主路所有者和完整走廊准备它自己的结构证据。
            if (ConfigService.routeSettings().structureAvoidanceEnabled()) {
                PathFinalizeOps.refreshPlanningSnapshot(level, donorConnection,
                        lowered.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
            }
            if (!validateDonor.test(donorConnection, lowered)) return false;
        }
        return automatic ? RoadShardStorage.commitConnectionJunction(level, merge.donor(), lowered, road)
                : RoadShardStorage.commitJunction(level, merge.donor(), lowered, road);
    }
}
