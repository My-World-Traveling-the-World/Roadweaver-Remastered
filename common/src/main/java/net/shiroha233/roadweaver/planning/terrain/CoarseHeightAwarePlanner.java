/* 文件职责：粗规划阶段的 3D 高度感知候选寻路。 */
package net.shiroha233.roadweaver.planning.terrain;

import static net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathfinding.impl.PathfindingHelper;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import net.shiroha233.roadweaver.core.constants.PathfindingConstants;

/** 三维粗候选展开实际Y层，允许地表绕坡或下挖隧道弦，入口仍受坡限约束。
 *
 * Coarse planning fallback that expands real Y levels. It can choose either a
 * surface contour or a lowered tunnel chord through a mountain, so a village
 * at the foot of a cliff is not approached by a single impossible drop.
 */
final class CoarseHeightAwarePlanner {
    private static final int COARSE_TUNNEL_VERTICAL_STEP = 2;
    private static final int COARSE_MIN_BUILD_Y = -64;
    /** 补充候选的预算独立封顶，避免长距离山脊拖慢开局所有路线。 */
    private static final int SURFACE_STATE_LIMIT = 24_000;
    private static final long SURFACE_TIME_LIMIT_NANOS = 300_000_000L;
    private static final int[] SURFACE_OFFSET = {0};
    /** 穿越预测建筑占地的边有独立代价，不可与硬保护终验混淆。 */
    private static final int[][] DIRECTIONS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1},
            {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
    };

    private CoarseHeightAwarePlanner() {
    }

    static List<BlockPos> find(BlockPos start,
                               BlockPos goal,
                               PathTerrainField terrain,
                               PathfindingCostConfig config,
                               int maxExpandedStates,
                               double slopeDeficit) {
        // 缺少爬升距离的隧道与地表候选都需要横向空间，展开数量仍沿用配置上限。
        double extraClimb = slopeDeficit > 0.0D && Double.isFinite(slopeDeficit)
                ? slopeDeficit / surfaceGradeLimit() : 0.0D;
        return find(start, goal, terrain, config, maxExpandedStates,
                false, Double.POSITIVE_INFINITY, null, extraClimb);
    }

    /** 地表只展开单层；没找到可验收的候选，仍可由多层分支规划隧道。 */
    static List<BlockPos> findSurface(ServerLevel level, BlockPos start, BlockPos goal, PathTerrainField terrain,
            PathfindingCostConfig config, int maxExpandedStates, List<BlockPos> baseline, double detourMultiplier) {
        return findSurface(level, start, goal, terrain, config, maxExpandedStates, baseline, detourMultiplier, 0.0D);
    }

    static List<BlockPos> findSurface(ServerLevel level, BlockPos start, BlockPos goal, PathTerrainField terrain,
            PathfindingCostConfig config, int maxExpandedStates, List<BlockPos> baseline, double detourMultiplier,
            double slopeDeficit) {
        double maxLength = 0.0D;
        for (int i = 1; i < baseline.size(); i++) {
            BlockPos a = baseline.get(i - 1), b = baseline.get(i);
            maxLength += Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
        }
        double grade = surfaceGradeLimit();
        double extra = slopeDeficit > 0.0 && Double.isFinite(slopeDeficit) ? slopeDeficit / grade : 0.0;
        // 明确缺接坡距离才给更多展开预算。平地连接仍用原来的搜索预算。
        int stateLimit = extra >= 64.0 ? SURFACE_STATE_LIMIT * 3 : SURFACE_STATE_LIMIT;
        return find(start, goal, terrain, config, Math.min(maxExpandedStates, stateLimit),
                true, surfaceLengthBudget(maxLength, detourMultiplier, slopeDeficit, grade), level, extra);
    }

    static double surfaceLengthBudget(double baseline, double multiplier, double deficit, double grade) {
        double configured = baseline * multiplier;
        if (!(deficit > 0.0D) || !Double.isFinite(deficit)) return configured;
        // 高度缺口除以坡度得到至少还缺多少路程；给转弯留余量，但不扩大状态或时间上限。
        return Math.max(configured, baseline + Math.min(Math.min(baseline, 512.0D), 1.5D * deficit / grade));
    }

    static double surfaceGradeLimit() {
        var appearance = ConfigService.get().roadAppearance();
        double grade = Math.max(0.1D, maxGradeFraction());
        return appearance.slopeLimitEnabled()
                ? Math.min(grade, Math.max(1, appearance.maxSlopeStepPerTwoSegments()) / 2.0D) : grade;
    }

    private static List<BlockPos> find(BlockPos start, BlockPos goal, PathTerrainField terrain,
            PathfindingCostConfig config, int maxExpandedStates, boolean surfaceOnly, double maxLength,
            ServerLevel level, double extraClimb) {
        if (start == null || goal == null || terrain == null || config == null
                || !terrain.contains(start.getX(), start.getZ())
                || !terrain.contains(goal.getX(), goal.getZ())) {
            return null;
        }
        int step = Math.max(1, config.effectivePathGridStep());
        int startX = PathfindingHelper.snapToGrid(start.getX(), step);
        int startZ = PathfindingHelper.snapToGrid(start.getZ(), step);
        int goalX = PathfindingHelper.snapToGrid(goal.getX(), step);
        int goalZ = PathfindingHelper.snapToGrid(goal.getZ(), step);
        if (!terrain.contains(startX, startZ) || !terrain.contains(goalX, goalZ)) {
            return null;
        }
        // 显式入口携带已核实的高度，普通端点仍来自同一个粗地形场。
        int startY = start.getX() == startX && start.getZ() == startZ ? start.getY() : terrain.height(startX, startZ);
        int goalY = goal.getX() == goalX && goal.getZ() == goalZ ? goal.getY() : terrain.height(goalX, goalZ);
        if (surfaceOnly && (terrain.isColumnWater(startX, startZ) || terrain.isColumnWater(goalX, goalZ))) {
            return null;
        }

        Corridor corridor = Corridor.forRoute(startX, startZ, goalX, goalZ, step, extraClimb);
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::score));
        Map<StateKey, Double> best = new HashMap<>();
        Node first = new Node(startX, startY, startZ, -1, 0.0D,
                heuristic(startX, startZ, goalX, goalZ, config), null, 0.0D);
        open.add(first);
        best.put(first.key(), 0.0D);
        int expanded = 0;
        // Read once per search: the hot expansion loop below must not hit the
        // synchronized ConfigService (nor allocate) for every neighbor.
        int[] verticalOffsets = surfaceOnly ? SURFACE_OFFSET : tunnelVerticalOffsets();
        var ban = config.corridorBan();
        boolean hasBan = surfaceOnly && ban != null && !ban.isEmpty();
        int roadRadius = planningRoadRadius();
        // 快照覆盖整个候选走廊，不能让绕坡绕出 BAND 原始查询范围后漏掉巨树。
        int margin = (int) Math.ceil(corridor.lateralLimit() + corridor.endpointPadding());
        var trees = surfaceOnly ? planningTreeMask(level,
                Math.min(startX, goalX) - margin, Math.min(startZ, goalZ) - margin,
                Math.max(startX, goalX) + margin, Math.max(startZ, goalZ) + margin, roadRadius) : null;
        boolean hasTrees = trees != null && !trees.isEmpty();
        // 搜索复用一次判据，避免每展开一个坡度状态都新建捕获对象。
        java.util.function.Predicate<BlockPos> blocks = pos ->
                StructureAvoidanceService.shouldAvoidPlanning(pos, roadRadius)
                        || (surfaceOnly && blocksVillageCluster(pos, roadRadius));
        long started = surfaceOnly ? System.nanoTime() : 0L;
        long budget = extraClimb >= 64.0 ? SURFACE_TIME_LIMIT_NANOS * 3 : SURFACE_TIME_LIMIT_NANOS;
        // Shared grade ceiling (default 0.5): the coarse search must never
        // accept a slope the post-hoc transition check would reject, so a
        // cliff is crossed by ramp/tunnel/bridge instead of a near-vertical
        // shaft that later grade repair cannot fix.
        double maxRisePerBlock = surfaceGradeLimit();
        int quantization = surfaceOnly ? terrain.verticalSampleStep() - 1 : 0;
        var appearance = ConfigService.get().roadAppearance();
        // 折返后的斜向粗网格不能借实际弧长获得施工剖面不允许的额外爬升量。
        boolean byArc = !appearance.slopeLimitEnabled() || appearance.slopeByArcLength();

        while (!open.isEmpty() && expanded < maxExpandedStates) {
            if (surfaceOnly && (expanded & 63) == 0
                    && (Thread.currentThread().isInterrupted() || System.nanoTime() - started >= budget)) {
                return null;
            }
            Node current = open.poll();
            Double known = best.get(current.key());
            if (known == null || current.cost() > known + 0.0001D) continue;
            if (current.x() == goalX && current.z() == goalZ) {
                var path = reconstruct(current, goalX, goalY, goalZ);
                // 回推的高度可能比粗格点高，发布候选前按真实草图高程重验同一保护。
                if (quantization == 0 || reconstructedIsClear(path, blocks, step)) return path;
                continue;
            }
            expanded++;

            for (int direction = 0; direction < DIRECTIONS.length; direction++) {
                int nextX = current.x() + DIRECTIONS[direction][0] * step;
                int nextZ = current.z() + DIRECTIONS[direction][1] * step;
                if (!corridor.contains(nextX, nextZ) || !terrain.contains(nextX, nextZ)) continue;
                double horizontal = Math.hypot(nextX - current.x(), nextZ - current.z());
                // 默认坡限按站计；斜走的栅格不会凭空多出 √2 倍的可铺站数。
                double gradeDistance = byArc ? horizontal : step;
                int riseBudget = (int)Math.floor(maxRisePerBlock * gradeDistance);
                double length = current.length + horizontal;
                if (surfaceOnly && (length + Math.hypot(goalX - nextX, goalZ - nextZ) > maxLength
                        || terrain.isColumnWater(nextX, nextZ)
                        || (hasBan && ban.intersectsSegment(current.x(), current.z(), nextX, nextZ))
                        || (hasTrees && trees.intersects(current.x(), current.z(), nextX, nextZ)))) continue;
                int terrainY = terrain.height(nextX, nextZ);
                boolean goalColumn = nextX == goalX && nextZ == goalZ;
                boolean startColumn = nextX == startX && nextZ == startZ;
                int candidateCount = goalColumn || startColumn ? 1 : verticalOffsets.length;
                for (int candidateIndex = 0; candidateIndex < candidateCount; candidateIndex++) {
                    int nextY = goalColumn ? goalY
                            : startColumn ? startY
                            : surfaceOnly ? terrainY : Math.max(COARSE_MIN_BUILD_Y, terrainY + verticalOffsets[candidateIndex]);
                    int surfaceTop = goalColumn || startColumn ? nextY : nextY + quantization;
                    // 传递前面整条路径的可达高程区间，不能每过一站就重新领取量化余量。
                    int low = Math.max(nextY, current.low - riseBudget);
                    int high = Math.min(surfaceTop, current.high + riseBudget);
                    if (low > high) continue;
                    int rise = Math.max(0, Math.max(nextY - current.high, current.low - surfaceTop));

                    BlockPos currentPos = new BlockPos(current.x(), current.y(), current.z());
                    BlockPos nextPos = new BlockPos(nextX, nextY, nextZ);
                    // Predicted building footprints add a heavy cost instead of
                    // pruning the edge (task 9): the fallback search still
                    // detours, but a corridor with no alternative remains
                    // routable and lets the local repair/gap fallback decide.
                    boolean obstacle = (surfaceOnly && blocks.test(nextPos))
                            || PathfindingHelper.edgeIntersectsPlanningObstacle(currentPos, nextPos, step, blocks);
                    if (surfaceOnly && obstacle) continue;
                    double obstaclePenalty = obstacle ? PathfindingConstants.PLANNING_OBSTACLE_COST : 0.0D;

                    // 地表分支已拒绝水列，避免在热循环重复取水深和群系。
                    PathTerrainField.SampleBundle sample = surfaceOnly ? null : terrain.sampleBundle(nextX, nextZ);
                    double waterPenalty = sample != null && sample.columnWater()
                            ? 2400.0D + sample.waterDepth() * Math.max(1.0D, config.waterDepthWeight())
                            : (terrain.isNearWater(nextX, nextZ, step)
                            ? 120.0D + config.nearWaterCost() : 0.0D);
                    double tunnelPenalty = Math.max(0, terrainY - nextY) * 2.5D;
                    double grade = rise / Math.max(1.0D, horizontal);
                    double turnPenalty = current.direction() < 0 || current.direction() == direction
                            ? 0.0D : 4.0D;
                    double deviation = distanceFromLine(nextX, nextZ, startX, startZ, goalX, goalZ)
                            * config.deviationWeight() / Math.max(1.0D, step);
                    double nextCost = current.cost()
                            + horizontal
                            + rise * 8.0D
                            + tunnelPenalty
                            + grade * grade * 90.0D
                            + waterPenalty
                            + turnPenalty
                            + deviation
                            + obstaclePenalty;

                    // 同坐标但可达区间不同，后续能接的坡也不同，不能互相覆盖。
                    StateKey key = new StateKey(nextX, low, high, nextZ, direction);
                    Double old = best.get(key);
                    if (old != null && old <= nextCost) continue;
                    Node next = new Node(nextX, nextY, nextZ, direction, nextCost,
                            nextCost + heuristic(nextX, nextZ, goalX, goalZ, config), current, length, low, high);
                    best.put(key, nextCost);
                    open.add(next);
                }
            }
        }
        return null;
    }

    private static boolean reconstructedIsClear(List<BlockPos> path,
            java.util.function.Predicate<BlockPos> blocks, int step) {
        for (int i = 1; i < path.size(); i++) {
            if (blocks.test(path.get(i)) || PathfindingHelper.edgeIntersectsPlanningObstacle(
                    path.get(i - 1), path.get(i), step, blocks)) return false;
        }
        return true;
    }

    /** 搜索和过渡共用坡度上限，配置不可取时使用同一默认比例。 */
    static double maxGradeFraction() {
        try {
            return Math.max(0.1D, Math.min(0.9D,
                    ConfigService.get().planning().maxGradeFraction()));
        } catch (Throwable ignored) {
            return 0.5D;
        }
    }

    /** 隧道候选层从地表逐层下移，层数受配置深度限制，避免无限Y状态。
 *
     * Tunnel candidate offsets below the sampled terrain, read once per
     * search. Level 0 is the surface; each further level drops one coarse
     * vertical step until the configured tunnel depth is covered.
     */
    private static int[] tunnelVerticalOffsets() {
        int tunnelDepth;
        try {
            tunnelDepth = Math.max(4, ConfigService.get().planning().tunnelDepthBlocks());
        } catch (Throwable ignored) {
            tunnelDepth = 12;
        }
        int levels = tunnelDepth / COARSE_TUNNEL_VERTICAL_STEP + 1;
        int[] offsets = new int[levels];
        for (int i = 1; i < levels; i++) {
            offsets[i] = -i * COARSE_TUNNEL_VERTICAL_STEP;
        }
        return offsets;
    }

    private static List<BlockPos> reconstruct(Node goal,
                                              int goalX,
                                              int goalY,
                                              int goalZ) {
        List<BlockPos> path = new ArrayList<>();
        int y = goalY;
        for (Node node = goal; node != null; node = node.parent()) {
            // 从锁定的终点回推一组满足整线窗口的高程，不把量化台阶重新写回草图。
            y = Math.clamp(y, node.low, node.high);
            path.add(new BlockPos(node.x(), y, node.z()));
        }
        Collections.reverse(path);
        if (path.isEmpty()) return null;
        path.set(path.size() - 1, new BlockPos(goalX, goalY, goalZ));
        return List.copyOf(path);
    }

    private static double heuristic(int x, int z, int goalX, int goalZ,
                                    PathfindingCostConfig config) {
        double dx = Math.abs(goalX - x);
        double dz = Math.abs(goalZ - z);
        return Math.sqrt(dx * dx + dz * dz) * Math.max(0.5D, config.heuristicWeight());
    }

    private static double distanceFromLine(int x, int z,
                                           int startX, int startZ,
                                           int goalX, int goalZ) {
        double dx = goalX - startX;
        double dz = goalZ - startZ;
        double length = Math.hypot(dx, dz);
        return length < 0.001D
                ? 0.0D
                : Math.abs((x - startX) * dz - (z - startZ) * dx) / length;
    }

    private record StateKey(int x, int low, int high, int z, int direction) {
    }

    private static final class Node {
        private final int x;
        private final int y;
        private final int z;
        private final int direction;
        private final double cost;
        private final double score;
        private final Node parent;
        private final double length;
        private final int low;
        private final int high;

        private Node(int x, int y, int z, int direction, double cost,
                     double score, Node parent, double length) {
            this(x, y, z, direction, cost, score, parent, length, y, y);
        }

        private Node(int x, int y, int z, int direction, double cost,
                     double score, Node parent, double length, int low, int high) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.direction = direction;
            this.cost = cost;
            this.score = score;
            this.parent = parent;
            this.length = length;
            this.low = low;
            this.high = high;
        }

        private int x() { return x; }
        private int y() { return y; }
        private int z() { return z; }
        private int direction() { return direction; }
        private double cost() { return cost; }
        private double score() { return score; }
        private Node parent() { return parent; }
        private StateKey key() { return new StateKey(x, low, high, z, direction); }
    }

    private record Corridor(int startX, int startZ, int goalX, int goalZ,
                            double directLength, double lateralLimit, double endpointPadding) {
        static Corridor forRoute(int startX, int startZ, int goalX, int goalZ, int step, double extraClimb) {
            double dx = goalX - startX;
            double dz = goalZ - startZ;
            double direct = Math.max(1.0D, Math.hypot(dx, dz));
            double lateral = Math.min(640.0D, Math.max(step * 18.0D, direct * 0.50D + extraClimb * 0.75D));
            double padding = Math.max(step * 6.0D, Math.min(144.0D, direct * 0.20D));
            return new Corridor(startX, startZ, goalX, goalZ, direct, lateral, padding);
        }

        boolean contains(int x, int z) {
            double dx = goalX - startX;
            double dz = goalZ - startZ;
            double fromX = x - startX;
            double fromZ = z - startZ;
            double projection = fromX * dx + fromZ * dz;
            if (projection < -endpointPadding * directLength
                    || projection > directLength * directLength + endpointPadding * directLength) {
                return false;
            }
            return Math.abs(fromX * dz - fromZ * dx) / directLength <= lateralLimit;
        }
    }
}
