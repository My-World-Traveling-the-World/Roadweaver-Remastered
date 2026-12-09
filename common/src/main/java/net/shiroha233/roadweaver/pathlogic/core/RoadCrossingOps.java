/* 文件职责：过水交叉与中心索引 —— 交叉类型判定与中心站反查。 */
package net.shiroha233.roadweaver.pathlogic.core;

import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import java.util.*;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;

/** 根据实测水域重建交叉跨度，并保留固定施工元数据。 */
public final class RoadCrossingOps {


    public static RoadData forceCrossingAtWaterCollision(RoadData road, int collisionIndex) {
        if (road == null || road.roadSegmentList() == null || road.roadSegmentList().size() < 2
                || collisionIndex < 0 || collisionIndex >= road.roadSegmentList().size()) return road;
        int size = road.roadSegmentList().size();
        int start = Math.max(0, collisionIndex - 1);
        int end = Math.min(size - 1, collisionIndex + 1);
        if (end <= start) {
            start = Math.max(0, Math.min(collisionIndex, size - 2));
            end = start + 1;
        }
        List<RoadSpan> spans = new ArrayList<>();
        for (RoadSpan span : road.spans()) {
            if (span == null || span.start() == null || span.end() == null) continue;
            int a = indexOfCenter(road.roadSegmentList(), span.start());
            int b = indexOfCenter(road.roadSegmentList(), span.end());
            int lo = a < 0 || b < 0 ? Integer.MAX_VALUE : Math.min(a, b);
            int hi = a < 0 || b < 0 ? Integer.MIN_VALUE : Math.max(a, b);
            if (span.type() == SpanType.TUNNEL || span.type() == SpanType.TUNNEL_JUNCTION
                    || span.type() == SpanType.NETWORK_REUSE || span.type() == SpanType.PROTECTED_GAP) {
                spans.add(span);
                continue;
            }
            if (span.type() == SpanType.ROAD_CROSSING && hi >= start && lo <= end) {
                continue;
            }
            spans.add(span);
        }
        RoadSegmentPlacement first = road.roadSegmentList().get(start);
        RoadSegmentPlacement last = road.roadSegmentList().get(end);
        if (first == null || last == null || first.middlePos() == null || last.middlePos() == null) return road;
        boolean exists = spans.stream().anyMatch(span -> span.type() == SpanType.BRIDGE
                && ((span.start().equals(first.middlePos()) && span.end().equals(last.middlePos()))
                || (span.start().equals(last.middlePos()) && span.end().equals(first.middlePos()))));
        SpanType crossingType = crossingTypeAtDistance(first.middlePos(), last.middlePos());
        if (!exists) spans.add(new RoadSpan(first.middlePos(), last.middlePos(), crossingType));
        RoadData candidate = new RoadData(road.width(), road.roadType(), road.materials(),
                road.slabMaterials(), road.roadSegmentList(), List.copyOf(spans), road.targetY(),
                road.ownerA2dKey(), road.ownerB2dKey());
        return RoadDataValidator.validateFinalRoad(candidate).valid() ? candidate : road;
    }

    public static SpanType crossingTypeAtCollision(RoadData road, int collisionIndex) {
        if (road == null || road.roadSegmentList() == null || road.roadSegmentList().size() < 2) {
            return SpanType.ROAD_CROSSING;
        }
        int size = road.roadSegmentList().size();
        int start = Math.max(0, Math.min(collisionIndex - 1, size - 2));
        int end = Math.min(size - 1, start + 2);
        RoadSegmentPlacement a = road.roadSegmentList().get(start);
        RoadSegmentPlacement b = road.roadSegmentList().get(end);
        return a == null || b == null ? SpanType.ROAD_CROSSING
                : crossingTypeAtDistance(a.middlePos(), b.middlePos());
    }

    public static SpanType crossingTypeAtDistance(BlockPos start, BlockPos end) {
        if (start == null || end == null) return SpanType.ROAD_CROSSING;
        long dx = (long) end.getX() - start.getX();
        long dz = (long) end.getZ() - start.getZ();
        double distance = Math.sqrt((double) dx * dx + (double) dz * dz);
        // 精修补上的局部跨越也按玩家设置分类，否则首稿和冲突恢复会用两套宽度。
        return distance <= RoadSpanProfileOps.shortCrossingMaxWidth() ? SpanType.ROAD_CROSSING : SpanType.BRIDGE;
    }

    public static int indexOfCenter(List<RoadSegmentPlacement> segments, BlockPos point) {
        if (segments == null || point == null) return -1;
        for (int i = 0; i < segments.size(); i++) {
            RoadSegmentPlacement segment = segments.get(i);
            if (segment != null && point.equals(segment.middlePos())) return i;
        }
        return -1;
    }

    /** 保护缺口、借道与路口元数据在重算水域和覆土时继续保留。 */
    static boolean isConstructionRepairMetadata(RoadSpan span) {
        return span.type() == SpanType.PROTECTED_GAP || span.type() == SpanType.NETWORK_REUSE
                || span.type() == SpanType.JUNCTION_ANCHOR;
    }

    public static long deterministicRoadSeed(long worldSeed, long ownerA2d, long ownerB2d) {
        return worldSeed ^ PlanningUtils.edgeKey(ownerA2d, ownerB2d) ^ 0x524F41445F534545L;
    }

    public static boolean containsPhysicalCrossing(List<RoadSpan> spans) {
        if (spans == null) return false;
        for (RoadSpan span : spans) {
            if (span != null && (span.type() == SpanType.BRIDGE
                    || span.type() == SpanType.ROAD_CROSSING)) return true;
        }
        return false;
    }
}
