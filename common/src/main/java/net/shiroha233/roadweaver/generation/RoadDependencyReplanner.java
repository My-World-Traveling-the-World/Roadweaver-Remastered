/* 文件职责：在供体删除后恢复失去施工支撑的连接，兼容旧档缺归属道路。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;

/** 供体删除事务完成后，撤销支路缓存并把失去实际路面的连接交回规划。 */
final class RoadDependencyReplanner {
    private RoadDependencyReplanner() {}

    static void replan(ServerLevel level, List<RoadData> invalidated) {
        if (invalidated.isEmpty()) return;
        long epoch = ThreadPoolManager.currentEpoch();
        Runnable replan = () -> {
            if (!ThreadPoolManager.isEpoch(epoch) || !RoadLifecycle.allowsWrites()) return;
            var provider = WorldDataProvider.getInstance();
            var current = provider.getStructureConnections(level);
            var connections = new ArrayList<>(current == null ? List.<StructureConnection>of() : current);
            for (var connection : candidates(connections, invalidated, RoadShardStorage.loadAll(level))) {
                if (StructureFileStorage.isConnectionSuppressed(level, connection.from(), connection.to())) continue;
                RoadGenerationService.cancelConnection(connection);
                PlannedPathCache.discard(level, PlannedPathKey.of(connection));
                RoadGenerationService.removeProcessed(level, connection);
                if (connections.stream().noneMatch(item -> PlanningUtils.sameEdge(item, connection))) {
                    connections.add(connection);
                    provider.setStructureConnections(level, new ArrayList<>(connections));
                    MapPatchService.publishConnection(level, connection);
                } else {
                    RuntimeConnectionUpdates.status(level, connection, ConnectionStatus.PLANNED);
                    connections = new ArrayList<>(provider.getStructureConnections(level));
                }
            }
        };
        var server = level.getServer();
        if (server == null || server.isSameThread()) replan.run();
        else server.execute(replan);
    }

    /** 有归属的道路只重开仍存在的连接，缺归属旧档用道路实际首尾恢复规划身份。 */
    static List<StructureConnection> candidates(List<StructureConnection> current, List<RoadData> invalidated,
                                                List<RoadData> stored) {
        var result = new ArrayList<StructureConnection>();
        for (RoadData road : invalidated) {
            if (road.roadSegmentList().size() < 2) continue;
            var endpoints = new StructureConnection(road.roadSegmentList().getFirst().middlePos(),
                    road.roadSegmentList().getLast().middlePos(), ConnectionStatus.PLANNED);
            var connection = current.stream().filter(item -> matches(road, item)).findFirst()
                    .orElse(road.hasOwnerPair() ? null : endpoints);
            if (connection == null || PlanningUtils.pos2dKey(connection.from()) == PlanningUtils.pos2dKey(connection.to())) continue;
            if (stored.stream().anyMatch(item -> matches(item, connection))) continue;
            if (result.stream().noneMatch(item -> PlanningUtils.sameEdge(item, connection))) result.add(connection);
        }
        return List.copyOf(result);
    }

    private static boolean matches(RoadData road, StructureConnection connection) {
        if (road.hasOwnerPair()) return road.containsOwner(PlanningUtils.pos2dKey(connection.from()))
                && road.containsOwner(PlanningUtils.pos2dKey(connection.to()));
        var stations = road.roadSegmentList();
        return stations.size() >= 2 && PlanningUtils.topologyKey(connection).equals(PlanningUtils.topologyKey(
                new StructureConnection(stations.getFirst().middlePos(), stations.getLast().middlePos())));
    }
}
