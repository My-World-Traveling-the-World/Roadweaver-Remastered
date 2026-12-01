/* 文件职责：把区块拒建站合并到最新持久化道路，避免覆盖其他区块的缺口。 */
package net.shiroha233.roadweaver.core.model;

import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.HashMap;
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
        // 施工编译会派生复用跨度，其余既有跨度或保护槽不能用来覆盖新桥隧。
        return road.spans().stream().filter(span -> span.type() != SpanType.NETWORK_REUSE
                && span.type() != SpanType.PROTECTED_GAP).toList();
    }

    /** 空返回值表示报告已过期，调度需用更新后的施工计划重试。 */
    public RoadData mergeInto(RoadData current) {
        if (!matches(current)) return null;
        var segments = current.roadSegmentList();
        var indices = new HashMap<Long, Integer>();
        for (int i = 0; i < segments.size(); i++) indices.putIfAbsent(xzKey(segments.get(i).middlePos()), i);
        var blocked = new boolean[segments.size()];
        for (RoadSpan span : current.spans()) {
            var from = indices.get(xzKey(span.start()));
            var to = indices.get(xzKey(span.end()));
            if (from == null || to == null) continue;
            // 先留住已确认的桥隧、共用路和保护缺口，不以旧报告覆盖已知跨度。
            java.util.Arrays.fill(blocked, Math.min(from, to), Math.max(from, to) + 1, true);
        }
        var spans = new ArrayList<>(current.spans());
        int first = -1, last = -1;
        for (int index : stations) {
            if (blocked[index]) continue;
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

    private static long xzKey(BlockPos pos) {
        return ((long) pos.getX() << 32) | (pos.getZ() & 0xffffffffL);
    }
}
