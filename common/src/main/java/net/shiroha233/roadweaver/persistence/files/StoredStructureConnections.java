/* 文件职责：统一持久连接的有效性、无向去重和状态优先级。 */
package net.shiroha233.roadweaver.persistence.files;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.persistence.WorldDataProvider.ConnectionSnapshot;

/** 文件读取、正式替换与合并共用原规则，迁移不能另造一套连接归并语义。 */
final class StoredStructureConnections {
    private StoredStructureConnections() {}

    record Change(boolean sameEndpoints, int index) {
        private static final Change REBUILD = new Change(false, ConnectionPage.COMPARE_ALL);
    }

    /** 兼容整表提交。按请求身份找出单条替换，增删或改端点仍需去重并核对归属。 */
    static Change compare(List<StructureConnection> previous, List<StructureConnection> incoming) {
        if (incoming == null || incoming.size() != previous.size()) return Change.REBUILD;
        int change = ConnectionPage.UNCHANGED;
        var prior = previous.listIterator();
        for (var next : incoming) {
            var old = prior.next();
            if (old == next) continue;
            if (!validConnection(next) || stable(next) != next
                    || !old.from().equals(next.from()) || !old.to().equals(next.to())) {
                return Change.REBUILD;
            }
            change = change == ConnectionPage.UNCHANGED ? prior.previousIndex() : ConnectionPage.COMPARE_ALL;
        }
        return new Change(true, change);
    }

    /** 存储锁内更新活动位，快照只按存档顺序取仍待建的请求。 */
    static final class Index {
        final Map<PlannedPathKey, Integer> positions;
        private final BitSet active = new BitSet();

        Index(List<StructureConnection> connections) {
            positions = HashMap.newHashMap(connections.size());
            for (int i = 0; i < connections.size(); i++) {
                var edge = connections.get(i);
                positions.put(PlannedPathKey.of(edge), i);
                setStatus(i, edge.status());
            }
        }

        void setStatus(int index, ConnectionStatus status) {
            active.set(index, status.requiresPlannedPath());
        }

        ConnectionSnapshot snapshot(List<StructureConnection> connections) {
            var all = List.copyOf(connections);
            if (active.cardinality() == all.size()) return new ConnectionSnapshot(all, all);
            return new ConnectionSnapshot(all, active.stream().mapToObj(all::get).toList());
        }
    }

    /** 同步生成按实例识别请求。只有旧档缺状态或坐标可变时才创建新记录。 */
    static StructureConnection stable(StructureConnection edge) {
        var from = edge.from().immutable();
        var to = edge.to().immutable();
        if (edge.status() != null && from == edge.from() && to == edge.to()) return edge;
        return new StructureConnection(from, to, edge.status() == null ? ConnectionStatus.PLANNED : edge.status());
    }

    static void mergeConnections(List<StructureConnection> target, List<StructureConnection> incoming) {
        if (incoming == null || incoming.isEmpty()) return;
        LinkedHashMap<PlannedPathKey, StructureConnection> merged = new LinkedHashMap<>();
        for (StructureConnection connection : target) {
            if (validConnection(connection)) merged.put(PlannedPathKey.of(connection), connection);
        }
        for (StructureConnection connection : incoming) {
            if (!validConnection(connection)) continue;
            PlannedPathKey key = PlannedPathKey.of(connection);
            StructureConnection previous = merged.get(key);
            if (previous == null || ConnectionStatus.mergePriority(connection.status()) >= ConnectionStatus.mergePriority(previous.status())) {
                merged.put(key, stable(connection));
            }
        }
        target.clear();
        target.addAll(merged.values());
    }

    static List<StructureConnection> normalizeConnections(List<StructureConnection> connections) {
        if (connections == null || connections.isEmpty()) return new ArrayList<>();
        LinkedHashMap<PlannedPathKey, StructureConnection> normalized = new LinkedHashMap<>();
        for (StructureConnection connection : connections) {
            if (!validConnection(connection)) continue;
            var safe = stable(connection);
            PlannedPathKey key = PlannedPathKey.of(safe);
            StructureConnection previous = normalized.get(key);
            if (previous == null || ConnectionStatus.mergePriority(safe.status()) >= ConnectionStatus.mergePriority(previous.status())) {
                normalized.put(key, safe);
            }
        }
        return new ArrayList<>(normalized.values());
    }

    static boolean validConnection(StructureConnection connection) {
        return connection != null && connection.from() != null && connection.to() != null;
    }
}
