/* 文件职责：路与结构/湖/河的冲突检测 —— 只回答「哪里冲突、冲突多重」。 */
package net.shiroha233.roadweaver.planning.terrain;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.HeightLookup;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.LakeLookup;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.RepairSlice;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.RiverLookup;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.Violation;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static net.shiroha233.roadweaver.planning.terrain.Bounds.key;
import static net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge.planningCollisionBox;

/**
 * 返回首段冲突的起止站、落差和水平长度。结构按保护盒聚类，湖河按实际路幅逐格扫描。
 * 湖岸另查挖填深度，局修时将湖面按半路宽和安全距离外扩后再检查中心线。
 */
final class ConflictDetector {
    static Violation findFirstLakeConstraintConflict(List<BlockPos> path,
                                                     int roadWidth,
                                                     LakeLookup lakes,
                                                     HeightLookup terrain) {
        Violation lake = findFirstLakeConflict(path, roadWidth, lakes);
        Violation shore = findFirstUnstableLakeShoreConflict(path, roadWidth, lakes, terrain);
        if (lake == null) return shore;
        if (shore == null) return lake;
        return lake.start() <= shore.start() ? lake : shore;
    }

    static Violation findFirstLakeClearanceConflict(List<BlockPos> path,
                                                     int roadWidth,
                                                     int clearanceBlocks,
                                                     LakeLookup lakes) {
        if (path == null || path.isEmpty() || lakes == null) return null;
        LakeLookup expanded = expandedLakeLookup(
                lakes, Math.max(1, roadWidth), Math.max(0, clearanceBlocks), new HashMap<>());
        return findFirstMaskConflict(path, expanded);
    }

    static Violation findFirstStructureConflict(List<BlockPos> path) {
        return findFirstStructureConflict(path, AccurateGradeRepairPlanner.STRUCTURE_AHEAD_CLEARANCE_BLOCKS);
    }

    static Violation findFirstStructureConflict(List<BlockPos> path, int structureClearance) {
        if (path == null || path.isEmpty()) return null;
        int clearance = Math.max(0, structureClearance);
        if (StructureAvoidanceService.shouldAvoidPlanning(path.get(0), clearance)) {
            return new Violation(0, Math.min(1, path.size() - 1), 0, 0.0D);
        }
        for (int i = 1; i < path.size(); i++) {
            BlockPos previous = path.get(i - 1);
            BlockPos current = path.get(i);
            if (edgeIntersectsProtected(previous, current, clearance)) {
                return new Violation(i - 1, i, Math.abs(current.getY() - previous.getY()),
                        AccurateGradeRepairPlanner.horizontalDistance(previous, current));
            }
        }
        return null;
    }

    /** 固定端若已在保护范围内，局修从第一处可接回的站开始。终验仍检查原路两端。 */
    static Violation findInteriorStructureConflict(List<BlockPos> path, int clearance) {
        int start = 0;
        int end = path.size() - 1;
        while (start < end && StructureAvoidanceService.shouldAvoidPlanning(path.get(start), clearance)) start++;
        while (end > start && StructureAvoidanceService.shouldAvoidPlanning(path.get(end), clearance)) end--;
        if (end <= start) return null;
        var conflict = findFirstStructureConflict(path.subList(start, end + 1), clearance);
        if (conflict == null || start == 0) return conflict;
        return new Violation(conflict.start() + start, conflict.end() + start, conflict.rise(), conflict.length());
    }

