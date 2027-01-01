/* 文件职责：维护暂缺输入的连接恢复凭据、完整三维边键和有限退避预算。 */
package net.shiroha233.roadweaver.persistence.files;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage.StateData;

/** 仅在结构存储锁内修改状态，由调用方与连接表共同原子提交。 */
final class StoredInputRetries {
    private StoredInputRetries() {}

    private static final int LIMIT = 3;
    private static final long DELAY_MILLIS = 5_000L;

    /** 恢复次数只在重新排队时增加，退出和重进不能重置额度。 */
    record InputRetry(int reactivations, long retryAfterMillis) {
        // 重排后置零，只有再次暂缺输入才写入下一次截止时间。
        boolean awaitingRetry() {
            return reactivations < LIMIT && (reactivations == 0 || retryAfterMillis != 0L);
        }
    }

    static void update(StateData state, List<StructureConnection> previous, Set<PlannedPathKey> missingInput) {
        if (state.inputRetries.isEmpty() && missingInput.isEmpty()) return;
        var old = new HashMap<PlannedPathKey, StructureConnection>();
        for (var edge : previous) old.put(PlannedPathKey.of(edge), edge);
        for (var edge : state.connections) {
            var key = PlannedPathKey.of(edge);
            update(state, old.get(key), edge, missingInput.contains(key));
        }
        retainCurrentEdges(state);
    }

    static void update(StateData state, StructureConnection previous, StructureConnection next, boolean missingInput) {
        if (!missingInput && state.inputRetries.isEmpty()) return;
        var key = key(next);
        if (missingInput && next.status() == ConnectionStatus.FAILED) {
            var retry = state.inputRetries.get(key);
            state.inputRetries.put(key, new InputRetry(retry == null ? 0 : retry.reactivations(),
                    System.currentTimeMillis() + DELAY_MILLIS));
        } else if (previous == null || next.status() == ConnectionStatus.COMPLETED
                || next.status() == ConnectionStatus.PROTECTED_GAP || next.status() == ConnectionStatus.FILTERED
                || next.status() == ConnectionStatus.FAILED && previous.status() != ConnectionStatus.FAILED
                || next.status() == ConnectionStatus.PLANNED && previous.status() == ConnectionStatus.FAILED) {
            state.inputRetries.remove(key);
        }
    }

    static void clear(StateData state, StructureConnection connection) {
        state.inputRetries.remove(key(connection));
    }

    static void retainCurrentEdges(StateData state) {
        if (state.inputRetries.isEmpty()) return;
        var retained = new HashSet<String>();
        for (var edge : state.connections) {
            if (edge.status() == ConnectionStatus.PLANNED || edge.status() == ConnectionStatus.GENERATING
                    || edge.status() == ConnectionStatus.FAILED) retained.add(key(edge));
        }
        state.inputRetries.keySet().retainAll(retained);
    }

    /** 仅恢复仍存在且未被新请求替代的三维原边。 */
    static List<StructureConnection> reactivate(StateData state, StoredStructureConnections.Index index, long nowMillis) {
        var reactivated = new ArrayList<StructureConnection>();
        for (var entry : state.inputRetries.entrySet()) {
            var retry = entry.getValue();
            if (!retry.awaitingRetry() || nowMillis < retry.retryAfterMillis()) continue;
            var position = index.positions.get(parseKey(entry.getKey()));
            if (position == null) continue;
            var edge = state.connections.get(position);
            if (edge.status() != ConnectionStatus.FAILED) continue;
            var planned = new StructureConnection(edge.from(), edge.to(), ConnectionStatus.PLANNED);
            state.connections.set(position, planned);
            index.setStatus(position, ConnectionStatus.PLANNED);
            entry.setValue(new InputRetry(retry.reactivations() + 1, 0L));
            reactivated.add(planned);
        }
        return reactivated;
    }

    /** 续建在退避期间保留拥有权，耗尽额度的失败不会阻止本轮结束。 */
    static boolean hasPending(StateData state, StoredStructureConnections.Index index, Set<PlannedPathKey> owned) {
        for (var entry : state.inputRetries.entrySet()) {
            if (!entry.getValue().awaitingRetry()) continue;
            var key = parseKey(entry.getKey());
            if (!owned.contains(key)) continue;
            var position = index.positions.get(key);
            if (position != null && state.connections.get(position).status() == ConnectionStatus.FAILED) return true;
        }
        return false;
    }

    static void normalize(StateData state) {
        if (state.inputRetries == null) state.inputRetries = new HashMap<>();
        state.inputRetries.entrySet().removeIf(entry -> {
            var retry = entry.getValue();
            if (retry == null || retry.reactivations() < 0 || retry.reactivations() > LIMIT
                    || retry.retryAfterMillis() < 0) return true;
            try {
                parseKey(entry.getKey());
                return false;
            } catch (IllegalArgumentException malformed) {
                return true;
            }
        });
        retainCurrentEdges(state);
    }

    private static PlannedPathKey parseKey(String key) {
        var parts = key.split(":", -1);
        if (parts.length != 6) throw new IllegalArgumentException("缺输入恢复边键格式错误");
        return PlannedPathKey.of(new BlockPos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2])),
                new BlockPos(Integer.parseInt(parts[3]), Integer.parseInt(parts[4]), Integer.parseInt(parts[5])));
    }

    /** 六个完整整数保留高世界的 Y，既有玩家接纳键继续沿用原格式。 */
    private static String key(StructureConnection connection) {
        var key = PlannedPathKey.of(connection);
        var first = key.first();
        var second = key.second();
        return first.x() + ":" + first.y() + ":" + first.z() + ":" + second.x() + ":" + second.y() + ":" + second.z();
    }
}
