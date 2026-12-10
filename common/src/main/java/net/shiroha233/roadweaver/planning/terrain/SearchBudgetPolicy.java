/* 文件职责：搜索预算与长度闸门 —— 只回答「还能不能继续搜」「这条路绕得太远没有」。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import java.util.List;


/** 按展开数、时间与路径长度限制局部搜索。搜索长度上限覆盖现有接纳层允许的绕行范围。 */
final class SearchBudgetPolicy {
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

    /** 局部搜索诊断（纯观测）。最后一次局部 A* 的展开数/预算/耗时。 */
    static final ThreadLocal<String> LAST_LOCAL_SEARCH_DIAG = new ThreadLocal<>();

    /** 局部结构绕行最多向冲突点下方搜索24格，并受世界最低高度约束。 */
    static final int LOCAL_DETOUR_TUNNEL_DEPTH = 24;

    static int localDetourTunnelFloor(ServerLevel level, BlockPos center) {
        int worldFloor = level == null ? 0 : level.getMinBuildHeight();
        int localFloor = (center == null ? 0 : center.getY()) - LOCAL_DETOUR_TUNNEL_DEPTH;
        return Math.max(worldFloor, localFloor);
    }

    static void recordLocalSearchDiag(int expanded, int limit, boolean tunnel,
                                               boolean localDetour, long startedAt,
                                               boolean found, boolean budgetExhausted,
                                               int prunedByLength) {
        recordLocalSearchDiag(expanded, limit, tunnel, localDetour, startedAt, found, budgetExhausted, prunedByLength, null);
    }

    static void recordLocalSearchDiag(int expanded, int limit, boolean tunnel, boolean localDetour, long startedAt,
            boolean found, boolean budgetExhausted, int prunedByLength, String forcedStop) {
        String stop = "no_path";
        if (found) stop = "found";
        else if (expanded >= limit) stop = "state_limit";
        else if (budgetExhausted) stop = "wall_timeout";
        if (forcedStop != null) stop = forcedStop;
        LAST_LOCAL_SEARCH_DIAG.set("expanded=" + expanded + " limit=" + limit
                + (tunnel ? " tunnel" : " surface")
                + (localDetour ? " localDetour" : "")
                + (found ? " found" : " no_path")
                + (budgetExhausted ? " budget=exhausted" : "")
                + " stop=" + stop
                + " prune=length " + prunedByLength
                + " wallMs=" + (System.nanoTime() - startedAt) / 1_000_000L);
    }

    /** {@code [PLAN-LENGTH-CAP]} 出现次数（节流用）。 */
    static final java.util.concurrent.atomic.AtomicLong LENGTH_CAP_SEEN =
            new java.util.concurrent.atomic.AtomicLong();
    /** 被长度上界剪掉的邻居节点累计数（只读观测）。 */
    static final java.util.concurrent.atomic.AtomicLong LENGTH_CAP_PRUNED =
            new java.util.concurrent.atomic.AtomicLong();

    static double profileLengthBudget(double existingCap, double originalLength, double rise, int step, int perTwo) {
        if (perTwo < 1) return existingCap;
        // 正式新窗口逐格落站，每两站的高度差就是每两格的预算，搜索网格不应改变实际坡限。
        double grade = Math.min(1.0D, perTwo / 2.0D);
        double deficit = Math.max(0.0D, rise - originalLength * grade);
        return Math.max(existingCap, CoarseHeightAwarePlanner.surfaceLengthBudget(originalLength, 1.0D, deficit, grade));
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
        return ConfigService.get().planning().gradeRepairLengthBoundPrune();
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

    /** 先与上一站可达高程相交，深洞只枚举真正能走到的层，保留原序列奇偶和顺序。 */
    static int[] reachableTunnelHeights(int terrainY, int horizontalStep, int tunnelFloorY, int currentY, int rise) {
        int verticalStep = Math.max(1, Math.min(2, horizontalStep));
        int floor = tunnelFloorY == Integer.MIN_VALUE ? terrainY - AccurateGradeRepairPlanner.tunnelDepthBlocks() : tunnelFloorY;
        int low = Math.max(floor, currentY - rise);
        int high = Math.min(terrainY, currentY + rise);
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
        // 窗口状态上限可配置，默认90000，允许按机器性能调整局部修复预算。

        int base = repairWindowStateLimit();
        if (!allowTunnel) return base;
        if (localStructureDetour) {
            // 局部结构绕行是"建筑挡路"的局部修补，不该用全局隧道搜索
            // 的 24 万放大预算。真机三次 tunnel 尝试 20~29s 全部 no_path。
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
        try {
            return Math.max(20_000, Math.min(500_000,
                    ConfigService.get().planning().gradeRepairWindowStateLimit()));
        } catch (Throwable ignored) {
            return AccurateGradeRepairPlanner.MAX_EXPANDED_STATES;
        }
    }

    /**
     * 单个局部修坡窗口的墙钟预算（纳秒）。
     *
     * <p>与 {@link #repairWindowStateLimit()} 完全同构：每次搜索读一次配置，读不到就
     * 退回 {@link #DEFAULT_LOCAL_SEARCH_BUDGET_NANOS}。刻意不做成静态缓存 ——
     * 配置热改（界面/配置文件）要在下一次窗口生效，且单次读开销远低于一次 A* 展开。</p>
     */
    static long repairWindowBudgetNanos() {
        try {
            return Math.max(1_000L, Math.min(600_000L,
                    ConfigService.get().planning().gradeRepairWindowBudgetMillis())) * 1_000_000L;
        } catch (Throwable ignored) {
            return AccurateGradeRepairPlanner.DEFAULT_LOCAL_SEARCH_BUDGET_NANOS;
        }
    }
}
