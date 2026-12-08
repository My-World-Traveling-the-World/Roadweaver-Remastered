/* 文件职责：把粗搜索走廊采样为地表、跨水与隧道候选剖面，生成接坡亏损草图。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.ArrayList;
import java.util.List;

final class CoarseTerrainProfilePlanner {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private CoarseTerrainProfilePlanner() {}

    /** 提示剖面对应自己的原始站序；两次搜索生成的不同站序不能逐索引对比。 */
    record CoarseProfile(List<BlockPos> surface, List<BlockPos> stations, boolean needsTunnel, boolean hasWater, CoarseRouteSketch sketch) {}

    /** 粗地形的持续山脊可投影隧道弦；水列受跨越保护，不在这里变山体隧道。 */
    static CoarseProfile applyCoarseTerrainModes(List<BlockPos> path,
                                                           PathTerrainField terrain,
                                                           PathfindingCostConfig config,
                                                           StreamsReflowingCompat.SamplingSession streams) {
        return applyCoarseTerrainModes(path, terrain, config, streams, false);
    }

    static CoarseProfile applyCoarseTerrainModes(List<BlockPos> path, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams, boolean acceptedSurfaceWindow) {
        return applyCoarseTerrainModes(path, terrain, config, streams, 0, acceptedSurfaceWindow ? path.size() : 0);
    }

    static CoarseProfile applyCoarseTerrainModes(List<BlockPos> path, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams, int surfaceFrom, int surfaceTo) {
        return applyCoarseTerrainModes(path, terrain, config, streams, surfaceFrom, surfaceTo, false);
    }

    static CoarseProfile applyHeightAwareModes(List<BlockPos> path, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams) {
        return applyCoarseTerrainModes(path, terrain, config, streams, 0, 0, true);
    }

    static CoarseProfile applyCoarseTerrainModes(List<BlockPos> path, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams,
            int surfaceFrom, int surfaceTo, boolean useSearchedGrade) {
        // 短线也要给出水域模式；隧道求解器本身会跳过节点不足的输入。
        int size = path.size();
        int[] sampledTerrain = new int[size];
        int[] rise = new int[size];
        boolean[] crossings = new boolean[size];
        int[] waterTop = new int[size], depth = new int[size];
        boolean hasWater = false;
        try {
            double grade = CoarseHeightAwarePlanner.maxGradeFraction();
            var cfg = ConfigService.get();
            var planning = cfg.planning();
            var appearance = cfg.roadAppearance();
            boolean byArc = !appearance.slopeLimitEnabled() || appearance.slopeByArcLength();
            double draftGrade = appearance.slopeLimitEnabled()
                    ? Math.min(grade, Math.max(1, appearance.maxSlopeStepPerTwoSegments()) / 2.0D) : grade;
            int[] stationAllowances = config.effectivePathGridStep() == 1 ? new int[size] : null;
            int perTwo = appearance.slopeLimitEnabled() ? appearance.maxSlopeStepPerTwoSegments() : 0;
            int axial = stationAllowances == null ? 0 : CoarseStationSlope.allowance(draftGrade, byArc, false, perTwo);
            int diagonal = stationAllowances == null ? 0 : CoarseStationSlope.allowance(draftGrade, byArc, true, perTwo);
            // 过水列不参与山体隧道预检；桥深与后续提取使用同一趋势口径。
            for (int i = 0; i < size; i++) {
                BlockPos point = path.get(i);
                var sample = terrain.sampleBundle(point.getX(), point.getZ());
                sampledTerrain[i] = sample.height();
                // 已确认的新河槽会离开原版河流群系；查询失败时保留粗采样的水深和高程。
                var river = streams == null || !streams.isAvailable() ? null
                        : streams.sample(point.getX(), point.getZ());
                if (river != null && river.isConfirmedChannel()) {
                    waterTop[i] = river.waterSurfaceY();
                    depth[i] = Math.max(1, waterTop[i] - river.bedY() + 1);
                } else if (sample.columnWater()) {
                    depth[i] = Math.max(1, sample.waterDepth());
                    waterTop[i] = sample.oceanFloor() + depth[i];
                }
                crossings[i] = depth[i] > 0;
                hasWater |= crossings[i];
                if (useSearchedGrade && !crossings[i] && (i == 0 || i == size - 1)) {
                    // 与搜索使用同一个入口锁高，避免拿村口所在粗格的地表替换已确认入口。
                    sampledTerrain[i] = point.getY();
                }
                // 仅接收地表搜索在对应量化窗口内求出的高程；普通路径 Y 和水位一律不从提示覆盖。
                boolean surfaceStation = i >= surfaceFrom && i < surfaceTo;
                if (surfaceStation && !crossings[i] && point.getY() >= sampledTerrain[i]
                        && point.getY() - sampledTerrain[i] < terrain.verticalSampleStep()) {
                    sampledTerrain[i] = point.getY();
                }
                if (i > 0) {
                    var previous = path.get(i - 1);
                    if (stationAllowances != null) {
                        if (CoarseRouteSketch.gradeDistance(previous, point, false) == 1.0D) {
                            boolean diagonalEdge = previous.getX() != point.getX() && previous.getZ() != point.getZ();
                            stationAllowances[i] = diagonalEdge ? diagonal : axial;
                        } else {
                            // 混合间距用实际站间距离，不能按密集草图少算绕行路程。
                            stationAllowances = null;
                        }
                    }
                    // 隧道预检沿用原地形坡率；地表候选不重复以未恢复的粗台阶判断。
                    boolean surfaceEdge = surfaceStation && i > surfaceFrom;
                    rise[i] = (int) Math.floor((surfaceEdge ? draftGrade : grade)
                            * CoarseRouteSketch.gradeDistance(previous, point, !surfaceEdge || byArc));
                }
            }
            // 多层搜索已有一份走廊的逐站坡面。再从地表压弦会覆盖洞内折返和洞口的爬升。
            if (!useSearchedGrade && stationAllowances != null) {
                // 单边可以升一格，是否连续升得太快由完整陆段的高程包络决定。
                java.util.Arrays.fill(rise, 1);
            }
            int[] tunnelAwareProfile = useSearchedGrade ? new int[size]
                    : RoadGradePlanner.planCoarseTerrainProfile(sampledTerrain, crossings, rise);
            if (!useSearchedGrade && stationAllowances != null) {
                CoarseStationSlope.constrainDryGrades(tunnelAwareProfile, crossings, stationAllowances);
            }
            if (!useSearchedGrade && terrain instanceof ConfirmedLandingTerrain landings) {
                landings.pinEnds(path, tunnelAwareProfile);
            }
            int changed = 0;
            List<BlockPos> result = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                if (useSearchedGrade) {
                    tunnelAwareProfile[i] = crossings[i] ? sampledTerrain[i] : path.get(i).getY();
                }
                int y = tunnelAwareProfile[i];
                if (y + 2 < sampledTerrain[i]) changed++;
                BlockPos point = path.get(i);
                result.add(new BlockPos(point.getX(), y, point.getZ()));
            }
            if (changed > 0) {
                LOGGER.info("【粗规划桥隧模式预检统计】 " + "RoadWeaver coarse terrain mode precheck: tunnelCandidateStations={} totalStations={} step={}",
                        changed, size, config.effectivePathGridStep());
            }
            // 初筛看坡限和挖填窗口；精修仍以真实结构入口、占地与地形为准。
            var sketch = CoarseRouteSketch.build(path, sampledTerrain, tunnelAwareProfile, waterTop, depth,
                    planning.surfaceCutMaxBlocks(), planning.surfaceFillMaxBlocks(),
                    planning.mountainOverburdenBlocks(), draftGrade, planning.shortCrossingMaxWidthBlocks(),
                    appearance.culvertEnabled() ? appearance.culvertMaxStations() : 0, appearance.culvertMaxWaterDepth(),
                    planning.dryDepressionBridgeDepth(), byArc, stationAllowances);
            return new CoarseProfile(path, List.copyOf(result), changed > 0, hasWater, sketch);
        } catch (RuntimeException failure) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.debug("【粗规划桥隧模式预检已跳过】 " + "RoadWeaver coarse terrain mode precheck skipped", failure);
            // 无草图不得把该候选判作已满足接坡；后续仍可精修已找到的 XZ 走廊。
            return new CoarseProfile(path, path, false, false,
                    new CoarseRouteSketch(new byte[0], new int[0], Double.POSITIVE_INFINITY));
        }
    }

}