    /** 仅合并触及当前路体的邻近结构碰撞，保持搜索范围有界。 */
    static Violation expandNearbyStructureCluster(List<BlockPos> path,
                                                           Violation first,
                                                           int structureClearance,
                                                           int localDetourBlocks) {
        if (path == null || first == null || path.size() < 2) return first;
        int start = Math.max(0, first.start());
        int end = Math.min(path.size() - 1, first.end());
        BoundingBox cluster = null;
        for (int index = start; index <= end; index++) {
            BoundingBox box = planningCollisionBox(
                    path.get(index), Math.max(0, structureClearance));
            if (box != null) cluster = cluster == null ? box : cluster.encapsulate(box);
        }
        if (cluster == null) return first;
        // 结构聚类按实际道路占地决定，不叠加独立地形采样半径。

        int bodyRadius = StructureRepair.roadBodyRadius();
        cluster = cluster.inflatedBy(Math.max(1, bodyRadius));
        boolean changed;
        do {
            changed = false;
            for (int index = start; index < path.size(); index++) {
                BlockPos point = path.get(index);
                BoundingBox box = point == null ? null
                        : planningCollisionBox(point, Math.max(0, structureClearance));
                // 只有真实碰撞盒的扩展占地触及当前结构簇时才扩窗，路径点位于矩形内不足以推断另一建筑。

                boolean joinsCluster = box != null && cluster.intersects(
                        box.inflatedBy(Math.max(1, bodyRadius)));
                if (joinsCluster && index > end) {
                    // 相邻建筑的查询边界可能链式相接，限制单次结构簇范围，后续修复轮处理其余冲突。

                    if (!structureClusterWindowAllows(path, start, index)) {
                        continue;
                    }
                    end = index;
                    cluster = cluster.encapsulate(box).inflatedBy(Math.max(1, bodyRadius));
                    changed = true;
                }
            }
        } while (changed);
        if (end == first.end()) return first;
        return new Violation(start, end,
                Math.abs(path.get(end).getY() - path.get(start).getY()),
                routeHorizontalLength(path, start, end));
    }

    static double routeHorizontalLength(List<BlockPos> path, int from, int to) {
        double distance = 0.0D;
        for (int i = Math.max(1, from + 1); i <= to && i < path.size(); i++) {
            distance += AccurateGradeRepairPlanner.horizontalDistance(path.get(i - 1), path.get(i));
        }
        return distance;
    }

    /** 按顺序生成有限端点保持窗口，既照顾近端点失败又不越过局部搜索半径。 */
    static List<RepairSlice> structureRepairSlices(List<BlockPos> path,
                                                             Violation conflict,
                                                             BlockPos center,
                                                             int contextBlocks) {
        if (path == null || path.size() < 3 || conflict == null) return List.of();
        int context = Math.max(1, contextBlocks);
        Map<Long, RepairSlice> unique = new LinkedHashMap<>();
        addRepairSlice(unique, path, conflict.start(), conflict.end(), context, center);
        addRepairSlice(unique, path, conflict.start(), conflict.end(), Math.max(8, context / 2), center);
        addRepairSlice(unique, path, conflict.start(), conflict.end(), 8, center);

        // 冲突靠近路端时保留该端锚点，将另一端内移，给进入和离开绕行区留出有效连接。

        if (center != null) {
            int entry = nearestIndexBefore(path, conflict.start(), center, context);
            int exit = nearestIndexAfter(path, conflict.end(), center, context);
            if (entry >= 0 && exit > entry) {
                addRepairSlice(unique, path, entry, exit, 0, center);
            }
        }
        // 局部搜索锁死两个切片端点。缩回受占用的锚点，不能让另一座建筑封住整次搜索。
        int clearance = StructureRepair.roadBodyRadius();
        var usable = new LinkedHashMap<Long, RepairSlice>();
        for (var slice : unique.values()) {
            int start = slice.startIndex();
            int end = slice.endIndex();
            while (start < conflict.start() && StructureAvoidanceService.shouldAvoidPlanning(path.get(start), clearance)) start++;
            while (end > conflict.end() && StructureAvoidanceService.shouldAvoidPlanning(path.get(end), clearance)) end--;
            if (StructureAvoidanceService.shouldAvoidPlanning(path.get(start), clearance)
                    || StructureAvoidanceService.shouldAvoidPlanning(path.get(end), clearance)) continue;
            if (start == slice.startIndex() && end == slice.endIndex()) {
                usable.putIfAbsent(key(start, end), slice);
            } else {
                addRepairSlice(usable, path, start, end, 0, center);
            }
        }
        return List.copyOf(usable.values());
    }

    static void addRepairSlice(Map<Long, RepairSlice> unique,
                                       List<BlockPos> path,
                                       int conflictStart,
                                       int conflictEnd,
                                       int context,
                                       BlockPos center) {
        int start = context <= 0
                ? Math.max(0, conflictStart)
                : walkContextStart(path, conflictStart, context);
        int end = context <= 0
                ? Math.min(path.size() - 1, conflictEnd)
                : walkContextEnd(path, conflictEnd, context);
        if (end - start < 2) return;
        List<BlockPos> slice = new ArrayList<>(path.subList(start, end + 1));
        long key = (((long) start) << 32) ^ (end & 0xffffffffL);
        unique.putIfAbsent(key, new RepairSlice(start, end, slice, center));
    }

