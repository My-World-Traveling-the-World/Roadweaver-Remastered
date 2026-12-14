/* 文件职责：协调岸边接入、端点锁高和边界接坡。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.*;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.pathlogic.grade.UnknownEndpointHeightRegistry;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.grade.SlopeContinuityEnforcer;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;

/** 根据结构边界、未知端点共享剖面和主路接点，协调单侧接坡与锁高。 */
public final class EndpointProfileOps {
    /** 同站锁高先保留接点试算旱岸路肩，仍无法接坡再比较村界其他入口。 */
    static void tryVillageApproaches(Road owner, boolean automatic, List<RoadSegmentPlacement> segments, int width,
            CulvertPlanner.Probe water, AccurateHeightSampler accurate, ProfileConflict conflict,
            java.util.function.Predicate<List<RoadSegmentPlacement>> accept) {
        var level = owner.level;
        var connection = owner.connection;
        boolean fromStart = conflict.station() == 0;
        if (automatic && conflict.station() == conflict.limitingStation()) {
            var narrowed = dryBankShoulders(segments, width, water, conflict.station());
            if (narrowed != segments && accept.test(narrowed)) return;
        }
        boolean fixedEnd = TargetYComputation.plannedJunctionEnd(level, connection) != null;
        if (!fromStart && fixedEnd) return;
        var end = (fromStart ? segments.getFirst() : segments.getLast()).middlePos();
        var village = ObstacleJudge.villageApproachBox(level, connection, end, fromStart);
        if (conflict.station() != conflict.limitingStation()) {
            if (automatic && conflict.requiredMinY() > conflict.reachableMaxY()) {
                VillageDryApproach.tryLowerEnd(segments, fromStart, width, village, water, accurate::surfaceHeight,
                        conflict.requiredMinY(), accept);
            }
            return;
        }
        var opposite = (fromStart ? segments.getLast() : segments.getFirst()).middlePos();
        var otherVillage = fixedEnd ? null : ObstacleJudge.villageApproachBox(level, connection, opposite, !fromStart);
        var selected = VillageDryApproach.tryWetEnd(segments, fromStart, width, village, water, accurate::surfaceHeight, true,
                candidate -> {
                    var both = VillageDryApproach.tryEnd(candidate, !fromStart, width, otherVillage, water,
                            accurate::surfaceHeight, accept);
                    return both != candidate || accept.test(candidate);
                });
        if (selected == segments) {
            VillageDryApproach.tryEnd(segments, !fromStart, width, otherVillage, water, accurate::surfaceHeight, accept);
        }
    }

    /** 路端圆头半径内只收回碰水的外沿。中心和紧邻一圈按原宽跨水，接岸两端一起重算坡长和桥涵范围。 */
    static List<RoadSegmentPlacement> dryBankShoulders(List<RoadSegmentPlacement> segments, int width,
            CulvertPlanner.Probe water, int endpoint) {
        int radius = width / 2;
        if (radius < 2) return segments;
        var result = new ArrayList<>(segments);
        int last = segments.size() - 1;
        for (int start : new int[]{endpoint, last - endpoint}) {
            int direction = start == 0 ? 1 : -1;
            for (int offset = 0; offset <= Math.min(radius, last / 2); offset++) {
                int index = start + direction * offset;
                var station = segments.get(index);
                var center = station.middlePos();
                var sample = water.at(center.getX(), center.getZ());
                if (!sample.available() || sample.water()) break;
                var kept = station.positions().stream().filter(column -> {
                    int dx = Math.abs(column.getX() - center.getX());
                    int dz = Math.abs(column.getZ() - center.getZ());
                    return Math.max(dx, dz) <= 1 || !water.at(column.getX(), column.getZ()).water();
                }).toList();
                if (!kept.isEmpty() && kept.size() < station.positions().size()) {
                    result.set(index, new RoadSegmentPlacement(center, kept, station.steepGrade(), station.openTunnelSide()));
                }
            }
            if (result.get(endpoint) == segments.get(endpoint)) return segments;
        }
        return List.copyOf(result);
    }

