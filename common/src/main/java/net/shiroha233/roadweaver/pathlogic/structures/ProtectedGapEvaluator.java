/* 文件职责：按建筑占地、过路村庄、双巨构和长城群系路幅生成持久保护缺口。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import net.shiroha233.roadweaver.compat.GreatWallRoadGuard;


/** 合并建筑快照与长城群系保护，保留缺口站序并区分需要修复的建筑断口。 */
public final class ProtectedGapEvaluator {
    static ObstacleJudge.WallMask planningWallMask(int minX, int minZ, int maxX, int maxZ, int radius) {
        if (!GreatWallRoadGuard.biomeMayIntersect(minX - radius, minZ - radius, maxX + radius, maxZ + radius)) {
            return null;
        }
        return (x, z) -> GreatWallRoadGuard.biomeExcludesRoad(x, z, radius);
    }

    private static final String WALL_BIOME = "wall-biome";
    private static final String BUILDING = "building-protection";

    public static String describePreparedProtection(ServerLevel level, StructureConnection connection,
                                                      List<RoadSegmentPlacement> segments) {
        if (!ConfigService.routeSettings().structureAvoidanceEnabled()) {
            return "buildings=disabled,gaps=" + protectedGapSpans(level, connection, segments).size();
        }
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
        var sanctuary = SanctuaryPlanningMask.forLevel(level);
        var snapshot = ConfigService.routeSettings().structureAvoidanceEnabled()
                ? StructureAvoidanceService.requirePlanningSnapshot(level, connection) : null;
        for (RoadSegmentPlacement segment : segments) {
            if (sanctuary != null && sanctuary.hits(segment)) return true;
            if (snapshot != null && snapshot.blocksSegmentFootprint(segment)) return true;
        }
        return false;
    }

    /** 巨构和长城独立于建筑开关，分别留存依据，避免刷新长城缺口时擦掉巨构保护。 */
    public static List<RoadSpan> protectedGapSpans(ServerLevel level,
                                                    StructureConnection connection,
                                                    List<RoadSegmentPlacement> segments) {
        return protectedGapSpans(level, connection, segments, false);
    }

    /** 自动施工的建筑占地由求坡后的三维终验处理，预先停铺会让终验跳过这一站。 */
    public static List<RoadSpan> protectedGapSpans(ServerLevel level, StructureConnection connection,
            List<RoadSegmentPlacement> segments, boolean deferBuildingFootprints) {
        if (level == null || connection == null || segments == null || segments.size() < 2) return List.of();
        boolean buildings = ConfigService.routeSettings().structureAvoidanceEnabled();
        PlanningSnapshot snapshot = buildings
                ? StructureAvoidanceService.requirePlanningSnapshot(level, connection) : PlanningSnapshot.EMPTY;
        var existing = protectedGapSpans(segments, snapshot, buildings, GreatWallRoadGuard::biomeExcludesRoad,
                deferBuildingFootprints);
        var sanctuary = SanctuaryPlanningMask.forLevel(level);
        if (sanctuary == null) return existing;
        boolean[] hits = new boolean[segments.size()];
        boolean found = false;
        for (int i = 0; i < hits.length; i++) {
            hits[i] = sanctuary.hits(segments.get(i));
            found |= hits[i];
        }
        if (!found) return existing;
        var centers = segments.stream().map(segment -> segment == null ? null : segment.middlePos()).toList();
        var gaps = new ArrayList<>(existing);
        gaps.addAll(protectedGapSpans(centers, hits, "sanctuary", true));
        return List.copyOf(gaps);
    }

    /** 保护查询只读取已发布索引；路肩进入群系时整站停铺，避免留下半幅路面。 */
    static List<RoadSpan> protectedGapSpans(List<RoadSegmentPlacement> segments,
            PlanningSnapshot snapshot, boolean buildings, BiPredicate<Integer, Integer> wallBiome) {
        return protectedGapSpans(segments, snapshot, buildings, wallBiome, false);
    }

    static List<RoadSpan> protectedGapSpans(List<RoadSegmentPlacement> segments, PlanningSnapshot snapshot,
            boolean buildings, BiPredicate<Integer, Integer> wallBiome, boolean deferBuildingFootprints) {
        if (segments.size() < 2) return List.of();
        var centers = segments.stream().map(segment -> segment == null ? null : segment.middlePos()).toList();
        boolean[] buildingMask = buildings ? snapshot.passThroughVillageGapMask(centers) : null;
        boolean[] wallMask = new boolean[segments.size()];
        boolean wallHit = false;
        for (int i = 0; i < segments.size(); i++) {
            RoadSegmentPlacement segment = segments.get(i);
            if (segment == null) continue;
            wallMask[i] = wallBiomeHits(segment, wallBiome);
            wallHit |= wallMask[i];
            if (buildings && !deferBuildingFootprints) buildingMask[i] |= snapshot.blocksSegmentFootprint(segment);
        }
        // 同站可能既有建筑又有长城。两种依据分别保留，换路肩撤掉墙标记时仍保护建筑。
        String buildingReason = deferBuildingFootprints ? "village-passage" : BUILDING;
        if (!wallHit) return buildings ? protectedGapSpans(centers, buildingMask, buildingReason, false) : List.of();
        var wallGaps = protectedGapSpans(centers, wallMask, WALL_BIOME, true);
        if (!buildings) return wallGaps;
        var buildingGaps = protectedGapSpans(centers, buildingMask, buildingReason, true);
        if (buildingGaps.isEmpty()) return wallGaps;
        var gaps = new ArrayList<>(buildingGaps);
        gaps.addAll(wallGaps);
        return List.copyOf(gaps);
    }

