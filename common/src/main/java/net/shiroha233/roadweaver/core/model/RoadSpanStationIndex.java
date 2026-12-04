/* 文件职责：用已保存的跨度坐标定位站号，区分同一列上的不同路层。 */
package net.shiroha233.roadweaver.core.model;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;

public final class RoadSpanStationIndex {
    private record Station(BlockPos position, int index) {}

    private final Map<Long, Station> byColumn = new HashMap<>();
    private final Map<BlockPos, Integer> stacked = new HashMap<>();
    private final boolean preferLast;

    public RoadSpanStationIndex() {
        this(true);
    }

    private RoadSpanStationIndex(boolean preferLast) {
        this.preferLast = preferLast;
    }

    /** 规划沿用首站回退，避免调整只有高程漂移的原跨度。 */
    public static RoadSpanStationIndex firstMatch(List<BlockPos> centers) {
        var index = new RoadSpanStationIndex(false);
        for (int i = 0; i < centers.size(); i++) index.add(centers.get(i), i);
        return index;
    }

    public void add(BlockPos center, int index) {
        if (center == null) return;
        var next = new Station(center, index);
        long column = column(center);
        var previous = preferLast ? byColumn.put(column, next) : byColumn.putIfAbsent(column, next);
        // 只有同列异高需要保存另一层。普通道路的站不重复建立三维索引。
        if (previous != null && !center.equals(previous.position())) {
            if (preferLast) stacked.put(previous.position(), previous.index());
            else stacked.putIfAbsent(center, index);
        }
    }

    public Integer find(BlockPos endpoint) {
        if (endpoint == null) return null;
        var fallback = byColumn.get(column(endpoint));
        if (fallback == null) return null;
        if (endpoint.equals(fallback.position())) return fallback.index();
        var exact = stacked.get(endpoint);
        // 仅高度漂移时沿用调用方原有的同列回退。
        return exact == null ? fallback.index() : exact;
    }

    private static long column(BlockPos point) {
        return ((long) point.getX() << 32) | (point.getZ() & 0xffffffffL);
    }
}