    static int nearestIndexBefore(List<BlockPos> path, int from,
                                          BlockPos center, int maxDistance) {
        int best = -1;
        double bestDistance = Double.MAX_VALUE;
        for (int i = Math.max(0, from - 1); i >= 0; i--) {
            double distance = AccurateGradeRepairPlanner.horizontalDistance(path.get(i), center);
            if (distance > maxDistance) {
                if (best >= 0) break;
                // 仅沿本地路段寻找圆内锚点，避免跨过无关远段重新进入搜索圈。

                break;
            }
            if (distance < bestDistance) {
                best = i;
                bestDistance = distance;
            }
        }
        return best;
    }

    static int nearestIndexAfter(List<BlockPos> path, int from,
                                         BlockPos center, int maxDistance) {
        int best = -1;
        double bestDistance = Double.MAX_VALUE;
        for (int i = Math.min(path.size() - 1, from + 1); i < path.size(); i++) {
            double distance = AccurateGradeRepairPlanner.horizontalDistance(path.get(i), center);
            if (distance > maxDistance) {
                if (best >= 0) break;
                break;
            }
            if (distance < bestDistance) {
                best = i;
                bestDistance = distance;
            }
        }
        return best;
    }

    static boolean sameHorizontalPath(List<BlockPos> first, List<BlockPos> second) {
        if (first == null || second == null || first.size() != second.size()) return false;
        for (int i = 0; i < first.size(); i++) {
            BlockPos a = first.get(i);
            BlockPos b = second.get(i);
            if (a == null || b == null || a.getX() != b.getX() || a.getZ() != b.getZ()) return false;
        }
        return true;
    }

    static boolean sameFullPath(List<BlockPos> first, List<BlockPos> second) {
        if (first == null || second == null || first.size() != second.size()) return false;
        for (int i = 0; i < first.size(); i++) {
            if (!first.get(i).equals(second.get(i))) return false;
        }
        return true;
    }

    static boolean structureClusterWindowAllows(List<BlockPos> path, int start, int candidateEnd) {
        return routeHorizontalLength(path, start, candidateEnd)
                <= AccurateGradeRepairPlanner.MAX_STRUCTURE_CLUSTER_SPAN_BLOCKS;
    }

    static Violation findFirstLakeConflict(List<BlockPos> path, int roadWidth, LakeLookup lakes) {
        return lakes == null ? null : firstWaterConflict(path, roadWidth, lakes::isLake);
    }

    static Violation findFirstRiverConflict(List<BlockPos> path, int roadWidth, RiverLookup channels) {
        return channels == null ? null : firstWaterConflict(path, roadWidth, channels::isChannel);
    }

    @FunctionalInterface
    private interface WaterMask {
        boolean contains(int x, int z);
    }

    /** 首站检查方形占地，后续站检查入边的全幅。首个连续冲突段结束即可返回。 */
    private static Violation firstWaterConflict(List<BlockPos> path, int width, WaterMask water) {
        if (path == null || path.isEmpty()) return null;
        int first = pointIntersectsWater(path.getFirst(), width, water) ? 0 : -1;
        int end = 0;
        for (int index = 1; index < path.size(); index++) {
            if (edgeIntersectsWater(path.get(index - 1), path.get(index), width, water)) {
                if (first < 0) first = index;
                end = index;
            } else if (first >= 0) {
                break;
            }
        }
        if (first < 0) return null;
        int start = Math.max(0, first - 1);
        return new Violation(start, end,
                Math.abs(path.get(end).getY() - path.get(start).getY()),
                AccurateGradeRepairPlanner.horizontalDistance(path.get(start), path.get(end)));
    }

    static boolean isRiverRepairAccepted(List<BlockPos> candidate, int roadWidth, RiverLookup channels) {
        return RepairAcceptance.isAccepted(candidate) && findFirstRiverConflict(candidate, roadWidth, channels) == null;
    }

    static boolean edgeIntersectsRiver(BlockPos from, BlockPos to, int roadWidth, RiverLookup channels) {
        return edgeIntersectsWater(from, to, roadWidth, channels::isChannel);
    }

