/* 文件职责：计算局部搜索的状态、时间与绕行长度预算，记录本趟停止原因。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import java.util.List;


/** 按展开数、时间与路径长度限制局部搜索。搜索长度上限覆盖现有接纳层允许的绕行范围。 */
final class SearchBudgetPolicy {
    /** 局修搜索及其结构等待共用同一连接恢复截止时间。 */
    static long remainingRecoveryNanos() {
        return RouteRefinementOps.remainingRecoveryNanos();
    }

    static boolean hasRecoveryTime() {
        return RouteRefinementOps.hasRecoveryTime();
    }

    static void noteDeadline() {
        RouteFailureScope.note(RouteFailureScope.Reason.DEADLINE);
    }

    static void recordLengthCapDiag(double cap,
                                            double chord, double originalLength,
                                            double pathLength, int prunedNodes, int expanded,
                                            boolean found) {
        long seq = LENGTH_CAP_SEEN.incrementAndGet();
        long prunedTotal = LENGTH_CAP_PRUNED.addAndGet(Math.max(0, prunedNodes));
        String verdict = found ? "found" : "no_path";
        if (prunedNodes > 0 && (seq <= 40L || seq % 200L == 0L)) {
            AccurateGradeRepairPlanner.LOGGER.info("【局部搜索长度上限和剪枝结果】 " + "[PLAN-LENGTH-CAP] #{} cap={} prunedNodes={} pathLen={} chord={} "
                            + "originalLength={} expanded={} prunedTotal={} result={}",
                    seq, fmt1(cap), prunedNodes,
                    pathLength < 0.0D ? "n/a" : fmt1(pathLength),
                    fmt1(chord), fmt1(originalLength), expanded, prunedTotal, verdict);
        } else if (AccurateGradeRepairPlanner.LOGGER.isDebugEnabled()) {
            AccurateGradeRepairPlanner.LOGGER.debug("【局部搜索长度上限和剪枝结果】 " + "[PLAN-LENGTH-CAP] #{} cap={} prunedNodes={} pathLen={} chord={} "
                            + "originalLength={} expanded={} prunedTotal={} result={}",
                    seq, fmt1(cap), prunedNodes,
                    pathLength < 0.0D ? "n/a" : fmt1(pathLength),
                    fmt1(chord), fmt1(originalLength), expanded, prunedTotal, verdict);
        }
    }

    static String fmt1(double value) {
        return String.format(java.util.Locale.ROOT, "%.1f", value);
    }

    /** 每个线程只保留最近一次局部搜索的诊断，调用方取走后清空。 */
    static final ThreadLocal<String> LAST_LOCAL_SEARCH_DIAG = new ThreadLocal<>();

    /** 局部结构绕行最多向冲突点下方搜索24格，并受世界最低高度约束。 */
    static final int LOCAL_DETOUR_TUNNEL_DEPTH = 24;

    static int localDetourTunnelFloor(ServerLevel level, BlockPos center) {
        int worldFloor = level == null ? 0 : level.getMinBuildHeight();
        int localFloor = (center == null ? 0 : center.getY()) - LOCAL_DETOUR_TUNNEL_DEPTH;
        return Math.max(worldFloor, localFloor);
    }

    /** 窗口已超时时，明确的停止原因优先于状态计数。 */
    enum Outcome {
        FOUND, NO_PATH, BUDGET_EXHAUSTED, WALL_TIMEOUT, EMPTY_WINDOW, MISSING_ENDPOINT;

        String stopReason(int expanded, int limit) {
            return switch (this) {
                case FOUND -> "found";
                case WALL_TIMEOUT -> "wall_timeout";
                case NO_PATH -> "no_path";
                case BUDGET_EXHAUSTED -> expanded >= limit ? "state_limit" : "wall_timeout";
                case EMPTY_WINDOW -> "prepare_empty_window";
                case MISSING_ENDPOINT -> "prepare_missing_endpoint_height";
            };
        }
    }

