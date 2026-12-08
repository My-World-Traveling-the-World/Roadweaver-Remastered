/* 文件职责：冲突采样窗口 —— 找出需要局部重规划的路段并合并相邻窗口。 */
package net.shiroha233.roadweaver.planning;
import java.util.*;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.planning.RoadPlanningService.LocalSamplingWindow;

/** 管理冲突窗口的局部候选、缺口提示与修复范围。 */
public final class ConflictWindowOps {
    static List<LocalSamplingWindow> conflictSamplingWindows(ServerLevel level, StructureConnection connection,
            int padding, List<BlockPos> path, BlockPos profileCenter) {
        List<LocalSamplingWindow> windows = new ArrayList<>();
        for (BlockPos hintedCenter : RoadPlanningService.consumeProtectedGapHints(level, connection)) {
            windows.add(windowForConflictCenter(hintedCenter, padding));
        }
        if (!windows.isEmpty()) {
            RoadPlanningService.LOGGER.info("【局部精修使用已保存的保护缺口提示】 " + "RoadWeaver local refinement using persisted protected-gap hints "
                            + "windows={} radius={} connection={}->{}",
                    windows.size(), padding, connection.from(), connection.to());
        }

        // 精确纵断面已定位失败时，保留已有保护缺口，但不因粗采 Y 的假跳变扩大精采范围。
        if (profileCenter != null) {
            windows.add(windowForConflictCenter(profileCenter, padding));
            return mergeNearbyWindows(windows, padding);
        }
        if (path.size() < 2) {
            return mergeNearbyWindows(windows, padding);
        }
        int runStart = -1;
        int runEnd = -1;
        // 结构快照已包含道路实际宽度，地形查询半径不再叠加为建筑避让半径。

        try (StructureAvoidanceService.PlanningScope ignored =
                     StructureAvoidanceService.activatePlanningSnapshot(level, connection)) {
            for (int i = 0; i < path.size(); i++) {
                BlockPos point = path.get(i);
                boolean structureConflict = point != null
                        && (StructureAvoidanceService.shouldAvoidPlanning(point)
                        || pathEdgeConflicts(path, i));
                boolean gradeConflict = false;
                if (i > 0 && point != null && path.get(i - 1) != null) {
                    BlockPos previous = path.get(i - 1);
                    double horizontal = Math.hypot(point.getX() - previous.getX(),
                            point.getZ() - previous.getZ());
                    int vertical = Math.abs(point.getY() - previous.getY());
                    // 普通粗路径允许少量升高，只有明显突跳才形成局部高度修复窗口。

                    gradeConflict = vertical >= 4 || (horizontal > 0.0D && vertical > horizontal * 1.5D);
                }
                boolean conflict = structureConflict || gradeConflict;
                if (conflict) {
                    if (runStart < 0) runStart = i;
                    runEnd = i;
                } else if (runStart >= 0) {
                    windows.add(windowForPathRange(path, runStart, runEnd, padding));
                    runStart = -1;
                    runEnd = -1;
                }
            }
        }
        if (runStart >= 0) windows.add(windowForPathRange(path, runStart, runEnd, padding));
        List<LocalSamplingWindow> merged = mergeNearbyWindows(windows, padding);
        if (merged.isEmpty()) {
            // 精确施工预检发现粗稿未显示的深洼地时，使用生成器记录的真实冲突站建立局部窗口。

            BlockPos hintedConflict = RoadPathCalculator.consumeConstructionConflictHint(connection);
            if (hintedConflict != null) {
                merged = List.of(windowForConflictCenter(hintedConflict, padding));
                RoadPlanningService.LOGGER.info("【局部精修已恢复最终施工冲突提示】 " + "RoadWeaver local refinement recovered final construction conflict hint: "
                                + "center={} radius={} connection={}->{}",
                        hintedConflict, padding, connection.from(), connection.to());
            }
        }
        if (merged.isEmpty()) {
            RoadPlanningService.LOGGER.info("【没有识别出局部冲突走廊，跳过额外采样】 " + "RoadWeaver local refinement found no conflict corridor: route={}->{} pathNodes={} "
                            + "action=skip_sampling",
                    connection.from(), connection.to(), path.size());
        }
        return merged;
    }

