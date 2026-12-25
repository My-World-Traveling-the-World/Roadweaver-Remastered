/* 文件职责：查询规划路径的建筑、村庄群与巨树障碍，并按实际路幅裁切结构端点。 */
package net.shiroha233.roadweaver.pathlogic.structures;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.BuildingObstacleMode;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.BuildingObstacleScope;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;


/**
 * BAND 在格点与跨边的四分点、中点、四分之三点按规划道路半径检查建筑。
 * 仅边内命中时，硬禁行作用于该移动边，端点仍可通往其他方向。
 * 软势查询独立读取建筑占用，最终端点裁切使用路段的实际铺设范围。
 */
public final class ObstacleJudge {
    /** 读取本次求解实际激活的快照，避免用另一个线程刚发布的版本做复用凭据。 */
    public static PlanningSnapshot activeRoutingSnapshot() {
        return StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get();
    }

    public static BuildingObstacleMode buildingObstacleMode() {
        return StructureAvoidanceService.BUILDING_OBSTACLE_MODE.get();
    }

    public static BuildingObstacleScope withBuildingObstacleMode(BuildingObstacleMode mode) {
        BuildingObstacleMode previous = StructureAvoidanceService.BUILDING_OBSTACLE_MODE.get();
        StructureAvoidanceService.BUILDING_OBSTACLE_MODE.set(mode == null ? BuildingObstacleMode.PENALTY : mode);
        return () -> StructureAvoidanceService.BUILDING_OBSTACLE_MODE.set(previous);
    }

    /** 直接查询当前快照的建筑施工带，供路线短接等场景使用，独立于建筑避让模式。 */
    public static boolean blocksVerifiedBuilding(BlockPos pos, int horizontalClearance) {
        return StructureAvoidanceService.shouldAvoidPlanning(pos, horizontalClearance);
    }

    /**
     * 罚分模式下此处允许通行，硬避让模式检查建筑，占地最严格的模式再检查村庄群盒。
     * 巨树和改道禁行带另由寻路入口独立检查。
     */
    public static boolean blocksPlanningObstacle(BlockPos pos, int horizontalClearance) {
        if (pos == null) return false;
        // 圣域是空间保护，不受普通建筑软代价模式的放宽影响。
        if (SanctuaryPlanningMask.blocks(pos, horizontalClearance)) return true;
        BuildingObstacleMode mode = StructureAvoidanceService.BUILDING_OBSTACLE_MODE.get();
        if (mode == BuildingObstacleMode.PENALTY) return false;
        if (StructureAvoidanceService.shouldAvoidPlanning(pos, horizontalClearance)) return true;
        return mode == BuildingObstacleMode.HARD_BUILDINGS_AND_CLUSTERS
                && blocksVillageCluster(pos, horizontalClearance);
    }

    /** 同一非端点结构的多片已验证建筑合并成群盒，再按水平余量和施工高度带检查。 */
    public static boolean blocksVillageCluster(BlockPos pos, int horizontalClearance) {
        if (pos == null) return false;
        PlanningSnapshot snapshot = StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get();
        if (!StructureAvoidanceCache.isUsableSnapshot(snapshot)) return false;
        return snapshot.blocksCluster(pos.getX(), pos.getZ(),
                pos.getY() - StructureAvoidanceService.CONSTRUCTION_BELOW, pos.getY() + StructureAvoidanceService.CONSTRUCTION_ABOVE,
                Math.max(0, horizontalClearance));
    }

    /** 按去重后的已验证建筑盒数量设定聚合下限。 */
    static final int VILLAGE_CLUSTER_MIN_PIECES = 3;
    static final int CLUSTER_BOX_CACHE_CAP = 16;
    static final ThreadLocal<IdentityHashMap<PlanningSnapshot, Map<StructureOwnerKey, BoundingBox>>>
            CLUSTER_BOX_CACHE = ThreadLocal.withInitial(IdentityHashMap::new);

