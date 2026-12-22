/* 文件职责：对局修加密后的实际路幅采样，锁定窗口端点并投影可施工的地表纵坡。 */
package net.shiroha233.roadweaver.pathlogic.pathcalc;

import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;

final class SurfaceProfileProjection {
    private SurfaceProfileProjection() {}

    static List<BlockPos> project(List<BlockPos> route, int width, int perTwo, AccurateHeightSampler sampler) {
        var stations = PathPostProcessor.densifyStationGaps(route, 1);
        int[] preferred = stations.stream().mapToInt(BlockPos::getY).toArray();
        int[] current = preferred;
        var road = road(stations, width, preferred);
        var scan = ConstructionContinuityInspector.inspect(road, sampler);
        // 求坡会改变对角铺面的高程。沿用正式施工列复检，变化未收敛时继续比较其它走线。
        for (int pass = 0; pass < 4; pass++) {
            int[] lower = new int[preferred.length], upper = new int[preferred.length];
            for (int i = 0; i < preferred.length; i++) {
                if (scan.minimumTerrainBySegment()[i] == Integer.MAX_VALUE) return null;
                lower[i] = scan.lowestBuildableY(i);
                upper[i] = scan.highestBuildableY(i, road.targetY().get(i));
            }
            lower[0] = upper[0] = preferred[0];
            lower[preferred.length - 1] = upper[preferred.length - 1] = preferred[preferred.length - 1];
            var projected = perTwo < 0
                    ? ProfileFeasibility.project(preferred, lower, upper, RoadConstants.MAX_HEIGHT_STEP, perTwo)
                    : ProfileFeasibility.projectRepair(stations, preferred, lower, upper,
                            RoadConstants.MAX_HEIGHT_STEP, perTwo);
            if (projected.isEmpty()) {
                RoadPathCalculator.LOGGER.info("【局修地表求坡未满足实际挖填】 [ROAD-LOCAL-SURFACE] result=profile_rejected pass={} width={} perTwo={} stations={} maxCut={} maxFill={}",
                        pass + 1, road.width(), perTwo, stations.size(), scan.maxCutDepth(), scan.maxFillDepth());
                return null;
            }
            int[] heights = projected.get();
            // 平面列不变，复用栅格化路幅。高程未改时，首次真实施工扫描已经足够。
            if (!Arrays.equals(current, heights)) {
                road = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                        road.roadSegmentList(), road.spans(), Arrays.stream(heights).boxed().toList(),
                        road.ownerA2dKey(), road.ownerB2dKey());
                scan = ConstructionContinuityInspector.inspect(road, sampler);
                current = heights;
            }
            if (RoadPathCalculator.isBuildableContinuity(scan)) {
                var result = new java.util.ArrayList<BlockPos>(stations.size());
                for (int i = 0; i < stations.size(); i++) result.add(stations.get(i).atY(heights[i]));
                return result;
            }
        }
        RoadPathCalculator.LOGGER.info("【局修地表接坡后路肩仍超限】 [ROAD-LOCAL-SURFACE] result=earthwork_rejected width={} perTwo={} stations={} maxCut={} maxFill={}",
                road.width(), perTwo, stations.size(), scan.maxCutDepth(), scan.maxFillDepth());
        return null;
    }

    private static RoadData road(List<BlockPos> stations, int width, int[] heights) {
        return new RoadData(Math.max(1, width), 0, List.of(), List.of(),
                PathPostProcessor.rasterizeStations(stations, Math.max(1, width)), List.of(),
                Arrays.stream(heights).boxed().toList(), 0, 0);
    }
}
