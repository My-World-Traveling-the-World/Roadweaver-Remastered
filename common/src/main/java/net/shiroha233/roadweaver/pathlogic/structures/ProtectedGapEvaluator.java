/* 文件职责：按真实建筑占地和过路村庄生成保护区间，识别端点接入缺口。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import java.util.ArrayList;
import java.util.List;


/** 基于准备好的真实建筑占地生成保护缺口，并区分端点接入与中间受保护区间。 */
public final class ProtectedGapEvaluator {
    public static String describePreparedProtection(ServerLevel level, StructureConnection connection,
                                                      List<RoadSegmentPlacement> segments) {
        if (!ConfigService.get().structureAvoidanceEnabled()) return "disabled";
        if (segments.size() < 2) return "no-product";
        try {
            // 沿用生产快照和判据；观察缺样时单列状态，不把未知保护区报成零缺口。
            return "collision=" + intersectsPreparedRoute(level, connection, segments)
                    + ",gaps=" + protectedGapSpans(level, connection, segments).size();
        } catch (PlanningSnapshotUnavailableException unavailable) {
            return "unavailable";
        }
    }

    public static boolean intersectsPreparedRoute(ServerLevel level,
                                                  StructureConnection connection,
                                                  List<RoadSegmentPlacement> segments) {
        if (level == null || connection == null || segments == null || segments.isEmpty()) return false;
        if (!ConfigService.get().structureAvoidanceEnabled()) return false;
        PlanningSnapshot snapshot = StructureAvoidanceService.requirePlanningSnapshot(level, connection);
        for (RoadSegmentPlacement segment : segments) {
            if (snapshot.blocksSegmentFootprint(segment)) return true;
        }
        return false;
    }

    /** 最终路的所有缺口均验证通过后才生成持久缺口跨度，不能只验第一处。 */
    public static List<RoadSpan> protectedGapSpans(ServerLevel level,
                                                    StructureConnection connection,
                                                    List<RoadSegmentPlacement> segments) {
        if (level == null || connection == null || segments == null || segments.size() < 3) return List.of();
        PlanningSnapshot snapshot = StructureAvoidanceService.requirePlanningSnapshot(level, connection);
        boolean[] collisions = new boolean[segments.size()];
        var centers = segments.stream().map(segment -> segment == null ? null : segment.middlePos()).toList();
        // 非端点村庄按配置裁出保护区间，端点村庄由其接入规则处理。
        boolean[] passThroughVillage = snapshot.passThroughVillageGapMask(centers);
        for (int i = 0; i < segments.size(); i++) {
            RoadSegmentPlacement segment = segments.get(i);
            collisions[i] = segment != null
                    && (snapshot.blocksSegmentFootprint(segment) || passThroughVillage[i]);
        }
        return protectedGapSpans(centers, collisions);
    }

    /** 将连续受保护站转换为实际跨度；整路被占用时交回空结果。 */
    static List<RoadSpan> protectedGapSpans(List<BlockPos> centers, boolean[] collisions) {
        double total = 0;
        for (int i = 1; i < centers.size(); i++) {
            var previous = centers.get(i - 1);
            var current = centers.get(i);
            if (previous != null && current != null) {
                total += Math.hypot((double) current.getX() - previous.getX(),
                        (double) current.getZ() - previous.getZ());
            }
        }
        if (total <= 0.0D) return List.of();
        List<RoadSpan> result = new ArrayList<>();
        for (int i = 0; i < collisions.length;) {
            if (!collisions[i]) { i++; continue; }
            int start = i;
            while (i + 1 < collisions.length && collisions[i + 1]) i++;
            int end = i;
            // 端点建筑允许接路，实物占用站点留空以停在建筑边缘；整条路均被建筑占用时仍不可用。

            if (start == 0 && end == collisions.length - 1) return List.of();
            BlockPos from = centers.get(start);
            BlockPos to = centers.get(end);
            if (from != null && to != null) result.add(new RoadSpan(from, to, SpanType.PROTECTED_GAP));
            i++;
        }
        return List.copyOf(result);
    }

