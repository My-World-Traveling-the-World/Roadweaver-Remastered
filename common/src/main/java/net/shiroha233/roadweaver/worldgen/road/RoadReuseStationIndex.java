/* 文件职责：按需为区块编译和借道复核建立分层站点索引。 */
package net.shiroha233.roadweaver.worldgen.road;

import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;

/** 同列先匹配高度，只有等距或旧档高度占位时才区分首末站。 */
final class RoadReuseStationIndex {
    private final List<RoadSegmentPlacement> stations;
    private RoadSpanStationIndex ranges;

    RoadReuseStationIndex(List<RoadSegmentPlacement> stations) { this.stations = stations; }

    int first(BlockPos point) {
        return lookup(point, true);
    }

    int last(BlockPos point) {
        return lookup(point, false);
    }

    private int lookup(BlockPos point, boolean first) {
        if (point == null) return -1;
        if (ranges == null) {
            var built = new RoadSpanStationIndex();
            for (int i = 0; i < stations.size(); i++) {
                var station = stations.get(i);
                if (station != null) built.add(station.middlePos(), i);
            }
            // 完成后才发布，构建异常不能留下半张索引；实例只由本轮调用线程持有。
            ranges = built;
        }
        Integer index = first ? ranges.findFirstOnTie(point) : ranges.find(point);
        return index == null ? -1 : index;
    }
}
