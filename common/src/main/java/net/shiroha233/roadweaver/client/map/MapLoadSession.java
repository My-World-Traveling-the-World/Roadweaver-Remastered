/* 文件职责：地图加载会话。 */
package net.shiroha233.roadweaver.client.map;

import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.map.snapshot.MapLoadPhase;
import net.shiroha233.roadweaver.map.snapshot.MapRequestRect;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * 地图加载会话。
 */
public final class MapLoadSession {
    private final int requestSeq;
    private final ResourceLocation dimensionId;
    private final int totalResponses;
    private final long startedAtMs;
    private final List<ResponseRequest> requests;
    private final HashSet<Integer> receivedResponses = new HashSet<>();
    private final HashMap<Integer, MapSnapshotPatch.Assembly> pending = new HashMap<>();
    private final EnumSet<MapLoadPhase> receivedPhases = EnumSet.noneOf(MapLoadPhase.class);

    private long lastProgressMs;
    private boolean hasData;
    private MapLoadPhase lastPhase;

    public MapLoadSession(int requestSeq, ResourceLocation dimensionId, List<ResponseRequest> requests) {
        this.requestSeq = requestSeq;
        this.dimensionId = dimensionId;
        this.requests = List.copyOf(requests != null ? requests : List.of());
        this.totalResponses = Math.max(1, this.requests.size());
        this.startedAtMs = System.currentTimeMillis();
        this.lastProgressMs = startedAtMs;
    }

    public boolean accepts(int requestSeq, ResourceLocation dimensionId) {
        return this.requestSeq == requestSeq && Objects.equals(this.dimensionId, dimensionId);
    }

    public ResponseRequest requestAt(int responseIndex) {
        if (responseIndex < 0 || responseIndex >= requests.size()) return null;
        return requests.get(responseIndex);
    }

    private boolean awaiting(MapLoadPhase phase, int responseIndex) {
        ResponseRequest request = requestAt(responseIndex);
        return request != null && request.phase == phase && !receivedResponses.contains(responseIndex);
    }

    /** 每个矩形独立收包，过期、重复及错阶段的分片不能清空缓存或推进进度。 */
    public MapSnapshot assemble(int seq, ResourceLocation dimension, MapLoadPhase phase, int index,
                                MapSnapshotPatch.Part part) {
        if (!accepts(seq, dimension) || !awaiting(phase, index)) return null;
        var assembly = pending.computeIfAbsent(index, ignored -> new MapSnapshotPatch.Assembly());
        var data = assembly.accept(part);
        lastProgressMs = Math.max(lastProgressMs, assembly.lastProgressMs());
        return data == null ? null : MapSnapshot.fromPatch(data);
    }

    /** 必须在覆盖旧矩形之前去重，防止重发把刚应用的增量覆盖回去。 */
    public boolean markReceived(MapLoadPhase phase, int responseIndex, MapSnapshot snapshot) {
        if (snapshot == null || !awaiting(phase, responseIndex)) return false;
        pending.remove(responseIndex);
        receivedResponses.add(responseIndex);
        receivedPhases.add(phase);
        lastPhase = phase;
        lastProgressMs = System.currentTimeMillis();
        if (!snapshot.structures().isEmpty() || !snapshot.connections().isEmpty() || !snapshot.roadPolylines().isEmpty()) {
            hasData = true;
        }
        return true;
    }

    /** 超时后按已覆盖的矩形重新发起请求，新序号使旧批次失效。 */
    boolean needsRetry(long nowMs) {
        return !isComplete() && nowMs - lastProgressMs >= MapSnapshotPatch.Assembly.RETRY_AFTER_MS;
    }

    public boolean hasData() {
        return hasData;
    }

    public boolean isComplete() {
        return completedResponses() >= totalResponses;
    }

    public boolean hasPhase(MapLoadPhase phase) {
        return phase != null && receivedPhases.contains(phase);
    }

    public int receivedPhaseCount() {
        return receivedPhases.size();
    }

    public MapLoadPhase lastPhase() {
        return lastPhase;
    }

    public int completedResponses() {
        return receivedResponses.size();
    }

    public int totalResponses() {
        return totalResponses;
    }

    public long elapsedMs() {
        return Math.max(0L, System.currentTimeMillis() - startedAtMs);
    }

    public record ResponseRequest(MapLoadPhase phase, MapRequestRect rect) {
        public static List<ResponseRequest> fromRects(List<MapRequestRect> structures,
                                                      List<MapRequestRect> roads,
                                                      List<MapRequestRect> connections) {
            ArrayList<ResponseRequest> out = new ArrayList<>();
            append(out, MapLoadPhase.STRUCTURES, structures);
            append(out, MapLoadPhase.ROADS, roads);
            append(out, MapLoadPhase.CONNECTIONS, connections);
            return out;
        }

        private static void append(ArrayList<ResponseRequest> out,
                                   MapLoadPhase phase,
                                   List<MapRequestRect> rects) {
            if (rects == null || rects.isEmpty()) return;
            for (MapRequestRect rect : rects) {
                if (rect != null) out.add(new ResponseRequest(phase, rect));
            }
        }
    }
}
