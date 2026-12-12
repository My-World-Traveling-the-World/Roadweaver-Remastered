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
    private record Station(BlockPos position, int index) {}

    private final Long2ObjectOpenHashMap<Station> byColumn;
    private final Map<BlockPos, Station> stacked = new HashMap<>();
    private final Map<BlockPos, IdentityHashMap<BlockPos, Integer>> tied = new HashMap<>();
    private final boolean preferLast;

    public RoadSpanStationIndex() {
        this(true, 16);
    }

    private RoadSpanStationIndex(boolean preferLast, int size) {
        this.preferLast = preferLast;
        this.byColumn = new Long2ObjectOpenHashMap<>(size);
    }

    /** 单次坐标定位优先匹配完整三维坐标，找不到时沿用第一同列站；不授予邻列漂移权限。 */
    public static int firstCoordinateMatch(List<BlockPos> centers, BlockPos endpoint) {
        if (centers == null || endpoint == null) return -1;
        int sameColumn = -1;
        long column = CoordKeys.blockXz(endpoint);
        for (int i = 0; i < centers.size(); i++) {
            var center = centers.get(i);
            if (endpoint.equals(center)) return i;
            if (sameColumn < 0 && center != null && CoordKeys.blockXz(center) == column) sameColumn = i;
        }
        return sameColumn;
    }

    /** 规划沿用首站回退，避免调整只有高程漂移的原跨度。 */
    public static RoadSpanStationIndex firstMatch(List<BlockPos> centers) {
        return build(centers, false);
    }

    /** 施工按末站回退，按站数预留列索引容量，避免长路分段扩容。 */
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
        var next = new Station(center, index);
        long column = CoordKeys.blockXz(center);
        var previous = preferLast ? byColumn.put(column, next) : byColumn.putIfAbsent(column, next);
        var same = previous != null && center.equals(previous.position()) ? previous : stacked.get(center);
        if (same != null && same.index() != index) {
            // 单位插站可与后方旧站提示XYZ相同。只有本次内存中的原引用能够临时消解站序。
            var references = tied.computeIfAbsent(center, ignored -> new IdentityHashMap<>());
            references.putIfAbsent(same.position(), same.index());
            references.merge(center, index, (old, added) -> old.equals(added) ? old : -1);
        }
        // 只有同列异高需要保存另一层。普通道路的站不重复建立三维索引。
        if (previous != null && !center.equals(previous.position())) {
            if (preferLast) stacked.put(previous.position(), previous);
            else stacked.putIfAbsent(center, next);
        }
    }

    public Integer find(BlockPos endpoint) {
        return find(endpoint, true);
    }

    /** 原本只认完整三维端点的掩码不因统一索引而新增同列回退权限。 */
    public Integer findExact(BlockPos endpoint) {
        return find(endpoint, false);
    }

    public boolean isAmbiguous(BlockPos endpoint) {
        var references = tied.get(endpoint);
        Integer exact = references == null ? null : references.get(endpoint);
        return references != null && (exact == null || exact < 0);
    }

    private Integer find(BlockPos endpoint, boolean columnFallback) {
        if (endpoint == null) return null;
        var fallback = byColumn.get(CoordKeys.blockXz(endpoint));
        if (fallback == null) return null;
        var references = tied.get(endpoint);
        if (references != null && !preferLast) {
            Integer exact = references.get(endpoint);
            // CODEC重读没有原引用，必须先由成稿targetY规范坐标，不能悄悄绑到另一遍经过。
            if (exact != null && exact >= 0) return exact;
            LOGGER.warn("【跨度端点提示坐标歧义，交回规划】 [ROAD-SPAN-AMBIGUOUS] endpoint={} stations={} source=memory_reference_missing",
                    endpoint, references.values());
            throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.NO_FEASIBLE_PROFILE,
                    fallback.index(), -1, endpoint.getY(), endpoint.getY(), endpoint));
        }
        // 默认施工索引完全保留旧末站口径，不依赖历史对象是否恰好共享引用。
        if (endpoint.equals(fallback.position())) return fallback.index();
        var exact = stacked.get(endpoint);
        // 仅高度漂移时沿用调用方原有的同列回退。
        if (exact != null) return exact.index();
        return columnFallback ? fallback.index() : null;
    }

}
