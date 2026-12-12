/* 文件职责：在精采和桥隧分类前合并共端点或空间重叠的粗路径，记录共享路段归属。 */
package net.shiroha233.roadweaver.planning.path;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapEvaluator;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 每批独立保存改写结果和待登记主路，端点高度由后续精采预协商。 */
public final class SharedEndpointPathReuse {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int MIN_REUSABLE_STATIONS = 4;
    private record Donor(StructureConnection connection, List<BlockPos> path) {}

    private final ServerLevel level;
    private final int pathStep;
    private final Map<StructureConnection, List<BlockPos>> rewritten;
    private final Map<StructureConnection, List<Donor>> pendingReuse = new LinkedHashMap<>();

    private SharedEndpointPathReuse(ServerLevel level, RoadTerrainPlanningPort.Result result, int pathStep) {
        this.level = level;
        this.pathStep = pathStep;
        this.rewritten = new LinkedHashMap<>(result.paths());
    }

    public static RoadTerrainPlanningPort.Result reuseSharedEndpointTails(
            RoadTerrainPlanningPort.Result result, int pathStep) {
        return reuseSharedEndpointTails(null, result, pathStep);
    }

    public static RoadTerrainPlanningPort.Result reuseSharedEndpointTails(
            ServerLevel level, RoadTerrainPlanningPort.Result result, int pathStep) {
        if (result == null || result.paths().size() < 2) return result;

        return new SharedEndpointPathReuse(level, result, pathStep).merge(result);
    }

    private RoadTerrainPlanningPort.Result merge(RoadTerrainPlanningPort.Result result) {
        // 共用距离按道路吸附阈值计算，粗网格步长只影响两段之间的插值密度。
        int reuseDistance = RoadConstants.ROAD_SNAP_THRESHOLD;
        int reused = mergeSharedEndpoints(reuseDistance);
        int spatialReused = mergeSpatialNeighbors(reuseDistance);
        if (reused == 0 && spatialReused == 0) return result;

        if (level != null) {
            revertExtraVillageCrossings(result.paths());
            for (var entry : pendingReuse.entrySet()) {
                for (var donor : entry.getValue()) {
                    PlannedPathCache.recordReuse(level, entry.getKey(), PlannedPathKey.of(donor.connection()), donor.path());
                }
            }
        }
        LOGGER.info("【精细规划前共用端点复用汇总】 RoadWeaver pre-detail shared-endpoint reuse completed paths={} endpointReused={} spatialReused={} joinDistance={}",
                result.paths().size(), reused, spatialReused, reuseDistance);
        return new RoadTerrainPlanningPort.Result(result.mode(), rewritten);
    }

    /** 共端点先按坐标分组，在每组内选择可供最多次路复用的主干。 */
    private int mergeSharedEndpoints(int reuseDistance) {
        Map<Long, List<StructureConnection>> byEndpoint = new HashMap<>();
        for (StructureConnection connection : rewritten.keySet()) {
            if (connection == null || connection.from() == null || connection.to() == null) continue;
            byEndpoint.computeIfAbsent(key(connection.from()), ignored -> new ArrayList<>()).add(connection);
            byEndpoint.computeIfAbsent(key(connection.to()), ignored -> new ArrayList<>()).add(connection);
        }

        int reused = 0;
        List<Long> endpointKeys = new ArrayList<>(byEndpoint.keySet());
        endpointKeys.sort(Long::compare);
        for (long endpointKey : endpointKeys) {
            List<StructureConnection> connections = byEndpoint.get(endpointKey);
            if (connections == null || connections.size() < 2) continue;
            connections.sort(Comparator.comparing(SharedEndpointPathReuse::connectionKey));
            BlockPos endpoint = endpointForKey(connections.get(0), endpointKey);
            if (endpoint == null) continue;
            PrimaryChoice choice = choosePrimary(connections, rewritten, endpoint, reuseDistance);
            if (choice == null) continue;
            StructureConnection primaryConnection = choice.connection();
            List<BlockPos> primary = choice.path();
            for (StructureConnection secondaryConnection : connections) {
                if (secondaryConnection.equals(primaryConnection)) continue;
                List<BlockPos> secondary = orientedTowardEndpoint(rewritten.get(secondaryConnection), endpoint);
                SpatialJoin join = choice.joins().get(secondaryConnection);
                List<BlockPos> merged = mergeIntoSharedTrunk(primary, secondary, join, reuseDistance, pathStep);
                if (merged == null) continue;
                rewritten.put(secondaryConnection, orientLikeConnection(merged, secondaryConnection));
                if (join != null) rememberDonor(secondaryConnection, primaryConnection, primary);
                reused++;
                LOGGER.info("【精细规划前共用端点走廊复用】 " + "RoadWeaver pre-detail shared-endpoint reuse endpoint={} primary={} secondary={} stations={}->{}",
                        endpoint, PlannedPathKey.of(primaryConnection), PlannedPathKey.of(secondaryConnection),
                        secondary.size(), merged.size());
            }
        }
        return reused;
    }

