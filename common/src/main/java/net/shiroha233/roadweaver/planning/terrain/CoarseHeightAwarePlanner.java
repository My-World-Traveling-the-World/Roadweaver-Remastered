/* 文件职责：粗规划阶段的 3D 高度感知候选寻路。 */
package net.shiroha233.roadweaver.planning.terrain;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.constants.PathfindingConstants;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.pathlogic.core.ProfileCandidateScope;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathfinding.impl.PathfindingHelper;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.Predicate;

/** 在粗地形走廊内比较可施工高程候选。 */
final class CoarseHeightAwarePlanner {
    static final double MIN_CLIMB_RESERVE_DEFICIT = 12.0D;
    private static final int COARSE_TUNNEL_VERTICAL_STEP = 2;
    private static final int COARSE_MIN_BUILD_Y = -64;
    private static final double RISE_UNIT_COST = 8.0D;
    private static final double GRADE_COST = 90.0D;
    private static final double PINNED_APPROACH_HEURISTIC_WEIGHT = 8.0D;
    // 每个候选都可能需要重算一条路的纵断面，局部搜索不能无限提交终验。
    private static final int PINNED_APPROACH_CANDIDATES = 3;
    // 备选窗口只是试另一侧山坡，有限额度耗尽后应尽快把队列还给主搜索。
    private static final int PINNED_ALTERNATE_STATE_LIMIT = 6_000;
    private static final int PINNED_ALTERNATE_CLEARANCE_SQUARED = 4 * 4;
    /** 补充候选的预算独立封顶，避免长距离山脊拖慢开局所有路线。 */
    private static final int SURFACE_STATE_LIMIT = 24_000;
    private static final long SURFACE_TIME_LIMIT_NANOS = 300_000_000L;
    /** 保留固定邻格顺序，使等价代价下的候选可重复。 */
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
        int depth = ConfigService.routeSettings().planning().tunnelDepthBlocks();
        // 困难路线只展开可达的逐格洞身，保留玩家设置的最大埋深。
        var layers = tunnelLayers(depth, extraClimb);
        return find(new SearchRequest(start, goal, terrain, config, maxExpandedStates,
                false, false, Double.POSITIVE_INFINITY, null, extraClimb, layers,
                null, null, new ExpansionCount()));
    }

    /** 平面搜索无稿时，以端点高差估算缺少的行程，逐格试可达的洞深并严格绕开建筑。 */
    static List<BlockPos> findAfterPlanarMiss(ServerLevel level, BlockPos start, BlockPos goal, PathTerrainField terrain,
            PathfindingCostConfig config, int maxExpandedStates) {
        var appearance = ConfigService.routeSettings().roadAppearance();
        boolean byArc = !appearance.slopeLimitEnabled() || appearance.slopeByArcLength();
        double extra = Math.max(0.0D, Math.abs(goal.getY() - start.getY()) / surfaceGradeLimit()
                - CoarseRouteSketch.gradeDistance(start, goal, byArc));
        var planning = ConfigService.routeSettings().planning();
        // 平面已经无解时，即使端点间距足够，山脚也可能缺一小段填方来接上洞口。
        var layers = new TunnelLayers(planning.tunnelDepthBlocks(), planning.surfaceFillMaxBlocks(), 1);
        return find(new SearchRequest(start, goal, terrain, config, maxExpandedStates,
                false, true, Double.POSITIVE_INFINITY, level, extra, layers,
                null, null, new ExpansionCount()));
    }

    /** 有了桥面草图后仍要复查，接水时抬高的站也可能进入保护带。 */
    static boolean clearsBuildings(List<BlockPos> path) {
        int radius = ObstacleJudge.planningRoadRadius();
        return reconstructedIsClear(path, pos -> blocksBuilding(pos, radius));
    }

    /** 复用圆内粗地形补足接坡长度，先从低处展开，防止先贴住高位村口再倒推不够长的坡。 */
    record ClimbSearch(List<BlockPos> path, int expanded, int candidates, String outcome,
                       int addedStates, int missingEdges) {}

    static ClimbSearch findCoarseClimb(ServerLevel level, BlockPos low, BlockPos high, PathTerrainField terrain,
            PathfindingCostConfig config, int states, double missingHeight, Predicate<List<BlockPos>> accept) {
        double extra = missingHeight / surfaceGradeLimit();
        var planning = ConfigService.routeSettings().planning();
        // 高山接坡不能继续沿用 12 格贴地薄壳和逐格洞深。缺高越大，山脚进洞需要的埋深越大，
        // 但垂直状态按 2 格量化，最后由精采和定稿补回中间高度，避免同一列产生一百多个等价状态。
        var layers = coarseClimbLayers(planning.tunnelDepthBlocks(), planning.surfaceFillMaxBlocks(), missingHeight,
                config.effectivePathGridStep());
        org.slf4j.LoggerFactory.getLogger("RoadWeaver/CoarseHeightAwarePlanner").info(
                "【高山接坡高程搜索范围】 [ROAD-CLIMB-LAYERS] low={} high={} missingY={} depth={} fill={} verticalStep={} states={}",
                low, high, missingHeight, layers.maxDepth(), layers.maxFill(), layers.step(), states);
        var count = new ExpansionCount();
        // 只有明确缺坡的圆形接坡使用预留额度，默认可把约 8.7 万增至约 26 万。
        if (config != null && config.coarseDetourDisk() && missingHeight >= MIN_CLIMB_RESERVE_DEFICIT) {
            count.climbReserve = states * 2;
        }
        var candidates = new int[1];
        var path = find(new SearchRequest(low, high, terrain, config, states,
                false, true, Double.POSITIVE_INFINITY, level, extra, layers, null, route -> {
                    candidates[0]++;
                    return accept.test(route);
                }, count));
        // 没有产物时区分预算耗尽与用完队列，便于确定该调预算还是改候选。
        String outcome = path != null ? "found" : Thread.currentThread().isInterrupted() ? "cancelled"
                : candidates[0] >= PINNED_APPROACH_CANDIDATES ? "candidate_limit"
                : count.expanded >= states + count.addedStates ? "state_budget"
                : count.expanded == 0 ? "blocked_endpoint" : "frontier_exhausted";
        return new ClimbSearch(path, count.expanded, candidates[0], outcome, count.addedStates, count.missingEdges);
    }

    private static boolean blocksBuilding(BlockPos pos, int radius) {
        return StructureAvoidanceService.shouldAvoidPlanning(pos, radius) || ObstacleJudge.blocksVillageCluster(pos, radius);
    }

    /** 地表只展开单层；没找到可验收的候选，仍可由多层分支规划隧道。 */
    static List<BlockPos> findSurface(ServerLevel level, BlockPos start, BlockPos goal, PathTerrainField terrain,
            PathfindingCostConfig config, int maxExpandedStates, List<BlockPos> baseline, double detourMultiplier) {
        return findSurface(level, start, goal, terrain, config, maxExpandedStates,
                new SurfaceSearch(baseline, detourMultiplier, 0.0D));
    }

    static List<BlockPos> findSurface(ServerLevel level, BlockPos start, BlockPos goal, PathTerrainField terrain,
            PathfindingCostConfig config, int maxExpandedStates, SurfaceSearch request) {
        var baseline = request.baseline();
        double detourMultiplier = request.detourMultiplier();
        double slopeDeficit = request.slopeDeficit();
        double maxLength = 0.0D;
        for (int i = 1; i < baseline.size(); i++) {
            BlockPos a = baseline.get(i - 1), b = baseline.get(i);
            maxLength += Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
        }
        double grade = surfaceGradeLimit();
        double extra = slopeDeficit > 0.0 && Double.isFinite(slopeDeficit) ? slopeDeficit / grade : 0.0;
        // 明确缺接坡距离才给更多展开预算。平地连接仍用原来的搜索预算。
        int stateLimit = extra >= 64.0 ? SURFACE_STATE_LIMIT * 3 : SURFACE_STATE_LIMIT;
        return find(new SearchRequest(start, goal, terrain, config,
                Math.min(maxExpandedStates, stateLimit), true, true,
                surfaceLengthBudget(maxLength, detourMultiplier, slopeDeficit, grade), level, extra,
                TunnelLayers.SURFACE, null, null, new ExpansionCount()));
    }

    static double surfaceLengthBudget(double baseline, double multiplier, double deficit, double grade) {
        double configured = baseline * multiplier;
        if (!(deficit > 0.0D) || !Double.isFinite(deficit)) return configured;
        // 高度缺口除以坡度得到必须补足的水平行程。高山盘旋可能远超直线两倍，
        // 不能再用“最多加一条基线”的硬上限把可行的 U 型路线提前剪掉。
        double requiredRun = deficit / Math.max(1.0E-6D, grade);
        return Math.max(configured, baseline + 1.5D * requiredRun);
    }

    static double surfaceGradeLimit() {
        double grade = Math.max(0.1D, maxGradeFraction());
        int perTwo = ordinaryGradePerTwo();
        return perTwo >= 0 ? Math.min(grade, perTwo / 2.0D) : grade;
    }

    static int ordinaryGradePerTwo() {
        var appearance = ConfigService.routeSettings().roadAppearance();
        return appearance.slopeLimitEnabled() ? Math.max(1, appearance.maxSlopeStepPerTwoSegments()) : -1;
    }

    /** 固定村口搜索复用地表和隧道高程状态；自带预算，避免为一段接坡重算整条路。 */
    static List<BlockPos> findPinnedApproach(ServerLevel level, BlockPos start, BlockPos goal, PathTerrainField terrain,
            PathfindingCostConfig config, double maxLength, double missingClimbDistance) {
        return findPinnedApproach(level, start, goal, terrain, config, maxLength, missingClimbDistance, path -> true);
    }

    static List<BlockPos> findPinnedApproach(ServerLevel level, BlockPos start, BlockPos goal, PathTerrainField terrain,
            PathfindingCostConfig config, double maxLength, double missingClimbDistance, Predicate<List<BlockPos>> accept) {
        var planning = ConfigService.routeSettings().planning();
        var layers = new TunnelLayers(planning.tunnelDepthBlocks(), planning.surfaceFillMaxBlocks(), 1);
        long deadline = Math.min(ProfileCandidateScope.recoveryDeadlineNanos(),
                System.nanoTime() + SearchBudgetPolicy.repairWindowBudgetNanos());
        var count = new ExpansionCount();
        int states = SearchBudgetPolicy.repairWindowStateLimit();
        long now = System.nanoTime();
        var budget = new PinnedBudget(now + Math.max(0, deadline - now) / 2, count, null);
        var submitted = new java.util.HashSet<List<BlockPos>>();
        // 山脚首搜与高处反搜共享总时间和状态，先为第二个方向保留一半额度。
        boolean reverse = start.getY() > goal.getY();
        var path = find(new SearchRequest(reverse ? goal : start, reverse ? start : goal, terrain,
                config.withPathGridStep(1), states / 2, false, true,
                maxLength, level, missingClimbDistance, layers, budget,
                candidate -> {
                    var oriented = reverse ? candidate.reversed() : candidate;
                    return submitted.size() < PINNED_APPROACH_CANDIDATES - 1
                            && submitted.add(List.copyOf(oriented)) && accept.test(oriented);
                }, budget.count()));
        if (path != null) return reverse ? path.reversed() : path;
        if (!ProfileCandidateScope.hasRecoveryTime() || System.nanoTime() >= deadline) return null;
        org.slf4j.LoggerFactory.getLogger("roadweaver").info("【山脚接坡未接受，从高处反向寻找缓坡】 [ROAD-PROFILE-REVERSE] from={} to={} expanded={} remainingStates={}",
                reverse ? start : goal, reverse ? goal : start, count.expanded, states - count.expanded);
        var reversedBudget = new PinnedBudget(deadline, count, null);
        path = find(new SearchRequest(reverse ? start : goal, reverse ? goal : start, terrain,
                config.withPathGridStep(1), states, false, true, maxLength, level, missingClimbDistance, layers,
                reversedBudget, candidate -> {
                    var oriented = reverse ? candidate : candidate.reversed();
                    return submitted.size() < PINNED_APPROACH_CANDIDATES
                            && submitted.add(List.copyOf(oriented)) && accept.test(oriented);
                }, count));
        return path == null || reverse ? path : path.reversed();
    }

    private static List<BlockPos> find(SearchRequest request) {
        var start = request.start();
        var goal = request.goal();
        var terrain = request.terrain();
        if (start == null || goal == null || terrain == null || request.config() == null
                || !terrain.contains(start.getX(), start.getZ())
                || !terrain.contains(goal.getX(), goal.getZ())) return null;
        if ((request.surfaceOnly() || request.pinned() != null)
                && (terrain.isColumnWater(start.getX(), start.getZ())
                || terrain.isColumnWater(goal.getX(), goal.getZ()))) return null;
        return new Search(request).run();
    }

    /** 单次搜索持有队列、高程状态和预算，备选搜索只共享请求中的累计计数。 */
    private static final class Search {
        private final SearchRequest request;
        private final PathTerrainField terrain;
        private final PathfindingCostConfig config;
        private final boolean surfaceOnly, avoidBuildings, dryApproach;
        private final double maxLength;
        private final TunnelLayers layers;
        private final PinnedBudget pinned;
        private final Predicate<List<BlockPos>> acceptApproach;
        private final ExpansionCount count;
        private int maxExpandedStates;
        private boolean candidateTimedOut;
        private final int step, startX, startY, startZ, goalX, goalY, goalZ, startGridX, startGridZ;
        private final boolean offGridStart, offGridGoal, byArc, singleBlockStations;
        private final boolean needsDistinctCenterline, compareFoldVolumes;
        private final Corridor corridor;
        private final double maxRisePerBlock;
        private final int axialAllowance, diagonalAllowance;
        private final RemainingCost heuristic;
        private final PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::score));
        private final StateCosts best;
        private final List<List<BlockPos>> tried;
        private final CorridorBan ban;
        private final boolean hasBan, hasTrees;
        private final int roadRadius, foldClearance;
        private final HugeTreeReservation.PlanningMask trees;
        private final Predicate<BlockPos> blocks;
        private final TerrainColumn[] columns = new TerrainColumn[4096];
        private final long started, budget;
        private final int quantization;
        private final RawPathSearch.MissingTerrain missingTerrain;

        private Search(SearchRequest request) {
            this.request = request;
            var start = request.start();
            var goal = request.goal();
            terrain = request.terrain();
            config = request.config();
            maxExpandedStates = request.maxExpandedStates();
            surfaceOnly = request.surfaceOnly();
            avoidBuildings = request.avoidBuildings();
            maxLength = request.maxLength();
            var level = request.level();
            double extraClimb = request.extraClimb();
            layers = request.layers();
            pinned = request.pinned();
            acceptApproach = request.acceptApproach();
            count = request.count();
            step = Math.max(1, config.effectivePathGridStep());
            startX = start.getX();
            startZ = start.getZ();
            goalX = goal.getX();
            goalZ = goal.getZ();
            startY = start.getY();
            goalY = goal.getY();
            startGridX = PathfindingHelper.snapToGrid(startX, step);
            startGridZ = PathfindingHelper.snapToGrid(startZ, step);
            offGridStart = startX != startGridX || startZ != startGridZ;
            offGridGoal = Math.floorMod(goalX, step) != 0 || Math.floorMod(goalZ, step) != 0;
            dryApproach = pinned != null;
            // 粗阶段扩搜时允许三维候选走到圆的两侧，实际范围仍受已采样瓦片限制。
            corridor = Corridor.forRoute(startX, startZ, goalX, goalZ, step, extraClimb,
                    !dryApproach && config.coarseDetourDisk());
            maxRisePerBlock = surfaceGradeLimit();
            var appearance = ConfigService.routeSettings().roadAppearance();
            byArc = !appearance.slopeLimitEnabled() || appearance.slopeByArcLength();
            singleBlockStations = step == 1;
            int perTwo = appearance.slopeLimitEnabled() ? appearance.maxSlopeStepPerTwoSegments() : 0;
            axialAllowance = singleBlockStations ? CoarseStationSlope.allowance(maxRisePerBlock, byArc, false, perTwo) : 0;
            diagonalAllowance = singleBlockStations ? CoarseStationSlope.allowance(maxRisePerBlock, byArc, true, perTwo) : 0;
            // 缺坡路线允许折返。先按还要爬多高估算剩余行程，避免预算都花在出口附近的短路径上。
            double climbGrade = !surfaceOnly && extraClimb > 0.0D ? maxRisePerBlock : 0.0D;
            needsDistinctCenterline = singleBlockStations || climbGrade > 0.0D || avoidBuildings && !surfaceOnly;
            compareFoldVolumes = !surfaceOnly && !dryApproach && config.coarseDetourDisk() && needsDistinctCenterline;
            // 接坡预算有限，优先展开已经贴近固定村口高度的候选，避免状态耗在绕低谷。
            double heuristicWeight = Math.max(dryApproach ? PINNED_APPROACH_HEURISTIC_WEIGHT : 0.5D,
                    config.heuristicWeight());
            // 逐格搜索升降一格至少支付斜向一步的坡度代价（90 / √2²）。粗网格仍沿用原估价。
            double riseUnitEstimate = dryApproach ? RISE_UNIT_COST + GRADE_COST / 2.0D
                    : extraClimb * maxRisePerBlock >= 24.0D ? RISE_UNIT_COST + GRADE_COST * 0.22D : RISE_UNIT_COST;
            heuristic = new RemainingCost(goalX, goalZ, goalY, climbGrade, heuristicWeight, riseUnitEstimate);
            Node first = new Node(startX, startY, startZ, -1, 0.0D,
                    heuristic.estimate(startX, startZ, startY),
                    null, 0.0D);
            open.add(first);
            best = new StateCosts(startX, startZ, singleBlockStations);
            best.put(first);
            tried = acceptApproach == null ? null : new ArrayList<List<BlockPos>>(PINNED_APPROACH_CANDIDATES);
            ban = config.corridorBan();
            hasBan = ban != null && !ban.isEmpty();
            roadRadius = ObstacleJudge.planningRoadRadius();
            // 洞身要容下净空、洞顶和上层铺面，粗搜也不能让两个路腿争用同一高度。
            foldClearance = foldClearance();
            // 快照覆盖整个候选走廊，不能让绕坡绕出 BAND 原始查询范围后漏掉巨树。
            int margin = (int) Math.ceil(corridor.lateralLimit() + corridor.endpointPadding());
            trees = avoidBuildings ? ObstacleJudge.planningTreeMask(level,
                    Math.min(startX, goalX) - margin, Math.min(startZ, goalZ) - margin,
                    Math.max(startX, goalX) + margin, Math.max(startZ, goalZ) + margin, roadRadius) : null;
            hasTrees = trees != null && !trees.isEmpty();
            // 同一条三维边可能由不同来向和坡度状态反复展开。判据和保护快照仅在本次搜索内共用。
            blocks = new ObstacleProbes(avoidBuildings ? pos -> blocksBuilding(pos, roadRadius)
                    : pos -> StructureAvoidanceService.shouldAvoidPlanning(pos, roadRadius));
            started = surfaceOnly ? System.nanoTime() : 0L;
            budget = extraClimb >= 64.0 ? SURFACE_TIME_LIMIT_NANOS * 3 : SURFACE_TIME_LIMIT_NANOS;
            quantization = surfaceOnly ? terrain.verticalSampleStep() - 1 : 0;
            missingTerrain = RawPathSearch.missingTerrainProbe();
        }

        private List<BlockPos> run() {
            // 硬避让要求每条入边都通过锁定的终点，受阻时无需搜完整个走廊。软避让仍允许留保护缺口。
            if (avoidBuildings && !surfaceOnly && (blocks.test(request.start()) || blocks.test(request.goal()))) return null;
            while (!open.isEmpty()) {
                if (!canExpand()) return null;
                Node current = open.poll();
                double known = best.get(current);
                if (Double.isNaN(known) || current.cost() > known + 0.0001D) continue;
                if (current.x() == goalX && current.z() == goalZ) {
                    var accepted = acceptCandidate(current);
                    if (accepted != null) return accepted;
                    if (candidateTimedOut) return null;
                    if (tried != null && tried.size() == PINNED_APPROACH_CANDIDATES) return null;
                    continue;
                }
                count.expanded++;
                expandNeighbors(current);
            }
            return null;
        }

        /** 定期让渡执行时间，首轮无候选时才领取既有爬坡预留额度。 */
        private boolean canExpand() {
            if ((count.expanded & 63) == 0 || count.expanded == maxExpandedStates) {
                net.shiroha233.roadweaver.runtime.ThreadPoolManager.throttleSearch();
                if (!ProfileCandidateScope.hasRecoveryTime()) return false;
                if (dryApproach && System.nanoTime() - pinned.deadline() >= 0L) return false;
                if (surfaceOnly && System.nanoTime() - started >= budget) {
                    // 可选绕坡按预算正常结束，已有粗稿仍可交接和复用，后续精采继续验收。
                    return false;
                }
            }
            if (count.expanded >= maxExpandedStates) {
                // 首段预算耗光且尚无可送验的路线才加额度，继续用原队列与高程状态。
                if (count.climbReserve == 0 || !tried.isEmpty()) return false;
                count.addedStates = count.climbReserve;
                count.climbReserve = 0;
                maxExpandedStates += count.addedStates;
            }
            return true;
        }

        /** 候选拒绝后保留原队列，固定村口首稿另试半份剩余预算。 */
        private List<BlockPos> acceptCandidate(Node current) {
            var path = reconstruct(current, goalX, goalY, goalZ);
            // 回推的高度可能比粗格点高，发布候选前按真实草图高程重验同一保护。
            if (quantization != 0 && !reconstructedIsClear(path, blocks)) return null;
            if (tried == null) return path;
            // 首个逐格候选的路幅可能自交。让未展开的队列继续工作，不重算地形或重启搜索。
            if (tried.contains(path)) return null;
            if (!ProfileCandidateScope.hasRecoveryTime()
                    || dryApproach && System.nanoTime() - pinned.deadline() >= 0L) {
                candidateTimedOut = true;
                return null;
            }
            if (acceptApproach.test(path)) return path;
            tried.add(path);
            if (dryApproach && tried.size() == 1 && pinned.excludedMiddle() == null) {
                // 路线汇合后，较贵的中段会被状态表合并掉。用一部分剩余预算绕开首稿中段，
                // 给另一条走法一次终验机会，回来还可以继续原队列。
                int alternateLimit = count.expanded + Math.min(PINNED_ALTERNATE_STATE_LIMIT,
                        (maxExpandedStates - count.expanded) / 2);
                long now = System.nanoTime();
                long remaining = pinned.deadline() - now;
                if (alternateLimit > count.expanded && remaining > 0L) {
                    var alternateBudget = new PinnedBudget(now + remaining / 2, count, path.get(path.size() / 2));
                    var alternate = find(request.with(alternateLimit, alternateBudget, candidate -> true));
                    if (alternate != null && System.nanoTime() - pinned.deadline() < 0L) {
                        if (acceptApproach.test(alternate)) return alternate;
                        tried.add(alternate);
                    }
                }
            }
            return null;
        }

        private void expandNeighbors(Node current) {
            // 精采端点可在粗网格之间。从入口连到所在格四角，靠近出口时补最后一段。
            // 接入边和普通边共用坡度、禁区和建筑检查，不能靠吸附端点省去高差。
            boolean entryLink = offGridStart && current.parent() == null;
            int neighbors = entryLink ? 4 : DIRECTIONS.length;
            boolean exitLink = (offGridGoal || entryLink)
                    && Math.max(Math.abs(current.x() - goalX), Math.abs(current.z() - goalZ)) <= step;
            var edges = new PathfindingHelper.PlanningEdges(blocks);
            for (int direction = 0; direction < neighbors + (exitLink ? 1 : 0); direction++) {
                int nextX = direction == neighbors ? goalX : entryLink
                        ? startGridX + (direction & 1) * step : current.x() + DIRECTIONS[direction][0] * step;
                int nextZ = direction == neighbors ? goalZ : entryLink
                        ? startGridZ + (direction / 2) * step : current.z() + DIRECTIONS[direction][1] * step;
                double lateral = corridor.lateralDistance(nextX, nextZ);
                if (lateral > corridor.lateralLimit()) continue;
                // 换村口后的包围盒对地表和洞内搜索都有效，让合法绕行有机会进入队列。
                if (hasBan && ban.intersectsSegment(current.x(), current.z(), nextX, nextZ)) continue;
                if (!terrain.contains(nextX, nextZ)) {
                    // 只有从已展开节点实际走到的边才是补采证据，矩形空角无需加载。
                    count.missingEdges++;
                    if (missingTerrain != null) missingTerrain.note(nextX, nextZ);
                    continue;
                }
                double horizontal = Math.hypot(nextX - current.x(), nextZ - current.z());
                // 默认坡限按站计；斜走的栅格不会凭空多出 √2 倍的可铺站数。
                double gradeDistance = byArc ? horizontal : Math.max(Math.abs(nextX - current.x()), Math.abs(nextZ - current.z()));
                int riseBudget = singleBlockStations ? 1 : (int) Math.floor(maxRisePerBlock * gradeDistance);
                if (riseBudget == 0 && (nextX != current.x() || nextZ != current.z())) riseBudget = 1;
                double length = current.length + horizontal;
                // 保留固定入口及拼接点。避开的只有首稿中段周围几格，仍需遵守原有禁行和施工坡度。
                if (dryApproach && (nextX != goalX || nextZ != goalZ) && pinned.blocksMiddle(nextX, nextZ)) continue;
                // 巨树预留还是 BAND 的整列禁令，平面无解不能借多层搜索穿过去。
                if (hasTrees && trees.intersects(current.x(), current.z(), nextX, nextZ)) continue;
                // 干地接坡依赖地形上界；遇水交回现有跨越与换岸流程。
                if ((surfaceOnly || dryApproach) && (length + Math.hypot(goalX - nextX, goalZ - nextZ) > maxLength
                        || terrain.isColumnWater(nextX, nextZ))) continue;
                expandColumn(current, direction, nextX, nextZ, horizontal, riseBudget, edges, lateral);
            }
        }

        private void expandColumn(Node current, int direction, int nextX, int nextZ,
                                  double horizontal, int riseBudget, PathfindingHelper.PlanningEdges edges, double lateral) {
            boolean goalColumn = nextX == goalX && nextZ == goalZ;
            boolean startColumn = nextX == startX && nextZ == startZ;
            boolean fixed = goalColumn || startColumn;
            var column = terrainColumn(nextX, nextZ, fixed);
            int terrainY = column.height;
            int top = goalColumn ? goalY : startColumn ? startY : terrainY;
            int firstDepth = 0, lastDepth = 0, depthStep = layers.step();
            int fill = column.fill;
            if (!fixed && singleBlockStations) {
                // 一格站具备真实整数高程，定深和量化地表都只枚举可达的三格范围。
                int bottom = surfaceOnly ? top : Math.max(COARSE_MIN_BUILD_Y, top - layers.maxDepth());
                firstDepth = Math.max(surfaceOnly ? -quantization : -fill, top - current.y() - riseBudget);
                lastDepth = top - Math.max(bottom, current.y() - riseBudget);
                depthStep = 1;
            } else if (!fixed && !surfaceOnly) {
                firstDepth = layers.firstReachableDepth(top, current.high + riseBudget, fill);
                lastDepth = layers.lastReachableDepth(top, current.low - riseBudget);
            }
            // 平面和逐格短接坡仍拒绝回访。粗三维候选要等下一站的高程区间确定再比较施工体积。
            if (firstDepth > lastDepth || !compareFoldVolumes && needsDistinctCenterline
                    && current.revisitsCenterline(nextX, nextZ)) return;
            var fold = compareFoldVolumes ? current.foldLimits(nextX, nextZ, horizontal, roadRadius, foldClearance)
                    : FoldLimits.UNBOUNDED;
            if (fold.floor() > fold.ceiling()) return;
            // 逐层保留保护体积和坡度检查，整列共用前站、转角、水平偏移与水文。
            BlockPos currentPos = new BlockPos(current.x(), current.y(), current.z());
            double turnPenalty = current.direction() < 0 || current.direction() == direction ? 0.0D : 4.0D;
            double deviation = lateral * config.deviationWeight() / step;
            for (int depth = firstDepth; depth <= lastDepth; depth += depthStep) {
                int nextY = top - depth;
                int surfaceTop = fixed || singleBlockStations ? nextY : nextY + quantization;
                // 传递前面整条路径的可达高程区间，不能每过一站就重新领取量化余量。
                int low = Math.max(nextY, current.low - riseBudget);
                int high = Math.min(surfaceTop, current.high + riseBudget);
                if (low > high || low < fold.floor() || high > fold.ceiling()) continue;
                int rise = Math.max(0, Math.max(nextY - current.high, current.low - surfaceTop));
                int slopeExcess = 0;
                if (singleBlockStations) {
                    int allowance = nextX != current.x() && nextZ != current.z() ? diagonalAllowance : axialAllowance;
                    slopeExcess = CoarseStationSlope.advance(current.slopeExcess,
                            nextY - current.y(), allowance);
                    if (!CoarseStationSlope.isReachable(slopeExcess)) continue;
                }

                // 无粗稿补搜必须实际找到无建筑冲突的边，受阻时不再读水文。
                if (avoidBuildings && edges.intersects(currentPos, new BlockPos(nextX, nextY, nextZ))) continue;

                if (Double.isNaN(column.waterPenalty)) {
                    PathTerrainField.SampleBundle sample = surfaceOnly ? null : terrain.sampleBundle(nextX, nextZ);
                    column.waterPenalty = sample != null && sample.columnWater()
                            ? 2400.0D + sample.waterDepth() * Math.max(1.0D, config.waterDepthWeight())
                            : (terrain.isNearWater(nextX, nextZ, step)
                            ? 120.0D + config.nearWaterCost() : 0.0D);
                }
                // 拟建路基也有造价，避免把可以贴地施工的道路无故抬高。
                double earthworkPenalty = Math.abs((double) terrainY - nextY) * 2.5D;
                double grade = rise / Math.max(1.0D, horizontal);
                double nextCost = current.cost()
                        + horizontal
                        + rise * RISE_UNIT_COST
                        + earthworkPenalty
                        + grade * grade * GRADE_COST
                        + column.waterPenalty
                        + turnPenalty
                        + deviation;

                double old = best.get(nextX, low, singleBlockStations ? slopeExcess : high, nextZ, direction);
                if (old <= nextCost) continue;
                // 软避让只增加代价。连无障碍下界也不能改写状态的边，无需逐格扫描建筑。
                if (!avoidBuildings && edges.intersects(currentPos, new BlockPos(nextX, nextY, nextZ))) {
                    nextCost += PathfindingConstants.PLANNING_OBSTACLE_COST;
                    if (old <= nextCost) continue;
                }
                Node next = new Node(nextX, nextY, nextZ, direction, nextCost,
                        nextCost + heuristic.estimate(nextX, nextZ, nextY), current, current.length + horizontal,
                        low, high, slopeExcess);
                best.put(next);
                open.add(next);
            }
        }

        /** 同一份只读地形上，不同来向、洞深和折返状态共用列高和水文。碰撞仍逐边逐层检查。 */
        private TerrainColumn terrainColumn(int x, int z, boolean fixed) {
            long key = ((long) x << 32) | (z & 0xffffffffL);
            int slot = (int) HashCommon.mix(key) & (columns.length - 1);
            var column = columns[slot];
            if (column == null || column.key != key) {
                int height = terrain.height(x, z);
                // 只在旱地垫坡，湿列和两端的固定高程均不允许填土。
                int fill = !fixed && layers.maxFill() > 0 && !terrain.isRoutingWater(x, z)
                        ? layers.maxFill() : 0;
                column = new TerrainColumn(key, height, fill);
                columns[slot] = column;
            }
            return column;
        }

        private static final class TerrainColumn {
            final long key;
            final int height, fill;
            double waterPenalty = Double.NaN;

            TerrainColumn(long key, int height, int fill) {
                this.key = key;
                this.height = height;
                this.fill = fill;
            }
        }
    }

    /** 单次搜索按列分组，同一列的每个高程独立记录已查、受阻两位。散列冲突只淘汰旧组。 */
    static final class ObstacleProbes implements Predicate<BlockPos> {
        private static final int CAPACITY = 16_384;
        private final Column[] columns = new Column[CAPACITY];
        private final Predicate<BlockPos> check;

        ObstacleProbes(Predicate<BlockPos> check) {
            this.check = check;
        }

        @Override
        public boolean test(BlockPos pos) {
            // 海面附近的路面、桥和洞身尽量留在同一组。
            int group = (pos.getY() + 32) >> 6;
            int index = (int) HashCommon.mix((pos.asLong() + 32L) & ~63L) & (CAPACITY - 1);
            var column = columns[index];
            if (column == null) {
                column = new Column();
                columns[index] = column;
            }
            if (column.x != pos.getX() || column.z != pos.getZ() || column.group != group) {
                column.x = pos.getX();
                column.z = pos.getZ();
                column.group = group;
                column.known = 0L;
                column.blocked = 0L;
            }
            long bit = 1L << (pos.getY() & 63);
            if ((column.known & bit) == 0L) {
                if (check.test(pos)) column.blocked |= bit;
                column.known |= bit;
            }
            return (column.blocked & bit) != 0L;
        }

        private static final class Column {
            int x, z, group;
            long known, blocked;
        }
    }

    private static boolean reconstructedIsClear(List<BlockPos> path,
            Predicate<BlockPos> blocks) {
        var edges = new PathfindingHelper.PlanningEdges(blocks);
        for (int i = 1; i < path.size(); i++) {
            if (edges.intersects(path.get(i - 1), path.get(i))) return false;
        }
        return true;
    }

    /** 搜索和过渡共用配置坡度上限，并沿用0.1至0.9的限幅。 */
    static double maxGradeFraction() {
        return Math.max(0.1D, Math.min(0.9D, ConfigService.routeSettings().planning().maxGradeFraction()));
    }

    private static TunnelLayers tunnelLayers(int depth, double extraClimb) {
        // 只有发现爬升缺口才细分洞深和开填方层，普通走廊用原来较少的高程状态。
        return extraClimb > 0.0D
                ? new TunnelLayers(depth, ConfigService.routeSettings().planning().surfaceFillMaxBlocks(), 1)
                : new TunnelLayers(depth, 0, COARSE_TUNNEL_VERTICAL_STEP);
    }

    static TunnelLayers coarseClimbLayers(int configuredDepth, int configuredFill, double missingHeight, int gridStep) {
        if (missingHeight < 24.0D) return new TunnelLayers(configuredDepth, configuredFill, 1);
        int requiredDepth = (int) Math.ceil(Math.max(0.0D, missingHeight)) + 12;
        int maxDepth = Math.max(configuredDepth, Math.min(96, requiredDepth));
        // 两格细网格的单边只许升一格，洞深奇偶会影响窄口可达性，因此继续逐格枚举。
        return new TunnelLayers(maxDepth, configuredFill, gridStep >= 4 ? COARSE_TUNNEL_VERTICAL_STEP : 1);
    }

    /** 列内高程与前站的可达坡度相交，给盘山地表、引道和洞身共用。 */
    record TunnelLayers(int maxDepth, int maxFill, int step) {
        private static final TunnelLayers SURFACE = new TunnelLayers(0, 0, 1);

        int firstReachableDepth(int ground, int reachableTop, int fill) {
            return Math.ceilDiv(Math.max(-fill, ground - reachableTop), step) * step;
        }

        int lastReachableDepth(int ground, int reachableBottom) {
            return Math.min(maxDepth, ground - Math.max(COARSE_MIN_BUILD_Y, reachableBottom));
        }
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

    private record StateKey(int x, int low, int upperOrExcess, int z, int direction) {
    }

    /** 单高程状态压成相对坐标各 22 位、高程 16 位、来向 4 位。量化区间和超界坐标仍用完整键。 */
    static final class StateCosts {
        private static final int HALF_RANGE = 1 << 21;
        private static final long FULL_KEY = -1L;
        private final int originX, originZ;
        private final boolean singleBlockStations;
        private final Long2DoubleOpenHashMap compact = new Long2DoubleOpenHashMap();
        private final Object2DoubleOpenHashMap<StateKey> full = new Object2DoubleOpenHashMap<>();

        StateCosts(int x, int z, boolean singleBlockStations) {
            originX = x;
            originZ = z;
            this.singleBlockStations = singleBlockStations;
            compact.defaultReturnValue(Double.NaN);
            full.defaultReturnValue(Double.NaN);
        }

        private double get(Node node) {
            return get(node.x, node.low, singleBlockStations ? node.slopeExcess : node.high, node.z, node.direction);
        }

        double get(int x, int low, int upper, int z, int direction) {
            long packed = pack(x, low, upper, z, direction);
            if (packed != FULL_KEY) return compact.get(packed);
            return full.getDouble(new StateKey(x, low, upper, z, direction));
        }

        private void put(Node node) {
            // 逐格模式使用接坡余量作为第三维，其余用高程区间上界。
            put(node.x, node.low, singleBlockStations ? node.slopeExcess : node.high, node.z, node.direction, node.cost);
        }

        void put(int x, int low, int upper, int z, int direction, double cost) {
            long packed = pack(x, low, upper, z, direction);
            if (packed == FULL_KEY) full.put(new StateKey(x, low, upper, z, direction), cost);
            else compact.put(packed, cost);
        }

        private long pack(int x, int low, int upper, int z, int direction) {
            if (low != upper || low != (short) low || direction < 0 || direction >= 15) return FULL_KEY;
            long dx = (long) x - originX + HALF_RANGE;
            long dz = (long) z - originZ + HALF_RANGE;
            if (dx < 0 || dx >= 2 * HALF_RANGE || dz < 0 || dz >= 2 * HALF_RANGE) return FULL_KEY;
            return (dx << 42) | (dz << 20) | ((low & 0xffffL) << 4) | direction;
        }
    }

    private static final class ExpansionCount {
        private int expanded;
        private int climbReserve;
        private int addedStates;
        private int missingEdges;
    }

    /** 地表绕行共用原稿长度、倍率和缺高，所有预算仍由正式搜索入口裁定。 */
    record SurfaceSearch(List<BlockPos> baseline, double detourMultiplier, double slopeDeficit) {
    }

    /** 备选搜索共享地形、规则及累计展开计数，只替换本轮额度和接纳回调。 */
    private record SearchRequest(BlockPos start, BlockPos goal, PathTerrainField terrain,
                                 PathfindingCostConfig config, int maxExpandedStates, boolean surfaceOnly,
                                 boolean avoidBuildings, double maxLength, ServerLevel level, double extraClimb,
                                 TunnelLayers layers, PinnedBudget pinned,
                                 Predicate<List<BlockPos>> acceptApproach, ExpansionCount count) {
        private SearchRequest with(int stateLimit, PinnedBudget nextPinned,
                                   Predicate<List<BlockPos>> nextAccept) {
            return new SearchRequest(start, goal, terrain, config, stateLimit, surfaceOnly, avoidBuildings,
                    maxLength, level, extraClimb, layers, nextPinned, nextAccept, count);
        }
    }

    private record RemainingCost(int goalX, int goalZ, int goalY, double climbGrade,
                                 double weight, double riseUnitEstimate) {
        private double estimate(int x, int z, int y) {
            double dx = (double) goalX - x, dz = (double) goalZ - z;
            double direct = Math.sqrt(dx * dx + dz * dz);
            if (climbGrade == 0.0D) return direct * weight;
            // 到出口的净高差既约束剩余路程，也至少要支付这些格的抬升代价。
            double rise = Math.abs((double) goalY - y);
            return Math.max(direct, rise / climbGrade) * weight + rise * riseUnitEstimate;
        }
    }

    private record PinnedBudget(long deadline, ExpansionCount count, BlockPos excludedMiddle) {
        boolean blocksMiddle(int x, int z) {
            return excludedMiddle != null
                    && Bounds.horizontalDistanceSquared(x, z, excludedMiddle.getX(), excludedMiddle.getZ())
                    < PINNED_ALTERNATE_CLEARANCE_SQUARED;
        }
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
        private final int slopeExcess;
        private final int minX, maxX, minZ, maxZ;

        private Node(int x, int y, int z, int direction, double cost,
                     double score, Node parent, double length) {
            this(x, y, z, direction, cost, score, parent, length, y, y, 0);
        }

        private Node(int x, int y, int z, int direction, double cost,
                     double score, Node parent, double length, int low, int high, int slopeExcess) {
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
            this.slopeExcess = slopeExcess;
            // 已走走廊的包围盒可以让常见的向外推进跳过回溯。
            minX = parent == null ? x : Math.min(x, parent.minX);
            maxX = parent == null ? x : Math.max(x, parent.maxX);
            minZ = parent == null ? z : Math.min(z, parent.minZ);
            maxZ = parent == null ? z : Math.max(z, parent.maxZ);
        }

        private boolean revisitsCenterline(int nextX, int nextZ) {
            boolean diagonal = x != nextX && z != nextZ;
            for (Node node = this; node != null && nextX >= node.minX && nextX <= node.maxX
                    && nextZ >= node.minZ && nextZ <= node.maxZ; node = node.parent) {
                if (node.x == nextX && node.z == nextZ) return true;
                Node before = node.parent;
                if (diagonal && before != null && node.x != before.x && node.z != before.z
                        && node.x + before.x == x + nextX && node.z + before.z == z + nextZ) return true;
            }
            return false;
        }

        private FoldLimits foldLimits(int nextX, int nextZ, double edgeLength, int roadRadius, int clearance) {
            int width = roadRadius * 2;
            int lowX = Math.min(x, nextX), highX = Math.max(x, nextX);
            int lowZ = Math.min(z, nextZ), highZ = Math.max(z, nextZ);
            int floor = Integer.MIN_VALUE, ceiling = Integer.MAX_VALUE;
            var candidateEdge = new CoarseRouteGeometry.Segment(x, z, nextX, nextZ);
            for (Node node = this; node != null && highX >= node.minX - width && lowX <= node.maxX + width
                    && highZ >= node.minZ - width && lowZ <= node.maxZ + width; node = node.parent) {
                Node before = node.parent;
                int fromX = before == null ? node.x : before.x;
                int fromZ = before == null ? node.z : before.z;
                int gap = Math.max(Math.max(lowX - Math.max(node.x, fromX), Math.min(node.x, fromX) - highX),
                        Math.max(lowZ - Math.max(node.z, fromZ), Math.min(node.z, fromZ) - highZ));
                if (gap > width) continue;
                boolean sameColumn = node.x == nextX && node.z == nextZ;
                var previousEdge = new CoarseRouteGeometry.Segment(fromX, fromZ, node.x, node.z);
                boolean crosses = gap <= 0 && before != null
                        && CoarseRouteGeometry.crosses(candidateEdge, previousEdge);
                // 连续坡面本来就会重叠一个路幅，回到旧列或直接穿过旧中心线时没有这个豁免。
                if (!sameColumn && !crosses && (length + edgeLength - node.length
                        <= Math.hypot(nextX - node.x, nextZ - node.z) + 2.0 * width
                        || !CoarseRouteGeometry.withinWidth(candidateEdge, previousEdge, width))) continue;
                int oldLow = before == null ? node.low : Math.min(node.low, before.low);
                int oldHigh = before == null ? node.high : Math.max(node.high, before.high);
                // 同一方向的所有候选高程共用这次历史路腿扫描。新边须整个留在旧边下方或上方。
                if (overlappingFoldHeights(low, high, oldLow, oldHigh, clearance)) return FoldLimits.BLOCKED;
                if (low > oldHigh) floor = Math.max(floor, oldHigh + clearance);
                else ceiling = Math.min(ceiling, oldLow - clearance);
            }
            return floor == Integer.MIN_VALUE && ceiling == Integer.MAX_VALUE
                    ? FoldLimits.UNBOUNDED : new FoldLimits(floor, ceiling);
        }

        private int x() { return x; }
        private int y() { return y; }
        private int z() { return z; }
        private int direction() { return direction; }
        private double cost() { return cost; }
        private double score() { return score; }
        private Node parent() { return parent; }
    }

    static boolean overlappingFoldHeights(int aLow, int aHigh, int bLow, int bHigh, int clearance) {
        return Math.max(aLow, bLow) - Math.min(aHigh, bHigh) < clearance;
    }

    static int foldClearance() {
        var appearance = ConfigService.routeSettings().roadAppearance();
        return Math.max(appearance.roadClearHeight(), appearance.tunnelClearHeight()) + 3;
    }

    private record FoldLimits(int floor, int ceiling) {
        private static final FoldLimits UNBOUNDED = new FoldLimits(Integer.MIN_VALUE, Integer.MAX_VALUE);
        private static final FoldLimits BLOCKED = new FoldLimits(1, 0);
    }

    private record Corridor(int startX, int startZ, int goalX, int goalZ,
                            double directLength, double lateralLimit, double endpointPadding) {
        static Corridor forRoute(int startX, int startZ, int goalX, int goalZ, int step, double extraClimb,
                                 boolean useDetourDisk) {
            double dx = goalX - startX;
            double dz = goalZ - startZ;
            double direct = Math.max(1.0D, Math.hypot(dx, dz));
            double lateral = Math.min(640.0D, Math.max(step * 18.0D, direct * 0.50D + extraClimb * 0.75D));
            if (useDetourDisk) lateral = Math.max(lateral, direct * 0.50D);
            double padding = Math.max(step * 6.0D, Math.min(144.0D, direct * 0.20D));
            return new Corridor(startX, startZ, goalX, goalZ, direct, lateral, padding);
        }

        /** 超出端部延伸范围时返回无穷大，其余点的垂距同时用于限宽和偏线计价。 */
        double lateralDistance(int x, int z) {
            double dx = goalX - startX;
            double dz = goalZ - startZ;
            double fromX = x - startX;
            double fromZ = z - startZ;
            double projection = fromX * dx + fromZ * dz;
            if (projection < -endpointPadding * directLength
                    || projection > directLength * directLength + endpointPadding * directLength) {
                return Double.POSITIVE_INFINITY;
            }
            return Math.abs(fromX * dz - fromZ * dx) / directLength;
        }
    }
}
