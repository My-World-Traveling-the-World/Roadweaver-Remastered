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
            if (previous == null || statusPriority(connection.status()) >= statusPriority(previous.status())) {
                merged.put(key, connection);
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
            ConnectionStatus status = connection.status() == null ? ConnectionStatus.PLANNED : connection.status();
            // 同步生成按实例识别请求。只有旧档缺状态或坐标可变时才创建新记录。
            var from = connection.from().immutable();
            var to = connection.to().immutable();
            StructureConnection safe = connection.status() == status && from == connection.from() && to == connection.to()
                    ? connection : new StructureConnection(from, to, status);
            PlannedPathKey key = PlannedPathKey.of(safe);
            StructureConnection previous = normalized.get(key);
            if (previous == null || statusPriority(status) >= statusPriority(previous.status())) {
                normalized.put(key, safe);
            }
        }
        return new ArrayList<>(normalized.values());
    }

    static boolean validConnection(StructureConnection connection) {
        return connection != null && connection.from() != null && connection.to() != null;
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
}
