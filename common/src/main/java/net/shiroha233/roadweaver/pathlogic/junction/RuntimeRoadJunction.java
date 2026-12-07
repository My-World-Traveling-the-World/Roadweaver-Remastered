/* 文件职责：持有一次运行期合并候选，并在新路定稿后原子提交主次路。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.postprocess.JunctionConnector;

/** 每次候选生成独占一份状态，失败时由道路入口重新定稿原路。 */
public final class RuntimeRoadJunction {
    private ExistingRoadJunctionService.RuntimeMerge merge;

    public RoadData connect(ServerLevel level, RoadData road, TerrainSamplingCache cache) {
        merge = ExistingRoadJunctionService.prepareRuntimeMerge(level, road, cache);
        return merge.road();
    }

    public boolean changed() {
        return merge != null && merge.donor() != null;
    }

    /** 存储中的主路已被并发改写时拒绝本次候选，由调用方恢复独立原路。 */
    public boolean publish(ServerLevel level, RoadData road, java.util.function.Predicate<RoadData> validateDonor) {
        if (!changed()) {
            return RoadShardStorage.addRoadsDetailed(level, java.util.List.of(road)).acceptedRoads()
                    .contains(RoadShardStorage.computeFingerprint(road));
        }
        RoadData lowered = JunctionConnector.lowerPrimaryTunnelGradeAtJunction(merge.donor(), road);
        if (lowered != merge.donor() && !validateDonor.test(lowered)) return false;
        return RoadShardStorage.commitJunction(level, merge.donor(), lowered, road);
    }
}
