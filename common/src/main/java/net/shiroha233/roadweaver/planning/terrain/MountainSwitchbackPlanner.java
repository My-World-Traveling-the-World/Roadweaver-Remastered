/* 文件职责：在受限走廊内搜索山地折返路线，按坡度改善和绕行长度决定是否采用。 */
package net.shiroha233.roadweaver.planning.terrain;

import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathfinding.impl.PathfindingHelper;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Predicate;

/** 为持续高山爬升生成连续折返候选。 */
final class MountainSwitchbackPlanner {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int MAX_EXPANDED_STATES = 180_000;
    private static final long MAX_SEARCH_NANOS = 900_000_000L;
    private static final double STEEP_GRADE_TRIGGER = 0.50D;
    private static final double SUSTAINED_GRADE_TRIGGER = 0.25D;
    private static final int MIN_SUSTAINED_STEPS = 4;
    private static final double MAX_BUILDABLE_SURFACE_GRADE = 0.42D;
    // 与坡度超出缓坡基准一整格时的代价同量级，避免盘山的下一条路腿切回上一条。
    private static final double FOLD_COST = 7_000.0D;
    private static final double MAX_ROUTE_LENGTH_MULTIPLIER = 2.35D;
    private static final double ACCEPTED_MAX_GRADE_IMPROVEMENT = 0.08D;
    private static final double LOCAL_RISE_WINDOW_BLOCKS = 12.0D;
    private static final int LOCAL_RISE_TRIGGER_BLOCKS = 10;
    private static final int LOCAL_CONTEXT_BLOCKS = 48;
    private static final int MAX_LOCAL_REPAIRS = 4;
    private static final int LOCAL_MAX_EXPANDED_STATES = 70_000;
    private static final long LOCAL_MAX_SEARCH_NANOS = 400_000_000L;
    private static final int[][] DIRECTIONS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1},
            {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
    };
    /** 八方向长度固定，避免盘山展开的每条边重复计算方向范数。 */
    private static final double[] DIRECTION_LENGTHS = {
            Math.hypot(DIRECTIONS[0][0], DIRECTIONS[0][1]),
            Math.hypot(DIRECTIONS[1][0], DIRECTIONS[1][1]),
            Math.hypot(DIRECTIONS[2][0], DIRECTIONS[2][1]),
            Math.hypot(DIRECTIONS[3][0], DIRECTIONS[3][1]),
            Math.hypot(DIRECTIONS[4][0], DIRECTIONS[4][1]),
            Math.hypot(DIRECTIONS[5][0], DIRECTIONS[5][1]),
            Math.hypot(DIRECTIONS[6][0], DIRECTIONS[6][1]),
            Math.hypot(DIRECTIONS[7][0], DIRECTIONS[7][1])
    };

    private MountainSwitchbackPlanner() {}

    static List<BlockPos> replaceIfSafer(List<BlockPos> primaryPath,
                                         BlockPos start,
                                         BlockPos goal,
                                         PathTerrainField terrain,
                                         PathfindingCostConfig config) {
        return replaceIfSafer(primaryPath, start, goal, terrain, config, false);
    }

    /** 粗规划阶段优先避免陡坡，减少后续隧道被迫修补不可达入口。 */
    static List<BlockPos> replaceIfSafer(List<BlockPos> primaryPath,
                                         BlockPos start,
                                         BlockPos goal,
                                         PathTerrainField terrain,
                                         PathfindingCostConfig config,
                                         boolean coarsePlanning) {
        if (primaryPath == null || primaryPath.size() < 2 || start == null || goal == null
                || terrain == null || config == null) return primaryPath;
        List<BlockPos> workingPath = repairExcessiveRiseWindows(primaryPath, terrain, config);
        GradeStats primary = measureGrade(workingPath, terrain);
        double switchback = switchbackStrength();
        boolean requiresRetry = coarsePlanning
                ? primary.maxGrade() >= Math.max(0.27D, 0.35D - switchback * 0.08D)
                || primary.steepSteps() >= (switchback >= 0.50D ? 1 : 2)
                : primary.requiresRetry();
        if (!requiresRetry) return workingPath;

        int stateLimit = coarsePlanning ? coarseStateLimit() : MAX_EXPANDED_STATES;
        long timeLimit = boundedByConnection(coarsePlanning
                ? Math.max(1_500_000_000L, stateLimit * 6_000L) : MAX_SEARCH_NANOS);
        SearchResult result = findContourRoute(start, goal, terrain, config, stateLimit, timeLimit);
        if (result.path() == null || result.path().size() < 2) {
            LOGGER.debug("【盘山折返重试保留原路线】 [ROAD-CONTOUR] from={} to={} expanded={} reason={}",
                    start, goal, result.expanded(), result.reason());
            return workingPath;
        }
        GradeStats candidate = measureGrade(result.path(), terrain);
        double terrainMultiplier = dominantTerrainMultiplier(workingPath, terrain);
        double maxLengthMultiplier = coarsePlanning
                ? (3.0D + switchback) * terrainMultiplier
                : MAX_ROUTE_LENGTH_MULTIPLIER * terrainMultiplier;
        double maxRouteLength = routeLengthBudget(primary, start, goal, maxLengthMultiplier);
        // 粗盘山与地表候选共用坡限，不能把 4 格跨 2 层的合法粗边提前拒掉。
        double maxBuildableGrade = coarsePlanning ? CoarseHeightAwarePlanner.surfaceGradeLimit() : MAX_BUILDABLE_SURFACE_GRADE;
        double acceptedImprovement = coarsePlanning ? 0.03D : ACCEPTED_MAX_GRADE_IMPROVEMENT;
        // 主线超坡时优先保住能爬上去的走廊。两线都可用时再按配置比较绕行代价与坡度收益。
        if (candidate.maxGrade() > maxBuildableGrade) return workingPath;
        if (primary.maxGrade() <= maxBuildableGrade
                && (candidate.length() > maxRouteLength
                || candidate.maxGrade() > primary.maxGrade() - acceptedImprovement
                && candidate.steepSteps() >= primary.steepSteps())) return workingPath;
        LOGGER.info("【山地盘山折返已接受】 " + "Accepted RoadWeaver {} mountain switchback: maxGrade={} -> {}, steepSteps={} -> {}, length={} -> {}, expanded={}",
                coarsePlanning ? "coarse" : "runtime",
                format(primary.maxGrade()), format(candidate.maxGrade()), primary.steepSteps(), candidate.steepSteps(),
                format(primary.length()), format(candidate.length()), result.expanded());
        return result.path();
    }

    /** 对局部爬升超过预算的窗口尝试折返改线。 */
    private static List<BlockPos> repairExcessiveRiseWindows(List<BlockPos> primaryPath,
                                                              PathTerrainField terrain,
                                                              PathfindingCostConfig config) {
        List<BlockPos> working = new ArrayList<>(primaryPath);
        int step = Math.max(1, config.effectivePathGridStep());
        int contextSteps = Math.max(4, (int) Math.ceil(LOCAL_CONTEXT_BLOCKS / (double) step));
        int repaired = 0;
        while (repaired < MAX_LOCAL_REPAIRS) {
            SteepWindow window = findExcessiveRiseWindow(working, terrain);
            if (window == null) break;
            int startIndex = Math.max(0, window.start() - contextSteps);
            int endIndex = Math.min(working.size() - 1, window.end() + contextSteps);
            if (endIndex - startIndex < 8) break;
            BlockPos localStart = working.get(startIndex);
            BlockPos localEnd = working.get(endIndex);
            SearchResult local = findContourRoute(localStart, localEnd, terrain, config,
                    LOCAL_MAX_EXPANDED_STATES, boundedByConnection(LOCAL_MAX_SEARCH_NANOS));
            if (local.path() == null || local.path().size() < 2) break;
            List<BlockPos> originalSlice = new ArrayList<>(working.subList(startIndex, endIndex + 1));
            GradeStats originalGrade = measureGrade(originalSlice, terrain);
            GradeStats candidateGrade = measureGrade(local.path(), terrain);
            if (candidateGrade.maxGrade() > MAX_BUILDABLE_SURFACE_GRADE
                    || originalGrade.maxGrade() <= MAX_BUILDABLE_SURFACE_GRADE
                    && candidateGrade.maxGrade() > originalGrade.maxGrade() - ACCEPTED_MAX_GRADE_IMPROVEMENT) {
                break;
            }
            ArrayList<BlockPos> replaced = new ArrayList<>(
                    working.size() - originalSlice.size() + local.path().size());
            replaced.addAll(working.subList(0, startIndex));
            replaced.addAll(local.path());
            replaced.addAll(working.subList(endIndex + 1, working.size()));
            working = replaced;
            repaired++;
            LOGGER.info("【局部山地盘山折返已接受】 " + "Accepted local mountain switchback: rise={} over {} blocks, maxGrade={} -> {}, length={} -> {}, expanded={}",
                    window.rise(), format(window.length()), format(originalGrade.maxGrade()),
                    format(candidateGrade.maxGrade()), format(originalGrade.length()),
                    format(candidateGrade.length()), local.expanded());
        }
        return List.copyOf(working);
    }

    private static SteepWindow findExcessiveRiseWindow(List<BlockPos> path, PathTerrainField terrain) {
        if (path == null || path.size() < 3) return null;
        for (int start = 0; start < path.size() - 2; start++) {
            double length = 0.0D;
            for (int end = start + 1; end < path.size(); end++) {
                BlockPos previous = path.get(end - 1);
                BlockPos current = path.get(end);
                length += horizontalDistance(previous.getX(), previous.getZ(), current.getX(), current.getZ());
                if (length + 0.001D < LOCAL_RISE_WINDOW_BLOCKS) continue;
                int rise = Math.abs(terrain.height(current.getX(), current.getZ())
                        - terrain.height(path.get(start).getX(), path.get(start).getZ()));
                if (rise > LOCAL_RISE_TRIGGER_BLOCKS) {
                    return new SteepWindow(start, end, rise, length);
                }
                break;
            }
        }
        return null;
    }

    static SearchResult findContourRoute(BlockPos start, BlockPos goal,
                                         PathTerrainField terrain,
                                         PathfindingCostConfig config,
                                         int maxExpandedStates,
                                         long maxSearchNanos) {
        if (!SearchBudgetPolicy.hasRecoveryTime()) return SearchResult.empty("connection budget exhausted");
        int step = Math.max(1, config.effectivePathGridStep());
        double direct = horizontalDistance(start.getX(), start.getZ(), goal.getX(), goal.getZ());
        // 短距离也可能要绕开窄障碍。相同水平端点由三维候选处理，此处无法按连线投影。
        if (direct == 0.0D || !terrain.contains(start.getX(), start.getZ())
                || !terrain.contains(goal.getX(), goal.getZ())) {
            return SearchResult.empty("coincident endpoints or outside terrain");
        }
        net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
        Corridor corridor = Corridor.forRoute(start, goal, step, direct);
        var columns = new ContourColumns(terrain, config, corridor, step);
        // 每条首尾边都必须通过同一地表列。锁定端点可能高于地面，沿用实际搜边的高度和路幅。
        var firstColumn = columns.at(start.getX(), start.getZ());
        var lastColumn = columns.at(goal.getX(), goal.getZ());
        if (firstColumn == null || lastColumn == null || firstColumn.blocked || lastColumn.blocked) {
            return SearchResult.empty("blocked endpoint");
        }
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::score));
        var best = new Long2DoubleOpenHashMap();
        best.defaultReturnValue(Double.POSITIVE_INFINITY);
        Node first = new Node(start.getX(), start.getZ(), -1, 0.0D,
                heuristic(start.getX(), start.getZ(), goal.getX(), goal.getZ(), config), null);
        open.add(first);
        best.put(first.key(), 0.0D);
        boolean goalOffGrid = Math.floorMod(goal.getX() - start.getX(), step) != 0
                || Math.floorMod(goal.getZ() - start.getZ(), step) != 0;
        long started = System.nanoTime();
        int expanded = 0, polled = 0;
        while (!open.isEmpty() && expanded < maxExpandedStates) {
            if ((polled++ & 255) == 0) {
                net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
                if (!SearchBudgetPolicy.hasRecoveryTime() || System.nanoTime() - started >= maxSearchNanos) {
                    // 此次可选盘山按预算结束，不撤销已经完成的主走廊及其输入证据。
                    return new SearchResult(null, expanded, "time limit");
                }
            }
            Node current = open.poll();
            if (current.cost() > best.get(current.key()) + 0.0001D) continue;
            if (current.x() == goal.getX() && current.z() == goal.getZ()) {
                return new SearchResult(reconstruct(current, terrain), expanded, "accepted");
            }
            expanded++;
            var column = columns.at(current.x(), current.z());
            var currentPos = column.position;
            double currentStability = column.stability(columns);
            // 非对齐目标只增加一条末段；正常网格与避障检查原样保留，不在终点附近细化整个搜索网格。
            boolean attachGoal = goalOffGrid
                    && Math.abs(goal.getX() - current.x()) <= step
                    && Math.abs(goal.getZ() - current.z()) <= step;
            int neighbors = DIRECTIONS.length + (attachGoal ? 1 : 0);
            for (int neighbor = 0; neighbor < neighbors; neighbor++) {
                boolean terminal = neighbor == DIRECTIONS.length;
                int direction = terminal ? directionToGoal(current, goal) : neighbor;
                int nextX = terminal ? goal.getX() : current.x() + DIRECTIONS[direction][0] * step;
                int nextZ = terminal ? goal.getZ() : current.z() + DIRECTIONS[direction][1] * step;
                var nextColumn = columns.neighbor(nextX, nextZ);
                if (nextColumn == null || column.blocksEdge(nextColumn, neighbor, columns.edgeProbe)) continue;
                double nextCost = current.cost() + movementCost(current, currentPos, nextColumn.position,
                        direction, corridor, config, step, columns.diagonalStepLength, currentStability,
                        nextColumn.waterPenalty, nextColumn.deviation);
                long key = stateKey(nextX, nextZ, direction);
                if (best.get(key) <= nextCost) continue;
                Node next = new Node(nextX, nextZ, direction, nextCost,
                        nextCost + heuristic(nextX, nextZ, goal.getX(), goal.getZ(), config), current);
                best.put(key, nextCost);
                open.add(next);
            }
        }
        return new SearchResult(null, expanded, expanded >= maxExpandedStates ? "state limit" : "no route");
    }

    private static long boundedByConnection(long requestedNanos) {
        return Math.min(requestedNanos, SearchBudgetPolicy.remainingRecoveryNanos());
    }

    /** 末段仍沿八邻域的航向计价，具体距离用真实的坐标差。 */
    private static int directionToGoal(Node current, BlockPos goal) {
        int dx = Integer.compare(goal.getX(), current.x());
        int dz = Integer.compare(goal.getZ(), current.z());
        int direction = 0;
        while (DIRECTIONS[direction][0] != dx || DIRECTIONS[direction][1] != dz) direction++;
        return direction;
    }

    private static double movementCost(Node current, BlockPos from, BlockPos to, int direction,
                                       Corridor corridor, PathfindingCostConfig config, int step,
                                       double diagonalStepLength, double stability, double water, double deviation) {
        int nextX = to.getX(), nextZ = to.getZ();
        int dx = nextX - from.getX(), dz = nextZ - from.getZ();
        double horizontal = Math.max(1.0D, Math.hypot(dx, dz));
        int vertical = Math.abs(to.getY() - from.getY());
        double grade = vertical / horizontal;
        boolean diagonal = dx != 0 && dz != 0;
        double movement = diagonal ? config.diagStepCost() : config.orthoStepCost();
        if (Math.max(Math.abs(dx), Math.abs(dz)) != step
                || (diagonal && Math.min(Math.abs(dx), Math.abs(dz)) != step)) {
            // 不用一个完整网格步的价格惩罚较短的合法进站边。
            movement *= horizontal / (diagonal ? diagonalStepLength : step);
        }
        double turn = headingCost(current, direction, dx, dz, step, config)
                + foldCost(current, nextX, nextZ, corridor, step);
        double gradePenalty = grade <= 0.16D ? 0.0D : Math.pow((grade - 0.16D) * 10.0D, 2.0D) * 70.0D;
        return movement + vertical * (double) config.elevationWeight() + stability
                + water + deviation + turn + gradePenalty;
    }

    /** 邻站共享铺面属正常现象。走出一个路宽又折回旧铺面时增加代价，仍允许窄口通行。 */
    private static double foldCost(Node current, int x, int z, Corridor corridor, int step) {
        int width = corridor.width();
        if (width <= step) return 0;
        int nearby = (width + step - 1) / step;
        // 直线坡长不足时必须折返，只对实际重叠计一次代价。其余弯道为落站取整多留一个步长。
        int clearance = corridor.needsClimb() ? width : width + step;
        double cost = 0;
        var previous = current.parent();
        for (int n = 2; previous != null && n <= nearby * 3; n++, previous = previous.parent()) {
            if (n <= nearby) continue;
            int dx = previous.x() - x, dz = previous.z() - z;
            int squared = dx * dx + dz * dz;
            if (squared >= clearance * clearance) continue;
            if (corridor.needsClimb()) return FOLD_COST;
            double overlap = (clearance - Math.sqrt(squared)) / step;
            cost += FOLD_COST * overlap * overlap;
        }
        return cost;
    }

    /** 相邻两次转向的叉积异号表示换向，同号表示沿同侧弯道继续。 */
    private static double headingCost(Node current, int direction, int dx, int dz, int step,
                                      PathfindingCostConfig config) {
        if (current.direction() < 0) return 0.0D;
        double turn = turnPenalty(current.direction(), direction);
        if (config.headingFlipCost() > 0.0D) {
            double prevDx = DIRECTIONS[current.direction()][0] * step;
            double prevDz = DIRECTIONS[current.direction()][1] * step;
            double cross = net.shiroha233.roadweaver.pathfinding.impl.HeadingContinuityCost
                    .cross(prevDx, prevDz, (double) dx, (double) dz);
            double prevCross = 0.0D;
            Node parent = current.parent();
            if (parent != null && parent.direction() >= 0) {
                double pdx = DIRECTIONS[parent.direction()][0] * step;
                double pdz = DIRECTIONS[parent.direction()][1] * step;
                prevCross = net.shiroha233.roadweaver.pathfinding.impl.HeadingContinuityCost
                        .cross(pdx, pdz, prevDx, prevDz);
            }
            turn += net.shiroha233.roadweaver.pathfinding.impl.HeadingContinuityCost
                    .cost(prevCross, cross, (double) step,
                            config.headingFlipCost(), config.headingCurveCost(),
                            config.headingShortLegBlocks(), config.headingShortLegMultiplier());
        }
        return turn;
    }

    private static List<BlockPos> reconstruct(Node goal, PathTerrainField terrain) {
        List<BlockPos> result = new ArrayList<>();
        for (Node node = goal; node != null; node = node.parent()) {
            result.add(new BlockPos(node.x(), terrain.height(node.x(), node.z()), node.z()));
        }
        Collections.reverse(result);
        return result;
    }

    private static GradeStats measureGrade(List<BlockPos> path, PathTerrainField terrain) {
        double max = 0.0D;
        double length = 0.0D;
        int steep = 0;
        for (int i = 1; i < path.size(); i++) {
            BlockPos previous = path.get(i - 1);
            BlockPos current = path.get(i);
            double horizontal = horizontalDistance(previous.getX(), previous.getZ(), current.getX(), current.getZ());
            if (horizontal < 0.001D) continue;
            double grade = Math.abs(terrain.height(current.getX(), current.getZ())
                    - terrain.height(previous.getX(), previous.getZ())) / horizontal;
            max = Math.max(max, grade);
            if (grade >= SUSTAINED_GRADE_TRIGGER) steep++;
            length += horizontal;
        }
        return new GradeStats(max, steep, length);
    }

    private static double heuristic(int x, int z, int goalX, int goalZ, PathfindingCostConfig config) {
        int dx = Math.abs(goalX - x), dz = Math.abs(goalZ - z);
        return (dx + dz - 0.6D * Math.min(dx, dz)) * config.heuristicWeight();
    }

    private static double turnPenalty(int previous, int next) {
        double denominator = DIRECTION_LENGTHS[previous] * DIRECTION_LENGTHS[next];
        double cosine = (DIRECTIONS[previous][0] * DIRECTIONS[next][0]
                + DIRECTIONS[previous][1] * DIRECTIONS[next][1]) / denominator;
        return (1.0D - Math.max(-1.0D, Math.min(1.0D, cosine))) * 3.5D;
    }

    private static double dominantTerrainMultiplier(List<BlockPos> path,
                                                     PathTerrainField terrain) {
        if (path == null || terrain == null) return 1.0D;
        Map<RoadTerrainType, Integer> counts = RoadTerrainClassifier.classifyRoute(path, terrain);
        RoadTerrainType dominant = RoadTerrainType.PLAIN;
        int best = -1;
        for (Map.Entry<RoadTerrainType, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > best) {
                best = entry.getValue();
                dominant = entry.getKey();
            }
        }
        var profile = ConfigService.routeSettings().terrainProfile();
        return switch (dominant) {
            case MOUNTAIN -> profile.mountainDetourMultiplier();
            case COAST -> profile.coastDetourMultiplier();
            case RIVER -> profile.riverDetourMultiplier();
            case LAKE -> profile.lakeDetourMultiplier();
            case OCEAN -> profile.oceanDetourMultiplier();
            case PLAIN -> 1.0D;
        };
    }

    private static double switchbackStrength() {
        return Math.clamp(ConfigService.routeSettings().planning().switchbackStrength() / 100.0D, 0.0D, 1.0D);
    }

    /** 盘山展开预算沿用三维高度配置，避免新增无效独立旋钮。 */
    private static int coarseStateLimit() {
        return Math.clamp(ConfigService.routeSettings().planning().heightAwareStateLimit(), 50_000, 1_000_000);
    }

    private static double horizontalDistance(int x1, int z1, int x2, int z2) {
        return Math.hypot(x2 - x1, z2 - z1);
    }

    /** 以最终纵坡契约估算端点高差所需的最低水平行程。 */
    private static double requiredGradeRun(BlockPos start, BlockPos goal) {
        var mode = GradeCap.current();
        double grade = GradeCap.riseBlocks(mode)
                / (GradeCap.riseStations(mode) * GradeCap.stationSpacing(mode));
        return Math.abs((double) start.getY() - goal.getY()) / Math.max(1.0E-6D, grade);
    }

    /** 高差路线按实际爬升行程放宽长度，普通路线继续使用原有地形倍数。 */
    private static double routeLengthBudget(GradeStats primary, BlockPos start, BlockPos goal,
                                           double multiplier) {
        double direct = horizontalDistance(start.getX(), start.getZ(), goal.getX(), goal.getZ());
        double requiredRun = requiredGradeRun(start, goal);
        double climbBudget = direct + Math.max(0.0D, requiredRun - direct) * 1.5D;
        return Math.max(primary.length() * multiplier, climbBudget);
    }

    private static String format(double value) {
        return String.format(java.util.Locale.ROOT, "%.2f", value);
    }

    private static long stateKey(int x, int z, int direction) {
        return BlockPos.asLong(x, direction + 1, z);
    }

    private record Node(int x, int z, int direction, double cost, double score, Node parent) {
        long key() { return stateKey(x, z, direction); }
    }

    /** 同一次搜索的地形与保护快照固定，来向不同只重算转弯及折返代价。 */
    private static final class ContourColumns {
        private final Long2ObjectOpenHashMap<ContourColumn> visited = new Long2ObjectOpenHashMap<>();
        private final PathTerrainField terrain;
        private final PathfindingCostConfig config;
        private final Corridor corridor;
        private final int step;
        private final double diagonalStepLength;
        private final int radius = ObstacleJudge.planningRoadRadius();
        private final Predicate<BlockPos> edgeProbe = pos -> StructureAvoidanceService.shouldAvoidPlanning(pos, radius);

        private ContourColumns(PathTerrainField terrain, PathfindingCostConfig config, Corridor corridor, int step) {
            this.terrain = terrain;
            this.config = config;
            this.corridor = corridor;
            this.step = step;
            this.diagonalStepLength = Math.hypot(step, step);
        }

        private ContourColumn neighbor(int x, int z) {
            if (!corridor.contains(x, z)) return null;
            return at(x, z);
        }

        private ContourColumn at(int x, int z) {
            long key = BlockPos.asLong(x, 0, z);
            var cached = visited.get(key);
            if (cached != null) return cached;
            // 缺列继续交还给采样前沿，不能把不同窗口之间的未知地形记成永久障碍。
            if (!terrain.contains(x, z)) return null;
            var position = new BlockPos(x, terrain.height(x, z), z);
            double water = terrain.isColumnWater(x, z)
                    ? 2_400.0D + terrain.waterDepth(x, z) * Math.max(1.0D, config.waterDepthWeight())
                    : terrain.isNearWater(x, z, step) ? 160.0D + config.nearWaterCost() : 0.0D;
            var column = new ContourColumn(position, water,
                    corridor.distanceFromLine(x, z) * config.deviationWeight() / step,
                    StructureAvoidanceService.shouldAvoidPlanningEndpoint(position, radius));
            visited.put(key, column);
            return column;
        }
    }

    private static final class ContourColumn {
        private final BlockPos position;
        private final double waterPenalty;
        private final double deviation;
        private final boolean blocked;
        private double stability = Double.NaN;
        private int checkedEdges;
        private int blockedEdges;

        private ContourColumn(BlockPos position, double waterPenalty, double deviation, boolean blocked) {
            this.position = position;
            this.waterPenalty = waterPenalty;
            this.deviation = deviation;
            this.blocked = blocked;
        }

        private double stability(ContourColumns columns) {
            if (Double.isNaN(stability)) {
                stability = PathfindingHelper.calculateTerrainStability(columns.terrain, position,
                        position.getY(), columns.step) * (double) columns.config.stabilityWeight();
            }
            return stability;
        }

        private boolean blocksEdge(ContourColumn destination, int neighbor, Predicate<BlockPos> edgeProbe) {
            if (blocked || destination.blocked) return true;
            int bit = 1 << neighbor;
            if ((checkedEdges & bit) == 0) {
                // 两端已按本次路幅核对，逐方向只需查中间列；离网终点单独占一个方向。
                if (PathfindingHelper.edgeInteriorIntersectsPlanningObstacle(position, destination.position, edgeProbe)) {
                    blockedEdges |= bit;
                }
                checkedEdges |= bit;
            }
            return (blockedEdges & bit) != 0;
        }
    }
    record SearchResult(List<BlockPos> path, int expanded, String reason) {
        static SearchResult empty(String reason) { return new SearchResult(null, 0, reason); }
    }
    private record SteepWindow(int start, int end, int rise, double length) {}
    private record GradeStats(double maxGrade, int steepSteps, double length) {
        boolean requiresRetry() { return maxGrade >= STEEP_GRADE_TRIGGER || steepSteps >= MIN_SUSTAINED_STEPS; }
    }
    private record Corridor(int startX, int startZ, int goalX, int goalZ,
                            double directLength, double lateralLimit, double endpointPadding, int width, boolean needsClimb) {
        static Corridor forRoute(BlockPos start, BlockPos goal, int step, double direct) {
            double requiredRun = requiredGradeRun(start, goal);
            double climbExtra = Math.max(0.0D, requiredRun - direct);
            double lateral = Math.min(640.0D, Math.max(step * 18.0D,
                    Math.max(direct * 0.45D, climbExtra * 0.25D)));
            double padding = Math.max(step * 6.0D, Math.min(112.0D, direct * 0.18D));
            double run = Math.abs((double) start.getY() - goal.getY()) * GradeCap.riseStations(GradeCap.current());
            return new Corridor(start.getX(), start.getZ(), goal.getX(), goal.getZ(), direct, lateral, padding,
                    ConfigService.routeSettings().roadAppearance().roadWidth(), run > direct);
        }
        boolean contains(int x, int z) {
            double dx = goalX - startX, dz = goalZ - startZ;
            double fromX = x - startX, fromZ = z - startZ;
            double projection = fromX * dx + fromZ * dz;
            if (projection < -endpointPadding * directLength
                    || projection > directLength * directLength + endpointPadding * directLength) return false;
            return distanceFromLine(x, z) <= lateralLimit;
        }
        double distanceFromLine(int x, int z) {
            double dx = goalX - startX, dz = goalZ - startZ;
            return Math.abs((x - startX) * dz - (z - startZ) * dx) / directLength;
        }
    }
}