    private static boolean edgeIntersectsWater(BlockPos from, BlockPos to, int roadWidth, WaterMask water) {
        double dx = to.getX() - from.getX();
        double dz = to.getZ() - from.getZ();
        double horizontal = Math.hypot(dx, dz);
        int samples = Math.max(1, (int) Math.ceil(horizontal));
        double normalX = horizontal < 0.001D ? 1.0D : -dz / horizontal;
        double normalZ = horizontal < 0.001D ? 0.0D : dx / horizontal;
        int halfWidth = Math.max(0, roadWidth / 2);
        for (int sample = 0; sample <= samples; sample++) {
            double t = sample / (double) samples;
            double centerX = from.getX() + dx * t;
            double centerZ = from.getZ() + dz * t;
            for (int offset = -halfWidth; offset <= halfWidth; offset++) {
                int x = (int) Math.round(centerX + normalX * offset);
                int z = (int) Math.round(centerZ + normalZ * offset);
                if (water.contains(x, z)) return true;
            }
        }
        return false;
    }

    private static boolean pointIntersectsWater(BlockPos point, int roadWidth, WaterMask water) {
        int halfWidth = Math.max(0, roadWidth / 2);
        for (int dx = -halfWidth; dx <= halfWidth; dx++) {
            for (int dz = -halfWidth; dz <= halfWidth; dz++) {
                if (water.contains(point.getX() + dx, point.getZ() + dz)) return true;
            }
        }
        return false;
    }

    static Violation findFirstUnstableLakeShoreConflict(List<BlockPos> path,
                                                                 int roadWidth,
                                                                 LakeLookup lakes,
                                                                 HeightLookup terrain) {
        if (path == null || path.size() < 2 || lakes == null || terrain == null) return null;
        for (int index = 1; index < path.size(); index++) {
            BlockPos previous = path.get(index - 1);
            BlockPos current = path.get(index);
            if (edgeIntersectsUnstableLakeShore(previous, current, roadWidth, lakes, terrain)) {
                return new Violation(index - 1, index,
                        Math.abs(current.getY() - previous.getY()),
                        AccurateGradeRepairPlanner.horizontalDistance(previous, current));
            }
        }
        return null;
    }

    static Violation findFirstMaskConflict(List<BlockPos> path, LakeLookup mask) {
        if (path == null || path.isEmpty() || mask == null) return null;
        if (mask.isLake(path.getFirst().getX(), path.getFirst().getZ())) {
            return new Violation(0, 0, 0, 0.0D);
        }
        for (int index = 1; index < path.size(); index++) {
            BlockPos previous = path.get(index - 1);
            BlockPos current = path.get(index);
            if (edgeIntersectsMask(previous, current, mask)) {
                return new Violation(index - 1, index,
                        Math.abs(current.getY() - previous.getY()),
                        AccurateGradeRepairPlanner.horizontalDistance(previous, current));
            }
        }
        return null;
    }

    static boolean edgeIntersectsMask(BlockPos from,
                                              BlockPos to,
                                              LakeLookup mask) {
        double horizontal = AccurateGradeRepairPlanner.horizontalDistance(from, to);
        int samples = Math.max(1, (int) Math.ceil(horizontal));
        for (int sample = 0; sample <= samples; sample++) {
            double t = sample / (double) samples;
            int x = (int) Math.round(from.getX() + (to.getX() - from.getX()) * t);
            int z = (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * t);
            if (mask.isLake(x, z)) return true;
        }
        return false;
    }

