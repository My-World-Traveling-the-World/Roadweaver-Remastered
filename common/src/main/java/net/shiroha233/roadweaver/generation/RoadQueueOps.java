/* 文件职责：道路生成队列的刷新与轮询 —— 谁先做、做哪些、什么时候暂停。 */
package net.shiroha233.roadweaver.generation;
import net.shiroha233.roadweaver.route.RouteBuildRegistry;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import java.util.HashSet;
import java.util.function.BooleanSupplier;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;

/** 按玩家距离和负载选择运行期任务，协调已处理占位及规划就绪范围。 */
public final class RoadQueueOps {
    /** 在队列交接和最终写入前，确认旧缺口仍属于当前连接表。 */
    public static CompletableFuture<Boolean> repairCorridorGap(ServerLevel level, StructureConnection gap,
            long epoch, BooleanSupplier current) {
        return RoadTaskExecutor.repairCorridorGap(level, gap, epoch, () -> current.getAsBoolean()
                && WorldDataProvider.getInstance().connectionSnapshot(level).all().contains(gap));
    }

    public static void refreshQueue(ServerLevel level) {
        RuntimeConnectionUpdates.reactivateMissingInput(level);
        WorldDataProvider provider = WorldDataProvider.getInstance();
        var snapshot = provider.connectionSnapshot(level);
        var active = snapshot.active();
        if (active.isEmpty()) return;
        // 只有待办时无需查旧路。移除冗余边前仍用完整连接表核对铺面与手绘归属。
        if (active.size() < snapshot.all().size()) {
            var topology = RoadGenerationService.reconcileConnections(level, snapshot.all());
            if (!topology.removed().isEmpty()) {
                provider.setStructureConnections(level, topology.connections());
                removeCovered(level, topology.removed());
                active = provider.connectionSnapshot(level).active();
            }
        }

        ConcurrentLinkedQueue<StructureConnection> q = RoadGenerationService.QUEUE;
        ConcurrentHashMap<PlannedPathKey, Boolean> proc = RoadGenerationService.PROCESSED;

        for (StructureConnection c : active) {
            if (c.status() != ConnectionStatus.PLANNED) continue;
            if (RoadPlanningReadinessIndex.shouldReserveForCoordinator(level, c)) {
                continue;
            }
            if (IdleRoadGenerationService.shouldReserveForIdle(level, c)) continue;
            PlannedPathKey key = PlannedPathKey.of(c);
            if (proc.putIfAbsent(key, Boolean.TRUE) == null) {
                q.add(c);
            }
        }
    }

    private static void removeCovered(ServerLevel level, List<StructureConnection> removed) {
        Set<PlannedPathKey> removedKeys = new HashSet<>();
        for (var connection : removed) {
            var key = PlannedPathKey.of(connection);
            removedKeys.add(key);
            RoadGenerationService.PROCESSED.remove(key);
            MapPatchService.publishConnectionRemoval(level, connection);
            RoadGenerationService.LOGGER.info("【已完工网络已覆盖该连接，移除冗余待处理项】 " + "RoadWeaver removed redundant pending connection already covered by completed network: {} -> {} status={}",
                    connection.from(), connection.to(), connection.status());
        }
        RoadGenerationService.QUEUE.removeIf(connection -> removedKeys.contains(PlannedPathKey.of(connection)));
    }

    public static StructureConnection pollNearest(ConcurrentLinkedQueue<StructureConnection> q,
                                                   List<ServerPlayer> players,
                                                   ServerLevel level) {
        if (q.isEmpty()) return null;

        // 已登记的手绘连接先出队，其余连接按玩家距离选择。
        if (level != null) {
            for (StructureConnection e : q) {
                if (e != null && RouteBuildRegistry.isPlayerRoute(level, e)) {
                    if (q.remove(e)) return e;
                }
            }
        }

        if (players == null || players.isEmpty()) return q.poll();

        StructureConnection best = null;
        long bestDist = Long.MAX_VALUE;
        for (StructureConnection e : q) {
            long d = RoadGenerationService.playerDistance2(e, players);
            if (d < bestDist) {
                bestDist = d;
                best = e;
            }
        }
        if (best != null && q.remove(best)) return best;
        return q.poll();
    }

    /** 只有配置启用并允许当前暂停原因时，调度器才使用手绘优先预算。 */
    public static boolean isPauseExemptForPlayerRoute() {
        var performance = ConfigService.get().performance();
        if (!performance.playerRoutePriorityEnabled()) return false;
        String spec = performance.playerRoutePriorityExemptPauseReasons();
        if (spec == null || spec.isBlank()) return false;
        var kind = RuntimeLoadPolicy.currentPauseKind();
        if (kind == RuntimeLoadPolicy.PauseKind.NONE) return true;
        String wanted = kind.name();
        for (String part : spec.split(",")) {
            if (part.trim().equalsIgnoreCase(wanted)) return true;
        }
        return false;
    }
}
