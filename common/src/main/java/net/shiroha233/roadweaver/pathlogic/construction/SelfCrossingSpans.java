/* 文件职责：为跨过本路下层洞身的上层路幅补齐短跨，避免填方堵住下层通道。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;

public final class SelfCrossingSpans {
    private SelfCrossingSpans() {}

    /** 只根据定稿断面的实际共列认跨越，不用二维近邻放宽普通填方。 */
    public static RoadData complete(RoadData road) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = ConstructionSpanMasks.of(road, 0);
        if (masks.tunnelCount() == 0) return road;
        var roofs = new Long2IntOpenHashMap();
        roofs.defaultReturnValue(Integer.MAX_VALUE);
        for (int i = 0; i < centers.size(); i++) {
            if (!masks.tunnelAt(i) || masks.protectedGapAt(i) || masks.networkReuseAt(i)) continue;
            var section = PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(i), i, centers, profile, i);
            if (section == null) continue;
            for (var column : section.shell()) {
                long key = BlockPos.asLong(column.getX(), 0, column.getZ());
                roofs.put(key, Math.min(roofs.get(key), column.getY() + RoadTunnelBuilder.roofOffset()));
            }
        }
        boolean[] crossing = new boolean[centers.size()];
        for (int i = 0; i < crossing.length; i++) {
            if (masks.tunnelAt(i) || masks.preserveGradeAt(i) || masks.directCrossingAt(i)
                    || masks.protectedGapAt(i) || masks.networkReuseAt(i)) continue;
            var segment = road.roadSegmentList().get(i);
            var heights = RoadConstructionVolumePlanner.ordinaryRoadHeights(centers, profile, masks, segment, i);
            for (int j = 0; j < heights.length; j++) {
                var column = segment.positions().get(j);
                int roof = roofs.get(BlockPos.asLong(column.getX(), 0, column.getZ()));
                // 上层路基位于下层顶板之上，保持两层分离。
                if ((long) roof + 1 < heights[j]) {
                    crossing[i] = true;
                    break;
                }
            }
        }
        var spans = new ArrayList<>(road.spans());
        for (int i = 0; i < crossing.length; i++) {
            if (!crossing[i]) continue;
            int first = i;
            while (i + 1 < crossing.length && crossing[i + 1]) i++;
            spans.add(new RoadSpan(centers.get(first), centers.get(i), SpanType.ROAD_CROSSING));
        }
        return spans.size() == road.spans().size() ? road
                : new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                        road.roadSegmentList(), List.copyOf(spans), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }
}
