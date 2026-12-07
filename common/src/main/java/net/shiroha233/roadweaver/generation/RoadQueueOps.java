/* 文件职责：道路生成队列的刷新与轮询 —— 谁先做、做哪些、什么时候暂停。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.map.MapPatchService;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.planning.ConnectionTopologyReconciler;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;

/** 按玩家距离和负载选择运行期任务，协调已处理占位及规划就绪范围。 */
public final class RoadQueueOps {
    public static void refreshQueue(ServerLevel level) {
        WorldDataProvider provider = WorldDataProvider.getInstance();
        List<StructureConnection> list = provider.getStructureConnections(level);
        if (list == null) return;

        ConnectionTopologyReconciler.Result topology = RoadGenerationService.reconcileConnections(level, list);
        if (!topology.removed().isEmpty()) {
            provider.setStructureConnections(level, topology.connections());
            Set<PlannedPathKey> removedKeys = new HashSet<>();
            for (StructureConnection removed : topology.removed()) {
                PlannedPathKey key = PlannedPathKey.of(removed);
                removedKeys.add(key);
                RoadGenerationService.PROCESSED.remove(key);
                MapPatchService.publishConnectionRemoval(level, removed);
                RoadGenerationService.LOGGER.info("【已完工网络已覆盖该连接，移除冗余待处理项】 " + "RoadWeaver removed redundant pending connection already covered by completed network: {} -> {} status={}",
                        removed.from(), removed.to(), removed.status());
            }
            RoadGenerationService.QUEUE.removeIf(connection -> removedKeys.contains(PlannedPathKey.of(connection)));
            list = topology.connections();
        }

        ConcurrentLinkedQueue<StructureConnection> q = RoadGenerationService.QUEUE;
        ConcurrentHashMap<PlannedPathKey, Boolean> proc = RoadGenerationService.PROCESSED;

        for (StructureConnection c : list) {
            if (c.status() != ConnectionStatus.PLANNED && c.status() != ConnectionStatus.GENERATING) continue;
            if (RoadPlanningReadinessIndex.shouldReserveForCoordinator(level, c)) {
                continue;
            }
            if (c.status() == ConnectionStatus.PLANNED
                    && IdleRoadGenerationService.shouldReserveForIdle(level, c)) {
                continue;
            }
            if (c.status() == ConnectionStatus.GENERATING
                    && IdleRoadGenerationService.isManagedByIdle(level, c)) {
                continue;
            }
            PlannedPathKey key = PlannedPathKey.of(c);
            if (proc.putIfAbsent(key, Boolean.TRUE) == null) {
                q.add(c);
            }
        }
    }

    public static StructureConnection pollNearest(ConcurrentLinkedQueue<StructureConnection> q,
                                                   List<ServerPlayer> players,
                                                   ServerLevel level) {
        if (q.isEmpty()) return null;

        // ★ 任务 C（2026-09-26）：**手绘路线连接永远先出队**
        //   （用户要求「手动道路优先级最高」）。
        //
        //   为什么必须加这一级：队列原本只按「离玩家近」排序，
        //   而自动规划可能一次性入队几十条连接 —— 手绘路线虽然刚提交、
        //   也离玩家近，但仍可能排在若干更近的自动连接后面。
        //   玩家点了施工在盯着屏幕，必须让它插到最前。
        //
        //   用 isPlayerRoute 判定（登记表），O(1) 查表；异常时按非手绘处理，
        //   绝不让优先级判定影响主流程。
        if (level != null) {
            for (StructureConnection e : q) {
                if (e != null && RoadGenerationService.isPlayerRouteSafe(level, e)) {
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

    public static boolean isPauseExemptForPlayerRoute() {
        try {
            var cfg = ConfigService.get();
            if (cfg == null || cfg.performance() == null
                    || !cfg.performance().playerRoutePriorityEnabled()) {
                return false;
            }
            String spec = cfg.performance().playerRoutePriorityExemptPauseReasons();
            if (spec == null || spec.isBlank()) {
                return false;
            }
            var kind = RuntimeLoadPolicy.currentPauseKind();
            if (kind == RuntimeLoadPolicy.PauseKind.NONE) {
                return true;   // 没暂停，无需豁免
            }
            String wanted = kind.name();
            for (String part : spec.split(",")) {
                if (part != null && part.trim().equalsIgnoreCase(wanted)) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException | LinkageError e) {
            // 配置读不到就按"不豁免"（保守：退回让路规则）
            return false;
        }
    }
}
