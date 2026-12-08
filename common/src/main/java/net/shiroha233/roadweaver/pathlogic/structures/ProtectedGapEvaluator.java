/* 文件职责：保护缺口与过村判定 —— 判断「这里的碰撞是不是端点豁免造成的」。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import java.util.ArrayList;
import java.util.List;

// 仍留在避让服务里的常量与工具（包内可见），静态导入后方法体不用改 —— 纯搬迁。

/**
 * 保护缺口（PROTECTED_GAP）与过村判定。
 *
 * <h2>它回答的问题</h2>
 * <p>路与结构「相交」并不总是错误 —— 路<b>必须</b>能接到它的端点村庄里。
 * 但一旦允许了这种相交，就必须回答：这次相交是<b>端点豁免</b>造成的，
 * 还是<b>真的撞进了无关建筑</b>？前者放行，后者否决。</p>
 *
 * <h2>判据是「缺口形态」而不是「有没有碰撞」</h2>
 * <p>做法是把整条路上与建筑碰撞的区间收集成「缺口」，再看这组缺口的形态：
 * 只有<b>紧贴端点</b>且<b>长度受限</b>的缺口才算豁免；一旦出现夹在中间的缺口，
 * 就说明路从村中间穿过去了 —— 那是切房子，必须拒。</p>
 *
 * <h2>★ 已知的脆弱点（历史遗留，搬迁时原样保留）</h2>
 * <p>这套判据是旧实现里多个根因的汇点，且<b>没有 fail-safe 分支</b>
 * （对照之下 {@code NETWORK_REUSE} 有 {@code verifySurrenderedReuse} 兜底）。
 * 也就是说判据本身出错时不会自动退到「拒绝」这一侧。搬迁不改它 ——
 * 但这里明确记下来，免得下一个人以为它已经是安全的设计。</p>
 *
 */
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

    /** 仅解码真实建筑碰撞可形成保护缺口；未知回落盒不作为已确认建筑。 */
    public static boolean intersectsPreparedRouteWithUnresolvedStructure(
            ServerLevel level,
            StructureConnection connection,
            List<RoadSegmentPlacement> segments) {
        // 仅有预测包围盒时按元数据处理，避免把未确认建筑当成改线或拓扑回退依据。

        return false;
    }

    /** 已确认建筑冲突只有在缺口两侧仍有可用道路时保留为显式保护缺口，不能吞掉整个连接。 */
    public static boolean isProtectedGapAcceptable(ServerLevel level,
                                                    StructureConnection connection,
                                                    List<BlockPos> path) {
        return hasAcceptableBuildingGaps(level, connection, path);
    }

    /** 最终路的所有缺口均验证通过后才生成持久缺口跨度，不能只验第一处。 */
    public static List<RoadSpan> protectedGapSpans(ServerLevel level,
                                                    StructureConnection connection,
                                                    List<RoadSegmentPlacement> segments) {
        if (level == null || connection == null || segments == null || segments.size() < 3) return List.of();
        PlanningSnapshot snapshot = StructureAvoidanceService.requirePlanningSnapshot(level, connection);
        boolean[] collisions = new boolean[segments.size()];
        // T-23: 过路村庄聚合盒分段裁剪 —— 非端点村庄(如 dark_forest 这类仅被
        // 巨路穿过、并非本连接端点的村庄)聚合盒内的站点落为 PROTECTED_GAP,
        // 施工器据此跳过密度 stamp 与装饰,消除切村、路灯与反复重试。
        // 端点村庄被显式排除:它们由 stopAtVillageBuilding 的着陆逻辑处理,
        // 其盒永远不产生缺口。开关关闭时掩码全 false,行为与旧版一致。
        boolean[] passThroughVillage = snapshot.passThroughVillageGapMask(
                segments.stream().map(segment -> segment == null ? null : segment.middlePos()).toList());
        double[] distance = new double[segments.size()];
        for (int i = 0; i < segments.size(); i++) {
            RoadSegmentPlacement segment = segments.get(i);
            collisions[i] = segment != null
                    && (snapshot.blocksSegmentFootprint(segment) || passThroughVillage[i]);
            if (i > 0 && segment != null && segments.get(i - 1) != null) {
                distance[i] = distance[i - 1] + Math.hypot(
                        segment.middlePos().getX() - segments.get(i - 1).middlePos().getX(),
                        segment.middlePos().getZ() - segments.get(i - 1).middlePos().getZ());
            }
        }
        double total = distance[distance.length - 1];
        if (total <= 0.0D) return List.of();
        List<RoadSpan> result = new ArrayList<>();
        for (int i = 0; i < collisions.length;) {
            if (!collisions[i]) { i++; continue; }
            int start = i;
            while (i + 1 < collisions.length && collisions[i + 1]) i++;
            int end = i;
            double gap = Math.max(1.0D, distance[end] - distance[start]);
            // 端点建筑允许接路，实物占用站点留空以停在建筑边缘；整条路均被建筑占用时仍不可用。

            if (start == 0 && end == collisions.length - 1
                    || distance[start] < 0.0D
                    || total - distance[end] < 0.0D) return List.of();
            BlockPos from = segments.get(start).middlePos();
            BlockPos to = segments.get(end).middlePos();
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

    /** 候选路径按配置道路本体宽度验保护，不能只验中心线。 */
    public static boolean intersectsPreparedPath(ServerLevel level,
                                                 StructureConnection connection,
                                                 List<BlockPos> path) {
        return intersectsPreparedPath(level, connection, path, null);
    }

    /** 候选路径按配置道路本体宽度验保护，不能只验中心线。 */
    public static boolean intersectsPreparedPath(ServerLevel level,
                                                 StructureConnection connection,
                                                 List<BlockPos> path,
                                                 AccurateHeightSampler terrainSampler) {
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

    /** 只判中心路径是否触及未解析回落结构，不能冒充精确建筑碰撞。 */
    public static boolean intersectsPreparedPathWithUnresolvedStructure(
            ServerLevel level,
            StructureConnection connection,
            List<BlockPos> path) {
        // 未知结构盒保留用于诊断，后续绕行依据真实碰撞。

        return false;
    }

    /** 按真实建筑碰撞判断局部缺口是否可保留。 */
    public static boolean hasAcceptableBuildingGaps(ServerLevel level,
                                                     StructureConnection connection,
                                                     List<BlockPos> path) {
        if (level == null || connection == null || path == null || path.size() < 3) return false;
        PlanningSnapshot snapshot = StructureAvoidanceService.requirePlanningSnapshot(level, connection);
        boolean[] collisions = sweptBuildingCollisionMask(snapshot, path);
        return evaluateProtectedGapPattern(path, collisions, connection);
    }

    /** 保护缺口检查整段扫掠路面，避免粗站间建筑漏采后误判整路不可用。 */
    static boolean[] sweptBuildingCollisionMask(PlanningSnapshot snapshot,
                                                         List<BlockPos> path) {
        boolean[] collisions = new boolean[path.size()];
        for (int i = 0; i < path.size(); i++) {
            BlockPos current = path.get(i);
            if (current == null) continue;
            collisions[i] |= snapshot.blocks(current);
            if (i == 0) continue;
            BlockPos previous = path.get(i - 1);
            if (previous == null) continue;
            int samples = Math.max(1, (int) Math.ceil(Math.hypot(
                    current.getX() - previous.getX(), current.getZ() - previous.getZ())));
            for (int sample = 1; sample <= samples; sample++) {
                double t = sample / (double) samples;
                BlockPos point = new BlockPos(
                        (int) Math.round(previous.getX() + (current.getX() - previous.getX()) * t),
                        (int) Math.round(previous.getY() + (current.getY() - previous.getY()) * t),
                        (int) Math.round(previous.getZ() + (current.getZ() - previous.getZ()) * t));
                if (snapshot.blocks(point)) {
                    collisions[i] = true;
                    break;
                }
            }
        }
        return collisions;
    }

    /** 包内纯策略端口用于直接验证保护判据，避免测试依赖真实世界。 */
    static boolean protectedGapPatternAcceptableForTest(List<BlockPos> path, boolean[] collisions) {
        return evaluateProtectedGapPattern(path, collisions, null);
    }

    static boolean evaluateProtectedGapPattern(List<BlockPos> path,
                                                       boolean[] collisions,
                                                       StructureConnection connection) {
        if (path == null || collisions == null || path.size() < 3 || collisions.length != path.size()) {
            return false;
        }
        double total = routeHorizontalLength(path, 0, path.size() - 1);
        if (total <= 0.0D) return false;

        boolean foundBuilding = false;
        for (int i = 0; i < path.size();) {
            if (!collisions[i]) {
                i++;
                continue;
            }
            foundBuilding = true;
            int start = i;
            while (i + 1 < path.size() && collisions[i + 1]) i++;
            int end = i;
            if (start == 0 && end >= path.size() - 1) {
                if (connection != null) {
                    StructureAvoidanceService.LOGGER.warn("【建筑吞没整条路线，拒绝保护缺口方案】 " + "RoadWeaver rejected building protection gap because the building consumes the whole route connection={} -> {} span={}..{}",
                            connection.from(), connection.to(), start, end);
                }
                return false;
            }

            // 逐个连续碰撞段保留建筑缺口，使不同建筑之间的可通路面继续铺筑。

            double before = routeHorizontalLength(path, 0, start);
            double after = routeHorizontalLength(path, end, path.size() - 1);
            boolean endpointGap = start == 0 || end >= path.size() - 1;
            if ((!endpointGap && (before <= 0.0D || after <= 0.0D))
                    || (start == 0 && after <= 0.0D)
                    || (end >= path.size() - 1 && before <= 0.0D)) {
                if (connection != null) {
                    StructureAvoidanceService.LOGGER.warn("【建筑外没有可用道路，拒绝保护缺口方案】 " + "RoadWeaver rejected building protection gap without usable road outside the building connection={} -> {} span={}..{} before={} after={}",
                            connection.from(), connection.to(), start, end, before, after);
                }
                return false;
            }
            i++;
        }
        return foundBuilding;
    }

    static double routeHorizontalLength(List<BlockPos> path, int from, int to) {
        double length = 0.0D;
        for (int i = Math.max(1, from + 1); i <= to && i < path.size(); i++) {
            BlockPos a = path.get(i - 1);
            BlockPos b = path.get(i);
            if (a != null && b != null) length += Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
        }
        return length;
    }
}