    /** 先按实际结构交界与已发布主路锁高，再把相同边界交给各类剖面求解。 */
    static LegacyTargetProfile.BoundaryLocks lockBoundaries(ServerLevel level, StructureConnection connection,
            AccurateHeightSampler accurate, List<BlockPos> centers, int[] terrainY, int[] smoothed) {
        boolean structureGradesLocked = false;
        boolean startVillage = false;
        boolean endVillage = false;
        boolean startUnknown = false;
        boolean endUnknown = false;
        int[] startSharedProfile = null;
        int[] endSharedProfile = null;
        int startBoundary = terrainY.length == 0 ? 0 : terrainY[0];
        int endBoundary = terrainY.length == 0 ? 0 : terrainY[terrainY.length - 1];
        if (connection != null && smoothed.length >= 2) {
            // 村庄、出生点和已命名结构按实际交界站点的地面锁高，避免结构中心屋顶被当成接路高度；未知端点另行协商，普通路口保持连续坡度。

            BlockPos startCross = boundaryCrossingAnchor(centers, connection.from(), true);
            BlockPos endCross = boundaryCrossingAnchor(centers, connection.to(), false);
            startUnknown = RoadSpanProfileOps.isUnknownStructureEndpoint(level, connection, true);
            endUnknown = RoadSpanProfileOps.isUnknownStructureEndpoint(level, connection, false);
            startVillage = RoadSpanProfileOps.isSharedElevationEndpoint(level, connection, true);
            endVillage = RoadSpanProfileOps.isSharedElevationEndpoint(level, connection, false);
            if (startUnknown) {
                startSharedProfile = UnknownEndpointHeightRegistry.forLevel(level).lockedProfile(
                        PlanningUtils.pos2dKey(connection.from()));
                if (startSharedProfile != null && startSharedProfile.length > 0) {
                    startBoundary = startSharedProfile[0];
                    applySharedApproachProfile(smoothed, 0, startSharedProfile);
                } else {
                    startBoundary = UnknownEndpointHeightRegistry.forLevel(level).lockedHeight(
                            PlanningUtils.pos2dKey(connection.from()),
                            crossingPreciseHeight(accurate, startCross, terrainY[0]),
                            smoothed, 0);
                    applyPreferCutBoundaryGrade(smoothed, 0, startBoundary);
                }
            } else if (startVillage) {
                startBoundary = crossingPreciseHeight(accurate, startCross, terrainY[0]);
                applySingleBoundaryGrade(smoothed, 0, startBoundary);
            }
            var junction = TargetYComputation.plannedJunctionEnd(level, connection);
            if (junction != null) {
                // 支路只能在主路发布的标高交接，纵断面从接点向村口分配坡长。
                endBoundary = junction.getY();
                endVillage = true;
                endUnknown = false;
                applySingleBoundaryGrade(smoothed, smoothed.length - 1, endBoundary);
            } else if (endUnknown) {
                endSharedProfile = UnknownEndpointHeightRegistry.forLevel(level).lockedProfile(
                        PlanningUtils.pos2dKey(connection.to()));
                if (endSharedProfile != null && endSharedProfile.length > 0) {
                    endBoundary = endSharedProfile[0];
                    applySharedApproachProfile(smoothed, smoothed.length - 1, endSharedProfile);
                } else {
                    endBoundary = UnknownEndpointHeightRegistry.forLevel(level).lockedHeight(
                            PlanningUtils.pos2dKey(connection.to()),
                            crossingPreciseHeight(accurate, endCross, terrainY[terrainY.length - 1]),
                            smoothed, smoothed.length - 1);
                    applyPreferCutBoundaryGrade(smoothed, smoothed.length - 1, endBoundary);
                }
            } else if (endVillage) {
                endBoundary = crossingPreciseHeight(accurate, endCross, terrainY[terrainY.length - 1]);
                applySingleBoundaryGrade(smoothed, smoothed.length - 1, endBoundary);
            }
            structureGradesLocked = startVillage || endVillage || startUnknown || endUnknown;
        }
        return new LegacyTargetProfile.BoundaryLocks(structureGradesLocked,
                startVillage, endVillage, startUnknown, endUnknown,
                startSharedProfile, endSharedProfile, startBoundary, endBoundary);
    }