    /** 当前线程按快照实例复用群盒，达到容量上限时清空再填入新快照。 */
    static Map<StructureOwnerKey, BoundingBox> clusterBoxes(PlanningSnapshot snapshot) {
        if (snapshot == null) return Map.of();
        IdentityHashMap<PlanningSnapshot, Map<StructureOwnerKey, BoundingBox>> cache = CLUSTER_BOX_CACHE.get();
        Map<StructureOwnerKey, BoundingBox> cached = cache.get(snapshot);
        if (cached != null) return cached;
        if (cache.size() >= CLUSTER_BOX_CACHE_CAP) cache.clear();
        Map<StructureOwnerKey, BoundingBox> built = buildClusterBoxes(snapshot);
        cache.put(snapshot, built);
        return built;
    }

    static Map<StructureOwnerKey, BoundingBox> buildClusterBoxes(PlanningSnapshot snapshot) {
        // 同一建筑盒可出现在多个区块桶里，先按所属结构去重再统计。
        Map<StructureOwnerKey, Set<OwnedStructureBox>> pieces = new HashMap<>();
        for (List<OwnedStructureBox> list : snapshot.boxesByChunk().values()) {
            if (list == null) continue;
            for (OwnedStructureBox owned : list) {
                if (owned == null || owned.box() == null) continue;
                StructureOwnerKey owner = owned.owner();
                if (owner == null || snapshot.ownsEndpoint(owner)) continue;
                // 被端点豁免的建筑不参与绕行簇，没必要解析真实占用。
                if (!WorldgenAvoidance.isVerifiedBuilding(owned)) continue;
                pieces.computeIfAbsent(owner, ignored -> new LinkedHashSet<>()).add(owned);
            }
        }
        Map<StructureOwnerKey, BoundingBox> clusters = new HashMap<>();
        for (Map.Entry<StructureOwnerKey, Set<OwnedStructureBox>> entry : pieces.entrySet()) {
            if (entry.getValue().size() < VILLAGE_CLUSTER_MIN_PIECES) continue;
            int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            for (OwnedStructureBox owned : entry.getValue()) {
                BoundingBox box = owned.box();
                minX = Math.min(minX, box.minX());
                minY = Math.min(minY, box.minY());
                minZ = Math.min(minZ, box.minZ());
                maxX = Math.max(maxX, box.maxX());
                maxY = Math.max(maxY, box.maxY());
                maxZ = Math.max(maxZ, box.maxZ());
            }
            clusters.put(entry.getKey(), new BoundingBox(minX, minY, minZ, maxX, maxY, maxZ));
        }
        return clusters;
    }

    /** 返回拒绝规划样本的保护部件，保留原因而不改避让行为。 */
    public static String describePlanningCollision(BlockPos pos) {
        PlanningSnapshot snapshot = StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get();
        if (SanctuaryPlanningMask.blocks(pos, snapshot == null ? 0 : snapshot.roadRadius())) return "sanctuary";
        // 快照缺失或仅有空哨兵时单列诊断，避免误判为已核实无冲突。
        return StructureAvoidanceCache.isUsableSnapshot(snapshot)
                ? snapshot.describeCollision(pos)
                : "no-active-snapshot";
    }

    /** 诊断一条规划边上首个受保护采样点，避免只报不可达。 */
    public static String describePlanningCollision(BlockPos from, BlockPos to) {
        PlanningSnapshot snapshot = StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get();
        return StructureAvoidanceCache.isUsableSnapshot(snapshot)
                ? snapshot.describeCollision(from, to)
                : "no-active-snapshot";
    }

    /** 返回冲突位置所属结构盒，供局部修复定位。 */
    public static BoundingBox planningCollisionBox(BlockPos pos, int horizontalClearance) {
        PlanningSnapshot snapshot = StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get();
        if (!StructureAvoidanceCache.isUsableSnapshot(snapshot) || pos == null) return null;
        int minY = pos.getY() - StructureAvoidanceService.CONSTRUCTION_BELOW;
        int maxY = PlanningSnapshot.planningClearanceTop(pos.getY());
        int radius = Math.max(0, horizontalClearance);
        OwnedStructureBox owned = snapshot.findBuildingCollision(
                pos.getX(), pos.getZ(), minY, maxY, radius);
        if (owned == null) {
            // 实体建筑未命中时再按通用冲突条件取盒，供局部绕行定位。
            owned = snapshot.findCollision(pos.getX(), pos.getZ(), minY, maxY, radius);
        }
        return owned == null ? null : owned.collisionBox();
    }

