/* 文件职责：在服务端线程发布运行期连接状态，保持地图、手绘登记和实际连接表一致。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.route.RouteBuildRegistry;
import net.shiroha233.roadweaver.route.PlayerRoute;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.generation.RoadGenerationService.GenerationAttempt;

/** 只更新表中仍存在的连接，用户已经删除的连接不能被迟到结果重新加入。 */
final class RuntimeConnectionUpdates {
    private RuntimeConnectionUpdates() {}

    /** 主线程接纳实际结果后才安排补建；撤销或迟到结果释放其未接纳的道路。 */
    static void publish(ServerLevel level, long epoch, StructureConnection original, GenerationAttempt attempt,
            Consumer<PlayerRoute> accepted, Runnable released) {
        Runnable publication = () -> {
            try {
                var playerRoute = RouteBuildRegistry.routeFor(level, original);
                if (!ThreadPoolManager.isEpoch(epoch) || ConnectionDeletionService.shouldAbort(level, original)
                        || !result(level, original, attempt.connection(), attempt.result().finalStatus(),
                                ConnectionStatus.GENERATING, ConnectionStatus.PLANNED)) {
                    discard(level, attempt);
                    return;
                }
                var road = attempt.outcome().road();
                RoadShardStorage.acceptJunction(level, road);
                accepted.accept(playerRoute);
                if (road != null) ThreadPoolManager.runAsync(ThreadPoolManager.TaskRole.POSTPROCESS,
                        () -> PublishedRoadsideContent.prepare(level, road));
            } finally {
                released.run();
            }
        };
        var server = level.getServer();
        if (server == null) publication.run();
        else server.execute(publication);
    }

    /** 已完成连接可能正在使用同一结果，撤销其他请求时保留其道路。 */
    static void discard(ServerLevel level, GenerationAttempt attempt) {
        var road = attempt.outcome().road();
        if (road == null) return;
        var connections = WorldDataProvider.getInstance().getStructureConnections(level);
        if (connections != null && connections.stream().anyMatch(connection ->
                PlanningUtils.sameEdge(connection, attempt.connection())
                        && (connection.status() == ConnectionStatus.COMPLETED
                        || connection.status() == ConnectionStatus.PROTECTED_GAP))) {
            RoadShardStorage.acceptJunction(level, road);
            return;
        }
        RoadShardStorage.deleteRoad(level, road);
    }

    /** 直接生成入口没有后续连接表回调，返回结果时即完成接纳。 */
    static RoadGenerationService.GenerationResult acceptDirect(ServerLevel level, GenerationAttempt attempt) {
        RoadShardStorage.acceptJunction(level, attempt.outcome().road());
        return attempt.result();
    }

    static boolean status(ServerLevel level, StructureConnection connection, ConnectionStatus status,
            ConnectionStatus... allowedFrom) {
        return result(level, connection, connection, status, allowedFrom);
    }

    static boolean result(ServerLevel level, StructureConnection original, StructureConnection effective,
            ConnectionStatus status, ConnectionStatus... allowedFrom) {
        var provider = WorldDataProvider.getInstance();
        List<StructureConnection> current = provider.getStructureConnections(level);
        if (current == null) return false;
        var next = new ArrayList<>(current);
        for (int i = 0; i < next.size(); i++) {
            var previous = next.get(i);
            if (!PlanningUtils.sameEdge(previous, original)) continue;
            if (allowedFrom.length > 0 && !List.of(allowedFrom).contains(previous.status())) return false;
            var updated = new StructureConnection(effective.from(), effective.to(), status);
            next.set(i, updated);
            provider.setStructureConnections(level, next);
            if (PlanningUtils.sameEdge(original, updated)) MapPatchService.publishConnection(level, updated);
            else MapPatchService.publishConnectionReplacement(level, original, updated);
            if (status == ConnectionStatus.COMPLETED || status == ConnectionStatus.PROTECTED_GAP) {
                MapPatchService.publishRoadForConnectionAsync(level, updated);
                RouteBuildRegistry.clearCompleted(level, original);
            }
            return true;
        }
        return false;
    }
}
