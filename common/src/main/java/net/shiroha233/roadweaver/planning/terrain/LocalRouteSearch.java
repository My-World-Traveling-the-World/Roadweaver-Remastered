/* 文件职责：在有界地形窗口内搜索替代走线，协调陆路比选与候选验收。 */
package net.shiroha233.roadweaver.planning.terrain;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.EdgeObstacle;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.Node;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.StateKey;
import net.shiroha233.roadweaver.planning.terrain.SearchBudgetPolicy.Outcome;

import static net.shiroha233.roadweaver.planning.terrain.Bounds.horizontalDistanceSquared;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.pathlogic.core.ProfileCandidateScope;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Predicate;

import static net.shiroha233.roadweaver.planning.terrain.Bounds.key;

/**
 * 在局部窗口内比较地表和隧道走线，窗口边界与施工约束分别传递。
 * <p>有水时先尝试预算内陆路，再按配置开放水域。搜索可调用完整候选验收，
 * 遭拒后在同一额度内继续比选，最终拼回整路与修复接纳仍由调用方完成。
 */
final class LocalRouteSearch {
    private static final double VERTICAL_COST = 8.0D;
    private static final double GRADE_COST = 90.0D;

    /** 搜索区域和网格。冲突中心存在时只展开圆域，端点保留其采样请求。 */
    record Window(int margin, int step, BoundingBox conflictBox, BlockPos conflictCenter) {}

    /** 一次局修窗口只共享地形。洞层、保护、候选和采纳额度由各趟重新确定。 */
    private final List<BlockPos> original;
    private final AccurateHeightSampler sampler;
    private final PathfindingCostConfig config;
    private final Window window;
    private Terrain terrain;

    // 同一窗口内可切换走法和边障碍，路幅、坡限、结构净距或水价改变则重新准备。
    private record TerrainInputs(Bounds bounds, int roadWidth, int profilePerTwo, int structureClearance,
            boolean localStructureDetour, WaterCostModel.LocalCosts costs) {}

    private record Terrain(TerrainInputs inputs,
            Map<Long, AccurateHeightSample> samples, Long2ObjectOpenHashMap<Integer> heights, int[] riverDistances) {}

    LocalRouteSearch(List<BlockPos> original, AccurateHeightSampler sampler, PathfindingCostConfig config, Window window) {
        this.original = List.copyOf(original);
        this.sampler = sampler;
        this.config = config;
        this.window = window;
    }

    /** 路体约束。正路宽固定原端点；地表待求坡标记仅供具备正式纵断面验收的入口使用。 */
    record Constraints(EdgeObstacle obstacle, boolean allowTunnel, int structureClearance, int tunnelFloorY,
            boolean localStructureDetour, int roadWidth, int profilePerTwo, boolean surfaceProfilePending) {
        Constraints(EdgeObstacle obstacle, boolean allowTunnel, int structureClearance, int tunnelFloorY,
                boolean localStructureDetour, int roadWidth, int profilePerTwo) {
            this(obstacle, allowTunnel, structureClearance, tunnelFloorY, localStructureDetour,
                    roadWidth, profilePerTwo, false);
        }
    }

    /** 同一窗口共用状态额度，验收期间的新搜索继承当前窗口剩余墙钟。 */
    private static final class SearchBudget {
        private static final ThreadLocal<SearchBudget> ACCEPTANCE = new ThreadLocal<>();
        final long duration = SearchBudgetPolicy.repairWindowBudgetNanos();
        final long startedAt = System.nanoTime();
        final long deadline;
        final int depth;
        int stateLimit;
        int expanded;

        SearchBudget() {
            var parent = ACCEPTANCE.get();
            deadline = Math.min(ProfileCandidateScope.recoveryDeadlineNanos(),
                    parent == null ? startedAt + duration : Math.min(startedAt + duration, parent.deadline));
            depth = parent == null ? 0 : parent.depth + 1;
        }

        /** 验收可继续修复其它路段；嵌套搜索沿用剩余时间，完整通过的候选照常交付。 */
        boolean accepts(Predicate<List<BlockPos>> accept, List<BlockPos> route) {
            if (accept == null) return true;
            var previous = ACCEPTANCE.get();
            ACCEPTANCE.set(this);
            try {
                return accept.test(route);
            } finally {
                if (previous == null) ACCEPTANCE.remove();
                else ACCEPTANCE.set(previous);
            }
        }

        int remainingStates(int requestedLimit) {
            if (stateLimit == 0) stateLimit = requestedLimit;
            return Math.max(0, stateLimit - expanded);
        }
    }

    static List<BlockPos> findLocalRoute(List<BlockPos> original, AccurateHeightSampler sampler,
            PathfindingCostConfig config, Window window, Constraints constraints,
            Predicate<List<BlockPos>> accept) {
        return new LocalRouteSearch(original, sampler, config, window).findLocalRoute(constraints, accept);
    }

    /** 普通局修在同一轮预算内验收地表纵坡。洞层高度已由三维搜索确定，沿用逐边坡限。 */
    List<BlockPos> findRepairRoute(Constraints constraints) {
        if (constraints.allowTunnel()) {
            return findLocalRoute(constraints, null);
        }
        class SurfaceProfile {
            List<BlockPos> accepted;

            boolean check(List<BlockPos> route) {
                var profile = RoadPathCalculator.projectSurfaceProfile(
                        route, constraints.roadWidth(), constraints.profilePerTwo(), sampler);
                if (profile == null) return false;
                // 改高或加密后可能碰到先前从上方掠过的建筑，按新高程复核整幅。
                if (!profile.equals(route)) {
                    for (int i = 1; i < profile.size(); i++) {
                        var from = profile.get(i - 1);
                        var to = profile.get(i);
                        if (ConflictDetector.edgeIntersectsProtected(from, to, constraints.structureClearance())
                                || constraints.obstacle().blocked(from, to)) return false;
                    }
                }
                accepted = profile;
                return true;
            }
        }
        var profile = new SurfaceProfile();
        return findLocalRoute(constraints, profile::check) == null ? null : profile.accepted;
    }

