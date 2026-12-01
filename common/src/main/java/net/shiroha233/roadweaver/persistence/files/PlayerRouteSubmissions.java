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
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage.PlayerRouteSubmission;

final class PlayerRouteSubmissions {
    private static final Gson GSON = new Gson();

    private PlayerRouteSubmissions() {}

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