    /** 每条次路按批次顺序尝试复用前序道路，首次有效合并后停止。 */
    private int mergeSpatialNeighbors(int reuseDistance) {
        int spatialReused = 0;
        List<StructureConnection> ordered = new ArrayList<>(rewritten.keySet());
        for (int secondaryIndex = 0; secondaryIndex < ordered.size(); secondaryIndex++) {
            StructureConnection secondaryConnection = ordered.get(secondaryIndex);
            List<BlockPos> secondary = rewritten.get(secondaryConnection);
            if (secondary == null || secondary.size() < MIN_REUSABLE_STATIONS) continue;
            for (int primaryIndex = 0; primaryIndex < secondaryIndex; primaryIndex++) {
                StructureConnection primaryConnection = ordered.get(primaryIndex);
                List<BlockPos> primary = rewritten.get(primaryConnection);
                if (sharesEndpoint(primaryConnection, secondaryConnection)) continue;
                SpatialJoin join = findSpatialJoin(primary, secondary, reuseDistance);
                if (join == null) continue;
                List<BlockPos> merged = mergeSpatialOverlap(primary, secondary, join, pathStep);
                if (merged == null || merged.equals(secondary)) continue;
                rewritten.put(secondaryConnection, merged);
                rememberDonor(secondaryConnection, primaryConnection, primary);
                spatialReused++;
                LOGGER.info("【精细规划前空间邻近道路复用】 " + "RoadWeaver pre-detail spatial road reuse primary={} secondary={} "
                                + "primaryStations={}..{} secondaryStations={}..{}",
                        PlannedPathKey.of(primaryConnection), PlannedPathKey.of(secondaryConnection),
                        join.primaryStart(), join.primaryEnd(), join.secondaryStart(), join.secondaryEnd());
                break;
            }
        }
        if (spatialReused > 0) {
            LOGGER.info("【空间邻近道路复用完成】 " + "RoadWeaver pre-detail spatial road reuse completed reused={} joinDistance={}",
                    spatialReused, reuseDistance);
        }
        return spatialReused;
    }

    /** 按次路保存合并时的主路坐标，即使随后主路再次改写也能找到原共享段。 */
    private void rememberDonor(StructureConnection secondary, StructureConnection primary, List<BlockPos> path) {
        if (level == null) return;
        pendingReuse.computeIfAbsent(secondary, ignored -> new ArrayList<>())
                .add(new Donor(primary, List.copyOf(path)));
    }

    /** 新增途经村庄时同时撤销几何改写和待登记归属，快照缺失时留给定稿阶段处理。 */
    private void revertExtraVillageCrossings(Map<StructureConnection, List<BlockPos>> originals) {
        for (var entry : rewritten.entrySet()) {
            var connection = entry.getKey();
            var original = originals.get(connection);
            var merged = entry.getValue();
            if (original.equals(merged)) continue;
            int before = ProtectedGapEvaluator.passThroughVillageCrossings(level, connection, original);
            if (before < 0) continue;
            int after = ProtectedGapEvaluator.passThroughVillageCrossings(level, connection, merged);
            if (after <= before) continue;
            entry.setValue(original);
            pendingReuse.remove(connection);
            LOGGER.info("【合并引入额外途经村庄冲突，撤销共用端点合并】 RoadWeaver reverted shared-endpoint merge that introduced a pass-through village "
                            + "crossing connection={} -> {} crossings={} -> {}",
                    connection.from(), connection.to(), before, after);
        }
    }

