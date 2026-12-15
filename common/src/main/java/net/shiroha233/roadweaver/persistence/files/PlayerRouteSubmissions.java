/* 文件职责：在现有结构状态元数据里保存每次接纳的手绘分段及其原始控制点。 */
package net.shiroha233.roadweaver.persistence.files;

import com.google.gson.Gson;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage.PlayerRouteSubmission;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class PlayerRouteSubmissions {
    private static final Gson GSON = new Gson();
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    private PlayerRouteSubmissions() {}

    static Set<UUID> ids(Map<String, String> meta) {
        var ids = new LinkedHashSet<UUID>();
        for (String key : meta.keySet()) {
            if (!key.startsWith("player_route_submissions:") && !key.startsWith("player_route_edges:")
                    && !key.startsWith("player_route_submitted:")) continue;
            try {
                ids.add(UUID.fromString(key.substring(key.indexOf(':') + 1)));
            } catch (IllegalArgumentException invalid) {
                LOGGER.warn("手绘接纳记录的路线编号无效，跳过此条恢复记录 key={}", key);
            }
        }
        return Set.copyOf(ids);
    }

    /** 与正式连接变更同次写盘，取消的边不能在后来换主人时重新取得旧施工意图。 */
    static boolean retainCurrentEdges(Map<String, String> meta, List<StructureConnection> connections) {
        var routes = ids(meta);
        if (routes.isEmpty()) return false;
        var existingEdges = new java.util.HashSet<String>();
        for (var connection : connections) existingEdges.add(StructureFileStorage.playerEdge(connection));
        boolean changed = false;
        for (UUID route : routes) {
            try {
                var previous = read(meta, route);
                var retained = new ArrayList<PlayerRouteSubmission>();
                for (var submission : previous) {
                    var edges = new LinkedHashSet<>(submission.edges());
                    edges.retainAll(existingEdges);
                    if (!edges.isEmpty()) retained.add(new PlayerRouteSubmission(submission.snapshot(), edges));
                }
                if (retained.equals(previous)) continue;
                // 保留空批次表示已明确取消，防止旧 READY 草稿被当作无接纳记录的旧档恢复。
                meta.put("player_route_submissions:" + route, GSON.toJson(retained));
                meta.remove("player_route_edges:" + route);
                meta.remove("player_route_submitted:" + route);
                changed = true;
            } catch (RuntimeException invalid) {
                LOGGER.warn("手绘接纳记录无法完整解析，保留此路线原记录 route={}", route, invalid);
            }
        }
        return changed;
    }

    /** 复用原有 meta 字符串，首次重提时也能保留旧单批的控制点。 */
    static List<PlayerRouteSubmission> read(Map<String, String> meta, UUID route) {
        String batches = meta.get("player_route_submissions:" + route);
        if (batches != null) {
            return List.of(GSON.fromJson(batches, PlayerRouteSubmission[].class));
        }
        String edges = meta.get("player_route_edges:" + route);
        String submitted = meta.get("player_route_submitted:" + route);
        if (edges == null && submitted == null) return null;
        return List.of(new PlayerRouteSubmission(submitted, edges == null || edges.isEmpty()
                ? Set.of() : new LinkedHashSet<>(List.of(edges.split(";")))));
    }

    /** 只保留还存在的旧连接。被删除的边未来重新接纳时应从新控制点生成。 */
    static void append(Map<String, String> meta, UUID route, Supplier<Set<String>> existing,
                       Set<String> acceptedEdges, String snapshot) {
        List<PlayerRouteSubmission> next = new ArrayList<>();
        List<PlayerRouteSubmission> previous = read(meta, route);
        if (previous != null) {
            Set<String> existingEdges = existing.get();
            for (var submission : previous) {
                Set<String> retained = new LinkedHashSet<>(submission.edges());
                retained.retainAll(existingEdges);
                if (!retained.isEmpty()) next.add(new PlayerRouteSubmission(submission.snapshot(), retained));
            }
        }
        next.add(new PlayerRouteSubmission(snapshot, acceptedEdges));
        meta.put("player_route_submissions:" + route, GSON.toJson(next));
        meta.remove("player_route_edges:" + route);
        meta.remove("player_route_submitted:" + route);
    }
}
