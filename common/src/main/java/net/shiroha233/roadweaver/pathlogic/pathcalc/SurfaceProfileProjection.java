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
        int[] current = stations.stream().mapToInt(BlockPos::getY).toArray();
        int[] preferred = current;
        int[] previousFailure = null;
        var road = road(stations, width, current);
        var scan = ConstructionContinuityInspector.inspect(road, sampler);
        boolean buildable = RoadPathCalculator.isBuildableContinuity(scan);
        int[] lower = new int[current.length], upper = new int[current.length];
        // 求坡会改变对角铺面的高程。沿用正式施工列复检，变化未收敛时继续比较其它走线。
        for (int pass = 0; pass < 4; pass++) {
            for (int i = 0; i < current.length; i++) {
                if (scan.minimumTerrainBySegment()[i] == Integer.MAX_VALUE) return null;
                lower[i] = scan.lowestBuildableY(i);
                upper[i] = scan.highestBuildableY(i, current[i]);
            }
            lower[0] = upper[0] = stations.getFirst().getY();
            lower[current.length - 1] = upper[current.length - 1] = stations.getLast().getY();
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
            boolean changed = !Arrays.equals(current, heights);
            if (changed) {
                // 复检只报告仍超限的列。两侧交替超限时，跳过已验失败的剖面，沿当前高度接着修。
                if (Arrays.equals(previousFailure, heights)) {
                    if (preferred == current) break;
                    preferred = current;
                    continue;
                }
                previousFailure = buildable ? null : current;
                road = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                        road.roadSegmentList(), road.spans(), Arrays.stream(heights).boxed().toList(),
                        road.ownerA2dKey(), road.ownerB2dKey());
                scan = ConstructionContinuityInspector.inspect(road, sampler);
                buildable = RoadPathCalculator.isBuildableContinuity(scan);
                current = heights;
            }
            if (buildable) {
                var result = new java.util.ArrayList<BlockPos>(stations.size());
                for (int i = 0; i < stations.size(); i++) result.add(stations.get(i).atY(heights[i]));
                return result;
            }
            if (!changed) break;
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