    /** 两处调用均要求沿主路正向推进，避免拼接出往返重复的走廊。 */
    private static SpatialJoin findSpatialJoin(List<BlockPos> primary,
                                               List<BlockPos> secondary,
                                               int reuseDistance) {
        if (primary == null || secondary == null
                || primary.size() < MIN_REUSABLE_STATIONS
                || secondary.size() < MIN_REUSABLE_STATIONS) return null;
        List<Match> matches = new ArrayList<>();
        for (int secondaryIndex = 1; secondaryIndex < secondary.size() - 1; secondaryIndex++) {
            BlockPos secondaryPos = secondary.get(secondaryIndex);
            int bestPrimary = -1;
            int bestDistance = Integer.MAX_VALUE;
            for (int primaryIndex = 1; primaryIndex < primary.size() - 1; primaryIndex++) {
                int distance = horizontalChebyshevDistance(secondaryPos, primary.get(primaryIndex));
                if (distance <= reuseDistance && distance < bestDistance) {
                    bestDistance = distance;
                    bestPrimary = primaryIndex;
                }
            }
            if (bestPrimary >= 0) matches.add(new Match(secondaryIndex, bestPrimary));
        }
        SpatialJoin best = null;
        int runStart = 0;
        int direction = 0;
        for (int index = 1; index <= matches.size(); index++) {
            boolean extendsRun = index < matches.size()
                    && compatibleSpatialMatch(matches.get(index - 1), matches.get(index), direction);
            if (extendsRun) {
                int delta = matches.get(index).primaryIndex() - matches.get(index - 1).primaryIndex();
                if (direction == 0 && delta != 0) direction = Integer.signum(delta);
                continue;
            }
            if (index - runStart >= 2) {
                Match left = matches.get(runStart);
                Match right = matches.get(index - 1);
                int secondarySpan = right.secondaryIndex() - left.secondaryIndex();
                // 保留主路站差的符号，反向平行的匹配段正序拼入会让次路整段折返。
                int primarySpan = right.primaryIndex() - left.primaryIndex();
                if (secondarySpan >= MIN_REUSABLE_STATIONS && primarySpan >= MIN_REUSABLE_STATIONS
                        && (best == null || Math.min(secondarySpan, primarySpan)
                        > Math.min(best.secondaryEnd() - best.secondaryStart(),
                        best.primaryEnd() - best.primaryStart()))) {
                    best = new SpatialJoin(left.primaryIndex(), right.primaryIndex(),
                            left.secondaryIndex(), right.secondaryIndex());
                }
            }
            runStart = index;
            direction = 0;
        }
        return best;
    }

    private static boolean compatibleSpatialMatch(Match previous, Match current, int direction) {
        int secondaryDelta = current.secondaryIndex() - previous.secondaryIndex();
        int primaryDelta = current.primaryIndex() - previous.primaryIndex();
        if (secondaryDelta <= 0 || secondaryDelta > 2 || Math.abs(primaryDelta) > 3) return false;
        int currentDirection = Integer.signum(primaryDelta);
        return direction == 0 || currentDirection == 0 || currentDirection == direction;
    }

    private static List<BlockPos> mergeSpatialOverlap(List<BlockPos> primary,
                                                       List<BlockPos> secondary,
                                                       SpatialJoin join,
                                                       int pathStep) {
        ArrayList<BlockPos> merged = new ArrayList<>(secondary.size() + join.primaryEnd() - join.primaryStart() + 8);
        appendRange(merged, secondary, 0, join.secondaryStart() + 1);
        appendConnector(merged, secondary.get(join.secondaryStart()),
                primary.get(join.primaryStart()), pathStep);
        appendRange(merged, primary, join.primaryStart(), join.primaryEnd() + 1);
        appendConnector(merged, primary.get(join.primaryEnd()),
                secondary.get(join.secondaryEnd()), pathStep);
        appendRange(merged, secondary, join.secondaryEnd(), secondary.size());
        removeConsecutiveDuplicates(merged);
        return merged.size() >= MIN_REUSABLE_STATIONS ? List.copyOf(merged) : null;
    }

    private record Match(int secondaryIndex, int primaryIndex) {}

    private record SpatialJoin(int primaryStart, int primaryEnd, int secondaryStart, int secondaryEnd) {}