    /** 端点道路可进入村庄空地，实际路面将触及已确认建筑体素前停止。 */
    public static List<RoadSegmentPlacement> stopAtVillageBuilding(ServerLevel level,
                                                                   StructureConnection connection,
                                                                   List<RoadSegmentPlacement> segments) {
        if (level == null || connection == null || segments == null || segments.size() < 3) return segments;
        PlanningSnapshot snapshot = StructureAvoidanceService.requirePlanningSnapshot(level, connection);
        return snapshot.stopAtVillageBuilding(connection, segments);
    }

    /** 选择替代入口时仍限定在这条连接所属的村庄边界。 */
    public static BoundingBox villageApproachBox(ServerLevel level, StructureConnection connection,
                                                 BlockPos position, boolean fromStart) {
        return StructureAvoidanceService.requirePlanningSnapshot(level, connection).villageApproachBox(connection, position, fromStart);
    }

    /** 粗规划只用已经发布的村庄盒，预测不足时沿用原始端点。 */
    public static BoundingBox activeVillageApproachBox(StructureConnection connection, boolean fromStart) {
        return activeVillageApproachBox(connection, fromStart ? connection.from() : connection.to(), fromStart);
    }

    /** 精修使用实际入口匹配村盒，路线反向拼接时也能找到正确的端点结构。 */
    public static BoundingBox activeVillageApproachBox(StructureConnection connection, BlockPos position, boolean fromStart) {
        var snapshot = activeRoutingSnapshot();
        return snapshot == null ? null : snapshot.villageApproachBox(connection, position, fromStart);
    }

    /** 未生成RoadData宽度前使用规划道路半径，避免中心线被当成零宽道路。 */
    public static int planningRoadRadius() {
        int width = Math.max(1, ConfigService.routeSettings().roadAppearance().roadWidth());
        return Math.max(0, (int) Math.ceil(width / 2.0D));
    }

    /** 与 BAND 同源；绕坡候选也须在展开前取一次巨树的只读保护快照。 */
    public static net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation.PlanningMask planningTreeMask(
            ServerLevel level, int minX, int minZ, int maxX, int maxZ, int radius) {
        return net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation.planningMask(
                level, minX, minZ, maxX, maxZ, radius);
    }

    /** 从两端裁去整幅触及端点建筑的连续站。裁切后不足两站时返回空引用。 */
    public static List<RoadSegmentPlacement> stopAtEndpointBuilding(ServerLevel level,
                                                                    StructureConnection connection,
                                                                    List<RoadSegmentPlacement> segments) {
        if (level == null || connection == null || segments == null || segments.size() < 3) return segments;
        PlanningSnapshot snapshot = StructureAvoidanceService.requirePlanningSnapshot(level, connection);
        int firstSafe = 0;
        while (firstSafe < segments.size()
                && snapshot.blocksEndpointBuildingSegmentFootprint(segments.get(firstSafe))) firstSafe++;
        int lastSafe = segments.size() - 1;
        while (lastSafe >= firstSafe
                && snapshot.blocksEndpointBuildingSegmentFootprint(segments.get(lastSafe))) lastSafe--;
        if (firstSafe == 0 && lastSafe == segments.size() - 1) return segments;
        if (firstSafe > lastSafe || lastSafe - firstSafe + 1 < 2) {
            StructureAvoidanceService.LOGGER.warn("【端点建筑占据整条路线，拒绝该连接】 " + "RoadWeaver endpoint building consumed the complete route connection={}->{}",
                    connection.from(), connection.to());
            return null;
        }
        List<RoadSegmentPlacement> clipped = List.copyOf(segments.subList(firstSafe, lastSafe + 1));
        StructureAvoidanceService.LOGGER.info("【建筑端点接近段已裁到最后安全站点】 " + "RoadWeaver stopped structure endpoint approach at last safe station connection={}->{} "
                        + "segments={} -> {} firstTrim={} lastTrim={}",
                connection.from(), connection.to(), segments.size(), clipped.size(),
                firstSafe, segments.size() - 1 - lastSafe);
        return clipped;
    }
}
