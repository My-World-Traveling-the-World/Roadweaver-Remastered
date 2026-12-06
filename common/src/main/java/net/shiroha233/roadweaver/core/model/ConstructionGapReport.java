/* 文件职责：把区块拒建站合并到最新持久化道路，避免覆盖其他区块的缺口。 */
package net.shiroha233.roadweaver.core.model;

import java.util.ArrayList;
import java.util.List;

public record ConstructionGapReport(RoadData previous, List<Integer> stations) {
    public ConstructionGapReport {
        // 调用方提交升序站号；冻结批次，磁盘锁内只消费同一份报告。
        stations = List.copyOf(stations);
    }

    /** 高度或道路占地改变后，旧区块观察到的拒绝不能施加给新的施工方案。 */
    private boolean matches(RoadData current) {
        return current != null && previous.roadSegmentList().equals(current.roadSegmentList())
                && previous.targetY().equals(current.targetY())
                && previous.materials().equals(current.materials())
                && previous.slabMaterials().equals(current.slabMaterials())
                && physicalSpans(previous).equals(physicalSpans(current));
    }

    private static List<RoadSpan> physicalSpans(RoadData road) {
        // 比较存档的原始施工输入，其他区块这轮追加的缺口可以同时保留。
        return road.spans().stream().filter(span -> span.type() != SpanType.PROTECTED_GAP).toList();
    }

    /** 空返回值表示报告已过期，调度需用更新后的施工计划重试。 */
    public RoadData mergeInto(RoadData current) {
        if (!matches(current)) return null;
        var segments = current.roadSegmentList();
        var indices = new RoadSpanStationIndex();
        for (int i = 0; i < segments.size(); i++) indices.add(segments.get(i).middlePos(), i);
        var blocked = new boolean[segments.size()];
        for (RoadSpan span : current.spans()) {
            // 桥隧仍保留原施工类型，保护缺口按站叠加；主路复用段始终由原道路记账。
            if (span.type() != SpanType.PROTECTED_GAP && span.type() != SpanType.NETWORK_REUSE) continue;
            var from = indices.find(span.start());
            var to = indices.find(span.end());
            if (from == null || to == null) continue;
            java.util.Arrays.fill(blocked, Math.min(from, to), Math.max(from, to) + 1, true);
        }
        var spans = new ArrayList<>(current.spans());
        int first = -1, last = -1;
        for (int index : stations) {
            if (blocked[index]) {
                if (first >= 0) {
                    spans.add(new RoadSpan(segments.get(first).middlePos(), segments.get(last).middlePos(), SpanType.PROTECTED_GAP));
                    first = -1;
                }
                continue;
            }
            if (first >= 0 && index != last + 1) {
                spans.add(new RoadSpan(segments.get(first).middlePos(), segments.get(last).middlePos(), SpanType.PROTECTED_GAP));
                first = -1;
            }
            if (first < 0) first = index;
            last = index;
        }
        if (first >= 0)
            spans.add(new RoadSpan(segments.get(first).middlePos(), segments.get(last).middlePos(), SpanType.PROTECTED_GAP));
        return spans.size() == current.spans().size() ? current
                : new RoadData(current.width(), current.roadType(), current.materials(), current.slabMaterials(),
                        segments, spans, current.targetY(), current.ownerA2dKey(), current.ownerB2dKey());
    }

}