    static String recordLocalSearchDiag(LocalRouteSearch.Constraints constraints, int expanded, int limit,
            long startedAt, int prunedByLength, Outcome outcome) {
        switch (outcome) {
            case WALL_TIMEOUT -> noteDeadline();
            case BUDGET_EXHAUSTED -> RouteFailureScope.note(expanded >= limit
                    ? RouteFailureScope.Reason.SEARCH_LIMIT : RouteFailureScope.Reason.DEADLINE);
            case EMPTY_WINDOW, MISSING_ENDPOINT -> RouteFailureScope.note(RouteFailureScope.Reason.MISSING_INPUT);
            case NO_PATH -> RouteFailureScope.note(RouteFailureScope.Reason.SEARCH_EXHAUSTED);
            case FOUND -> { }
        }
        boolean budgetExhausted = outcome == Outcome.BUDGET_EXHAUSTED || outcome == Outcome.WALL_TIMEOUT;
        String summary = "expanded=" + expanded + " limit=" + limit
                + (constraints.allowTunnel() ? " tunnel" : " surface")
                + (constraints.localStructureDetour() ? " localDetour" : "")
                + (outcome == Outcome.FOUND ? " found" : " no_path")
                + (budgetExhausted ? " budget=exhausted" : "")
                + " stop=" + outcome.stopReason(expanded, limit)
                + " prune=length " + prunedByLength
                + " wallMs=" + (System.nanoTime() - startedAt) / 1_000_000L;
        LAST_LOCAL_SEARCH_DIAG.set(summary);
        return summary;
    }

    /** {@code [PLAN-LENGTH-CAP]} 出现次数（节流用）。 */
    static final java.util.concurrent.atomic.AtomicLong LENGTH_CAP_SEEN =
            new java.util.concurrent.atomic.AtomicLong();
    /** 被长度上界剪掉的邻居节点累计数（只读观测）。 */
    static final java.util.concurrent.atomic.AtomicLong LENGTH_CAP_PRUNED =
            new java.util.concurrent.atomic.AtomicLong();

    /** 盘山按连续坡窗预留里程。单位站走对角线时还需要容纳实际边长。 */
    static double climbLength(double rise) {
        return Math.ceil(rise * GradeCap.riseStations(GradeCap.current()) * Math.sqrt(2.0D));
    }

    static double profileLengthBudget(double existingCap, double originalLength, double rise, int perTwo) {
        if (perTwo < 1) return existingCap;
        // 正式新窗口逐格落站，每两站的高度差就是每两格的预算，搜索网格不应改变实际坡限。
        double grade = Math.min(1.0D, perTwo / 2.0D);
        double deficit = Math.max(0.0D, rise - originalLength * grade);
        double shortSteps = CoarseHeightAwarePlanner.surfaceLengthBudget(originalLength, 1.0D, deficit, grade);
        return Math.max(existingCap, Math.max(shortSteps, climbLength(rise)));
    }

    /** 起终点水平弦长，与{@link AccurateGradeRepairPlanner#routeLength(List)}同样只计水平分量。 */
    static double chordLength(List<BlockPos> path) {
        if (path == null || path.size() < 2) return 0.0D;
        BlockPos first = path.get(0);
        BlockPos last = path.get(path.size() - 1);
        if (first == null || last == null) return 0.0D;
        return Math.hypot(last.getX() - first.getX(), last.getZ() - first.getZ());
    }

    /** 局部候选长度剪枝开关（PlanningConfig.gradeRepairLengthBoundPrune，默认 true）。 */
    static boolean lengthBoundPruneEnabled() {
        return ConfigService.routeSettings().planning().gradeRepairLengthBoundPrune();
    }

    /** 当前搜索分支在出口消费自己的线程诊断，避免下一条连接读到残留值。 */
    static void logLocalSearchDiag(String stage) {
        AccurateGradeRepairPlanner.LOGGER.info("【局部路径搜索阶段诊断】 " + "RoadWeaver local search diag stage={} {}", stage, consumeLocalSearchDiag());
    }

    static String consumeLocalSearchDiag() {
        String diag = LAST_LOCAL_SEARCH_DIAG.get();
        LAST_LOCAL_SEARCH_DIAG.remove();
        return diag == null ? "diag=none" : diag;
    }

    static int[] tunnelHeights(int terrainY, int horizontalStep, int tunnelFloorY) {
        int verticalStep = Math.max(1, Math.min(2, horizontalStep));
        int depth = tunnelFloorY == Integer.MIN_VALUE
                ? AccurateGradeRepairPlanner.tunnelDepthBlocks()
                : Math.max(0, terrainY - tunnelFloorY);
        int levels = depth / verticalStep + 1;
        int[] result = new int[levels];
        for (int i = 0; i < levels; i++) result[i] = terrainY - i * verticalStep;
        return result;
    }

