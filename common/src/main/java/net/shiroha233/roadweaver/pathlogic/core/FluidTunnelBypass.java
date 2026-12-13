/* 文件职责：按已探明的岩浆底面规划缓坡下穿，保留既有桥涵、借道及路口的标高。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.SpanConflictResolver;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator.Collision;

/** 仅提出纵坡候选。降坡可能碰到更低的流体，交付前须重新检查整个洞壳。 */
public final class FluidTunnelBypass {
    private FluidTunnelBypass() {}

    public static RoadData lower(RoadData road, List<Collision> collisions, int minY) {
        var config = ConfigService.routeSettings();
        if (collisions.isEmpty() || !config.roadAppearance().landTunnelEnabled()) return road;
        var masks = ConstructionSpanMasks.of(road, config.bridgeRampSegments());
        if (masks.unmatchedCount() != 0) return road;
        int size = road.targetY().size();
        int[] ceilings = new int[size];
        Arrays.fill(ceilings, Integer.MAX_VALUE);
        // 顶板上留一格岩层，弯道侧列插值比中心高一格时也不会直接挖入岩浆。
        int clearance = RoadTunnelBuilder.roofOffset() + 2;
        for (var hit : collisions) {
            int index = hit.segmentIndex();
            if (hit.position() == null || index <= 0 || index >= size - 1) return road;
            ceilings[index] = Math.min(ceilings[index], hit.position().getY() - clearance);
        }

        // 只传播流体给出的高度上界，不能把远处已验收的陡坡也顺带削平。
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var grade = GradeCap.current();
        joinApproach(centers, road.targetY(), ceilings, heights, masks, grade, 1);
        joinApproach(centers, road.targetY(), ceilings, heights, masks, grade, -1);
        var profile = new ArrayList<>(road.targetY());
        var segments = new ArrayList<>(road.roadSegmentList());
        var spans = new ArrayList<>(road.spans());
        // 两侧接回原高才算独立的下穿段。桥头锁高只影响与它相连的坡道，其余低点仍能成洞。
        for (int start = 0; start < size; ) {
            if (heights[start] >= profile.get(start)) {
                start++;
                continue;
            }
            int end = start;
            boolean blocked = start == 0;
            while (end < size && heights[end] < profile.get(end)) {
                if (heights[end] <= minY || fixed(masks, end)) blocked = true;
                end++;
            }
            if (blocked || end == size) {
                start = end;
                continue;
            }
            int first = fixed(masks, start - 1) ? start : start - 1;
            int last = fixed(masks, end) ? end - 1 : end;
            if (first == last) {
                start = end;
                continue;
            }
            spans.add(new RoadSpan(centers.get(first), centers.get(last), SpanType.TUNNEL));
            for (int i = start; i < end; i++) {
                profile.set(i, heights[i]);
                var segment = segments.get(i);
                if (segment.openTunnelSide() != 0) {
                    segments.set(i, new RoadSegmentPlacement(segment.middlePos(), segment.positions(), segment.steepGrade()));
                }
            }
            start = end;
        }
        if (spans.size() == road.spans().size()) return road;
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(), segments,
                SpanConflictResolver.normalizeTunnelSpans(spans, centers), profile, road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 从受阻列往外按水平里程放坡。接回原路就停止，越过谷底继续压低下一座山会引入新的碰撞。 */
    private static void joinApproach(List<BlockPos> centers, List<Integer> original, int[] ceilings,
            int[] heights, ConstructionSpanMasks.Masks masks, GradeCap.Mode grade, int direction) {
        int anchor = Integer.MAX_VALUE;
        double distance = 0;
        for (int i = direction > 0 ? 0 : heights.length - 1; i >= 0 && i < heights.length; i += direction) {
            int limit = Integer.MAX_VALUE;
            if (anchor != Integer.MAX_VALUE) {
                var previous = centers.get(i - direction);
                var current = centers.get(i);
                distance += Math.hypot(current.getX() - previous.getX(), current.getZ() - previous.getZ());
                limit = anchor + GradeCap.maxRise(distance, grade);
            }
            if (ceilings[i] <= limit && ceilings[i] < original.get(i)) {
                anchor = limit = ceilings[i];
                distance = 0;
            }
            if (limit >= original.get(i) || fixed(masks, i)) anchor = Integer.MAX_VALUE;
            heights[i] = Math.min(heights[i], limit);
        }
    }

    private static boolean fixed(ConstructionSpanMasks.Masks masks, int station) {
        return masks.preserveGradeAt(station) || masks.junctionAt(station)
                || masks.networkReuseAt(station) || masks.protectedGapAt(station);
    }
}