    public static void logEndpointProfile(String stage,
                                           StructureConnection connection,
                                           int[] profile,
                                           int[] terrain,
                                           int stations,
                                           int startBoundary,
                                           int endBoundary) {
        if (profile == null || profile.length == 0 || !Road.LOGGER.isInfoEnabled()) return;
        int last = profile.length - 1;
        int startTerrain = terrain != null && terrain.length > 0 ? terrain[0] : -1;
        int endTerrain = terrain != null && terrain.length > 0 ? terrain[terrain.length - 1] : -1;
        Road.LOGGER.info("【端点纵断面高度与锁高差异】 " + "RoadWeaver endpoint profile stage={} connection={}->{} stations={} "
                        + "profileStart={} terrainStart={} lockedStart={} startDelta={} "
                        + "profileEnd={} terrainEnd={} lockedEnd={} endDelta={}",
                stage,
                connection == null ? "?" : connection.from(),
                connection == null ? "?" : connection.to(),
                stations,
                profile[0], startTerrain, startBoundary, profile[0] - startTerrain,
                profile[last], endTerrain, endBoundary, profile[last] - endTerrain);
    }

    /** 按端点朝路内方向复制已协商的共享剖面，避免每条来路独立定入口坡。 */
    public static void applySharedApproachProfile(int[] profile,
                                                   int endpoint,
                                                   int[] shared) {
        if (profile == null || shared == null || shared.length == 0) return;
        if (endpoint < 0 || endpoint >= profile.length) return;
        int direction = endpoint == 0 ? 1 : -1;
        for (int station = 0; station < shared.length; station++) {
            int index = endpoint + direction * station;
            if (index < 0 || index >= profile.length) break;
            profile[index] = shared[station];
        }
    }

    /** 固定入口站并在有限半路窗口内接坡，避免改动另一端入口。 */
    public static void applySingleBoundaryGrade(int[] profile,
                                                 int endpoint,
                                                 int boundaryHeight) {
        if (profile == null || endpoint < 0 || endpoint >= profile.length) return;
        profile[endpoint] = boundaryHeight;
        int half = Math.max(1, Math.min(96, (profile.length - 1) / 2));
        RoadSpanProfileOps.constrainEndpointRamp(profile, endpoint, endpoint == 0 ? 1 : -1, half);
    }

    /** 将结构边界锁高向路内以优先下切方式接坡。 */
    public static void applyPreferCutBoundaryGrade(int[] profile,
                                                    int endpoint,
                                                    int boundaryHeight) {
        if (profile == null || endpoint < 0 || endpoint >= profile.length) return;
        profile[endpoint] = boundaryHeight;
        int direction = endpoint == 0 ? 1 : -1;
        for (int distance = 1; ; distance++) {
            int index = endpoint + direction * distance;
            if (index < 0 || index >= profile.length) return;
            int previous = profile[index - direction];
            if (profile[index] > previous + 1) profile[index] = previous + 1;
        }
    }