    /** 两站只许变一格时，先按实际站数和上一格的来坡裁掉必定无解的洞层。 */
    static int[] reachableTunnelHeights(AccurateGradeRepairPlanner.Node current, int nextX, int nextZ, int terrainY,
            int tunnelFloorY, int step, int perTwo) {
        int dx = Math.abs(nextX - current.x()), dz = Math.abs(nextZ - current.z());
        if (perTwo != 1) {
            return reachableTunnelHeights(terrainY, perTwo >= 0 ? 1 : step, tunnelFloorY,
                    current.y(), (int) Math.floor(Math.hypot(dx, dz)));
        }
        int parts = Math.max(dx, dz);
        int incoming = current.parent() == null ? 0 : current.incomingRise();
        // 与逐站 Math.round 一致，+0.5 在第一站上升，-0.5 到下一站才下降。
        int rise = incoming > 0 ? (parts - 1) / 2 : (parts + 1) / 2;
        int drop = incoming < 0 ? parts / 2 : (parts + 1) / 2;
        return tunnelHeightsBetween(terrainY, 1, tunnelFloorY, current.y() - drop, current.y() + rise);
    }

    /** 先与上一站可达高程相交，深洞只枚举真正能走到的层，保留原序列奇偶和顺序。 */
    static int[] reachableTunnelHeights(int terrainY, int horizontalStep, int tunnelFloorY, int currentY, int rise) {
        return tunnelHeightsBetween(terrainY, horizontalStep, tunnelFloorY, currentY - rise, currentY + rise);
    }

    private static int[] tunnelHeightsBetween(int terrainY, int horizontalStep, int tunnelFloorY, int minimum, int maximum) {
        int verticalStep = Math.max(1, Math.min(2, horizontalStep));
        int floor = tunnelFloorY == Integer.MIN_VALUE ? terrainY - AccurateGradeRepairPlanner.tunnelDepthBlocks() : tunnelFloorY;
        int low = Math.max(floor, minimum);
        int high = Math.min(terrainY, maximum);
        int first = terrainY - Math.ceilDiv(terrainY - high, verticalStep) * verticalStep;
        if (first < low) return new int[0];
        int[] result = new int[(first - low) / verticalStep + 1];
        for (int i = 0; i < result.length; i++) result[i] = first - i * verticalStep;
        return result;
    }

    static int expandedStateLimit(int sampledColumns, boolean allowTunnel, int horizontalStep) {
        return expandedStateLimit(sampledColumns, allowTunnel, horizontalStep, false);
    }

    static int expandedStateLimit(int sampledColumns, boolean allowTunnel, int horizontalStep,
                                  boolean localStructureDetour) {
        int base = repairWindowStateLimit();
        if (!allowTunnel) return base;
        if (localStructureDetour) {
            // 建筑绕行只修补局部冲突，逐格搜索使用独立上限。
            return horizontalStep == 1 ? Math.min(AccurateGradeRepairPlanner.MAX_EXACT_BUILDING_EXPANDED_STATES, base) : base;
        }
        int verticalStep = Math.max(1, Math.min(2, horizontalStep));
        int verticalLevels = AccurateGradeRepairPlanner.tunnelDepthBlocks() / verticalStep + 1;
        long requested = Math.max(0L, (long) sampledColumns) * verticalLevels;
        // 24万仅限制按地形列数自动推导的额度；玩家明确给的额度不能再被旧默认硬上限压回。
        // 建筑逐格绕行已在上面的独立分支限流，普通山路不能误用建筑的2.4万状态上限。
        return (int) Math.max(base, Math.min(AccurateGradeRepairPlanner.MAX_TUNNEL_EXPANDED_STATES, requested));
    }

    static int repairWindowStateLimit() {
        return Math.max(20_000, Math.min(500_000,
                ConfigService.routeSettings().planning().gradeRepairWindowStateLimit()));
    }

    /** 每个局部窗口开启时读取一次墙钟预算，窗口内两趟搜索共用同一截止时间。 */
    static long repairWindowBudgetNanos() {
        return Math.max(1_000L, Math.min(600_000L,
                ConfigService.routeSettings().planning().gradeRepairWindowBudgetMillis())) * 1_000_000L;
    }
}
