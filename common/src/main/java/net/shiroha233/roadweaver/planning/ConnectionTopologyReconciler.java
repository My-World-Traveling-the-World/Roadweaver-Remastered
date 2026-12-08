/* 文件职责：阻止「待建直连边」与已完成的网络路径重复 —— 否则会沿同一条走廊再规划一遍。 */
package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 待建直连边不能重复已完成网络通路，避免在同一连通网重复铺路。 */
public final class ConnectionTopologyReconciler {
    private ConnectionTopologyReconciler() {
    }

    public static Result reconcile(List<StructureConnection> existing,
                                   List<StructureConnection> incoming) {
        return reconcile(existing, incoming, connection -> false);
    }

    /** 自动补边使用二维拓扑，显式保留的手绘连接继续持有完整施工意图。 */
    public static Result reconcile(List<StructureConnection> existing, List<StructureConnection> incoming,
            java.util.function.Predicate<StructureConnection> preserve) {
        LinkedHashMap<PlannedPathKey, StructureConnection> normalized = new LinkedHashMap<>();
        if (existing != null) {
            for (StructureConnection connection : existing) {
                if (!valid(connection)) continue;
                PlannedPathKey key = PlannedPathKey.of(connection);
                StructureConnection previous = normalized.get(key);
                if (previous == null || statusPriority(connection.status()) > statusPriority(previous.status())) {
                    normalized.put(key, connection);
                }
            }
        }

        Components completed = new Components();
        for (StructureConnection connection : normalized.values()) {
            if (connection.status() == ConnectionStatus.COMPLETED) {
                completed.join(connection.from(), connection.to());
            }
        }

        ArrayList<StructureConnection> retained = new ArrayList<>(normalized.size());
        ArrayList<StructureConnection> removed = new ArrayList<>();
        for (StructureConnection connection : normalized.values()) {
            if (isPending(connection.status()) && !preserve.test(connection)
                    && completed.connected(connection.from(), connection.to())) {
                removed.add(connection);
            } else {
                retained.add(connection);
            }
        }

        LinkedHashMap<PlannedPathKey, StructureConnection> merged = new LinkedHashMap<>();
        var occupiedTopology = new java.util.HashSet<PlannedPathKey>();
        for (StructureConnection connection : retained) {
            merged.put(PlannedPathKey.of(connection), connection);
            occupiedTopology.add(PlanningUtils.topologyKey(connection));
        }

        Components accepted = completed.copy();
        ArrayList<StructureConnection> added = new ArrayList<>();
        if (incoming != null) {
            for (StructureConnection candidate : incoming) {
                if (!valid(candidate)) continue;
                PlannedPathKey key = PlannedPathKey.of(candidate);
                // 自动补边按水平身份判重，已存的手绘分层连接继续保留其完整坐标。
                if (!occupiedTopology.add(PlanningUtils.topologyKey(candidate))) continue;
                if (accepted.connected(candidate.from(), candidate.to())) continue;

                StructureConnection planned = new StructureConnection(
                        candidate.from(), candidate.to(), ConnectionStatus.PLANNED);
                merged.put(key, planned);
                added.add(planned);
                accepted.join(planned.from(), planned.to());
            }
        }
        return new Result(List.copyOf(merged.values()), List.copyOf(removed), List.copyOf(added));
    }

    public static List<StructureConnection> filterNewConnections(
            List<StructureConnection> existing,
            List<StructureConnection> candidates) {
        return reconcile(existing, candidates).added();
    }

    /** 在世界入口一次读取已接纳归属，后台线程与重进世界使用同一持久身份。 */
    public static Result reconcile(net.minecraft.server.level.ServerLevel level,
            List<StructureConnection> existing, List<StructureConnection> incoming) {
        var submitted = net.shiroha233.roadweaver.persistence.files.StructureFileStorage.submittedPlayerEdges(level);
        return reconcile(existing, incoming, connection -> submitted.contains(
                net.shiroha233.roadweaver.persistence.files.StructureFileStorage.playerEdge(connection))
                || net.shiroha233.roadweaver.route.RouteBuildRegistry.isPlayerRoute(level, connection));
    }

    private static boolean valid(StructureConnection connection) {
        return connection != null && connection.from() != null && connection.to() != null;
    }

    private static boolean isPending(ConnectionStatus status) {
        return status == ConnectionStatus.PLANNED || status == ConnectionStatus.GENERATING;
    }

    private static int statusPriority(ConnectionStatus status) {
        if (status == null) return 0;
        return switch (status) {
            case COMPLETED -> 4;
            case PROTECTED_GAP -> 3;
            case GENERATING -> 3;
            case PLANNED -> 2;
            case FAILED -> 1;
            // 规划前过滤的连接不再有任何待办工作，优先级等同失败（最低）。
            case FILTERED -> 0;
        };
    }

    public record Result(List<StructureConnection> connections,
                         List<StructureConnection> removed,
                         List<StructureConnection> added) {
        public boolean changed() {
            return !removed.isEmpty() || !added.isEmpty();
        }
    }

    private static final class Components {
        private final Map<Long, Long> parent;

        Components() {
            this(new HashMap<>());
        }

        private Components(Map<Long, Long> parent) {
            this.parent = parent;
        }

        Components copy() {
            return new Components(new HashMap<>(parent));
        }

        void join(BlockPos first, BlockPos second) {
            long firstKey = PlanningUtils.pos2dKey(first);
            long secondKey = PlanningUtils.pos2dKey(second);
            long firstRoot = root(firstKey);
            long secondRoot = root(secondKey);
            if (firstRoot != secondRoot) parent.put(firstRoot, secondRoot);
        }

        boolean connected(BlockPos first, BlockPos second) {
            long firstKey = PlanningUtils.pos2dKey(first);
            long secondKey = PlanningUtils.pos2dKey(second);
            if (firstKey == secondKey) return true;
            if (!parent.containsKey(firstKey) || !parent.containsKey(secondKey)) return false;
            return root(firstKey) == root(secondKey);
        }

        private long root(long key) {
            long current = parent.computeIfAbsent(key, ignored -> key);
            while (current != parent.get(current)) {
                current = parent.get(current);
            }
            long root = current;
            current = key;
            while (current != parent.get(current)) {
                long next = parent.get(current);
                parent.put(current, root);
                current = next;
            }
            return root;
        }
    }
}
