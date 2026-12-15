/* 文件职责：找一条已完工的自动路作为后续自动连接的端点（刻意做成生成器：每次只产出一个候选）。 */
package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.function.Function;

/** 复用共享端点的既有道路，缩短本批新增接入段。 */
public final class ExistingRoadEndpointReuse {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    /** 同村来路常在村口前数十格分开，按水平切比雪夫距离寻找可提前接入的内点。 */
    static final int APPROACH_THRESHOLD = 48;

    private ExistingRoadEndpointReuse() {
    }

    public static StructureConnection findCandidate(ServerLevel level, StructureConnection original) {
        if (level == null || original == null || original.from() == null || original.to() == null
                || original.status() == ConnectionStatus.COMPLETED
                || original.status() == ConnectionStatus.FAILED) {
            return null;
        }
        if (isManualEndpoint(level, original.from()) || isManualEndpoint(level, original.to())) return null;

        var readDraft = PlannedPathCache.batchReader(level, TerrainSamplingSessions.forLevel(level).effectiveMode(),
                ConfigService.routeSettings().pathfindingCost());
        var planned = readDraft.apply(original);
        if (planned.size() < 4) return null;

        List<StructureConnection> connections = WorldDataProvider.getInstance().getStructureConnections(level);
        if (connections == null || connections.isEmpty()) return null;
        Candidate best = null;
        for (StructureConnection existing : connections) {
            if (existing == null || !isReusableStatus(existing.status())
                    || PlanningUtils.sameEdge(existing, original)) continue;
            SharedEndpoint shared = sharedEndpoint(existing, original);
            if (shared == null || isManualEndpoint(level, shared.replacementEndpoint())) continue;
            int routeIndex = nearestInteriorIndex(planned, shared.replacementEndpoint());
            if (routeIndex < 0) continue;
            StructureConnection replacement = new StructureConnection(
                    shared.replacementEndpoint(), shared.otherOriginalEndpoint(), ConnectionStatus.PLANNED);
            if (same2d(replacement.from(), replacement.to()) || hasEdge(connections, replacement)) continue;
            // 共享端点且能接入的待建邻路才需查稿，避免遍历路网时逐条读盘。
            if (existing.status().requiresPlannedPath() && !hasPlannedPath(existing, readDraft)) continue;
            int distance = horizontalDistance(planned.get(routeIndex), shared.replacementEndpoint());
            Candidate candidate = new Candidate(replacement, distance, routeIndex,
                    PlannedPathKey.of(existing));
            if (best == null || candidate.betterThan(best)) best = candidate;
        }
        if (best == null) return null;
        LOGGER.info("【既有道路端点复用候选】 " + "RoadWeaver existing-road endpoint candidate original={} -> {} replacement={} -> {} "
                        + "approachDistance={} routeIndex={} existingEdge={}",
                original.from(), original.to(), best.connection().from(), best.connection().to(),
                best.distance(), best.routeIndex(), best.existingEdge());
        return best.connection();
    }

    /**
     * 判断既有连接能否被复用，包括已完成、同批可用及已有真实路体的保护缺口连接。
     */
    static boolean isReusableStatus(ConnectionStatus status) {
        if (status == null) return false;
        return switch (status) {
            case COMPLETED, PROTECTED_GAP, PLANNED, GENERATING -> true;
            case FAILED, FILTERED -> false;
        };
    }

    private static boolean hasPlannedPath(StructureConnection connection,
                                          Function<StructureConnection, List<BlockPos>> readDraft) {
        try {
            return readDraft.apply(connection).size() >= 4;
        } catch (RuntimeException couldNotRead) {
            TaskFailures.rethrowIfCancelledOrFatal(couldNotRead);
            return false;
        }
    }

    private static SharedEndpoint sharedEndpoint(StructureConnection existing,
                                                 StructureConnection original) {
        if (same2d(existing.from(), original.from())) {
            return new SharedEndpoint(existing.to(), original.to());
        }
        if (same2d(existing.from(), original.to())) {
            return new SharedEndpoint(existing.to(), original.from());
        }
        if (same2d(existing.to(), original.from())) {
            return new SharedEndpoint(existing.from(), original.to());
        }
        if (same2d(existing.to(), original.to())) {
            return new SharedEndpoint(existing.from(), original.from());
        }
        return null;
    }

    private static int nearestInteriorIndex(List<BlockPos> path, BlockPos target) {
        int bestIndex = -1;
        int bestDistance = Integer.MAX_VALUE;
        for (int index = 1; index < path.size() - 1; index++) {
            BlockPos position = path.get(index);
            int distance = horizontalDistance(position, target);
            if (distance <= APPROACH_THRESHOLD && distance < bestDistance) {
                bestDistance = distance;
                bestIndex = index;
            }
        }
        return bestIndex;
    }

    private static boolean hasEdge(List<StructureConnection> connections, StructureConnection candidate) {
        for (StructureConnection connection : connections) {
            if (connection != null && PlanningUtils.sameEdge(connection, candidate)) return true;
        }
        return false;
    }

    private static boolean isManualEndpoint(ServerLevel level, BlockPos position) {
        return StructureFileStorage.getStructureSnapshot(level).sourceAt(position)
                == StructureFileStorage.SOURCE_MANUAL;
    }

    private static boolean same2d(BlockPos first, BlockPos second) {
        return first != null && second != null
                && first.getX() == second.getX() && first.getZ() == second.getZ();
    }

    private static int horizontalDistance(BlockPos first, BlockPos second) {
        if (first == null || second == null) return Integer.MAX_VALUE;
        return Math.max(Math.abs(first.getX() - second.getX()), Math.abs(first.getZ() - second.getZ()));
    }

    private record SharedEndpoint(BlockPos replacementEndpoint, BlockPos otherOriginalEndpoint) {
    }

    private record Candidate(StructureConnection connection, int distance, int routeIndex,
                             PlannedPathKey existingEdge) {
        private boolean betterThan(Candidate other) {
            if (distance != other.distance) return distance < other.distance;
            return routeIndex < other.routeIndex;
        }
    }
}
