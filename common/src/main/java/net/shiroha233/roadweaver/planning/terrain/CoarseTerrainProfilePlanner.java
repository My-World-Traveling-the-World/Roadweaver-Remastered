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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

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
        return applyCoarseTerrainModes(path, terrain, config, streams, 0, 0, false);
    }

    static CoarseProfile applyCoarseTerrainModes(List<BlockPos> path, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams, int surfaceFrom, int surfaceTo) {
        return applyCoarseTerrainModes(path, terrain, config, streams, surfaceFrom, surfaceTo, false);
    }

    static CoarseProfile applyHeightAwareModes(List<BlockPos> path, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams) {
        return applyCoarseTerrainModes(path, terrain, config, streams, 0, 0, true);
    }

    private static CoarseProfile applyCoarseTerrainModes(List<BlockPos> path, PathTerrainField terrain,
            PathfindingCostConfig config, StreamsReflowingCompat.SamplingSession streams,
            int surfaceFrom, int surfaceTo, boolean useSearchedGrade) {
        try {
            double grade = CoarseHeightAwarePlanner.maxGradeFraction();
            int step = config.effectivePathGridStep();
            var samples = samplePath(path, terrain, streams, surfaceFrom, surfaceTo, useSearchedGrade);
            var rules = rules(path, grade, step);
            List<Integer> banks = !useSearchedGrade && config.coarseDetourDisk()
                    && terrain.verticalSampleStep() > 1 ? samples.confirmApproaches(path, terrain) : List.of();
            int[] profile = useSearchedGrade ? samples.searchedGrade(path)
                    : samples.planGrade(path, terrain, rules.grade(), grade, surfaceFrom, surfaceTo);
            // 岸外的粗密度常偏低，不能把实测岸高压成洞底。草图仍用同一接坡包络检查两侧高差。
            for (int bank : banks) profile[bank] = samples.ground()[bank];
            return samples.build(path, profile, rules, step);
        } catch (RuntimeException failure) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.debug("【粗规划桥隧模式预检已跳过】 " + "RoadWeaver coarse terrain mode precheck skipped", failure);
            // 无草图不得把该候选判作已满足接坡；后续仍可精修已找到的 XZ 走廊。
            return new CoarseProfile(path, path, false, false,
                    new CoarseRouteSketch(new byte[0], new int[0], Double.POSITIVE_INFINITY));
        }
    }

    /** 原稿与岸线候选共用挖填、桥头净空和短跨判据。 */
    static CoarseRouteSketch.Rules rules(List<BlockPos> path, double grade, int step) {
        var cfg = ConfigService.routeSettings();
        var planning = cfg.planning();
        var appearance = cfg.roadAppearance();
        boolean byArc = !appearance.slopeLimitEnabled() || appearance.slopeByArcLength();
        int perTwo = appearance.slopeLimitEnabled() ? appearance.maxSlopeStepPerTwoSegments() : 0;
        double draftGrade = appearance.slopeLimitEnabled() ? Math.min(grade, Math.max(1, perTwo) / 2.0D) : grade;
        int[] allowances = step == 1 ? stationAllowances(path, draftGrade, byArc, perTwo) : null;
        return new CoarseRouteSketch.Rules(
                new CoarseRouteSketch.GroundRules(planning.surfaceCutMaxBlocks(),
                        planning.surfaceFillMaxBlocks(), planning.mountainOverburdenBlocks(),
                        planning.dryDepressionBridgeDepth()),
                new CoarseRouteSketch.GradeRules(draftGrade, byArc, allowances),
                new CoarseRouteSketch.CrossingRules(planning.shortCrossingMaxWidthBlocks(),
                        appearance.culvertEnabled() ? appearance.culvertMaxStations() : 0,
                        appearance.culvertMaxWaterDepth(), Math.max(1, cfg.bridgeDeckClearance())));
    }

    /** 短线也要保留水域模式，已确认的河槽优先于粗采样水深。 */
    private static Samples samplePath(List<BlockPos> path, PathTerrainField terrain,
            StreamsReflowingCompat.SamplingSession streams, int surfaceFrom, int surfaceTo, boolean useSearchedGrade) {
        int size = path.size();
        int[] ground = new int[size], waterTop = new int[size], depth = new int[size];
        boolean[] crossings = new boolean[size];
        for (int i = 0; i < size; i++) {
            BlockPos point = path.get(i);
            var sample = terrain.sampleBundle(point.getX(), point.getZ());
            ground[i] = sample.height();
            var river = streams == null || !streams.isAvailable() ? null : streams.sample(point.getX(), point.getZ());
            if (river != null && river.isConfirmedChannel()) {
                waterTop[i] = river.waterSurfaceY() + 1;
                depth[i] = Math.max(1, river.depth());
            } else if (sample.columnWater()) {
                depth[i] = Math.max(1, sample.waterDepth());
                waterTop[i] = sample.oceanFloor() + depth[i];
            }
            if (depth[i] > 0) {
                crossings[i] = true;
                continue;
            }
            // 多层搜索保留入口锁高，地表搜索只接受对应量化层内的高程提示。
            if (useSearchedGrade && (i == 0 || i == size - 1)) ground[i] = point.getY();
            if (i >= surfaceFrom && i < surfaceTo && point.getY() >= ground[i]
                    && point.getY() - ground[i] < terrain.verticalSampleStep()) {
                ground[i] = point.getY();
            }
        }
        return new Samples(ground, crossings, waterTop, depth);
    }

    /** 只有全程一格站距才使用整数坡面包络，混合间距按实际边长计算。 */
    private static int[] stationAllowances(List<BlockPos> path, double grade, boolean byArc, int perTwo) {
        int axial = CoarseStationSlope.allowance(grade, byArc, false, perTwo);
        int diagonal = CoarseStationSlope.allowance(grade, byArc, true, perTwo);
        int[] allowances = new int[path.size()];
        for (int i = 1; i < path.size(); i++) {
            var previous = path.get(i - 1);
            var point = path.get(i);
            if (CoarseRouteSketch.gradeDistance(previous, point, false) != 1.0D) return null;
            boolean diagonalEdge = previous.getX() != point.getX() && previous.getZ() != point.getZ();
            allowances[i] = diagonalEdge ? diagonal : axial;
        }
        return allowances;
    }

    private record Samples(int[] ground, boolean[] crossings, int[] waterTop, int[] depth) {
        /** 粗水口两侧仍可能读到海床。岸高和偏差过大的村口引道合批复核，取样跟随候选走向。 */
        List<Integer> confirmApproaches(List<BlockPos> path, PathTerrainField terrain) {
            var bankProbes = new LinkedHashSet<BlockPos>();
            for (int i = 1; i < path.size(); i++) {
                if (crossings[i] == crossings[i - 1]) continue;
                int direction = crossings[i] ? -1 : 1;
                int bank = crossings[i] ? i - 1 : i;
                for (int j = bank; j >= 0 && j < path.size() && !crossings[j]; j += direction) {
                    var point = path.get(j);
                    if (CoarseRouteSketch.gradeDistance(path.get(bank), point, true) > ShorelineRoute.APPROACH) break;
                    if (ground[j] < terrain.seaLevel() && !terrain.hasAccurateSample(point.getX(), point.getZ())) {
                        bankProbes.add(point.atY(0));
                    }
                }
            }
            var probes = new LinkedHashSet<>(bankProbes);
            if (terrain instanceof ConfirmedLandingTerrain landings) {
                probeLanding(path, landings, probes, 0, 1);
                probeLanding(path, landings, probes, path.size() - 1, -1);
            }
            if (probes.isEmpty()) return List.of();
            var samples = VillageLandingInputs.sampleBanks(List.copyOf(probes));
            if (samples.size() != probes.size()) return List.of();
            var banks = new ArrayList<Integer>();
            for (int i = 0; i < path.size(); i++) {
                var column = samples.get(path.get(i).atY(0));
                if (column == null) continue;
                ground[i] = column.height();
                if (column.dry()) {
                    // 岸高继续作为桥头依据，村口邻列仅校准地形，仍允许按纵坡包络挖填。
                    if (bankProbes.contains(path.get(i).atY(0))) banks.add(i);
                    continue;
                }
                crossings[i] = true;
                waterTop[i] = column.height();
                depth[i] = column.depth();
            }
            return banks;
        }

        private void probeLanding(List<BlockPos> path, ConfirmedLandingTerrain terrain, Set<BlockPos> probes,
                                  int anchor, int direction) {
            if (path.size() < 3) return;
            int reach = terrain.approachCheckLength(path.get(anchor));
            if (reach == 0) return;
            double length = 0;
            for (int i = anchor + direction; i > 0 && i < path.size() - 1; i += direction) {
                var p = path.get(i);
                length += CoarseRouteSketch.gradeDistance(path.get(i - direction), p, true);
                if (length > reach || crossings[i]) break;
                // 粗图已回到村口所在的高度层时，远端无需继续精采。
                if (length > ShorelineRoute.APPROACH
                        && Math.abs(ground[i] - ground[anchor]) < terrain.verticalSampleStep()) break;
                if (!terrain.hasAccurateSample(p.getX(), p.getZ())) probes.add(p.atY(0));
            }
        }

        /** 保留多层搜索给出的洞内折返和洞口爬升。水面接岸交由草图统一处理。 */
        int[] searchedGrade(List<BlockPos> path) {
            int[] profile = new int[path.size()];
            for (int i = 0; i < profile.length; i++) {
                profile[i] = crossings[i] ? ground[i] : path.get(i).getY();
            }
            return profile;
        }

        int[] planGrade(List<BlockPos> path, PathTerrainField terrain, CoarseRouteSketch.GradeRules slope,
                        double grade, int surfaceFrom, int surfaceTo) {
            int[] rise = new int[path.size()];
            if (slope.stationAllowances() != null) {
                // 单边允许一格台阶，完整陆段的高程包络再约束连续爬升。
                java.util.Arrays.fill(rise, 1);
            } else {
                for (int i = 1; i < rise.length; i++) {
                    boolean surfaceEdge = i > surfaceFrom && i < surfaceTo;
                    double distance = CoarseRouteSketch.gradeDistance(path.get(i - 1), path.get(i),
                            !surfaceEdge || slope.byArcLength());
                    rise[i] = (int) Math.floor((surfaceEdge ? slope.maxGrade() : grade) * distance);
                }
            }
            int[] profile = RoadGradePlanner.planCoarseTerrainProfile(ground, crossings, rise);
            if (slope.stationAllowances() != null) {
                CoarseStationSlope.constrainDryGrades(profile, crossings, slope.stationAllowances());
            }
            if (terrain instanceof ConfirmedLandingTerrain landings) landings.pinEnds(path, profile);
            return profile;
        }

        CoarseProfile build(List<BlockPos> path, int[] profile, CoarseRouteSketch.Rules rules, int step) {
            int changed = 0;
            boolean hasWater = false;
            List<BlockPos> result = new ArrayList<>(path.size());
            for (int i = 0; i < profile.length; i++) {
                hasWater |= crossings[i];
                if (profile[i] + 2 < ground[i]) changed++;
                BlockPos point = path.get(i);
                result.add(new BlockPos(point.getX(), profile[i], point.getZ()));
            }
            if (changed > 0) {
                LOGGER.info("【粗规划桥隧模式预检统计】 RoadWeaver coarse terrain mode precheck: tunnelCandidateStations={} totalStations={} step={}",
                        changed, path.size(), step);
            }
            var sketch = CoarseRouteSketch.build(path, ground, profile, waterTop, depth, rules);
            return new CoarseProfile(path, List.copyOf(result), changed > 0, hasWater, sketch);
        }
    }
}