    public static LocalSamplingWindow windowForConflictCenter(BlockPos center, int padding) {
        int radius = Math.max(1, padding);
        return new LocalSamplingWindow(new int[]{
                PlanningBoundsOps.saturatingAdd(center.getX(), -radius),
                PlanningBoundsOps.saturatingAdd(center.getZ(), -radius),
                PlanningBoundsOps.saturatingAdd(center.getX(), radius),
                PlanningBoundsOps.saturatingAdd(center.getZ(), radius)}, center, radius);
    }

    /** 检查粗节点间扫掠线，避免建筑藏在相邻采样点之间。 */
    public static boolean pathEdgeConflicts(List<BlockPos> path, int index) {
        if (path == null || index <= 0 || index >= path.size()) return false;
        BlockPos from = path.get(index - 1);
        BlockPos to = path.get(index);
        if (from == null || to == null) return false;
        int samples = Math.max(1, (int) Math.ceil(Math.hypot(
                to.getX() - from.getX(), to.getZ() - from.getZ())));
        for (int sample = 0; sample <= samples; sample++) {
            double t = sample / (double) samples;
            BlockPos probe = new BlockPos(
                    (int) Math.round(from.getX() + (to.getX() - from.getX()) * t),
                    (int) Math.round(from.getY() + (to.getY() - from.getY()) * t),
                    (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * t));
            if (StructureAvoidanceService.shouldAvoidPlanning(probe)) return true;
        }
        return false;
    }

    public static LocalSamplingWindow windowForPathRange(List<BlockPos> path, int start, int end, int padding) {
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (int i = Math.max(0, start); i <= Math.min(end, path.size() - 1); i++) {
            BlockPos point = path.get(i);
            if (point == null) continue;
            minX = Math.min(minX, point.getX());
            minZ = Math.min(minZ, point.getZ());
            maxX = Math.max(maxX, point.getX());
            maxZ = Math.max(maxZ, point.getZ());
        }
        if (minX == Integer.MAX_VALUE) return new LocalSamplingWindow(new int[]{0, 0, 0, 0}, null, 0);
        BlockPos first = path.get(Math.max(0, start));
        BlockPos last = path.get(Math.min(end, path.size() - 1));
        BlockPos center = new BlockPos(
                Math.floorDiv(first.getX() + last.getX(), 2),
                Math.floorDiv(first.getY() + last.getY(), 2),
                Math.floorDiv(first.getZ() + last.getZ(), 2));
        return new LocalSamplingWindow(new int[]{
                PlanningBoundsOps.saturatingAdd(minX, -padding),
                PlanningBoundsOps.saturatingAdd(minZ, -padding),
                PlanningBoundsOps.saturatingAdd(maxX, padding),
                PlanningBoundsOps.saturatingAdd(maxZ, padding)}, center, padding);
    }