    static boolean approachHitsWall(List<RoadSegmentPlacement> approach, BlockPos path) {
        if (GreatWallRoadGuard.biomeExcludesRoad(path.getX(), path.getZ())) return true;
        return approach.stream().anyMatch(segment -> wallBiomeHits(segment, GreatWallRoadGuard::biomeExcludesRoad));
    }

    private static boolean wallBiomeHits(RoadSegmentPlacement segment, BiPredicate<Integer, Integer> wallBiome) {
        if (segment == null) return false;
        if (segment.positions() != null && !segment.positions().isEmpty()) {
            for (BlockPos column : segment.positions()) {
                if (column != null && wallBiome.test(column.getX(), column.getZ())) return true;
            }
            return false;
        }
        BlockPos center = segment.middlePos();
        return center != null && wallBiome.test(center.getX(), center.getZ());
    }

    /** 绕河或绕楼后重新检查新路幅途经的村庄、长城和巨构，已确认的工程跨度仍按原站序保留。 */
    public static RoadData protectDetour(ServerLevel level, StructureConnection connection, RoadData road) {
        var gaps = protectedGapSpans(level, connection, road.roadSegmentList(), true);
        if (gaps.isEmpty() || road.spans().containsAll(gaps)) return road;
        var spans = new ArrayList<>(road.spans());
        for (var gap : gaps) if (!spans.contains(gap)) spans.add(gap);
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), spans, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 合路、换口和修坡可能改变路幅，发布前以当前路肩精确刷新长城缺口。 */
    public static RoadData retainWallBiomeGaps(RoadData road) {
        if (road == null || !GreatWallRoadGuard.isAvailable()) return road;
        return retainWallBiomeGaps(road, GreatWallRoadGuard::biomeExcludesRoad, GreatWallRoadGuard::canRefreshBiomeGaps);
    }

    static RoadData retainWallBiomeGaps(RoadData road, BiPredicate<Integer, Integer> wallBiome,
            BooleanSupplier published) {
        boolean refresh = road.spans().stream().anyMatch(ProtectedGapEvaluator::isWallGap) && published.getAsBoolean();
        var gaps = protectedGapSpans(road.roadSegmentList(), PlanningSnapshot.EMPTY, false, wallBiome);
        // 扫描期间若遇到停服撤销发布，只补新命中，旧缺口仍能供下次恢复使用。
        boolean replace = refresh && published.getAsBoolean();
        if (replace) {
            if (gaps.equals(road.spans().stream().filter(ProtectedGapEvaluator::isWallGap).toList())) return road;
        } else if (gaps.isEmpty() || road.spans().containsAll(gaps)) return road;
        var spans = new ArrayList<>(road.spans());
        if (replace) spans.removeIf(ProtectedGapEvaluator::isWallGap);
        for (var gap : gaps) if (replace || !spans.contains(gap)) spans.add(gap);
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), spans, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    private static boolean isWallGap(RoadSpan span) {
        return span.type() == SpanType.PROTECTED_GAP && WALL_BIOME.equals(span.reason());
    }

    /** 长城群系内允许断开，建筑局修只比较群系外仍可修复的缺口。 */
    public static ProtectedGapMetrics repairableGapMetrics(RoadData road) {
        if (!GreatWallRoadGuard.isAvailable()) return ProtectedGapMetrics.of(road);
        return repairableGapMetrics(road, GreatWallRoadGuard::biomeExcludesRoad);
    }

    static ProtectedGapMetrics repairableGapMetrics(RoadData road, BiPredicate<Integer, Integer> wallBiome) {
        var savedWallGap = savedWallGapMask(road);
        return ProtectedGapMetrics.of(road, i -> savedWallGap[i]
                || wallBiomeHits(road.roadSegmentList().get(i), wallBiome));
    }

    private static boolean[] savedWallGapMask(RoadData road) {
        int size = road.roadSegmentList().size();
        var saved = new boolean[size];
        if (road.spans().stream().noneMatch(ProtectedGapEvaluator::isWallGap)) return saved;
        var indices = RoadSpanStationIndex.constructionMatch(
                road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList());
        for (var span : road.spans()) {
            if (!isWallGap(span)) continue;
            var from = indices.find(span.start());
            var to = indices.find(span.end());
            if (from != null && to != null) java.util.Arrays.fill(saved, Math.min(from, to), Math.max(from, to) + 1, true);
        }
        return saved;
    }

