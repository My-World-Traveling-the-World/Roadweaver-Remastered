/* 文件职责：按需为区块编译和借道复核建立分层站点索引。 */
package net.shiroha233.roadweaver.worldgen.road;

import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;

/** 同列优先匹配高度，等距统一取首站，规划与施工保持相同站序。 */
final class RoadReuseStationIndex {
    private final List<RoadSegmentPlacement> stations;
    private RoadSpanStationIndex ranges;

    RoadReuseStationIndex(List<RoadSegmentPlacement> stations) { this.stations = stations; }

    int first(BlockPos point) {
        return lookup(point);
    }

    int last(BlockPos point) {
        return lookup(point);
    }

    private int lookup(BlockPos point) {
        if (point == null) return -1;
        if (ranges == null) {
            var built = RoadSpanStationIndex.constructionMatch(stations.stream()
                    .map(station -> station == null ? null : station.middlePos()).toList());
            // 完成后才发布，构建异常不能留下半张索引；实例只由本轮调用线程持有。
            ranges = built;
        }
        Integer index = ranges.find(point);
        return index == null ? -1 : index;
    }
}