    public static List<LocalSamplingWindow> mergeNearbyWindows(List<LocalSamplingWindow> windows, int padding) {
        if (windows == null || windows.isEmpty()) return List.of();
        // 同一建筑的起止、中点及相邻保护列靠得很近，合并这些窗口中心，独立建筑仍分开处理。

        //
        // 0.8.316：合并半径从 padding/4（=25）放大到 localRepairWindowClusterRadiusBlocks
        // （默认 50）。同一条路的相邻冲突中心常相距 30~60 格，圆几乎完全重叠，却各自
        // 跑一遍完整的局部重规划（step=2 圆内 A* + 粗地形预检 + 隧道重路由 + 走廊快照）。
        // 圆内 A* 的节点数由半径决定、与圆里有几个冲突无关，所以合并成更少的圆是
        // "单次成本不变、次数减少"。设 0/负数恢复旧阈值。
        int configuredClusterRadius = 0;
        try {
            configuredClusterRadius = ConfigService.get().planning().localRepairWindowClusterRadiusBlocks();
        } catch (Throwable ignored) {
        }
        int clusterRadius = configuredClusterRadius > 0
                ? configuredClusterRadius
                : Math.max(8, Math.min(32, padding / 4));
        List<LocalSamplingWindow> result = new ArrayList<>();
        for (LocalSamplingWindow current : windows) {
            if (current == null || current.bounds().length < 4) continue;
            boolean merged = false;
            for (int index = 0; index < result.size(); index++) {
                LocalSamplingWindow existing = result.get(index);
                if (existing.center() == null || current.center() == null) continue;
                long dx = (long) existing.center().getX() - current.center().getX();
                long dz = (long) existing.center().getZ() - current.center().getZ();
                if (dx * dx + dz * dz <= (long) clusterRadius * clusterRadius) {
                    BlockPos a = existing.center();
                    BlockPos b = current.center();
                    BlockPos midpoint = new BlockPos(
                            Math.floorDiv(a.getX() + b.getX(), 2),
                            Math.floorDiv(a.getY() + b.getY(), 2),
                            Math.floorDiv(a.getZ() + b.getZ(), 2));
                    result.set(index, windowForConflictCenter(midpoint, padding));
                    merged = true;
                    break;
                }
            }
            if (!merged) result.add(current);
        }
        return List.copyOf(result);
    }

    public static int[] initialSamplingBounds(
            ServerLevel level, List<StructureConnection> connections) {
        if (level == null) return new int[]{0, 0, 0, 0};
        ModConfig config = ConfigService.get();
        int radiusChunks = Math.max(1, config.planning().initialPlanRadiusChunks());
        BlockPos spawn = level.getSharedSpawnPos();
        int cx = spawn.getX() >> 4;
        int cz = spawn.getZ() >> 4;
        int minX = (cx - radiusChunks) * 16;
        int maxX = (cx + radiusChunks) * 16;
        int minZ = (cz - radiusChunks) * 16;
        int maxZ = (cz + radiusChunks) * 16;
        return PlanningBoundsOps.boundsIncludingConnections(minX, minZ, maxX, maxZ, connections);
    }

    /** 候选及绕行的采样矩形有界合并，防止局部失败膨胀成全域扫描。 */
    public static int[] samplingBoundsForConnections(
            List<StructureConnection> connections, int paddingBlocks) {
        int[] bounds = PlanningBoundsOps.boundsIncludingConnections(0, 0, 0, 0, connections);
        int padding = Math.max(0, paddingBlocks);
        return new int[]{
                PlanningBoundsOps.saturatingAdd(bounds[0], -padding),
                PlanningBoundsOps.saturatingAdd(bounds[1], -padding),
                PlanningBoundsOps.saturatingAdd(bounds[2], padding),
                PlanningBoundsOps.saturatingAdd(bounds[3], padding)};
    }

    /** 失败路线只提取端点走廊窗口，不无条件重采完整地图。 */
    public static int[] samplingBoundsForConnection(
            StructureConnection connection, int paddingBlocks) {
        if (connection == null) return new int[]{0, 0, 0, 0};
        int minX = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        BlockPos from = connection.from();
        BlockPos to = connection.to();
        if (from != null) {
            minX = Math.min(minX, from.getX());
            minZ = Math.min(minZ, from.getZ());
            maxX = Math.max(maxX, from.getX());
            maxZ = Math.max(maxZ, from.getZ());
        }
        if (to != null) {
            minX = Math.min(minX, to.getX());
            minZ = Math.min(minZ, to.getZ());
            maxX = Math.max(maxX, to.getX());
            maxZ = Math.max(maxZ, to.getZ());
        }
        if (minX == Integer.MAX_VALUE) return new int[]{0, 0, 0, 0};
        int padding = Math.max(0, paddingBlocks);
        return new int[]{
                PlanningBoundsOps.saturatingAdd(minX, -padding),
                PlanningBoundsOps.saturatingAdd(minZ, -padding),
                PlanningBoundsOps.saturatingAdd(maxX, padding),
                PlanningBoundsOps.saturatingAdd(maxZ, padding)};
    }
}