    /** 将连续受保护站转换为实际跨度；整路被占用时交回空结果。 */
    static List<RoadSpan> protectedGapSpans(List<BlockPos> centers, boolean[] collisions) {
        return protectedGapSpans(centers, collisions, BUILDING, false);
    }

    private static List<RoadSpan> protectedGapSpans(List<BlockPos> centers, boolean[] collisions,
            String reason, boolean retainWholeGap) {
        boolean hasLength = false;
        for (int i = 1; i < centers.size(); i++) {
            var previous = centers.get(i - 1);
            var current = centers.get(i);
            if (previous != null && current != null
                    && (previous.getX() != current.getX() || previous.getZ() != current.getZ())) {
                hasLength = true;
                break;
            }
        }
        if (!hasLength) return List.of();
        List<RoadSpan> result = new ArrayList<>();
        for (int i = 0; i < collisions.length;) {
            if (!collisions[i]) { i++; continue; }
            int start = i;
            while (i + 1 < collisions.length && collisions[i + 1]) i++;
            int end = i;
            // 建筑整路占用沿用原判据；长城群系覆盖整路时仍须保存完整缺口。
            if (!retainWholeGap && start == 0 && end == collisions.length - 1) return List.of();
            BlockPos from = centers.get(start);
            BlockPos to = centers.get(end);
            if (from != null && to != null) result.add(new RoadSpan(from, to, SpanType.PROTECTED_GAP, reason));
            i++;
        }
        return List.copyOf(result);
    }

    /** 借道合并前后比较非端点村庄占用站数，开关关闭或快照未就绪时返回负一。 */
    public static int passThroughVillageCrossings(ServerLevel level,
                                                  StructureConnection connection,
                                                  List<BlockPos> path) {
        if (level == null || connection == null || path == null || path.isEmpty()) return 0;
        if (!ConfigService.routeSettings().planning().passThroughVillageClipping()) return -1;
        PlanningSnapshot snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(StructureAvoidanceService.routeKey(level, connection));
        if (snapshot == null || snapshot == PlanningSnapshot.EMPTY
                || snapshot.boxes() == null || snapshot.boxes().isEmpty()) return -1;
        boolean[] mask = snapshot.passThroughVillageGapMask(path);
        int crossings = 0;
        for (boolean value : mask) if (value) crossings++;
        return crossings;
    }

    /** 长城群系缺口允许保留，其余连续缺口必须完整落在同一侧接入段内。 */
    public static boolean hasOnlyEndpointProtectedGaps(ServerLevel level,
                                                        StructureConnection connection,
                                                        RoadData road) {
        if (connection == null || road == null || road.roadSegmentList().size() < 2) return false;
        var gaps = repairableGapMetrics(road);
        return road.hasProtectedGap() && gaps.internalRuns() == 0;
    }

    /** 沿路径扫掠准备快照的建筑占地，站间按格插值，避免稀疏中心站漏查碰撞。 */
    public static boolean intersectsPreparedPath(ServerLevel level,
            StructureConnection connection, List<BlockPos> path) {
        if (level == null || connection == null || path == null || path.isEmpty()) return false;
        var sanctuary = SanctuaryPlanningMask.forLevel(level);
        var snapshot = ConfigService.routeSettings().structureAvoidanceEnabled()
                ? StructureAvoidanceService.requirePlanningSnapshot(level, connection) : null;
        boolean buildings = snapshot != null && !snapshot.boxes().isEmpty();
        if (sanctuary == null && !buildings) return false;
        int radius = snapshot == null ? ObstacleJudge.planningRoadRadius() : snapshot.roadRadius();
        BlockPos previous = null;
        // 两个判据都只在调用期间读取坐标，插值点不写回粗稿。
        var sample = new BlockPos.MutableBlockPos();
        for (BlockPos current : path) {
            if (current == null) continue;
            boolean checkSanctuary = sanctuary != null
                    && (previous == null || sanctuary.mayIntersectEdge(previous, current, radius));
            if (previous != null && (buildings || checkSanctuary)) {
                double distance = Math.hypot(current.getX() - previous.getX(), current.getZ() - previous.getZ());
                int samples = Math.max(1, (int) Math.ceil(distance));
                for (int i = 1; i < samples; i++) {
                    double t = i / (double) samples;
                    sample.set(
                            (int) Math.round(previous.getX() + (current.getX() - previous.getX()) * t),
                            (int) Math.round(previous.getY() + (current.getY() - previous.getY()) * t),
                            (int) Math.round(previous.getZ() + (current.getZ() - previous.getZ()) * t));
                    if (checkSanctuary && sanctuary.intersects(sample, radius)) return true;
                    if (snapshot != null && snapshot.blocks(sample)) return true;
                }
            }
            // 折点只查一次。即使建筑快照为空也要登记两端，保留整条边的查询范围。
            if (checkSanctuary && sanctuary.intersects(current, radius)) return true;
            if (snapshot != null && snapshot.blocks(current)) return true;
            previous = current;
        }
        return false;
    }

}
