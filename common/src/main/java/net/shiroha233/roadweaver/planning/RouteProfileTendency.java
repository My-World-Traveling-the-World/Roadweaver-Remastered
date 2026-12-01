/* 文件职责：保存 AUTO 档按地形占比解析出的"路线级倾向"，仅影响该条路线。 */
package net.shiroha233.roadweaver.planning;

import static net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance.*;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PlanningConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.path.PlannedPathKey;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** AUTO按本连接地形占比记录偏桥或偏隧道倾向；不回写全局配置，显式模式忽略该表。
 *
 * Per-route terrain tendency resolved by the coarse AUTO profile
 * ({@code RawPathSearch} classifies the route and, when the global mode is
 * AUTO, stores TUNNEL_FIRST / BRIDGE_FIRST / BALANCED here). Consumers in the
 * exact generation phase (grade clamps via {@code RoadGradePlanner}, bridge
 * depth via {@code RoadSpanExtractor} call sites in {@code Road}) read the
 * tendency for their own connection only.
 *
 * <p>The tendency is deliberately NOT written back to {@link ConfigService}:
 * other routes keep the global mode and the persisted planning fingerprint
 * never sees the route-level override. Explicit TUNNEL_FIRST / BRIDGE_FIRST /
 * LIGHT_CUT selections ignore this registry entirely — {@link #effectiveMode}
 * returns the global mode for any non-AUTO selection.
 *
 * <p>Entries are overwritten on every planning pass of the same connection and
 * bounded by the number of live connections (one small enum each); a stale
 * entry after a route's terminal state is harmless because it is refreshed
 * before every retry wave and only consulted while the global mode is AUTO.
 */
public final class RouteProfileTendency {
    public enum Tendency { BALANCED, TUNNEL_FIRST, BRIDGE_FIRST }

    private static final ConcurrentHashMap<PlannedPathKey, Tendency> ACTIVE = new ConcurrentHashMap<>();
    private static final ThreadLocal<Candidate> CANDIDATE = new ThreadLocal<>();

    private RouteProfileTendency() {}

    public static void set(StructureConnection connection, Tendency tendency) {
        if (connection == null || tendency == null) return;
        var key = PlannedPathKey.of(connection);
        var candidate = CANDIDATE.get();
        if (candidate != null && candidate.key.equals(key)) candidate.tendency = tendency;
        else ACTIVE.put(key, tendency);
    }

    /** 粗搜只交付候选。超时后退出较慢的任务不能覆盖已经交给精采的桥隧倾向。 */
    public static <T> Draft<T> evaluate(StructureConnection connection, Supplier<T> search) {
        return evaluate(connection, get(connection), search);
    }

    /** 共桥重搜沿用本批已选的倾向，整批结束前无须写到共享表。 */
    public static <T> Draft<T> evaluate(StructureConnection connection, Tendency initial, Supplier<T> search) {
        var previous = CANDIDATE.get();
        var candidate = new Candidate(PlannedPathKey.of(connection), initial);
        CANDIDATE.set(candidate);
        try {
            T result = search.get();
            return new Draft<>(result, candidate.tendency);
        } finally {
            if (previous == null) CANDIDATE.remove();
            else CANDIDATE.set(previous);
        }
    }

    public record Draft<T>(T result, Tendency tendency) {}

    private static final class Candidate {
        private final PlannedPathKey key;
        private Tendency tendency;

        private Candidate(PlannedPathKey key, Tendency tendency) {
            this.key = key;
            this.tendency = tendency;
        }
    }

    public static void clear(StructureConnection connection) {
        if (connection == null) return;
        ACTIVE.remove(PlannedPathKey.of(connection));
    }

    /** 世界切换及缓存清理时清除所有连接倾向，避免跨存档复用。 */
    public static void clearAll() {
        ACTIVE.clear();
    }

    /** 显式模式优先，AUTO才读取本连接倾向，平衡倾向映回AUTO基准。
 *
     * The profile mode the exact generation phase should apply to this route:
     * the global mode when it is an explicit selection, otherwise the route's
     * AUTO tendency (BALANCED reads back as AUTO, which is the balanced
     * baseline).
     */
    public static PlanningConfig.TerrainProfileMode effectiveMode(StructureConnection connection) {
        PlanningConfig.TerrainProfileMode global =
                ConfigService.get().planning().terrainProfileMode();
        if (global != PlanningConfig.TerrainProfileMode.AUTO) return global;
        return switch (get(connection)) {
            case TUNNEL_FIRST -> PlanningConfig.TerrainProfileMode.TUNNEL_FIRST;
            case BRIDGE_FIRST -> PlanningConfig.TerrainProfileMode.BRIDGE_FIRST;
            case BALANCED -> PlanningConfig.TerrainProfileMode.AUTO;
        };
    }

    /** 整条粗稿交接时，高程倾向要和路线一起恢复。 */
    public static Tendency get(StructureConnection connection) {
        if (connection == null) return Tendency.BALANCED;
        var key = PlannedPathKey.of(connection);
        var candidate = CANDIDATE.get();
        if (candidate != null && candidate.key.equals(key)) return candidate.tendency;
        return ACTIVE.getOrDefault(key, Tendency.BALANCED);
    }

    static Tendency peekForTest(StructureConnection connection) {
        return get(connection);
    }
}
