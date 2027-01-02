/* 文件职责：合并规划候选，只有已发布的通路才能替代仍在等待施工的自动连接。 */
package net.shiroha233.roadweaver.planning;

import com.google.common.base.Suppliers;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialNetworkConnectivity;
import net.shiroha233.roadweaver.generation.PublishedPavement;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.route.RouteBuildRegistry;

/** 二维端点图只用于筛选可能重复的边。删除待办或放弃补边前还要核对分片与高度。 */
public final class ConnectionTopologyReconciler {
    private ConnectionTopologyReconciler() {}

    public static Result reconcile(List<StructureConnection> existing, List<StructureConnection> incoming) {
        return reconcile(existing, incoming, edge -> false);
    }

    /** 无世界的拓扑对照保留显式分层。实际规划使用带世界的入口。 */
    public static Result reconcile(List<StructureConnection> existing, List<StructureConnection> incoming,
                                   Predicate<StructureConnection> preserve) {
        var heights = new HashMap<Long, Integer>();
        var layered = new HashSet<Long>();
        if (existing != null) for (var edge : existing) {
            if (!valid(edge) || edge.status() != ConnectionStatus.COMPLETED) continue;
            for (var point : List.of(edge.from(), edge.to())) {
                if (point.getY() == 0) continue;
                long key = PlanningUtils.pos2dKey(point);
                var prior = heights.putIfAbsent(key, point.getY());
                if (prior != null && prior != point.getY()) layered.add(key);
            }
        }
        var safe = existing == null ? List.<StructureConnection>of() : existing.stream().filter(edge -> valid(edge)
                && !layered.contains(PlanningUtils.pos2dKey(edge.from()))
                && !layered.contains(PlanningUtils.pos2dKey(edge.to()))).toList();
        var known = InitialNetworkConnectivity.from(safe);
        return reconcile(existing, incoming, preserve, edge -> known.connected(edge.from(), edge.to()), () -> safe);
    }

    /** 一个批次只在首次需要丢弃候选时建立铺面索引。 */
    public static Result reconcile(ServerLevel level, List<StructureConnection> existing,
                                   List<StructureConnection> incoming) {
        if (level == null) return reconcile(existing, incoming);
        var submitted = StructureFileStorage.submittedPlayerEdgeFilter(level);
        var pavement = Suppliers.memoize(() -> new PublishedPavement(level, existing));
        return reconcile(existing, incoming, edge -> RouteBuildRegistry.isPlayerRoute(level, edge)
                || submitted.test(edge), edge -> pavement.get().connects(edge.from(), edge.to()),
                () -> pavement.get().planningView(existing));
    }

    /** 一轮走廊复核共用同一份候选集，端点反向或高度不同也只试一次。 */
    static final class CorridorAttempts {
        private final Set<PlannedPathKey> attempted = new HashSet<>();

        boolean allowed(ServerLevel level, StructureConnection edge) {
            return !attempted.contains(PlanningUtils.topologyKey(edge))
                    && !StructureFileStorage.isConnectionSuppressed(level, edge.from(), edge.to())
                    && !RouteBuildRegistry.isPlayerRoute(level, edge);
        }

        void record(StructureConnection edge) { attempted.add(PlanningUtils.topologyKey(edge)); }
        int size() { return attempted.size(); }
    }

    private static Result reconcile(List<StructureConnection> existing, List<StructureConnection> incoming,
                                    Predicate<StructureConnection> preserve, Predicate<StructureConnection> covered,
                                    Supplier<List<StructureConnection>> reliable) {
        var merged = new LinkedHashMap<PlannedPathKey, StructureConnection>();
        if (existing != null) for (var edge : existing) {
            if (!valid(edge)) continue;
            merged.merge(PlannedPathKey.of(edge), edge, (old, next) ->
                    ConnectionStatus.mergePriority(next.status()) > ConnectionStatus.mergePriority(old.status()) ? next : old);
        }
        var completed = InitialNetworkConnectivity.from(merged.values());
        var removed = new ArrayList<StructureConnection>();
        for (var iterator = merged.values().iterator(); iterator.hasNext();) {
            var edge = iterator.next();
            if (edge.status() != null && edge.status().requiresPlannedPath()
                    && completed.connected(edge.from(), edge.to()) && !preserve.test(edge) && covered.test(edge)) {
                removed.add(edge);
                iterator.remove();
            }
        }
        var added = new ArrayList<StructureConnection>();
        if (incoming != null && !incoming.isEmpty()) {
            var occupied = new HashSet<PlannedPathKey>();
            for (var edge : merged.values()) occupied.add(PlanningUtils.topologyKey(edge));
            // 两条新边可能合成绕行。把旧缺口算进环路会错误地删掉绕行的后一半。
            var accepted = InitialNetworkConnectivity.from(incoming.size() > 1 && !merged.isEmpty()
                    ? reliable.get() : List.of());
            for (var candidate : incoming) {
                if (!valid(candidate) || !occupied.add(PlanningUtils.topologyKey(candidate))) continue;
                // 旧端点之间先核对实际铺面，新边形成的环按本轮候选顺序去重。
                if (completed.connected(candidate.from(), candidate.to()) ? covered.test(candidate)
                        : accepted.connected(candidate.from(), candidate.to())) continue;
                var planned = new StructureConnection(candidate.from(), candidate.to());
                merged.put(PlannedPathKey.of(planned), planned);
                added.add(planned);
                accepted.join(planned);
            }
        }
        return new Result(List.copyOf(merged.values()), List.copyOf(removed), List.copyOf(added));
    }

    public static List<StructureConnection> filterNewConnections(List<StructureConnection> existing,
                                                                   List<StructureConnection> candidates) {
        return reconcile(existing, candidates).added();
    }

    private static boolean valid(StructureConnection connection) {
        return connection != null && connection.from() != null && connection.to() != null;
    }

    public record Result(List<StructureConnection> connections, List<StructureConnection> removed,
                         List<StructureConnection> added) {
        public boolean changed() { return !removed.isEmpty() || !added.isEmpty(); }
    }
}
