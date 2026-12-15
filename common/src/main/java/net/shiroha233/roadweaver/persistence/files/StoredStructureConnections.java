/* 文件职责：统一持久连接的有效性、无向去重和状态优先级。 */
package net.shiroha233.roadweaver.persistence.files;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;

/** 文件读取、正式替换与合并共用原规则，迁移不能另造一套连接归并语义。 */
final class StoredStructureConnections {
    private StoredStructureConnections() {}

    /** 原表已去重且已过滤禁用边，只有三维端点和顺序都一致时才能直接替换请求。 */
    static boolean sameEndpoints(List<StructureConnection> previous, List<StructureConnection> incoming) {
        if (incoming == null || incoming.size() != previous.size()) return false;
        var prior = previous.iterator();
        for (var next : incoming) {
            var old = prior.next();
            if (old == next) continue;
            if (!validConnection(next) || stable(next) != next
                    || !old.from().equals(next.from()) || !old.to().equals(next.to())) {
                return false;
            }
        }
        return true;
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