    /** 按固定站闭合引道。桥内坡度由跨度负责，普通隔站坡限不能使整路放弃接坡。 */
    static void closePinnedGrades(int[] profile, boolean[] pins, boolean[] crossing, int step2, double[] spacing) {
        if (step2 <= 0 || profile.length < 2) return;
        int adjacent = Math.max(1, (step2 + 1) / 2);
        long[] lower = new long[profile.length], upper = new long[profile.length];
        java.util.Arrays.fill(lower, Long.MIN_VALUE / 4);
        java.util.Arrays.fill(upper, Long.MAX_VALUE / 4);
        for (int i = 0; i < profile.length; i++) {
            if (pins[i]) lower[i] = upper[i] = profile[i];
        }
        for (int direction : new int[]{1, -1}) {
            for (int i = direction > 0 ? 0 : profile.length - 1; i >= 0 && i < profile.length; i += direction) {
                int previous = i - direction, second = i - direction * 2;
                if (previous < 0 || previous >= profile.length) continue;
                int rise = SlopeContinuityEnforcer.adjacentStepAt(
                        adjacent, spacing, Math.max(i, previous));
                lower[i] = Math.max(lower[i], lower[previous] - rise);
                upper[i] = Math.min(upper[i], upper[previous] + rise);
                if (second >= 0 && second < profile.length && !crossesBridgeEdge(crossing, i, second)) {
                    int two = SlopeContinuityEnforcer.twoStepAt(
                            step2, spacing, Math.max(i, second));
                    lower[i] = Math.max(lower[i], lower[second] - two);
                    upper[i] = Math.min(upper[i], upper[second] + two);
                }
            }
        }
        // 固定站本身不满足普通坡限时保留显式许可，由正式道路校验处理，不能擅自移走锚点。
        for (int i = 0; i < profile.length; i++) if (lower[i] > upper[i]) return;
        for (int direction : new int[]{1, -1}) {
            for (int i = direction > 0 ? 0 : profile.length - 1; i >= 0 && i < profile.length; i += direction) {
                if (pins[i]) continue;
                long low = lower[i], high = upper[i];
                int previous = i - direction, second = i - direction * 2;
                if (previous >= 0 && previous < profile.length) {
                    int rise = SlopeContinuityEnforcer.adjacentStepAt(
                            adjacent, spacing, Math.max(i, previous));
                    low = Math.max(low, (long) profile[previous] - rise);
                    high = Math.min(high, (long) profile[previous] + rise);
                }
                if (second >= 0 && second < profile.length && !crossesBridgeEdge(crossing, i, second)) {
                    int two = SlopeContinuityEnforcer.twoStepAt(
                            step2, spacing, Math.max(i, second));
                    low = Math.max(low, (long) profile[second] - two);
                    high = Math.min(high, (long) profile[second] + two);
                }
                profile[i] = (int) Math.max(low, Math.min(high, profile[i]));
            }
        }
    }

    private static boolean crossesBridgeEdge(boolean[] crossing, int first, int second) {
        if (crossing == null) return false;
        int low = Math.min(first, second);
        return crossing[low] && crossing[low + 1] || crossing[low + 1] && crossing[low + 2];
    }

    /** 取得跨水边界精确高度，缺样结果沿用调用方回退契约。 */
    public static int crossingPreciseHeight(AccurateHeightSampler accurate,
                                             BlockPos crossing,
                                             int fallback) {
        if (crossing == null || accurate == null) return fallback;
        try {
            Map<Long, AccurateHeightSample> samples =
                    accurate.samplePositions(List.of(crossing));
            AccurateHeightSample sample = samples.get(
                    AccurateHeightSample.key(crossing.getX(), crossing.getZ()));
            if (sample != null) return accurate.surfaceHeight(sample);
        } catch (RuntimeException failure) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
            // 普通采样失败沿用本次精采地形，取消和中断必须结束任务。
        }
        return fallback;
    }

    /** 裁切后首尾站才是结构穿越锚点，不可用建筑中心屋顶代替道路接地位置。 */
    public static BlockPos boundaryCrossingAnchor(List<BlockPos> centers,
                                                    BlockPos connectionEndpoint,
                                                    boolean start) {
        if (centers == null || centers.isEmpty()) return connectionEndpoint;
        BlockPos station = start ? centers.get(0) : centers.get(centers.size() - 1);
        return station != null ? station : connectionEndpoint;
    }
}