    /**
     * T-23.2: SharedEndpointPathReuse 合并完成后重新执行的过路村庄检查入口。
     * 返回 path 上落入非端点村庄聚合盒的站点数;快照不可用或开关关闭时返回 -1
     * (调用方据此跳过检查,finalize 阶段的缺口计算仍会在快照就绪后执行)。
     */
    public static int passThroughVillageCrossings(ServerLevel level,
                                                  StructureConnection connection,
                                                  List<BlockPos> path) {
        if (level == null || connection == null || path == null || path.isEmpty()) return 0;
        try {
            if (!ConfigService.get().planning().passThroughVillageClipping()) return -1;
        } catch (Throwable ignored) {
            return -1;
        }
        PlanningSnapshot snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(StructureAvoidanceService.routeKey(level, connection));
        if (snapshot == null || snapshot == PlanningSnapshot.EMPTY
                || snapshot.boxes() == null || snapshot.boxes().isEmpty()) return -1;
        boolean[] mask = snapshot.passThroughVillageGapMask(path);
        int crossings = 0;
        for (boolean value : mask) if (value) crossings++;
        return crossings;
    }

    /** 判断保护缺口是否全部位于端点接入范围。 */
    public static boolean hasOnlyEndpointProtectedGaps(ServerLevel level,
                                                        StructureConnection connection,
                                                        RoadData road) {
        if (road == null || connection == null || !road.hasProtectedGap()
                || road.roadSegmentList() == null || road.roadSegmentList().size() < 2) {
            return false;
        }
        BlockPos first = road.roadSegmentList().getFirst().middlePos();
        BlockPos last = road.roadSegmentList().getLast().middlePos();
        if (first == null || last == null) return false;
        return endpointOnlyProtectedGapPattern(
                List.of(first, last), road.spans());
    }

    static boolean endpointOnlyProtectedGapPatternForTest(List<BlockPos> endpoints,
                                                           List<RoadSpan> spans) {
        return endpointOnlyProtectedGapPattern(endpoints, spans);
    }

    static boolean endpointOnlyProtectedGapPattern(List<BlockPos> endpoints,
                                                            List<RoadSpan> spans) {
        if (endpoints == null || endpoints.size() < 2 || spans == null || spans.isEmpty()) return false;
        BlockPos first = endpoints.getFirst();
        BlockPos last = endpoints.getLast();
        if (first == null || last == null) return false;
        for (RoadSpan span : spans) {
            if (span == null || span.type() != SpanType.PROTECTED_GAP) continue;
            BlockPos start = span.start();
            BlockPos end = span.end();
            if (start == null && end == null) return false;
            long nearest = Math.min(
                    Math.min(StructureAvoidanceService.horizontalDistanceSquared(start, first), StructureAvoidanceService.horizontalDistanceSquared(start, last)),
                    Math.min(StructureAvoidanceService.horizontalDistanceSquared(end, first), StructureAvoidanceService.horizontalDistanceSquared(end, last)));
            if (nearest > (long) StructureAvoidanceService.ENDPOINT_PROTECTED_GAP_RADIUS_BLOCKS
    * StructureAvoidanceService.ENDPOINT_PROTECTED_GAP_RADIUS_BLOCKS) {
                return false;
            }
        }
        return true;
    }

    /** 沿路径扫掠准备快照的建筑占地，站间按格插值，避免稀疏中心站漏查碰撞。 */
    public static boolean intersectsPreparedPath(ServerLevel level,
            StructureConnection connection, List<BlockPos> path) {
        if (level == null || connection == null || path == null || path.isEmpty()) return false;
        if (!ConfigService.get().structureAvoidanceEnabled()) return false;
        PlanningSnapshot snapshot = StructureAvoidanceService.requirePlanningSnapshot(level, connection);
        BlockPos previous = null;
        for (BlockPos current : path) {
            if (current == null) continue;
            if (previous == null) {
                if (snapshot.blocks(current)) return true;
            } else {
                double distance = Math.hypot(current.getX() - previous.getX(), current.getZ() - previous.getZ());
                int samples = Math.max(1, (int) Math.ceil(distance));
                for (int i = 0; i <= samples; i++) {
                    double t = i / (double) samples;
                    BlockPos sample = new BlockPos(
                            (int) Math.round(previous.getX() + (current.getX() - previous.getX()) * t),
                            (int) Math.round(previous.getY() + (current.getY() - previous.getY()) * t),
                            (int) Math.round(previous.getZ() + (current.getZ() - previous.getZ()) * t));
                    if (snapshot.blocks(sample)) return true;
                }
            }
            previous = current;
        }
        return false;
    }

}