    static LakeLookup expandedLakeLookup(LakeLookup lakes,
                                                 int roadWidth,
                                                 int clearanceBlocks,
                                                 Map<Long, Boolean> cache) {
        int radius = Math.max(0, roadWidth / 2) + Math.max(0, clearanceBlocks);
        return (x, z) -> cache.computeIfAbsent(key(x, z), ignored -> {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (lakes.isLake(x + dx, z + dz)) return true;
                }
            }
            return false;
        });
    }

    static boolean edgeIntersectsUnstableLakeShore(BlockPos from,
                                                            BlockPos to,
                                                            int roadWidth,
                                                            LakeLookup lakes,
                                                            HeightLookup terrain) {
        double dx = to.getX() - from.getX();
        double dz = to.getZ() - from.getZ();
        double horizontal = Math.hypot(dx, dz);
        int samples = Math.max(1, (int) Math.ceil(horizontal));
        double normalX = horizontal < 0.001D ? 1.0D : -dz / horizontal;
        double normalZ = horizontal < 0.001D ? 0.0D : dx / horizontal;
        int halfWidth = Math.max(0, roadWidth / 2);
        int shoreProbe = halfWidth + AccurateGradeRepairPlanner.LAKE_SHORE_PROBE_BLOCKS;
        for (int sample = 0; sample <= samples; sample++) {
            double t = sample / (double) samples;
            double centerX = from.getX() + dx * t;
            double centerZ = from.getZ() + dz * t;
            boolean nearLake = false;
            for (int offset = -shoreProbe; offset <= shoreProbe; offset++) {
                int x = (int) Math.round(centerX + normalX * offset);
                int z = (int) Math.round(centerZ + normalZ * offset);
                if (lakes.isLake(x, z)) {
                    nearLake = true;
                    break;
                }
            }
            if (!nearLake) continue;

            int roadY = (int) Math.round(from.getY() + (to.getY() - from.getY()) * t);
            for (int offset = -halfWidth; offset <= halfWidth; offset++) {
                int x = (int) Math.round(centerX + normalX * offset);
                int z = (int) Math.round(centerZ + normalZ * offset);
                int terrainY = terrain.height(x, z);
                if (terrainY - roadY > AccurateGradeRepairPlanner.MAX_LAKE_SHORE_CUT_DEPTH
                        || roadY - terrainY > AccurateGradeRepairPlanner.MAX_LAKE_SHORE_FILL_DEPTH) return true;
            }
        }
        return false;
    }

    static boolean edgeIntersectsProtected(BlockPos from, BlockPos to) {
        return edgeIntersectsProtected(from, to, 0);
    }

    static boolean edgeIntersectsProtected(BlockPos from, BlockPos to, int horizontalClearance) {
        double horizontal = AccurateGradeRepairPlanner.horizontalDistance(from, to);
        int samples = Math.max(1, (int) Math.ceil(horizontal));
        for (int i = 0; i <= samples; i++) {
            double t = i / (double) samples;
            int x = (int) Math.round(from.getX() + (to.getX() - from.getX()) * t);
            int y = (int) Math.round(from.getY() + (to.getY() - from.getY()) * t);
            int z = (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * t);
            if (StructureAvoidanceService.shouldAvoidPlanning(
                    new BlockPos(x, y, z), Math.max(0, horizontalClearance))) return true;
        }
        return false;
    }

    static int walkContextStart(List<BlockPos> path, int index, double blocks) {
        double distance = 0.0D;
        int result = Math.max(0, index);
        while (result > 0 && distance < blocks) {
            distance += AccurateGradeRepairPlanner.horizontalDistance(path.get(result - 1), path.get(result));
            result--;
        }
        return result;
    }

    /** 河流窗口可跨邻近湿段与短干岸，但新增站数有界，避免绕流无限扩张。 */
    static int extendWindowAcrossNearbyWetRuns(List<BlockPos> path,
                                                       int from,
                                                       int direction,
                                                       RiverLookup channels,
                                                       int maxStations) {
        int size = path.size();
        int index = Math.max(0, Math.min(size - 1, from));
        int result = index;
        int dryRun = 0;
        for (int step = 1; step <= maxStations; step++) {
            int next = index + direction * step;
            if (next < 0 || next >= size) break;
            BlockPos point = path.get(next);
            if (point == null) break;
            if (channels.isChannel(point.getX(), point.getZ())) {
                result = next;
                dryRun = 0;
                continue;
            }
            dryRun++;
            // 较长陆地间隔表示后续湿段属于另一组跨水冲突。

            if (dryRun > AccurateGradeRepairPlanner.RIVER_RUN_MERGE_MAX_DRY_STATIONS) break;
        }
        return result;
    }

    static int walkContextEnd(List<BlockPos> path, int index, double blocks) {
        double distance = 0.0D;
        int result = Math.min(path.size() - 1, index);
        while (result + 1 < path.size() && distance < blocks) {
            distance += AccurateGradeRepairPlanner.horizontalDistance(path.get(result), path.get(result + 1));
            result++;
        }
        return result;
    }
}