    List<BlockPos> findLocalRoute(Constraints constraints, Predicate<List<BlockPos>> accept) {
        TaskFailures.throwIfInterrupted();
        var budget = new SearchBudget();
        // 已到期的嵌套调用直接沿用搜索停止诊断，避免在水域检查时再次采样。
        if (System.nanoTime() >= budget.deadline) return searchLocalRoute(constraints, false, accept, budget);
        var deferred = new ArrayList<List<BlockPos>>();
        // 绕行倍率决定陆路优先级。含水搜索失败后仍可使用超过优先预算的旱路。
        double gateFactor = Math.max(0.0D, Math.min(10.0D,
                ConfigService.routeSettings().planning().landDetourFactor()));
        if (gateFactor > 0.0D && checkCorridorWater()) {
            long gateStartedAt = System.nanoTime();
            AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(false);
            double direct = AccurateGradeRepairPlanner.horizontalDistance(original.get(0), original.get(original.size() - 1));
            double landCap = WaterCostModel.landDetourCap(direct, AccurateGradeRepairPlanner.routeLength(original), gateFactor);
            double landCapMetric = landCap + AccurateGradeRepairPlanner.routeClimb(original) * AccurateGradeRepairPlanner.VERTICAL_EQUIV_BLOCKS;
            Predicate<List<BlockPos>> landAccept = accept == null ? null : route -> {
                if (equivalentLength(route) <= landCapMetric) return accept.test(route);
                // 验收回调会保存候选的定稿结果，只有选用这条路线时才调用。
                deferred.add(route);
                return false;
            };
            List<BlockPos> land = searchLocalRoute(constraints, true, landAccept, budget);
            // 绕行上限同时容纳直连倍数和原走廊长度，已绕远的局部窗口仍可修复。
            long gateNanos = System.nanoTime() - gateStartedAt;
            String verdict;
            double landLength = -1.0D;
            if (land == null) {
                if (Boolean.TRUE.equals(AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get())) {
                    verdict = "land-budget-exhausted";
                } else verdict = "no-land-route";
            } else {
                landLength = AccurateGradeRepairPlanner.routeLength(land);
                // 两侧都将爬升折算为等效长度，避免用更陡的陆路交换少量水平距离。
                if (equivalentLength(land) <= landCapMetric) {
                    WaterCostModel.recordWaterGateDiag("land", landLength, direct, gateFactor, gateNanos);
                    return land;
                }
                deferred.add(land);
                verdict = "detour-too-long";
            }
            WaterCostModel.recordWaterGateDiag(verdict, landLength, direct, gateFactor, gateNanos);
        }
        var mixed = searchLocalRoute(constraints, false, accept, budget);
        if (mixed != null) return mixed;
        for (var candidate : deferred) {
            TaskFailures.throwIfInterrupted();
            boolean accepted = budget.accepts(accept, candidate);
            TaskFailures.throwIfInterrupted();
            if (accepted) {
                AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(false);
                return candidate;
            }
        }
        return null;
    }

