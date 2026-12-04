/* 文件职责：用已保存的跨度坐标定位站号，区分同一列上的不同路层。 */
package net.shiroha233.roadweaver.core.model;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;

public final class RoadSpanStationIndex {
    private record Station(BlockPos position, int index) {}

    private final Map<Long, Station> lastByColumn = new HashMap<>();
    private final Map<BlockPos, Integer> stacked = new HashMap<>();

    public void add(BlockPos center, int index) {
        if (center == null) return;
        var next = new Station(center, index);
        var previous = lastByColumn.put(column(center), next);
        // 只有同列异高需要保存另一层。普通道路的站不重复建立三维索引。
        if (previous != null && !center.equals(previous.position())) {
            stacked.put(previous.position(), previous.index());
        }
    }

    public Integer find(BlockPos endpoint) {
        if (endpoint == null) return null;
        var last = lastByColumn.get(column(endpoint));
        if (last == null) return null;
        if (endpoint.equals(last.position())) return last.index();
        var exact = stacked.get(endpoint);
        // 仅高度漂移时沿用同列末站的旧规则，保住仍可定位的历史跨度。
        return exact == null ? last.index() : exact;
    }

    private static long column(BlockPos point) {
        return ((long) point.getX() << 32) | (point.getZ() & 0xffffffffL);
    }
}
