/* 文件职责：根据精确地形中的纵坡、结构和水域冲突执行有界局部修复。 */
package net.shiroha233.roadweaver.planning.terrain;
import net.shiroha233.roadweaver.pathlogic.structures.SnapshotOrchestrator;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import static net.shiroha233.roadweaver.planning.terrain.Bounds.key;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.RoadTerrainCapture;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.util.RoadPlanningTimeoutException;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** 按实际不可施工冲突执行有界精确地形修复。 */
public final class AccurateGradeRepairPlanner {
    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    /** 当前线程最近一趟局搜是否耗尽预算，供陆路比选区分搜索超限与未找到路径。 */
    static final ThreadLocal<Boolean> LAST_SEARCH_BUDGET_EXHAUSTED = new ThreadLocal<>();
    static final int LOCAL_WINDOW_BLOCKS = 12;
    static final int SEARCH_MARGIN_BLOCKS = 80;
    static final int STRUCTURE_CONTEXT_BLOCKS = 96;
    static final int STRUCTURE_SEARCH_MARGIN_BLOCKS = 192;
    static final int STRUCTURE_AHEAD_CLEARANCE_BLOCKS = 10;
    /** 没有世界高度上下文时才用保守下界，运行修复使用真实世界最低高程。 */
    static final int DEFAULT_TUNNEL_DEPTH_BLOCKS = 12;
    static final int LAKE_CONTEXT_BLOCKS = 96;
    static final int LAKE_SHORE_PROBE_BLOCKS = 8;
    static final int LAKE_REROUTE_CLEARANCE_BLOCKS = 10;
    /** 湖岸仅轻微整平，避免绕水修复挖出深沟。 */
    static final int MAX_LAKE_SHORE_CUT_DEPTH = 2;
    static final int MAX_LAKE_SHORE_FILL_DEPTH = 2;
    static final int MAX_LOCAL_REPAIRS = 4;
    /** 施工高差改线从冲突两侧各取这段水平距离，必要时扩到配置上限。 */
    static final int HEIGHT_ANOMALY_DETOUR_BLOCKS = 50;
    /** 每个层级对每个局部冲突修一次，已成功窗口不反复返工。 */
    static final int MAX_STRUCTURE_REPAIRS = 8;
    /** 单组结构碰撞聚类的最大平面范围。 */
    static final int MAX_STRUCTURE_CLUSTER_SPAN_BLOCKS = 192;
    static final int MAX_LAKE_REPAIRS = 8;
    static final int MAX_RIVER_REPAIRS = 8;
    /** 同组水跨越允许少量干岸站连接，避免河道被碎分重复绕行。 */
    static final int RIVER_RUN_MERGE_MAX_DRY_STATIONS = 12;
    static final int MAX_TUNNEL_EXPANDED_STATES = 240_000;
    /** 精确建筑修复有局部预算，避免一栋建筑拖住整路。 */
    static final int MAX_EXACT_BUILDING_EXPANDED_STATES = 24_000;
    static final int[][] DIRECTIONS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1},
            {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
    };

    private AccurateGradeRepairPlanner() {
    }

    /** 已知路宽按本道路复核，未传路宽的窗口继承本轮快照。 */
    static int effectiveRoadWidth(int requestedWidth) {
        return Math.max(1, requestedWidth > 0 ? requestedWidth : ConfigService.routeSettings().roadAppearance().roadWidth());
    }

    /** 局部改线沿用整路求解的有效路宽和当前配置坡限。 */
    static LocalRouteSearch.Constraints localRouteConstraints(
            EdgeObstacle obstacle, boolean allowTunnel, int structureClearance, int tunnelFloorY,
            boolean localStructureDetour, int requestedWidth) {
        int width = effectiveRoadWidth(requestedWidth);
        return new LocalRouteSearch.Constraints(
                obstacle, allowTunnel, Math.max(structureClearance, (width + 1) / 2), tunnelFloorY,
                localStructureDetour, width, CoarseHeightAwarePlanner.ordinaryGradePerTwo(), !allowTunnel);
    }

    public static List<BlockPos> repair(List<BlockPos> accuratePath,
                                        ServerLevel level,
                                        AccurateHeightSampler sampler,
                                        PathfindingCostConfig config,
                                        StructureConnection connection) {
        if (accuratePath == null || accuratePath.size() < 3 || level == null
                || sampler == null || config == null) return accuratePath;

        var settings = ConfigService.captureRouteSettings();
        try (var scope = ConfigService.useRouteSettings(settings)) {
            // 首次检测、并行窗口和拼接复检都按提交时的坡限计算。
            if (findFirstViolation(accuratePath) == null) return accuratePath;
            PathfindingCostConfig fine = config.withPathGridStep(2);
            return repairWindows(accuratePath, sampler, settings.planning().heightRepairContextBlocks(),
                    window -> ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.GRADE_REPAIR,
                            RoadTerrainCapture.propagate(ConnectionRecoveryBudget.propagate(() -> {
                                try (var worker = ConfigService.useRouteSettings(settings)) {
                                    return computeGradePlan(level, sampler, fine, connection, window);
                                }
                            }))));
        }
    }

    /** 按同一份路径和上下文距离确定整批窗口，任务只读取各自的站点副本。 */
    static List<BlockPos> repairWindows(List<BlockPos> accuratePath, AccurateHeightSampler sampler,
                                        int context, Function<GradeWindow, Future<List<BlockPos>>> submit) {
        List<BlockPos> working = new ArrayList<>(accuratePath);
        int repaired = 0;
        while (repaired < MAX_LOCAL_REPAIRS && SearchBudgetPolicy.hasRecoveryTime()) {
            List<GradeWindow> batch = new ArrayList<>();
            int cursor = 1;
            Violation unrepaired = null;
            while (batch.size() < MAX_LOCAL_REPAIRS - repaired) {
                // 只跳过末站已覆盖的冲突，跨接缝的陡阶和长坡仍要给后窗一次机会。
                Violation absolute = findFirstViolation(working, cursor);
                if (absolute == null) break;
                int windowStart = ConflictDetector.walkContextStart(working, absolute.start(), context);
                int windowEnd = ConflictDetector.walkContextEnd(working, absolute.end(), context);
                if (windowEnd - windowStart < 2) {
                    unrepaired = absolute;
                    break;
                }
                logGradeDiagnostics(working, absolute, sampler);
                batch.add(new GradeWindow(windowStart, windowEnd,
                        new ArrayList<>(working.subList(windowStart, windowEnd + 1)), absolute));
                cursor = windowEnd + 1;
            }
            if (batch.isEmpty()) {
                // 窗口过短时也记录冲突附近的真实地面，便于定位无法求坡的位置。
                if (unrepaired != null) {
                    logGradeDiagnostics(working, unrepaired, sampler);
                }
                break;
            }

            int applied = applyIndependentWindows(working, batch, submit);
            if (applied == 0) break;
            repaired += applied;
        }
        return List.copyOf(working);
    }

    /** 后窗向左扩展时可能覆盖前窗。任一窗口改线后，都要在新路径上重新定位余下冲突。 */
    private static int applyIndependentWindows(List<BlockPos> working, List<GradeWindow> batch,
                                               Function<GradeWindow, Future<List<BlockPos>>> submit) {
        while (!batch.isEmpty()) {
            List<GradeWindow> deferred = new ArrayList<>();
            List<GradeWindow> independent = new ArrayList<>();
            for (GradeWindow window : batch) {
                if (!independent.isEmpty() && window.startIndex() <= independent.getLast().endIndex()) {
                    deferred.add(window);
                } else {
                    independent.add(window);
                }
            }
            int applied = applyBatch(working, independent, submit);
            if (applied > 0) return applied;
            // 前窗全部失败时，原站号仍有效，重叠的后窗还有独立修复的机会。
            batch = deferred;
        }
        return 0;
    }

    /** 依提交顺序取结果，用累计增减的站数校正后窗位置。取消、中断和致命错误终止整批。 */
    private static int applyBatch(List<BlockPos> working, List<GradeWindow> batch,
                                  Function<GradeWindow, Future<List<BlockPos>>> submit) {
        List<Future<List<BlockPos>>> futures = new ArrayList<>(batch.size());
        int applied = 0;
        int offset = 0;
        try {
            for (GradeWindow window : batch) {
                if (!SearchBudgetPolicy.hasRecoveryTime()) break;
                futures.add(submit.apply(window));
            }
            for (int i = 0; i < futures.size(); i++) {
                List<BlockPos> candidate;
                try {
                    candidate = futures.get(i).get();
                } catch (Exception failure) {
                    TaskFailures.rethrowIfCancelledOrFatal(failure);
                    LOGGER.warn("【纵坡修复任务失败，跳过当前窗口】", failure);
                    continue;
                }
                GradeWindow window = batch.get(i);
                candidate = joinWindow(window.original(), candidate);
                if (candidate == null) continue;
                int start = window.startIndex() + offset;
                working.subList(start, window.endIndex() + offset + 1).clear();
                working.addAll(start, candidate);
                offset += candidate.size() - window.original().size();
                applied++;
            }
            return applied;
        } finally {
            for (var future : futures) if (!future.isDone()) future.cancel(true);
        }
    }

    /** 精采地面可能远高于既定洞口。两端固定为原路高程，沿候选实际站序分摊高差。 */
    static List<BlockPos> joinWindow(List<BlockPos> original, List<BlockPos> candidate) {
        if (candidate == null || candidate.size() < 2) return null;
        var start = original.getFirst();
        var end = original.getLast();
        if (start.equals(candidate.getFirst()) && end.equals(candidate.getLast())) return candidate;
        if (!start.atY(candidate.getFirst().getY()).equals(candidate.getFirst())
                || !end.atY(candidate.getLast().getY()).equals(candidate.getLast())) return null;
        int[] target = candidate.stream().mapToInt(BlockPos::getY).toArray();
        int[] lower = new int[target.length], upper = new int[target.length];
        Arrays.fill(lower, -Integer.MAX_VALUE);
        Arrays.fill(upper, Integer.MAX_VALUE);
        lower[0] = upper[0] = start.getY();
        lower[target.length - 1] = upper[target.length - 1] = end.getY();
        return projectWindow(candidate, target, lower, upper, CoarseHeightAwarePlanner.ordinaryGradePerTwo());
    }

    private static List<BlockPos> projectWindow(List<BlockPos> candidate, int[] target, int[] lower,
                                                int[] upper, int perTwo) {
        var profile = ProfileFeasibility.projectRepair(candidate, target, lower, upper,
                RoadConstants.MAX_HEIGHT_STEP, perTwo);
        if (profile.isEmpty()) return null;
        int[] heights = profile.get();
        var result = new ArrayList<BlockPos>(heights.length);
        for (int i = 0; i < heights.length; i++) result.add(candidate.get(i).atY(heights[i]));
        return RepairAcceptance.isAccepted(result) ? result : null;
    }

    /** 先逐站精采并求纵断面，未通过时才按两格网格依次尝试地表改线和允许隧道的改线。 */
    private static List<BlockPos> computeGradePlan(ServerLevel level, AccurateHeightSampler sampler,
                                                  PathfindingCostConfig fine, StructureConnection connection,
                                                  GradeWindow window) {
        int startIndex = window.startIndex();
        int endIndex = window.endIndex();
        List<BlockPos> original = window.original();
        Violation violation = window.violation();
        int roadWidth = ConfigService.routeSettings().roadAppearance().roadWidth();
        try {
            if (!SearchBudgetPolicy.hasRecoveryTime()) return null;
            // 各阶段共用接纳条件，局搜没有返回路径时默认保留上一候选供后续判断。
            // 原线接不回两端时，继续尝试能补足坡长的绕行。
            List<BlockPos> candidate = joinWindow(original, solveGradeProfileWindow(original, sampler));
            var search = new LocalRouteSearch(original, sampler, fine,
                    new LocalRouteSearch.Window(HEIGHT_ANOMALY_DETOUR_BLOCKS, 2, null, null));
            if (!RepairAcceptance.isAccepted(candidate)) {
                List<BlockPos> searched;
                try (StructureAvoidanceService.PlanningScope ignored =
                             StructureAvoidanceService.activatePlanningSnapshot(
                                     level, connection)) {
                    searched = search.findRepairRoute(localRouteConstraints(
                            EdgeObstacle.NONE, false, 0, Integer.MIN_VALUE, false, roadWidth));
                }
                candidate = keepCandidateOnNull(candidate, joinWindow(original, searched),
                        windowLabel(startIndex, endIndex), "surface");
            }
            if (!RepairAcceptance.isAccepted(candidate)) {
                List<BlockPos> searched;
                try (StructureAvoidanceService.PlanningScope ignored =
                             StructureAvoidanceService.activatePlanningSnapshot(
                                     level, connection)) {
                    searched = search.findRepairRoute(localRouteConstraints(
                            EdgeObstacle.NONE, true, 0, level.getMinBuildHeight(), false, roadWidth));
                }
                candidate = keepCandidateOnNull(candidate, joinWindow(original, searched),
                        windowLabel(startIndex, endIndex), "tunnel");
            }
            if (!RepairAcceptance.isAccepted(candidate)) {
                candidate = joinWindow(original, StructureRepair.forceSmoothHeightWindow(original));
            }
            if (!RepairAcceptance.isAccepted(candidate)) {
                SearchBudgetPolicy.logLocalSearchDiag("grade-rejected");
                LOGGER.warn("【精确纵坡修复无法替换陡崖窗口】 " + "RoadWeaver accurate grade repair could not replace cliff window start={} end={} rise={} length={}",
                        violation.start(), violation.end(), violation.rise(), format(violation.length()));
                return null;
            }
            SearchBudgetPolicy.logLocalSearchDiag("grade-accepted");
            LOGGER.info("【精确纵坡修复已接受】 " + "Accepted accurate RoadWeaver grade repair: rise={} over {} blocks, nodes={} -> {}",
                    violation.rise(), format(violation.length()), original.size(), candidate.size());
            return candidate;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("【纵坡修复窗口计算失败】 start={} end={}", startIndex, endIndex, failure);
            return null;
        }
    }

    /** 保留原站的平面位置，用逐站采样的地面高度调用当前配置的纵坡求解器。 */
    static List<BlockPos> solveGradeProfileWindow(List<BlockPos> original,
                                                          AccurateHeightSampler sampler) {
        if (original == null || original.size() < 4 || sampler == null) {
            return original;
        }
        int[] terrain = new int[original.size()];
        for (int i = 0; i < terrain.length; i++) {
            if (!SearchBudgetPolicy.hasRecoveryTime()) return null;
            BlockPos position = original.get(i);
            terrain[i] = sampler.surfaceHeight(position.getX(), position.getZ());
        }
        if (!SearchBudgetPolicy.hasRecoveryTime()) return null;
        int[] profile = RoadGradePlanner.planConfiguredGradeProfile(terrain, null);
        List<BlockPos> result = new ArrayList<>(original.size());
        for (int i = 0; i < original.size(); i++) {
            BlockPos position = original.get(i);
            result.add(profile[i] == position.getY()
                    ? position
                    : new BlockPos(position.getX(), profile[i], position.getZ()));
        }
        return result;
    }

    record GradeWindow(int startIndex, int endIndex, List<BlockPos> original, Violation violation) {
    }

    /** 默认保留策略下，局搜未返回至少两站路径的累计次数。 */
    static final java.util.concurrent.atomic.AtomicLong REPAIR_NULL_SEEN =
            new java.util.concurrent.atomic.AtomicLong();

    /** 返回路径不足两站的累计次数，包含未触发日志的失败。 */
    static long repairNullCount() {
        return REPAIR_NULL_SEEN.get();
    }

    /** 默认保留上一候选。将 {@code roadweaver.keepNullCandidate} 设为 false、0 或 off 时直接采用本次局搜结果。 */
    static boolean keepNullCandidateEnabled() {
        String raw = System.getProperty(RoadConstants.KEEP_NULL_CANDIDATE_PROPERTY);
        if (raw == null) return true;
        String value = raw.trim();
        if (value.isEmpty()) return true;
        return !(value.equalsIgnoreCase("false") || value.equals("0") || value.equalsIgnoreCase("off"));
    }

    /** 用原路径上的起止站号标识修坡窗口。 */
    static String windowLabel(int startIndex, int endIndex) {
        return "grade:" + startIndex + "-" + endIndex;
    }

    /**
     * 局搜得到至少两站时采用新路。启用保留策略且局搜失败时，按窗口和搜索阶段记录原因，
     * 返回上一候选。调用方仍需检查该候选是否满足接纳条件。
     */
    static List<BlockPos> keepCandidateOnNull(List<BlockPos> previous, List<BlockPos> searched,
                                              String window, String reason) {
        if (!keepNullCandidateEnabled()) return searched;
        if (searched != null && searched.size() >= 2) return searched;
        long seen = REPAIR_NULL_SEEN.incrementAndGet();
        if (seen <= 40L || seen % 200L == 0L) {
            LOGGER.info("【局部修复未产生路径及原路保留状态】 " + "[REPAIR-NULL] #{} window={} reason={} keptOriginal={} keptNodes={} searchedNodes={}",
                    seen, window, reason, previous != null,
                    previous == null ? 0 : previous.size(),
                    searched == null ? 0 : searched.size());
        }
        return previous;
    }

    /** 优先围绕高度冲突改线，按配置逐级扩大局部窗口。 */
    public static List<BlockPos> rerouteConstructionHeightConflict(
            List<BlockPos> path,
            int conflictSegment,
            ServerLevel level,
            AccurateHeightSampler sampler,
            PathfindingCostConfig config,
            StructureConnection connection) {
        if (path == null || path.size() < 3 || conflictSegment < 0
                || conflictSegment >= path.size() || level == null
                || sampler == null || config == null || connection == null) return path;

        // 最多尝试初始和最大两个范围，按累计水平距离取站。每个范围先允许隧道，再试地表。
        int startMargin = HEIGHT_ANOMALY_DETOUR_BLOCKS;
        int maxMargin = Math.max(startMargin, heightAnomalyDetourMaxBlocks());
        var appearance = ConfigService.routeSettings().roadAppearance();
        int roadWidth = appearance.roadWidth();
        int clearance = Math.max(appearance.roadClearHeight(), appearance.tunnelClearHeight());
        for (int margin = startMargin; ; margin = maxMargin) {
            int startIndex = ConflictDetector.walkContextStart(path, conflictSegment, margin);
            int endIndex = ConflictDetector.walkContextEnd(path, conflictSegment, margin);
            if (endIndex - startIndex < 2) {
                if (margin >= maxMargin) return path;
                continue;
            }

            List<BlockPos> original = new ArrayList<>(path.subList(startIndex, endIndex + 1));
            BlockPos conflictCenter = path.get(conflictSegment);
            PathfindingCostConfig fine = config.withPathGridStep(2);
            var search = new LocalRouteSearch(original, sampler, fine,
                    new LocalRouteSearch.Window(margin, 2, null, conflictCenter));
            List<BlockPos> candidate;

            // 深填方先尝试具备隧道能力的三维绕行，避免先接受纵坡合格但仍需超深填方的地表候选。

            try (StructureAvoidanceService.PlanningScope ignored =
                         StructureAvoidanceService.activatePlanningSnapshot(level, connection)) {
                candidate = search.findRepairRoute(localRouteConstraints(
                        EdgeObstacle.NONE, true, 0, level.getMinBuildHeight(), false, roadWidth));
            }
            var replaced = RepairAcceptance.isAccepted(candidate)
                    ? HeightDetourGeometry.splice(path, startIndex, endIndex, candidate, clearance) : null;
            if (replaced == null) {
                try (StructureAvoidanceService.PlanningScope ignored =
                             StructureAvoidanceService.activatePlanningSnapshot(level, connection)) {
                    candidate = search.findRepairRoute(localRouteConstraints(
                            EdgeObstacle.NONE, false, 0, Integer.MIN_VALUE, false, roadWidth));
                }
                if (RepairAcceptance.isAccepted(candidate)) {
                    // 也查拼接两端及窗外的既有路，单独检查候选会漏掉这些相交。
                    replaced = HeightDetourGeometry.splice(path, startIndex, endIndex, candidate, clearance);
                }
            }
            if (replaced != null) {
                SearchBudgetPolicy.logLocalSearchDiag("height-reroute-accepted");
                LOGGER.info("【施工前高度局部绕行已接受】 " + "RoadWeaver accepted pre-construction height reroute conflictSegment={} "
                                + "window={}..{} margin={} nodes={} -> {}",
                        conflictSegment, startIndex, endIndex, margin, original.size(), candidate.size());
                return replaced;
            }
            if (margin >= maxMargin) break;
        }
        SearchBudgetPolicy.logLocalSearchDiag("height-reroute-no-bypass");
        LOGGER.warn("【施工高度绕行未找到旁路，保留原缺口】 " + "RoadWeaver construction-height reroute no bypass; keeping original gap "
                + "connection={}->{} conflictSegment={} rise={} triedMargin={}..{}",
                connection.from(), connection.to(), conflictSegment,
                path.get(conflictSegment).getY(), startMargin, maxMargin);
        return path;
    }

    /** 局部换线补入的新站也必须能施工，避免搜索网格与最终站距的差异绕过检查。 */
    public static boolean hasBuildableHeightDetour(List<BlockPos> stations, int clearance) {
        return HeightDetourGeometry.conflict(stations, clearance) == null;
    }

    static int heightAnomalyDetourMaxBlocks() {
        return ConfigService.routeSettings().planning().heightAnomalyDetourMaxBlocks();
    }

    /** 从冲突站段确定局部搜索中心。 */
    static BlockPos conflictCenter(List<BlockPos> path, Violation conflict) {
        if (path == null || conflict == null || path.isEmpty()) return null;
        int start = Math.max(0, Math.min(path.size() - 1, conflict.start()));
        int end = Math.max(0, Math.min(path.size() - 1, conflict.end()));
        BlockPos first = path.get(start);
        BlockPos last = path.get(end);
        if (first == null) return last;
        if (last == null) return first;
        return new BlockPos(
                Math.floorDiv(first.getX() + last.getX(), 2),
                Math.floorDiv(first.getY() + last.getY(), 2),
                Math.floorDiv(first.getZ() + last.getZ(), 2));
    }

    /** 快照等待按采样等待派生且限制在明确范围，避免永久阻塞。 */
    static long snapshotWaitTimeoutMs() {
        return ConfigService.routeSettings().planning().structureSnapshotWaitTimeoutMs();
    }

    /** 局修时间到只结束当前搜索。外部取消、中断和快照本身的异常仍向上传递。 */
    static boolean awaitLocalStructureCircle(ServerLevel level, StructureConnection connection,
                                             BlockPos center, int radius) {
        if (connection == null || center == null) return true;
        TaskFailures.throwIfInterrupted();
        if (!SearchBudgetPolicy.hasRecoveryTime()) return false;
        int effectiveRadius = SnapshotOrchestrator.clampCircleProbeRadius(Math.max(1, radius));
        var future = SnapshotOrchestrator.ensurePlanningSnapshotForCircleAsync(level, connection, center, effectiveRadius);
        return awaitLocalSnapshot(future, level == null ? null : level.getServer());
    }

    static boolean awaitLocalSnapshot(CompletableFuture<Void> future, MinecraftServer server) {
        if (future == null) return SearchBudgetPolicy.hasRecoveryTime();
        long waitNanos = Math.min(TimeUnit.MILLISECONDS.toNanos(snapshotWaitTimeoutMs()),
                SearchBudgetPolicy.remainingRecoveryNanos());
        return awaitLocalSnapshot(future, server, waitNanos);
    }

    static boolean awaitLocalSnapshot(CompletableFuture<Void> future, MinecraftServer server, long waitNanos) {
        long epoch = ThreadPoolManager.currentEpoch();
        try {
            if (waitNanos <= 0L) return false;
            // 同主走廊，服务端线程须泵送回投任务。后台等待只消耗独占之外的连接余额。
            if (server != null && server.isSameThread() && !future.isDone()) {
                long deadline = System.nanoTime() + waitNanos;
                server.managedBlock(() -> future.isDone() || Thread.currentThread().isInterrupted()
                        || System.nanoTime() >= deadline);
                TaskFailures.throwIfInterrupted();
                future.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } else {
                RuntimeLoadPolicy.awaitBackgroundNanos(future, waitNanos);
            }
            return SearchBudgetPolicy.hasRecoveryTime();
        } catch (java.util.concurrent.TimeoutException timedOut) {
            ThreadPoolManager.requireCurrentEpoch(epoch);
            if (!SearchBudgetPolicy.hasRecoveryTime()) return false;
            throw new RoadPlanningTimeoutException("局部圆形结构快照等待超时");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException(
                    "interrupted while preparing local structure circle");
        } catch (java.util.concurrent.ExecutionException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("local structure circle preparation failed", cause);
        } finally {
            // 圆窗拥有独立的走廊任务。余额耗尽、中断和超时都须归还名额。
            if (!future.isDone()) future.cancel(true);
        }
    }

    public static boolean intersectsRiver(List<BlockPos> path,
                                           int roadWidth,
                                           StreamsReflowingCompat.SamplingSession streams) {
        if (path == null || path.isEmpty() || streams == null
                || !streams.isAvailable()) return false;
        Map<Long, Boolean> cache = new HashMap<>();
        RiverLookup channels = (x, z) -> cache.computeIfAbsent(
                key(x, z), ignored -> {
                    StreamsReflowingCompat.RiverColumn column = streams.sample(x, z);
                    return column.isUnknown() || column.inChannel();
                });
        return ConflictDetector.findFirstRiverConflict(path, effectiveRoadWidth(roadWidth), channels) != null;
    }

    public static boolean intersectsLake(List<BlockPos> path,
                                         int roadWidth,
                                         StreamsReflowingCompat.SamplingSession streams) {
        if (path == null || path.isEmpty() || streams == null
                || !streams.isAvailable()) return false;
        Map<Long, Boolean> lakeCache = new HashMap<>();
        LakeLookup lakes = (x, z) -> lakeCache.computeIfAbsent(
                key(x, z), ignored -> {
                    StreamsReflowingCompat.LakeColumn column = streams.sampleLake(x, z);
                    return column.isUnknown() || column.present();
                });
        return ConflictDetector.findFirstLakeConflict(path, effectiveRoadWidth(roadWidth), lakes) != null;
    }

    public static boolean intersectsLakeConstraints(List<BlockPos> path,
                                                     int roadWidth,
                                                     AccurateHeightSampler sampler,
                                                     StreamsReflowingCompat.SamplingSession streams) {
        if (path == null || path.isEmpty() || sampler == null
                || streams == null || !streams.isAvailable()) return false;
        Map<Long, Boolean> lakeCache = new HashMap<>();
        LakeLookup lakes = (x, z) -> lakeCache.computeIfAbsent(
                key(x, z), ignored -> {
                    StreamsReflowingCompat.LakeColumn column = streams.sampleLake(x, z);
                    return column.isUnknown() || column.present();
                });
        return ConflictDetector.findFirstLakeConstraintConflict(
                path, effectiveRoadWidth(roadWidth), lakes, sampler::surfaceHeight) != null;
    }

    static int localWindowRise() {
        return ConfigService.routeSettings().planning().heightTunnelThresholdBlocks();
    }

    static int tunnelDepthBlocks() {
        return ConfigService.routeSettings().planning().tunnelDepthBlocks();
    }

    /** 对照冲突段及两侧各两站的计划高度和地形高度，缺样位置跳过最大偏差统计。 */
    static void logGradeDiagnostics(List<BlockPos> path, Violation violation,
                                            AccurateHeightSampler sampler) {
        if (path == null || violation == null || sampler == null) return;
        int start = Math.max(0, violation.start() - 2);
        int end = Math.min(path.size() - 1, violation.end() + 2);
        StringBuilder planned = new StringBuilder();
        StringBuilder terrain = new StringBuilder();
        int maxDelta = 0;
        for (int i = start; i <= end; i++) {
            BlockPos pos = path.get(i);
            int surface;
            try {
                surface = sampler.surfaceHeight(pos.getX(), pos.getZ());
            } catch (Throwable unavailable) {
                net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(unavailable);
                surface = Integer.MIN_VALUE;
            }
            if (surface != Integer.MIN_VALUE) {
                maxDelta = Math.max(maxDelta, Math.abs(pos.getY() - surface));
            }
            if (planned.length() > 0) {
                planned.append(',');
                terrain.append(',');
            }
            planned.append(pos.getY());
            terrain.append(surface == Integer.MIN_VALUE ? "?" : Integer.toString(surface));
        }
        LOGGER.info("【纵坡超限窗口的计划高度与地形高度诊断】 " + "RoadWeaver grade violation diagnostics: rise={} over={} window={}..{} "
                        + "maxDeltaVsTerrain={} plannedY=[{}] terrainY=[{}]",
                violation.rise(), format(violation.length()), violation.start(), violation.end(),
                maxDelta, planned, terrain);
    }

    static Violation findFirstViolation(List<BlockPos> path) {
        return findFirstViolation(path, 1);
    }

    private static Violation findFirstViolation(List<BlockPos> path, int firstEnd) {
        if (path == null || path.size() < 2 || firstEnd >= path.size()) return null;
        int size = path.size();
        int windowRise = localWindowRise();
        for (int i = firstEnd; i < size; i++) {
            BlockPos previous = path.get(i - 1);
            BlockPos current = path.get(i);
            double length = horizontalDistance(previous, current);
            int rise = Math.abs(current.getY() - previous.getY());
            // 相邻非重合站与下方滑窗共用配置中的高差阈值，触发修复后再决定是否需要隧道。

            if (length > 0.001D && rise > windowRise) {
                return new Violation(i - 1, i, rise, length);
            }
        }
        // 每个起站只比较累计水平距离首次达到窗口长度的末站。前缀里程单调，末站可复用。
        int base = ConflictDetector.walkContextStart(path, firstEnd - 1, LOCAL_WINDOW_BLOCKS);
        double[] prefix = new double[size - base];
        for (int i = 1; i < prefix.length; i++) {
            prefix[i] = prefix[i - 1] + horizontalDistance(path.get(base + i - 1), path.get(base + i));
        }
        int end = 1;
        for (int start = 0; start < prefix.length - 2; start++) {
            if (end < start + 1) end = start + 1;
            while (end < prefix.length && prefix[end] - prefix[start] + 0.001D < LOCAL_WINDOW_BLOCKS) {
                end++;
            }
            if (end >= prefix.length) break;
            if (base + end < firstEnd) continue;
            int rise = Math.abs(path.get(base + end).getY() - path.get(base + start).getY());
            if (rise > windowRise) {
                return new Violation(base + start, base + end, rise, prefix[end] - prefix[start]);
            }
        }
        return null;
    }

    /** 沿搜索父链还原从起点到目标的三维站序。 */
    static List<BlockPos> reconstruct(Node goal) {
        List<BlockPos> result = new ArrayList<>();
        for (Node node = goal; node != null; node = node.parent()) {
            result.add(new BlockPos(node.x(), node.y(), node.z()));
        }
        Collections.reverse(result);
        return result;
    }

    /** 二维欧氏距离启发式，与搜索边的水平距离单位一致。 */
    static double heuristic(int x, int z, int goalX, int goalZ) {
        return Math.hypot(goalX - x, goalZ - z);
    }

    static double routeLength(List<BlockPos> path) {
        double result = 0.0D;
        for (int i = 1; i < path.size(); i++) result += horizontalDistance(path.get(i - 1), path.get(i));
        return result;
    }

    /** 累计相邻站的绝对高差，上坡与下坡都计入陆路绕行的等效长度。 */
    static double routeClimb(List<BlockPos> path) {
        if (path == null || path.size() < 2) return 0.0D;
        double result = 0.0D;
        for (int i = 1; i < path.size(); i++) {
            result += Math.abs(path.get(i).getY() - path.get(i - 1).getY());
        }
        return result;
    }

    /** 陆路比选时，每格绝对高差折算的水平距离。 */
    static final double VERTICAL_EQUIV_BLOCKS = 8.0D;

    static double horizontalDistance(BlockPos a, BlockPos b) {
        return Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
    }

    static int nearestGrid(int value, int origin, int step) {
        return origin + (int) Math.round((value - origin) / (double) step) * step;
    }

    static String format(double value) {
        return String.format(java.util.Locale.ROOT, "%.2f", value);
    }

    record Violation(int start, int end, int rise, double length) {
    }

    record RepairSlice(int startIndex, int endIndex,
                               List<BlockPos> path, BlockPos center) {
    }

    @FunctionalInterface
    interface LakeLookup {
        boolean isLake(int x, int z);
    }

    @FunctionalInterface
    interface RiverLookup {
        boolean isChannel(int x, int z);
    }

    @FunctionalInterface
    interface HeightLookup {
        int height(int x, int z);
    }

    @FunctionalInterface
    interface EdgeObstacle {
        EdgeObstacle NONE = (from, to) -> false;

        boolean blocked(BlockPos from, BlockPos to);

        /** 外围尚可调坡的草稿只增加比选代价，最终可建性仍由正式纵断面判断。 */
        default double penalty(BlockPos from, BlockPos to) {
            return 0.0D;
        }

        default double penalty(BlockPos from, BlockPos to, double travelled) {
            return penalty(from, to);
        }
    }

    /** 点是否落在冲突盒内（用于"禁止进入建筑盒"的硬绕行重试）。 */
    static boolean pointInsideBox(BoundingBox box, BlockPos pos) {
        if (box == null || pos == null) return false;
        return pos.getX() >= box.minX() && pos.getX() <= box.maxX()
                && pos.getZ() >= box.minZ() && pos.getZ() <= box.maxZ()
                && pos.getY() >= box.minY() && pos.getY() <= box.maxY();
    }

    record StateKey(int x, int y, int z, int direction, int incomingRise) {
        StateKey(int x, int y, int z, int direction) { this(x, y, z, direction, 0); }
    }

    /**
     * 搜索节点保存累计水平长度及连续涉水站数，分别用于长度剪枝和过河代价。
     * 连续涉水站数不进入状态键，同一状态保留累计代价更低的路径，控制搜索规模。
     */
    record Node(int x, int y, int z, int direction, double cost, double length,
                        int wetRun, double score, Node parent, int incomingRise) {
        Node(int x, int y, int z, int direction, double cost, double length, int wetRun, double score, Node parent) {
            this(x, y, z, direction, cost, length, wetRun, score, parent, 0);
        }
        StateKey key() {
            return new StateKey(x, y, z, direction, incomingRise);
        }
    }

}
