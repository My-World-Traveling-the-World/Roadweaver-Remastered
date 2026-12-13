/* 文件职责：按道路快照复用跨度站号与各类路口掩码。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;

import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** 与施工采用相同的三维端点定位，只有高度提示漂移时才回退到同列末站。 */
class RoadIndex {
    private final int segmentCount;
    final RoadSpanStationIndex stations = new RoadSpanStationIndex();
    private final List<RoadSpan> spans;
    private final Map<SpanType, boolean[]> masks = new EnumMap<>(SpanType.class);

    RoadIndex(RoadData road) {
        var segments = road.roadSegmentList();
        this.segmentCount = segments.size();
        this.spans = road.spans();
        for (int i = 0; i < segmentCount; i++) {
            stations.add(segments.get(i).middlePos(), i);
        }
    }

    /** 各跨度类型掩码只构建一次，调用方只读以避免相互污染。 */
    boolean[] spanMask(SpanType type) {
        boolean[] cached = masks.get(type);
        if (cached != null) return cached;
        boolean[] mask = new boolean[segmentCount];
        for (RoadSpan span : spans) {
            if (span == null || span.type() != type) continue;
            if (span.start() == null || span.end() == null) continue;
            Integer start = stations.find(span.start());
            Integer end = stations.find(span.end());
            if (start == null || end == null) continue;
            for (int i = Math.min(start, end); i <= Math.max(start, end); i++) mask[i] = true;
        }
        masks.put(type, mask);
        return mask;
    }

    boolean inSpan(int index, SpanType type) {
        if (index < 0 || index >= segmentCount) return false;
        return spanMask(type)[index];
    }
}
