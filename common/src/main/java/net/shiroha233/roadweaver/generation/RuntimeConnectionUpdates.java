/* 文件职责：在服务端线程发布运行期连接状态，保持地图、手绘登记和实际连接表一致。 */
package net.shiroha233.roadweaver.generation;

import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.route.RouteBuildRegistry;
import net.shiroha233.roadweaver.route.PlayerRoute;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.generation.RoadGenerationService.GenerationAttempt;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.util.RouteFailureScope;

/** 只更新表中仍存在的连接，用户已经删除的连接不能被迟到结果重新加入。 */
final class RuntimeConnectionUpdates {
    private RuntimeConnectionUpdates() {}

    /** 连接表先撤销待建分段，再同步释放两类队列和草稿。已开工路段仍按原意图继续施工。 */
    static void cancelPending(ServerLevel level, java.util.List<StructureConnection> removed) {
        var changes = new MapPatchService.ConnectionBatch();
        for (var edge : removed) {
            RoadGenerationService.cancelConnection(edge);
            RoadGenerationService.discardPlannedPath(level, edge);
            changes.remove(edge);
        }
        var players = level.getServer().getPlayerList();
        if (players != null && players.getPlayerCount() > 0) {
            changes.reconcile(WorldDataProvider.getInstance().connectionSnapshot(level).all());
            changes.publish(level, false);
        }
    }

    /** 主线程接纳实际结果后才安排补建；撤销或迟到结果释放其未接纳的道路。 */
    static void publish(ServerLevel level, long epoch, StructureConnection original, GenerationAttempt attempt,
            Consumer<PlayerRoute> accepted, Runnable released) {
        boolean trace = RoadFlowDiagnostics.enabled();
        long queuedAt = trace ? System.nanoTime() : 0L;
        String scope = trace ? original.from() + "->" + original.to() : "";
        if (trace) {
            RoadFlowDiagnostics.log("runtime.publish.queued", scope,
                    "epoch=" + epoch + " status=" + attempt.result().finalStatus());
        }
        Runnable publication = () -> {
            String outcome = "exception";
            try {
                var playerRoute = RouteBuildRegistry.routeFor(level, original);
                if (!ThreadPoolManager.isEpoch(epoch)) {
                    outcome = "discarded_stale_epoch";
                    discard(level, attempt);
                    return;
                }
                if (ConnectionDeletionService.shouldAbort(level, original)) {
                    outcome = "discarded_deleted_connection";
                    discard(level, attempt);
                    return;
                }
                if (!result(level, original, attempt.connection(), attempt.result().finalStatus(),
                        attempt.outcome().failureReason() == RouteFailureScope.Reason.MISSING_INPUT,
                        ConnectionStatus.GENERATING)) {
                    outcome = "discarded_status_update_rejected";
                    discard(level, attempt);
                    return;
                }
                var road = attempt.outcome().road();
                RoadShardStorage.acceptJunction(level, road);
                accepted.accept(playerRoute);
                if (road != null) ThreadPoolManager.runAsync(ThreadPoolManager.TaskRole.POSTPROCESS,
                        () -> PublishedRoadsideContent.prepare(level, road));
                outcome = "published";
            } catch (RuntimeException | Error failure) {
                outcome = "exception:" + failure.getClass().getSimpleName();
                throw failure;
            } finally {
                try {
                    released.run();
                } finally {
                    if (trace) {
                        RoadFlowDiagnostics.log("runtime.publish.end", scope,
                                "outcome=" + outcome + " status=" + attempt.result().finalStatus()
                                        + " effective=" + attempt.connection().from() + "->" + attempt.connection().to()
                                        + " queue_to_publish_us=" + (System.nanoTime() - queuedAt) / 1_000L);
                    }
                }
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
        var connections = WorldDataProvider.getInstance().connectionSnapshot(level).all();
        if (connections.stream().anyMatch(connection ->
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

    static void fail(ServerLevel level, StructureConnection original, RouteFailureScope.Reason reason) {
        result(level, original, original, ConnectionStatus.FAILED,
                reason == RouteFailureScope.Reason.MISSING_INPUT, ConnectionStatus.GENERATING);
    }

    static boolean result(ServerLevel level, StructureConnection original, StructureConnection effective,
            ConnectionStatus status, ConnectionStatus... allowedFrom) {
        return result(level, original, effective, status, false, allowedFrom);
    }

    static boolean result(ServerLevel level, StructureConnection original, StructureConnection effective,
            ConnectionStatus status, boolean missingInput, ConnectionStatus... allowedFrom) {
        var proposed = new StructureConnection(effective.from(), effective.to(), status);
        var updated = StructureFileStorage.updateStructureConnectionResult(level, original, proposed, missingInput, allowedFrom);
        if (updated == null) return false;
        if (PlanningUtils.sameEdge(original, updated)) MapPatchService.publishConnection(level, updated);
        else MapPatchService.publishConnectionReplacement(level, original, updated);
        if (updated.status() == ConnectionStatus.COMPLETED || updated.status() == ConnectionStatus.PROTECTED_GAP) {
            MapPatchService.publishRoadForConnectionAsync(level, updated);
            RouteBuildRegistry.clearCompleted(level, original);
        }
        return true;
    }

    /** 恢复与普通发布共用服务端线程，先落盘再解除旧队列的去重占位。 */
    static void reactivateMissingInput(ServerLevel level) {
        for (var edge : StructureFileStorage.reactivateMissingInputFailures(level, System.currentTimeMillis())) {
            RoadGenerationService.PROCESSED.remove(PlannedPathKey.of(edge));
            MapPatchService.publishConnection(level, edge);
        }
    }
}
