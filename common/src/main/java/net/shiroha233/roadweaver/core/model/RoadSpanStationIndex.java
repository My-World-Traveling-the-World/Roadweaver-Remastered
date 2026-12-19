/* 文件职责：用已保存的跨度坐标定位站号，区分同一列上的不同路层。 */
package net.shiroha233.roadweaver.core.model;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RoadSpanStationIndex {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private record Station(BlockPos position, int index, Station previous) {}

    private final Long2ObjectOpenHashMap<Station> byColumn;
    private final Map<BlockPos, IdentityHashMap<BlockPos, Integer>> tied = new HashMap<>();
    private final boolean preferLast;
    private boolean rejectAmbiguous;

    public RoadSpanStationIndex() {
        this(false, 16);
    }

    private RoadSpanStationIndex(boolean preferLast, int size) {
        this.preferLast = preferLast;
        this.byColumn = new Long2ObjectOpenHashMap<>(size);
    }

    /** 单次定位只查同列，优先完整三维坐标，高度漂移时找最近层。 */
    public static int firstCoordinateMatch(List<BlockPos> centers, BlockPos endpoint) {
        if (centers == null || endpoint == null) return -1;
        int sameColumn = -1;
        long nearest = Long.MAX_VALUE;
        long column = CoordKeys.blockXz(endpoint);
        for (int i = 0; i < centers.size(); i++) {
            var center = centers.get(i);
            if (endpoint.equals(center)) return i;
            if (center == null || CoordKeys.blockXz(center) != column) continue;
            long delta = heightDistance(center, endpoint);
            if (delta < nearest) {
                nearest = delta;
                sameColumn = i;
            }
        }
        return sameColumn;
    }

    /** 旧档端点可用零占位。真实零高度站仍精确命中，其余层等距，保留原站序回退。 */
    private static long heightDistance(BlockPos center, BlockPos endpoint) {
        if (endpoint.getY() == 0 && center.getY() != 0) return 1;
        return Math.abs((long) center.getY() - endpoint.getY());
    }

    /** 规划在两层等距时沿用首站。 */
    public static RoadSpanStationIndex firstMatch(List<BlockPos> centers) {
        var index = build(centers, false);
        index.rejectAmbiguous = true;
        return index;
    }

    /** 成稿查询统一先认三维坐标，等高差时取首站；重读后也不依赖临时对象引用。 */
    public static RoadSpanStationIndex constructionMatch(List<BlockPos> centers) {
        return build(centers, false);
    }

    /** 旧档施工在两层等距时沿用末站。 */
    public static RoadSpanStationIndex lastMatch(List<BlockPos> centers) {
        return build(centers, true);
    }

    private static RoadSpanStationIndex build(List<BlockPos> centers, boolean preferLast) {
        var index = new RoadSpanStationIndex(preferLast, centers.size());
        for (int i = 0; i < centers.size(); i++) index.add(centers.get(i), i);
        return index;
    }

    public void add(BlockPos center, int index) {
        if (center == null) return;
        long column = CoordKeys.blockXz(center);
        var previous = byColumn.get(column);
        var same = previous;
        while (same != null && !center.equals(same.position())) same = same.previous();
        if (same != null && same.index() != index) {
            // 单位插站可与后方旧站提示XYZ相同。只有本次内存中的原引用能够临时消解站序。
            var references = tied.computeIfAbsent(center, ignored -> new IdentityHashMap<>());
            references.putIfAbsent(same.position(), same.index());
            references.merge(center, index, (old, added) -> old.equals(added) ? old : -1);
        }
        // 同一列的站按加入顺序逆向串联。普通路段每列只有一个站。
        byColumn.put(column, new Station(center, index, previous));
    }

    public Integer find(BlockPos endpoint) {
        return find(endpoint, true, preferLast);
    }

    /** 施工复用同一张索引，旧档高度无法区分时，跨度种类沿用首站。 */
    public Integer findFirstOnTie(BlockPos endpoint) {
        return find(endpoint, true, false);
    }

    /** 原本只认完整三维端点的掩码不因统一索引而新增同列回退权限。 */
    public Integer findExact(BlockPos endpoint) {
        return find(endpoint, false, preferLast);
    }

    public boolean isAmbiguous(BlockPos endpoint) {
        var references = tied.get(endpoint);
        Integer exact = references == null ? null : references.get(endpoint);
        return references != null && (exact == null || exact < 0);
    }

    private Integer find(BlockPos endpoint, boolean columnFallback, boolean lastOnTie) {
        if (endpoint == null) return null;
        var fallback = byColumn.get(CoordKeys.blockXz(endpoint));
        if (fallback == null) return null;
        var references = tied.get(endpoint);
        if (references != null && rejectAmbiguous) {
            Integer exact = references.get(endpoint);
            // 仅规划中的重叠提示依赖原引用，成稿始终按坐标定位，重读前后保持一致。
            if (exact != null && exact >= 0) return exact;
            LOGGER.warn("【跨度端点提示坐标歧义，交回规划】 [ROAD-SPAN-AMBIGUOUS] endpoint={} stations={} source=memory_reference_missing",
                    endpoint, references.values());
            throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.NO_FEASIBLE_PROFILE,
                    fallback.index(), -1, endpoint.getY(), endpoint.getY(), endpoint));
        }
        long nearest = heightDistance(fallback.position(), endpoint);
        for (var station = fallback.previous(); station != null; station = station.previous()) {
            long delta = heightDistance(station.position(), endpoint);
            if (delta < nearest || (delta == nearest && !lastOnTie)) {
                fallback = station;
                nearest = delta;
            }
        }
        return nearest == 0 || columnFallback ? fallback.index() : null;
    }

}