    /** 共享主干后保留次路自己的另一端，避免直接把整条次路替换成主路。 */
    static List<BlockPos> mergeIntoSharedTrunk(List<BlockPos> primary,
                                               List<BlockPos> secondary,
                                               SpatialJoin precomputedJoin,
                                               int reuseDistance,
                                               int pathStep) {
        if (primary == null || secondary == null
                || primary.size() < MIN_REUSABLE_STATIONS || secondary.size() < MIN_REUSABLE_STATIONS) {
            return null;
        }
        SpatialJoin join = precomputedJoin == null
                ? findSharedTrunkJoin(primary, secondary, reuseDistance) : precomputedJoin;
        if (join == null) return null;

        // 次路保留尾段可能仍贴着主干，越过这些重复站，再接到真正离开主干的首站。

        int tailStart = join.secondaryEnd() + 1;
        while (tailStart < secondary.size()
                && withinTrunkCorridor(secondary.get(tailStart), primary,
                join.primaryEnd(), reuseDistance)) {
            tailStart++;
        }
        if (tailStart < secondary.size() && tailStart > join.secondaryEnd() + 1) {
            LOGGER.info("【次路桩段与主干重叠，已裁除重叠部分】 " + "RoadWeaver shared-endpoint trunk trim removed secondary stub overlapping "
                            + "trunk secondary={}..{} joinPrimaryEnd={}",
                    join.secondaryEnd() + 1, tailStart - 1, join.primaryEnd());
        }
        List<BlockPos> merged = new ArrayList<>(secondary.size() + primary.size());
        appendRange(merged, primary, 0, join.primaryEnd() + 1);
        if (tailStart >= secondary.size()) {
            // 整条次路尾段都留在主干走廊时保留它的远端，后续端点裁切再处理长度。

            LOGGER.warn("【次路始终未离开主干走廊，保留端点尾段】 " + "RoadWeaver shared-endpoint merge kept overlapping tail: secondary never "
                            + "leaves the trunk corridor; preserving its endpoint tail");
            appendConnector(merged, primary.get(join.primaryEnd()),
                    secondary.get(join.secondaryEnd()), pathStep);
            appendRange(merged, secondary, join.secondaryEnd() + 1, secondary.size());
        } else {
            appendConnector(merged, primary.get(join.primaryEnd()),
                    secondary.get(tailStart), pathStep);
            appendRange(merged, secondary, tailStart, secondary.size());
        }
        removeConsecutiveDuplicates(merged);
        return merged.size() >= MIN_REUSABLE_STATIONS ? List.copyOf(merged) : null;
    }

    /** 按复用距离检查是否位于主干附近，不以单个完全相等坐标为必要条件。 */
    private static boolean withinTrunkCorridor(BlockPos position,
                                               List<BlockPos> primary,
                                               int primaryEndInclusive,
                                               int reuseDistance) {
        if (position == null || primary == null) return false;
        int upper = Math.min(primary.size() - 1, Math.max(0, primaryEndInclusive));
        for (int index = 0; index <= upper; index++) {
            BlockPos station = primary.get(index);
            if (station != null && horizontalChebyshevDistance(position, station) <= reuseDistance) {
                return true;
            }
        }
        return false;
    }

    private static PrimaryChoice choosePrimary(List<StructureConnection> connections,
                                               Map<StructureConnection, List<BlockPos>> paths,
                                               BlockPos endpoint,
                                               int reuseDistance) {
        if (connections == null || connections.isEmpty()) return null;
        PrimaryChoice best = null;
        for (StructureConnection candidate : connections) {
            List<BlockPos> primary = orientedTowardEndpoint(paths.get(candidate), endpoint);
            if (primary == null) continue;
            Map<StructureConnection, SpatialJoin> joins = new HashMap<>();
            int joinable = 0;
            long reusableStations = 0L;
            for (StructureConnection other : connections) {
                if (other.equals(candidate)) continue;
                List<BlockPos> secondary = orientedTowardEndpoint(paths.get(other), endpoint);
                SpatialJoin join = findSharedTrunkJoin(primary, secondary, reuseDistance);
                if (join == null) continue;
                joins.put(other, join);
                joinable++;
                reusableStations += Math.min(join.primaryEnd() - join.primaryStart(),
                        join.secondaryEnd() - join.secondaryStart());
            }
            PrimaryChoice current = new PrimaryChoice(candidate, primary, Map.copyOf(joins),
                    joinable, reusableStations);
            if (best == null || current.betterThan(best)) best = current;
        }
        if (best != null && !best.connection().equals(connections.get(0))) {
            LOGGER.info("【共用端点主干选择结果】 " + "RoadWeaver selected shared-endpoint trunk endpoint={} primary={} routes={} "
                            + "joinable={} reusableStations={}",
                    endpoint, PlannedPathKey.of(best.connection()), connections.size(),
                    best.joinable(), best.reusableStations());
        }
        return best;
    }

