/* 文件职责：端点剖面 —— 端点日志、共用接近剖面、单侧/优先挖边界坡度。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.*;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.grade.SlopeContinuityEnforcer;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;

import static net.shiroha233.roadweaver.pathlogic.core.Road.*;
import static net.shiroha233.roadweaver.pathlogic.core.RoadSpanProfileOps.*;

/**
 * 端点剖面。
 *
 * <h2>它在收什么口</h2>
 * <p>路的两个端点必须落到目标高度上，而落法有两种：**单侧让坡**（只改一侧）
 * 与**共用接近剖面**（两侧一起改，用于交汇）。选错会让端点出现明显折角。</p>
 *
 * <h2>★ 「优先挖」与「优先填」的区别</h2>
 * <p>同样要降 3 格，挖是把高点削掉、填是把低点垫起。山坡上挖便宜，
 * 水边填会灌水，所以两者不能混用。</p>
 *
 */
public final class EndpointProfileOps {
    /** 村界换口仍由原端点约束驱动，编排只负责交付当次候选。 */
    static void tryVillageApproaches(Road owner, boolean automatic, List<RoadSegmentPlacement> segments, int width,
            CulvertPlanner.Probe water, AccurateHeightSampler accurate, ProfileConflict conflict,
            java.util.function.Predicate<List<RoadSegmentPlacement>> accept) {
        var level = owner.level;
        var connection = owner.connection;
        boolean fromStart = conflict.station() == 0;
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

    public static void logEndpointProfile(String stage,
                                           StructureConnection connection,
                                           int[] profile,
                                           int[] terrain,
                                           int stations,
                                           int startBoundary,
                                           int endBoundary) {
        if (profile == null || profile.length == 0 || !LOGGER.isInfoEnabled()) return;
        int last = profile.length - 1;
        int startTerrain = terrain != null && terrain.length > 0 ? terrain[0] : -1;
        int endTerrain = terrain != null && terrain.length > 0 ? terrain[terrain.length - 1] : -1;
        LOGGER.info("【端点纵断面高度与锁高差异】 " + "RoadWeaver endpoint profile stage={} connection={}->{} stations={} "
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
        constrainEndpointRamp(profile, endpoint, endpoint == 0 ? 1 : -1, half);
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