    /** 水域预查早于搜索窗口，单独记录这里的采样异常，原异常由调用方处理。 */
    private boolean checkCorridorWater() {
        if (!diagnosticsEnabled()) return corridorTouchesWater(original, sampler);
        long start = System.nanoTime();
        try {
            boolean wet = corridorTouchesWater(original, sampler);
            long elapsedUs = (System.nanoTime() - start) / 1_000L;
            String scope = original.getFirst() + "->" + original.getLast();
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("route.local_search.water_precheck", scope,
                        "stations=" + original.size() + " wet=" + wet + " sample_us=" + elapsedUs);
            } else {
                AccurateGradeRepairPlanner.LOGGER.info("【局修走廊水域预查】 [ROAD-LOCAL-WATER] start={} goal={} stations={} wet={} sampleUs={}",
                        original.getFirst(), original.getLast(), original.size(), wet, elapsedUs);
            }
            return wet;
        } catch (RuntimeException failure) {
            traceFailure("water", failure, start);
            throw failure;
        }
    }

    /** 后端缺列会在返回采样表之前抛出异常，保留原消息中的坐标和中断状态。 */
    private void traceFailure(String stage, RuntimeException failure, long start) {
        Throwable cause = TaskFailures.unwrap(failure);
        boolean cancelled = cause instanceof CancellationException || cause instanceof InterruptedException
                || Thread.currentThread().isInterrupted();
        String stop = cancelled ? "cancelled" : "exception";
        long elapsedUs = (System.nanoTime() - start) / 1_000L;
        String scope = original.getFirst() + "->" + original.getLast();
        if (RoadFlowDiagnostics.enabled()) {
            RoadFlowDiagnostics.log("route.local_search.failure", scope,
                    "stop=" + stop + " stage=" + stage + " center=" + window.conflictCenter()
                            + " step=" + window.step() + " margin=" + window.margin()
                            + " elapsed_us=" + elapsedUs + " error=" + cause);
        } else {
            AccurateGradeRepairPlanner.LOGGER.info("【局修中断或异常】 [ROAD-LOCAL-TRACE] stop={} stage={} start={} goal={} center={} step={} margin={} elapsedUs={} error={}",
                    stop, stage, original.getFirst(), original.getLast(), window.conflictCenter(),
                    window.step(), window.margin(), elapsedUs, cause.toString());
        }
    }

    private static boolean diagnosticsEnabled() {
        return LocalSearchTrace.enabled() || RoadFlowDiagnostics.enabled();
    }

    private static double equivalentLength(List<BlockPos> route) {
        return AccurateGradeRepairPlanner.routeLength(route)
                + AccurateGradeRepairPlanner.routeClimb(route) * AccurateGradeRepairPlanner.VERTICAL_EQUIV_BLOCKS;
    }

    /** 走廊水深大于一格时启用前置陆路比选，无可检查路径时仍尝试。 */
    static boolean corridorTouchesWater(List<BlockPos> original, AccurateHeightSampler sampler) {
        if (original == null || original.size() < 2 || sampler == null) return true;
        List<BlockPos> requests = new ArrayList<>(original.size());
        for (BlockPos pos : original) {
            if (pos != null) requests.add(pos);
        }
        if (requests.isEmpty()) return true;
        Map<Long, AccurateHeightSample> samples = sampler.samplePositions(requests);
        for (BlockPos pos : requests) {
            if (WaterCostModel.isWetColumn(samples.get(AccurateHeightSample.key(pos.getX(), pos.getZ())))) return true;
        }
        return false;
    }
    /** 单趟搜索，禁水开关仅用于前置陆路比选。 */
    static List<BlockPos> searchLocalRoute(List<BlockPos> original, AccurateHeightSampler sampler,
            PathfindingCostConfig config, Window window, Constraints constraints, boolean wetBlocked,
            Predicate<List<BlockPos>> accept) {
        return new LocalRouteSearch(original, sampler, config, window)
                .searchLocalRoute(constraints, wetBlocked, accept, new SearchBudget());
    }

    private List<BlockPos> searchLocalRoute(Constraints constraints, boolean wetBlocked,
            Predicate<List<BlockPos>> accept, SearchBudget budget) {
        TaskFailures.throwIfInterrupted();
        AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(false);
        SearchBudgetPolicy.LAST_LOCAL_SEARCH_DIAG.remove();
        if (System.nanoTime() >= budget.deadline) {
            AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(true);
            String summary = SearchBudgetPolicy.recordLocalSearchDiag(constraints, 0, Math.max(0, budget.stateLimit - budget.expanded),
                    budget.startedAt, 0, Outcome.WALL_TIMEOUT);
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("route.local_search", original.getFirst() + "->" + original.getLast(),
                        "outcome=budget_exhausted stage=entry nested_depth=" + budget.depth + " " + summary);
            } else if (LocalSearchTrace.enabled()) {
                AccurateGradeRepairPlanner.LOGGER.info("【局修进入窗口时已超时】 [ROAD-LOCAL-TRACE] stage=entry start={} goal={} nestedDepth={} {}",
                        original.getFirst(), original.getLast(), budget.depth, summary);
            }
            return null;
        }
        var search = new Search(constraints, wetBlocked, accept, budget);
        try {
            return search.prepareTerrain() ? search.run() : null;
        } catch (RuntimeException failure) {
            SearchBudgetPolicy.LAST_LOCAL_SEARCH_DIAG.remove();
            if (search.trace != null) {
                traceFailure(search.trace.stage, failure, search.searchStartedAt);
            }
            throw failure;
        }
    }

    /** 每趟单独维护队列和诊断，陆路与含水两趟共享当前走法的窗口预算。 */
    private final class Search {
        private final boolean wetBlocked;
        private final Predicate<List<BlockPos>> accept;
        private final SearchBudget budget;
        private final int step, structureClearance, tunnelFloorY, roadWidth, profilePerTwo, radius;
        private final EdgeObstacle obstacle;
        private final Constraints constraints;
        private final boolean allowTunnel, pinnedEndpoints, surfaceProfilePending;
        private final BlockPos conflictCenter, start, goal;
        private final Bounds bounds;
        private int expandedStateLimit, startX, startZ, goalX, goalZ, startGridX, startGridZ, startY, goalY;
        private long searchStartedAt, searchDeadlineNanos;
        private boolean offGridStart, offGridGoal, lengthBoundPrune;
        private double chord, originalLength, lengthBound, lengthSlack, searchHeuristicWeight;
        private WaterCostModel.LocalCosts waterCosts;
        private Map<Long, AccurateHeightSample> samples;
        private Long2ObjectOpenHashMap<Integer> heights;
        private int[] riverDistanceField;
        private int riverDistanceGridW;
        private LocalCandidateFrontiers frontiers;
        private FoldChecks foldChecks;
        private Set<List<BlockPos>> rejectedPaths;
        private int expanded, footprintPruned, footprintDeferred, gradePruned, prunedByLength;
        private final LocalSearchTrace trace = diagnosticsEnabled() ? new LocalSearchTrace() : null;

        Search(Constraints constraints, boolean wetBlocked, Predicate<List<BlockPos>> accept, SearchBudget budget) {
            this.wetBlocked = wetBlocked;
            this.accept = accept;
            this.budget = budget;
            step = Math.max(1, window.step());
            obstacle = constraints.obstacle();
            allowTunnel = constraints.allowTunnel();
            structureClearance = constraints.structureClearance();
            tunnelFloorY = constraints.tunnelFloorY();
            this.constraints = constraints;
            roadWidth = constraints.roadWidth();
            profilePerTwo = constraints.profilePerTwo();
            surfaceProfilePending = constraints.surfaceProfilePending() && !allowTunnel
                    && roadWidth > 0 && profilePerTwo >= 0 && accept != null;
            var conflictBox = window.conflictBox();
            conflictCenter = window.conflictCenter();
            start = original.get(0);
            goal = original.get(original.size() - 1);
            pinnedEndpoints = roadWidth > 0;
            radius = Math.max(step, window.margin());
            bounds = conflictCenter == null
                    ? Bounds.around(original, radius, step, conflictBox)
                    : Bounds.aroundConflict(conflictCenter, radius, step, start, goal, conflictBox);
        }

        /** 先分配本趟额度，再采齐地形与水域代价；采样耗时计入窗口墙钟。 */
        private boolean prepareTerrain() {
            searchStartedAt = System.nanoTime();
            waterCosts = WaterCostModel.captureLocalCosts();
            boolean localStructureDetour = constraints.localStructureDetour();
            var inputs = new TerrainInputs(bounds, roadWidth, profilePerTwo, structureClearance, localStructureDetour, waterCosts);
            if (terrain != null && !terrain.inputs().equals(inputs)) terrain = null;
            var requests = terrain == null
                    ? bounds.positionsForRoute(step, conflictCenter, radius, start, goal, pinnedEndpoints) : null;
            int columns = requests == null ? terrain.heights().size() : requests.size();
            if (trace != null) trace.requested = columns;
            if (columns == 0) {
                recordOutcome(Outcome.EMPTY_WINDOW);
                return false;
            }
            expandedStateLimit = SearchBudgetPolicy.expandedStateLimit(columns, allowTunnel, step, localStructureDetour);
            expandedStateLimit = budget.remainingStates(expandedStateLimit);
            // 墙钟从当前走法入口计时，包含水域检查和本次需要的采样。
            searchDeadlineNanos = budget.deadline;
            if (wetBlocked) {
                // 陆路比选最多使用四分之一总额度，其余留给允许过水的候选。
                expandedStateLimit = Math.min(expandedStateLimit, budget.stateLimit / 4);
                searchDeadlineNanos = Math.min(searchDeadlineNanos, System.nanoTime() + budget.duration / 4L);
            }
            if (roadWidth > 0) AccurateGradeRepairPlanner.LOGGER.info("【完整路幅局部搜索实际预算】 [ROAD-LOCAL-BUDGET] configuredStates={} effectiveStates={} budgetMs={} step={} tunnel={} building={} landGate={} sampledColumns={} nestedDepth={}",
                    SearchBudgetPolicy.repairWindowStateLimit(), expandedStateLimit, (searchDeadlineNanos - searchStartedAt) / 1_000_000L,
                    step, allowTunnel, localStructureDetour, wetBlocked, columns, budget.depth);
            chord = SearchBudgetPolicy.chordLength(original);
            originalLength = AccurateGradeRepairPlanner.routeLength(original);
            // 仅限制搜索展开范围。已找到的绕行线按坡度和实际冲突决定能否接回。
            lengthBound = Math.max(originalLength + 200, originalLength * 3);
            // 两端偏差各 <= step*sqrt(2)，取 4*step (> 2.83*step) 做安全余量。
            lengthSlack = 4.0D * step;
            lengthBoundPrune = SearchBudgetPolicy.lengthBoundPruneEnabled();
            if (terrain == null) {
                if (trace != null) trace.startSampling();
                samples = sampler.samplePositions(requests);
                if (trace != null) trace.endSampling();
                TaskFailures.throwIfInterrupted();
                heights = new Long2ObjectOpenHashMap<>(columns);
                for (BlockPos request : requests) {
                    long column = key(request.getX(), request.getZ());
                    var sample = samples.get(column);
                    if (sample != null) heights.put(column, Integer.valueOf(sampler.surfaceHeight(sample)));
                    else if (trace != null) trace.missing(request);
                }
                riverDistanceField = waterCosts.riverPenalty() > 0.0D && waterCosts.riverRadius() > 0
                        ? WaterCostModel.buildRiverDistanceField(bounds, step, samples) : null;
                // 缺列允许下一趟补采，避免把暂时缺失的接点永久判为无路。
                if (heights.size() == columns) terrain = new Terrain(inputs, samples, heights, riverDistanceField);
                else RouteFailureScope.note(RouteFailureScope.Reason.MISSING_INPUT);
            } else {
                samples = terrain.samples();
                heights = terrain.heights();
                riverDistanceField = terrain.riverDistances();
                if (trace != null) trace.reused = true;
            }
            riverDistanceGridW = riverDistanceField == null ? 0
                    : (bounds.maxX() - bounds.minX()) / step + 1;

            if (prepareEndpoints()) return true;
            recordOutcome(Outcome.MISSING_ENDPOINT);
            return false;
        }

        /** 固定定稿接点并建立搜索队列，逐格坡限沿用调用方的施工站口径。 */
        private boolean prepareEndpoints() {
            startX = pinnedEndpoints ? start.getX() : AccurateGradeRepairPlanner.nearestGrid(start.getX(), bounds.minX(), step);
            startZ = pinnedEndpoints ? start.getZ() : AccurateGradeRepairPlanner.nearestGrid(start.getZ(), bounds.minZ(), step);
            goalX = pinnedEndpoints ? goal.getX() : AccurateGradeRepairPlanner.nearestGrid(goal.getX(), bounds.minX(), step);
            goalZ = pinnedEndpoints ? goal.getZ() : AccurateGradeRepairPlanner.nearestGrid(goal.getZ(), bounds.minZ(), step);
            startGridX = Math.floorDiv(startX, step) * step;
            startGridZ = Math.floorDiv(startZ, step) * step;
            offGridStart = pinnedEndpoints && (startX != startGridX || startZ != startGridZ);
            offGridGoal = pinnedEndpoints && (Math.floorMod(goalX, step) != 0 || Math.floorMod(goalZ, step) != 0);
            Integer sampledStartY = heights.get(key(startX, startZ));
            Integer sampledGoalY = heights.get(key(goalX, goalZ));
            if (trace != null) {
                trace.sampledStart = sampledStartY;
                trace.sampledGoal = sampledGoalY;
            }
            if (sampledStartY == null || sampledGoalY == null) return false;
            startY = sampledStartY;
            goalY = sampledGoalY;
            // 完整路幅冲突可能发生在深洞内，修复必须接回已定稿路面，不能重新吸到山顶。
            if (pinnedEndpoints) {
                AccurateGradeRepairPlanner.LOGGER.info("【局部候选固定定稿接坡】 [ROAD-LOCAL-ENDPOINTS] start={} goal={} sampledY={}/{} floor={} step={} tunnel={} pinnedXZ=true",
                        start, goal, startY, goalY, tunnelFloorY, step, allowTunnel);
                startY = start.getY();
                goalY = goal.getY();
            }
            if (profilePerTwo >= 0) {
                double previousCap = lengthBound;
                lengthBound = SearchBudgetPolicy.profileLengthBudget(lengthBound, originalLength, Math.abs((double) goalY - startY), profilePerTwo);
                AccurateGradeRepairPlanner.LOGGER.info("【局部候选按实际爬升预留路程】 [ROAD-LOCAL-GRADE] perTwo={} stationStep=1 verticalStep=1 rise={} lengthCap={} previousCap={}",
                        profilePerTwo, Math.abs((double) goalY - startY), lengthBound, previousCap);
            }

            // 纵断面局部搜索沿用现有配置的启发权重，优先把有限展开投向能接回定高终点的层。
            // 未带正式纵坡约束的旧调用仍使用原来的 A* 权重 1，避免改变其它修复口径。
            searchHeuristicWeight = profilePerTwo >= 0 && Double.isFinite(config.heuristicWeight())
                    ? Math.max(0.0D, config.heuristicWeight()) : 1.0D;
            if (roadWidth > 0) AccurateGradeRepairPlanner.LOGGER.info("【局部候选启发权重】 [ROAD-LOCAL-HEURISTIC] profilePerTwo={} weight={}",
                    profilePerTwo, searchHeuristicWeight);

            Node first = new Node(startX, startY, startZ, -1, 0.0D, 0.0D, 0,
                    allowTunnel && roadWidth > 0 ? pinnedTunnelHeuristic(
                            AccurateGradeRepairPlanner.heuristic(startX, startZ, goalX, goalZ), startY, goalY, step, profilePerTwo)
                            * searchHeuristicWeight
                            : AccurateGradeRepairPlanner.heuristic(startX, startZ, goalX, goalZ) * searchHeuristicWeight, null);
            frontiers = new LocalCandidateFrontiers(first, goalX, goalZ, profilePerTwo >= 0 && accept != null,
                    expandedStateLimit, searchDeadlineNanos);
            foldChecks = new FoldChecks(roadWidth, allowTunnel, heights, samples, startX, startZ);
            rejectedPaths = accept == null ? null : new HashSet<>();
            return true;
        }

        private List<BlockPos> run() {
            if (trace != null) trace.startSearch();
            if (allowTunnel && pinnedEndpoints) frontiers.reserveTunnelCandidate(System.nanoTime());
            while (expanded < expandedStateLimit) {
                long now = System.nanoTime();
                if (now >= searchDeadlineNanos || !frontiers.prepare(expanded, now)) break;
                Node current = frontiers.poll();
                if (!frontiers.current(current)) continue;
                if (current.x() == goalX && current.z() == goalZ && (!pinnedEndpoints || current.y() == goalY)) {
                    var route = acceptCandidate(current);
                    if (route != null) return route;
                    continue;
                }
                expand(current);
            }
            // 状态键没有完整父链；队列耗尽只说明本次搜索未交付，不代表所有折返走法都已排除。
            // 状态或墙钟额度中断仍返回 null 交回上层换方案，诊断必须保留本次停止原因。
            // 队列尚有状态即为额度中断，状态上限与墙钟上限都不能被陆路闸门当作确实无路。
            TaskFailures.throwIfInterrupted();
            boolean budgetExhausted = frontiers.hasWork();
            frontiers.finish(budgetExhausted ? "budget_exhausted" : "queue_empty", expanded);
            AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(budgetExhausted);
            recordOutcome(budgetExhausted ? Outcome.BUDGET_EXHAUSTED : Outcome.NO_PATH);
            SearchBudgetPolicy.recordLengthCapDiag(lengthBound, chord, originalLength, -1.0D,
                    prunedByLength, expanded, false);
            if (roadWidth > 0) AccurateGradeRepairPlanner.LOGGER.info("【局部选线完整路幅预筛】 [ROAD-LOCAL-FOOTPRINT] width={} rejected={} gradeRejected={} perTwo={} expanded={} triggered={} deferred={} hintExcess={} result=no_path",
                    roadWidth, footprintPruned, gradePruned, profilePerTwo, expanded, foldChecks.triggers, footprintDeferred, roadWidth / 2.0D);
            return null;
        }

        /** 完整候选拒绝后沿用剩余状态和墙钟额度，重复路线只验收一次。 */
        private List<BlockPos> acceptCandidate(Node current) {
            List<BlockPos> route = AccurateGradeRepairPlanner.reconstruct(current);
            if (!pinnedEndpoints) {
                // 先对齐离网接点的平面坐标，再把采样面与原桥面、洞口的高差摊到引道上。
                route.set(0, start.atY(route.getFirst().getY()));
                route.set(route.size() - 1, goal.atY(route.getLast().getY()));
                route = AccurateGradeRepairPlanner.joinWindow(original, route);
                if (route == null) {
                    if (trace != null) trace.joinRejected++;
                    return null;
                }
            }
            TaskFailures.throwIfInterrupted();
            if (accept != null) {
                if (rejectedPaths.contains(route)) {
                    if (trace != null) trace.duplicateCandidates++;
                    return null;
                }
                long acceptanceStartedAt = System.nanoTime();
                if (trace != null) trace.stage = "validation";
                boolean accepted = budget.accepts(accept, route);
                TaskFailures.throwIfInterrupted();
                if (trace != null) trace.endValidation(acceptanceStartedAt, accepted);
                AccurateGradeRepairPlanner.LOGGER.info("【局部候选完整规划验收】 [ROAD-LOCAL-CANDIDATE] candidate={} objective={} tunnel={} width={} stations={} length={} engineeringCost={} expanded={} accepted={} validationMs={} nestedDepth={}",
                        rejectedPaths.size() + 1, frontiers.objective(), allowTunnel, roadWidth, route.size(),
                        AccurateGradeRepairPlanner.routeLength(route), current.cost(), expanded, accepted,
                        (System.nanoTime() - acceptanceStartedAt) / 1_000_000L, budget.depth);
                if (!accepted) {
                    rejectedPaths.add(List.copyOf(route));
                    frontiers.rejected(expanded, System.nanoTime());
                    return null;
                }
            }
            AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(false);
            frontiers.finish("found", expanded);
            recordOutcome(Outcome.FOUND);
            // 同时记录本轮长度上限、实际路长与直连距离。
            SearchBudgetPolicy.recordLengthCapDiag(lengthBound, chord, originalLength,
                    AccurateGradeRepairPlanner.routeLength(route), prunedByLength, expanded, true);
            if (roadWidth > 0) AccurateGradeRepairPlanner.LOGGER.info("【局部选线完整路幅预筛】 [ROAD-LOCAL-FOOTPRINT] width={} rejected={} gradeRejected={} perTwo={} expanded={} triggered={} deferred={} hintExcess={} result=found",
                    roadWidth, footprintPruned, gradePruned, profilePerTwo, expanded, foldChecks.triggers, footprintDeferred, roadWidth / 2.0D);
            return route;
        }

        private void recordOutcome(Outcome outcome) {
            long finishedAt = trace == null ? 0L : System.nanoTime();
            String summary = SearchBudgetPolicy.recordLocalSearchDiag(constraints, expanded, expandedStateLimit,
                    searchStartedAt, prunedByLength, outcome);
            if (RoadFlowDiagnostics.enabled()) {
                RoadFlowDiagnostics.log("route.local_search", original.getFirst() + "->" + original.getLast(),
                        "outcome=" + outcome.name().toLowerCase(java.util.Locale.ROOT)
                                + " start=" + start + " goal=" + goal + " center=" + conflictCenter
                                + " bounds=" + bounds + " radius=" + radius + " step=" + step
                                + " width=" + roadWidth + " per_two=" + profilePerTwo
                                + " tunnel=" + constraints.allowTunnel() + " floor=" + tunnelFloorY
                                + " wet_blocked=" + wetBlocked + " nested_depth=" + budget.depth
                                + " heights=" + (heights == null ? 0 : heights.size())
                                + " grade_pruned=" + gradePruned + " fold_checks="
                                + (foldChecks == null ? 0 : foldChecks.triggers)
                                + " fold_pruned=" + footprintPruned + " fold_deferred=" + footprintDeferred
                                + " " + summary + " " + trace.summary(searchStartedAt, finishedAt));
            } else if (trace != null) {
                AccurateGradeRepairPlanner.LOGGER.info("【局修搜索结果】 [ROAD-LOCAL-TRACE] {} start={} goal={} center={} bounds={} radius={} step={} width={} perTwo={} floor={} wetBlocked={} nestedDepth={} heights={} gradePruned={} foldChecks={} foldPruned={} foldDeferred={} {}",
                        summary, start, goal, conflictCenter, bounds, radius, step, roadWidth, profilePerTwo, tunnelFloorY,
                        wetBlocked, budget.depth, heights == null ? 0 : heights.size(), gradePruned,
                        foldChecks == null ? 0 : foldChecks.triggers, footprintPruned, footprintDeferred,
                        trace.summary(searchStartedAt, finishedAt));
            }
        }

        private void expand(Node current) {
            expanded++;
            budget.expanded++;
            frontiers.expanded();
            if ((expanded & 2047) == 0) {
                net.shiroha233.roadweaver.runtime.ThreadPoolManager.throttleSearch();
                // 定期响应任务中断，保留中断位并向上层传播取消。
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancellationException(
                            "interrupted during local grade repair search");
                }
                SamplingTelemetry.advanceCurrentRoadTask(
                        240 + (int) Math.min(280L, expanded * 280L / expandedStateLimit),
                        "road_grade_search");
            }
            Node parent = current.parent();
            // 定稿接点可位于网格之间。入口连到所在格四角，出口补实际短边，不能事后改写端点。
            boolean entryLink = offGridStart && parent == null;
            int neighbors = entryLink ? 4 : AccurateGradeRepairPlanner.DIRECTIONS.length;
            boolean exitLink = (offGridGoal || entryLink)
                    && Math.max(Math.abs(current.x() - goalX), Math.abs(current.z() - goalZ)) <= step;
            for (int direction = 0; direction < neighbors + (exitLink ? 1 : 0); direction++) {
                int nextX = direction == neighbors ? goalX : entryLink
                        ? startGridX + (direction & 1) * step : current.x() + AccurateGradeRepairPlanner.DIRECTIONS[direction][0] * step;
                int nextZ = direction == neighbors ? goalZ : entryLink
                        ? startGridZ + (direction / 2) * step : current.z() + AccurateGradeRepairPlanner.DIRECTIONS[direction][1] * step;
                if (nextX == current.x() && nextZ == current.z()) {
                    if (trace != null) trace.noMove++;
                    continue;
                }
                // 同一条边折回不能靠改变 Y 爬升。施工无法为折返点确定断面，搜相邻新列继续爬坡。
                if (parent != null && nextX == parent.x() && nextZ == parent.z()) {
                    if (trace != null) trace.reverseEdge++;
                    continue;
                }
                if (!bounds.contains(nextX, nextZ)) {
                    if (trace != null) trace.outsideBounds++;
                    continue;
                }
                if (conflictCenter != null && !(nextX == goalX && nextZ == goalZ)
                        && horizontalDistanceSquared(nextX, nextZ, conflictCenter.getX(), conflictCenter.getZ())
                        > (long) radius * radius) {
                    if (trace != null) trace.outsideConflictCircle++;
                    continue;
                }
                Integer terrainY = heights.get(key(nextX, nextZ));
                if (terrainY == null) {
                    if (trace != null) trace.missingHeight++;
                    continue;
                }
                // 陆路禁水检查保留已定端点，后续仍按端点高度与占地验收接坡。
                if (wetBlocked
                        && !(nextX == goalX && nextZ == goalZ)
                        && !(nextX == startX && nextZ == startZ)
                        && WaterCostModel.isWetColumn(samples.get(AccurateHeightSample.key(nextX, nextZ)))) {
                    if (trace != null) trace.wetBlocked++;
                    continue;
                }
                // 固定接坡可能高于本列地表；优先提交定稿高程，单层候选直接验收。
                if (nextX == goalX && nextZ == goalZ) {
                    offerHeight(current, direction, nextX, goalY, nextZ, terrainY);
                } else if (nextX == startX && nextZ == startZ) {
                    offerHeight(current, direction, nextX, startY, nextZ, terrainY);
                } else if (!allowTunnel) {
                    offerHeight(current, direction, nextX, terrainY, nextZ, terrainY);
                } else {
                    int[] candidateYs = SearchBudgetPolicy.reachableTunnelHeights(terrainY,
                            profilePerTwo >= 0 ? 1 : step, tunnelFloorY, current.y(),
                            (int) Math.floor(Math.hypot(nextX - current.x(), nextZ - current.z())));
                    if (trace != null && candidateYs.length == 0) trace.noTunnelLayer++;
                    for (int nextY : candidateYs) {
                        offerHeight(current, direction, nextX, nextY, nextZ, terrainY);
                    }
                }
            }
        }

        private void offerHeight(Node current, int direction, int nextX, int nextY, int nextZ, int terrainY) {
            double horizontal = Math.hypot(nextX - current.x(), nextZ - current.z());
            int rise = Math.abs(nextY - current.y());
            // 地表候选的内站高度是地形提示，正式剖面可以在施工预算内挖填并重新分配坡长。
            // 只有明确承诺正式求坡的入口可推迟此判定；真实三维洞层仍按已搜索高度逐边约束。
            if (!surfaceProfilePending && rise > Math.floor(horizontal)) {
                if (trace != null) trace.excessiveRise++;
                return;
            }
            // 搜索网格只决定一次走多远；正式新窗口逐格落站，不能按两格一站多要求一倍坡长。
            int stationParts = Math.max(1, Math.max(Math.abs(nextX - current.x()), Math.abs(nextZ - current.z())));
            if (!surfaceProfilePending && profilePerTwo >= 0
                    && !profileGradeAllowed(current, nextY, stationParts, profilePerTwo)) {
                gradePruned++;
                return;
            }
            // 廉价长度下界先剪枝，再执行施工列和外部保护查询。
            double remaining = AccurateGradeRepairPlanner.heuristic(nextX, nextZ, goalX, goalZ);
            double nextLength = current.length() + horizontal;
            if (lengthBoundPrune && nextLength + remaining - lengthSlack > lengthBound) {
                prunedByLength++;
                return;
            }
            // 未指定正式单位坡限的旧入口保留原廉价预筛，避免改变其预算与候选行为。
            if (roadWidth > 0 && profilePerTwo < 0 && legacyFoldConflicts(current, nextX, nextY, nextZ, roadWidth, allowTunnel)) {
                footprintPruned++;
                return;
            }
            BlockPos currentPos = new BlockPos(current.x(), current.y(), current.z());
            BlockPos nextPos = new BlockPos(nextX, nextY, nextZ);
            if (ConflictDetector.edgeIntersectsProtected(currentPos, nextPos, Math.max(0, structureClearance))) {
                if (trace != null) trace.protectedEdges++;
                return;
            }
            if (obstacle.blocked(currentPos, nextPos)) {
                if (trace != null) trace.obstacleEdges++;
                return;
            }

            double grade = rise / Math.max(1.0D, horizontal);
            AccurateHeightSample nextSample = samples.get(AccurateHeightSample.key(nextX, nextZ));
            boolean wet = WaterCostModel.isWetColumn(nextSample);
            // 连续湿站使用累计水价的边际增量，窄水阈值按步长换算为格数。
            int nextWetRun = wet ? current.wetRun() + 1 : 0;
            int wetDepth = wet
                    ? Math.max(0, nextSample.worldSurfaceWg() - nextSample.oceanFloorWg())
                    : 0;
            double waterPenalty = wet ? waterCosts.crossingIncrement(nextWetRun, wetDepth, step) : 0.0D;
            // 临河代价读取本轮距离场，并随离水距离线性衰减。
            double riverCost = waterCosts.proximityCost(WaterCostModel.riverDistanceBlocks(
                    riverDistanceField, riverDistanceGridW, bounds, step, nextX, nextZ));
            double turnPenalty = current.direction() < 0 || current.direction() == direction ? 0.0D : 4.0D;
            double tunnelPenalty = Math.max(0, terrainY - nextY) * 2.5D;
            double baseCost = current.cost() + horizontal + rise * VERTICAL_COST + tunnelPenalty
                    + grade * grade * GRADE_COST + waterPenalty + riverCost + turnPenalty;
            double obstaclePenalty = obstacle.penalty(currentPos, nextPos, current.length());
            double nextCost = baseCost + obstaclePenalty;
            int incomingRise = profilePerTwo < 0 ? 0 : nextY - current.y()
                    - Math.round((float) (nextY - current.y()) * (stationParts - 1) / stationParts);
            StateKey state = new StateKey(nextX, nextY, nextZ, direction, incomingRise);
            // 折返附加代价非负。连无惩罚下界都无法改善的状态，无需重建父链和洞壳。
            if (!frontiers.improves(state, nextCost, nextLength)) {
                if (trace != null) trace.dominated++;
                return;
            }
            PathMetricsOps.LocalFoldClash foldClash = null;
            if (roadWidth > 0 && profilePerTwo >= 0) {
                long foldStart = trace == null ? 0L : System.nanoTime();
                foldClash = foldChecks.find(current, nextX, nextY, nextZ);
                if (trace != null) trace.foldNanos += System.nanoTime() - foldStart;
            }
            if (foldClash != null) {
                if (foldClash.deferred()) {
                    footprintDeferred++;
                    // 未确认的洞壳只能影响比选代价，完整干燥覆土尚未采齐时不能宣告无路。
                    nextCost = baseCost + 90.0D * horizontal + obstaclePenalty;
                    if (!frontiers.improves(state, nextCost, nextLength)) {
                        if (trace != null) trace.deferredDominated++;
                        return;
                    }
                } else footprintPruned++;
                if (foldClash.deferred() ? footprintDeferred <= 3 : footprintPruned <= 3) {
                    AccurateGradeRepairPlanner.LOGGER.info("【局部近折返施工列判据】 [ROAD-LOCAL-FOOTPRINT] reason=stable_shared_column action={} source={} mode={} stations={}/{} column={} separation={} tailDeferred={}",
                            foldClash.deferred() ? "deferred" : "hard", foldClash.deferred() ? foldClash.deferredReason()
                                    : foldClash.tunnel() ? "sampled_full_shell" : "surface_columns",
                            foldClash.tunnel() ? "tunnel_proposal" : "surface", foldClash.earlier(), foldClash.later(),
                            foldClash.column(), foldClash.separation(), PathMetricsOps.localFoldTail(roadWidth));
                }
                if (!foldClash.deferred()) return;
            }
            double remainingHeuristic = allowTunnel && roadWidth > 0
                    ? pinnedTunnelHeuristic(remaining, nextY, goalY, step, profilePerTwo) : remaining;
            Node next = new Node(nextX, nextY, nextZ, direction, nextCost, nextLength,
                    nextWetRun, nextCost + remainingHeuristic * searchHeuristicWeight, current, incomingRise);
            frontiers.offer(next);
            if (trace != null) trace.offered++;
        }
    }

    static boolean profileGradeAllowed(Node current, int nextY, int parts, int perTwo) {
        int previous = current.y() - current.incomingRise();
        int last = current.y();
        boolean hasPrevious = current.parent() != null;
        // 与正式新窗口相同地逐格插值。相邻及隔站坡限按实际施工站检查，粗网格不能跳过平台。
        for (int part = 1; part <= parts; part++) {
            int y = current.y() + Math.round((float) (nextY - current.y()) * part / parts);
            if (Math.abs(y - last) > Math.max(1, (perTwo + 1) / 2)
                    || hasPrevious && Math.abs(y - previous) > perTwo) return false;
            previous = last;
            last = y;
            hasPrevious = true;
        }
        return true;
    }

    static double pinnedTunnelHeuristic(double horizontal, int y, int goalY, int step) {
        return pinnedTunnelHeuristic(horizontal, y, goalY, step, -1);
    }

    static double pinnedTunnelHeuristic(double horizontal, int y, int goalY, int step, int perTwo) {
        double rise = Math.abs((long) goalY - y);
        if (perTwo > 0) {
            // 至少要付出隔站坡限要求的行程，首末各留一个网格的短接余量，仍是代价下界。
            horizontal = Math.max(horizontal, 2.0D * rise / perTwo - 1.0D - 2.0D * step);
        }
        // 每步整格高差，dy²至少为|dy|，单步水平距²至多2*step²。
        // 把必付爬升及坡度代价的下界交给A*，避免深洞窗口只按XZ距离向无助于接坡的层扩散。
        double gradeFloor = GRADE_COST / (2.0D * step * step);
        return Math.max(horizontal, rise) + rise * (VERTICAL_COST + gradeFloor);
    }

    static boolean foldConflicts(Node current, int nextX, int nextY, int nextZ, int width, boolean tunnel) {
        Node first = current;
        while (first.parent() != null) first = first.parent();
        return new FoldChecks(width, tunnel, null, null, first.x(), first.z())
                .find(current, nextX, nextY, nextZ) != null;
    }

    /** 同一趟复用地形和路幅，只有接近稳定回折段时才装配完整壳体。 */
    private static final class FoldChecks {
        private final int width;
        private final boolean allowTunnel;
        private final PathMetricsOps.CandidateBuffer candidateBuffer;
        private final FoldCandidatePathBuffer candidatePath;
        private final int startX, startZ;
        private int triggers;

        FoldChecks(int width, boolean allowTunnel, Map<Long, Integer> heights, Map<Long, AccurateHeightSample> samples,
                   int startX, int startZ) {
            this.width = width;
            this.allowTunnel = allowTunnel;
            this.startX = startX;
            this.startZ = startZ;
            candidateBuffer = new PathMetricsOps.LocalFoldCache(width, samples, heights).candidateBuffer();
            candidatePath = new FoldCandidatePathBuffer(allowTunnel);
        }

        private PathMetricsOps.LocalFoldClash find(Node current, int nextX, int nextY, int nextZ) {
            if (!mayFoldNearStableSection(current, nextX, nextY, nextZ, startX, startZ, width, allowTunnel))
                return null;
            triggers++;
            // 允许隧道时只构造壳几何提案；完整已采干壳覆土确认后才可硬筛，其余记风险。
            if (candidatePath.prepareParent(current)) {
                candidateBuffer.prepareParent(candidatePath.path(), candidatePath.tunnelModes());
            }
            return candidateBuffer.findCandidate(new BlockPos(nextX, nextY, nextZ), allowTunnel);
        }
    }

    /** 只保存父链。兄弟候选的末站由稠密断面缓冲区追加，避免两处重复拼接。 */
    static final class FoldCandidatePathBuffer {
        private final boolean allowTunnel;
        private Node parent;
        private List<BlockPos> path = List.of();
        private boolean[] tunnelModes = new boolean[0];

        FoldCandidatePathBuffer(boolean allowTunnel) {
            this.allowTunnel = allowTunnel;
        }

        boolean prepareParent(Node current) {
            if (parent == current) return false;
            path = AccurateGradeRepairPlanner.reconstruct(current);
            tunnelModes = new boolean[path.size()];
            Arrays.fill(tunnelModes, allowTunnel);
            parent = current;
            return true;
        }

        List<BlockPos> path() {
            return path;
        }

        boolean[] tunnelModes() {
            return tunnelModes;
        }
    }

    private static boolean legacyFoldConflicts(Node current, int nextX, int nextY, int nextZ, int width, boolean tunnel) {
        int lowX = Math.min(current.x(), nextX), highX = Math.max(current.x(), nextX);
        int lowZ = Math.min(current.z(), nextZ), highZ = Math.max(current.z(), nextZ);
        int lowY = Math.min(current.y(), nextY), highY = Math.max(current.y(), nextY);
        double length = current.length() + Math.hypot(nextX - current.x(), nextZ - current.z());
        var candidate = new CoarseRouteGeometry.Segment(current.x(), current.z(), nextX, nextZ);
        for (Node node = current.parent(); node != null; node = node.parent()) {
            Node before = node.parent() == null ? node : node.parent();
            if (Math.max(node.x(), before.x()) + width < lowX || Math.min(node.x(), before.x()) - width > highX
                    || Math.max(node.z(), before.z()) + width < lowZ || Math.min(node.z(), before.z()) - width > highZ) continue;
            int oldLow = Math.min(node.y(), before.y()), oldHigh = Math.max(node.y(), before.y());
            if (Math.max(highY, oldHigh) - Math.min(lowY, oldLow) < 2) continue;
            if (tunnel && Math.max(lowY, oldLow) - Math.min(highY, oldHigh) >= CoarseHeightAwarePlanner.foldClearance()) continue;
            double chord = Math.hypot(nextX - node.x(), nextZ - node.z());
            if (length - node.length() <= chord + width) continue;
            var previous = new CoarseRouteGeometry.Segment(before.x(), before.z(), node.x(), node.z());
            if (CoarseRouteGeometry.withinWidth(candidate, previous, width)) return true;
        }
        return false;
    }

    private static boolean mayFoldNearStableSection(Node current, int nextX, int nextY, int nextZ,
            int startX, int startZ, int width, boolean tunnel) {
        int lowX = Math.min(current.x(), nextX), highX = Math.max(current.x(), nextX);
        int lowZ = Math.min(current.z(), nextZ), highZ = Math.max(current.z(), nextZ);
        int lowY = Math.min(current.y(), nextY), highY = Math.max(current.y(), nextY);
        int stableTail = PathMetricsOps.localFoldTail(width);
        int tail = 0;
        for (Node node = current; node.parent() != null && tail < stableTail; node = node.parent()) {
            var before = node.parent();
            tail += Math.max(Math.abs(node.x() - before.x()), Math.abs(node.z() - before.z()));
            lowX = Math.min(lowX, before.x()); highX = Math.max(highX, before.x());
            lowZ = Math.min(lowZ, before.z()); highZ = Math.max(highZ, before.z());
            lowY = Math.min(lowY, before.y()); highY = Math.max(highY, before.y());
        }
        int added = Math.max(Math.abs(nextX - current.x()), Math.abs(nextZ - current.z()));
        if (tail + added <= stableTail) return false;
        int reach = width + (tunnel ? 4 : 0) + stableTail;
        double length = current.length() + Math.hypot(nextX - current.x(), nextZ - current.z());
        // 整段路线的折返量是任一子段折返量的上界，整段未达到阈值时无需扫描祖先。
        if (length - Math.hypot(nextX - startX, nextZ - startZ) < width / 2.0D - 1.0e-9D)
            return false;
        boolean nearBend = false;
        for (Node node = current.parent(); node != null; node = node.parent()) {
            Node before = node.parent() == null ? node : node.parent();
            lowY = Math.min(lowY, before.y()); highY = Math.max(highY, before.y());
            if (nearBend && (long) highY - lowY >= 2) return true;
            if (Math.max(node.x(), before.x()) + reach < lowX || Math.min(node.x(), before.x()) - reach > highX
                    || Math.max(node.z(), before.z()) + reach < lowZ || Math.min(node.z(), before.z()) - reach > highZ) continue;
            double chord = Math.hypot(nextX - node.x(), nextZ - node.z());
            // 普通转弯不重复装配洞壳；近距回折才给提示，其余仍由完整候选终验收口。
            nearBend |= length - node.length() > chord + width / 2.0D;
            if (nearBend && (long) highY - lowY >= 2) return true;
        }
        return false;
    }
}