    private static SpatialJoin findSharedTrunkJoin(List<BlockPos> primary,
                                                   List<BlockPos> secondary,
                                                   int reuseDistance) {
        // 至少一段稳定近邻站才能改写为共用主干，孤立接近点不足以确定分叉。

        return findSpatialJoin(primary, secondary, reuseDistance);
    }

    private static List<BlockPos> orientedTowardEndpoint(List<BlockPos> path, BlockPos endpoint) {
        if (path == null || path.size() < MIN_REUSABLE_STATIONS || endpoint == null) return null;
        BlockPos first = path.get(0);
        BlockPos last = path.get(path.size() - 1);
        // 共用端点应位于定向路径首站，避免因距离比较方向反了而把整路倒置。

        if (horizontalChebyshevDistance(first, endpoint) > horizontalChebyshevDistance(last, endpoint)) {
            ArrayList<BlockPos> reversed = new ArrayList<>(path);
            java.util.Collections.reverse(reversed);
            return reversed;
        }
        return path;
    }

    private static List<BlockPos> orientLikeConnection(List<BlockPos> path, StructureConnection connection) {
        if (path == null || path.size() < 2 || connection == null || connection.from() == null) return path;
        BlockPos first = path.getFirst();
        BlockPos last = path.getLast();
        if (horizontalChebyshevDistance(first, connection.from())
                <= horizontalChebyshevDistance(last, connection.from())) {
            return List.copyOf(path);
        }
        ArrayList<BlockPos> reversed = new ArrayList<>(path);
        java.util.Collections.reverse(reversed);
        return List.copyOf(reversed);
    }

    private static void appendConnector(List<BlockPos> out, BlockPos from, BlockPos to, int pathStep) {
        if (from == null || to == null) return;
        int distance = horizontalChebyshevDistance(from, to);
        int increments = Math.max(1, (distance + Math.max(1, pathStep) - 1) / Math.max(1, pathStep));
        for (int step = 1; step <= increments; step++) {
            double fraction = (double) step / increments;
            out.add(new BlockPos(
                    (int) Math.round(from.getX() + (to.getX() - from.getX()) * fraction),
                    (int) Math.round(from.getY() + (to.getY() - from.getY()) * fraction),
                    (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * fraction)));
        }
    }

    private static void appendRange(List<BlockPos> out, List<BlockPos> source, int from, int toExclusive) {
        for (int index = Math.max(0, from); index < Math.min(source.size(), toExclusive); index++) {
            out.add(source.get(index));
        }
    }

    private static void removeConsecutiveDuplicates(List<BlockPos> path) {
        for (int index = path.size() - 1; index > 0; index--) {
            BlockPos current = path.get(index);
            BlockPos previous = path.get(index - 1);
            if (current != null && current.equals(previous)) path.remove(index);
        }
    }

    private static BlockPos endpointForKey(StructureConnection connection, long endpointKey) {
        if (connection == null) return null;
        if (key(connection.from()) == endpointKey) return connection.from();
        return key(connection.to()) == endpointKey ? connection.to() : null;
    }

    private static String connectionKey(StructureConnection connection) {
        return PlannedPathKey.of(connection).toString();
    }

    private static boolean sharesEndpoint(StructureConnection first, StructureConnection second) {
        if (first == null || second == null) return false;
        return key(first.from()) == key(second.from())
                || key(first.from()) == key(second.to())
                || key(first.to()) == key(second.from())
                || key(first.to()) == key(second.to());
    }

    private static long key(BlockPos position) {
        return position == null ? Long.MIN_VALUE : (((long) position.getX()) << 32) ^ (position.getZ() & 0xffffffffL);
    }

    private static int horizontalChebyshevDistance(BlockPos first, BlockPos second) {
        if (first == null || second == null) return Integer.MAX_VALUE;
        return Math.max(Math.abs(first.getX() - second.getX()), Math.abs(first.getZ() - second.getZ()));
    }

    private record PrimaryChoice(StructureConnection connection,
                                 List<BlockPos> path,
                                 Map<StructureConnection, SpatialJoin> joins,
                                 int joinable,
                                 long reusableStations) {
        private boolean betterThan(PrimaryChoice other) {
            int joinableOrder = Integer.compare(joinable, other.joinable);
            if (joinableOrder != 0) return joinableOrder > 0;
            int reuseOrder = Long.compare(reusableStations, other.reusableStations);
            if (reuseOrder != 0) return reuseOrder > 0;
            return connectionKey(connection).compareTo(connectionKey(other.connection)) < 0;
        }
    }
}
