/* 文件职责：在给定高程窗口、逐站代价、坡限和锁高约束下求最低代价的纵断面。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.Optional;

/**
 * 在分层有向无环图上求最短路。每层对应一站，代价由调用方按可选高度给出。
 * 桥隧、端点和接缝等约束在进入求解器前转换为高度窗口或锁定标记。
 *
 * <p>令 n 为站数，H 为全线最低下界至最高上界的整数高度数。一阶状态记录站号和高度，
 * 以单调队列维护相邻站高差允许范围内的最小前驱代价，时间复杂度为 {@code O(n·H)}。</p>
 *
 * <p>启用隔站上限 N 后，状态还记录到达当前站的高差，取值从 −N 到 N，共 D = 2N + 1 种。
 * {@link ProfilePairTransitions} 利用前缀与后缀最小值完成每层转移，时间复杂度为
 * {@code O(n·H·D)}。两层代价表覆盖全局高度范围，回溯只为各站自身的高度窗口分配父节点。</p>
 */
public final class ProfileDpSolver {

    private ProfileDpSolver() {
    }

    /** 一个待求解的剖面问题。全部是普通数组，方便脱离世界构造。 */
    public record Problem(
            /** 每站允许的最低高度（含）。 */
            int[] lo,
            /** 每站允许的最高高度（含）。 */
            int[] hi,
            /** 每站在各个高度上的代价；{@code cost[i][y - lo[i]]}。允许为 null（等价于全 0）。 */
            double[][] cost,
            /** 相邻两站之间允许的最大高度差（格）。 */
            int maxStep,
            /** 每站被钉死的高度；有无锁高由独立标记决定。 */
            int[] pin,
            /**
             * 相隔两个路段的净高差上限，负数表示只检查相邻站。
             * 例如上限为一格时，连续两段各升一格会在第二段被拒绝。
             */
            int maxStepPerTwo,
            boolean[] pinnedStations) {

        /** 一阶模型的便捷构造（无二阶约束）。 */
        public Problem(int[] lo, int[] hi, double[][] cost, int maxStep, int[] pin) {
            this(lo, hi, cost, maxStep, pin, -1);
        }

        /** 兼容未传锁高标记的输入，非负值表示锁高。锁定负高程时须显式传入标记数组。 */
        public Problem(int[] lo, int[] hi, double[][] cost, int maxStep, int[] pin, int maxStepPerTwo) {
            this(lo, hi, cost, maxStep, pin, maxStepPerTwo, ProfileDpSource.nonNegativePins(pin));
        }

        public Problem {
            if (lo == null || hi == null) throw new IllegalArgumentException("lo/hi 不能为 null");
            if (lo.length != hi.length) throw new IllegalArgumentException("lo/hi 长度不一致");
            if (lo.length == 0) throw new IllegalArgumentException("至少需要一站");
            for (int i = 0; i < lo.length; i++) {
                if (lo[i] > hi[i]) {
                    throw new IllegalArgumentException("第 " + i + " 站窗口为空：lo=" + lo[i] + " hi=" + hi[i]);
                }
            }
            if (maxStep < 0) throw new IllegalArgumentException("maxStep 不能为负");
            if (pin != null && pin.length != lo.length) {
                throw new IllegalArgumentException("pin 长度与站数不一致");
            }
            if (pinnedStations != null && (pin == null || pinnedStations.length != lo.length)) {
                throw new IllegalArgumentException("锁高标记长度与站数不一致");
            }
            if (cost != null && cost.length != lo.length) {
                throw new IllegalArgumentException("cost 行数与站数不一致");
            }
        }

        public int stations() {
            return lo.length;
        }

        /** 高程可以为负，不能借数值判断该站有没有锁高。 */
        public boolean pinned(int station) {
            return pinnedStations != null && pinnedStations[station];
        }
    }

    /** 求解结果。 */
    public record Solution(
            /** 每站的最终高度。 */
            int[] profile,
            /** 总代价（含钉住站的代价）。 */
            double totalCost) {

        public Solution {
            profile = profile.clone();
        }

        @Override
        public int[] profile() {
            return profile.clone();
        }
    }

    /** 返回满足输入约束的最低代价剖面，无法构成完整可达路径时返回空结果。 */
    public static Optional<Solution> solve(Problem p) {
        net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
        int n = p.stations();
        int minH = Integer.MAX_VALUE;
        int maxH = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            minH = Math.min(minH, p.lo()[i]);
            maxH = Math.max(maxH, p.hi()[i]);
        }
        int width = maxH - minH + 1;

        // 隔站高差是连续两个路段高差之和，转移时需要保留上一个路段的高差。
        if (p.maxStepPerTwo() >= 0) {
            return solveWithTwoStationLimit(p, n, minH, width);
        }

        final double INF = Double.POSITIVE_INFINITY;
        double[] prev = new double[width];
        double[] cur = new double[width];
        // parent[i][k] = 第 i 站在高度 (minH+k) 时，上一站选的是哪个 k
        int[][] parent = new int[n][width];

        // ── 第 0 站 ──
        for (int k = 0; k < width; k++) {
            int y = minH + k;
            if (!allowed(p, 0, y)) {
                prev[k] = INF;
                parent[0][k] = -1;
                continue;
            }
            prev[k] = costAt(p, 0, y);
            parent[0][k] = -1;
        }

        int[] deque = new int[width];
        for (int i = 1; i < n; i++) {
            net.shiroha233.roadweaver.runtime.ThreadPoolManager.throttleSearch();
            java.util.Arrays.fill(cur, INF);
            // 单调队列：在滑动窗口 [k-maxStep, k+maxStep] 上维护 prev 的最小值
            int head = 0;
            int tail = 0;
            int next = 0;                       // 下一个待入队的 k'
            for (int k = 0; k < width; k++) {
                int y = minH + k;
                // 把窗口右边界推进到 k+maxStep
                while (next < width && next <= k + p.maxStep()) {
                    while (tail > head && prev[deque[tail - 1]] >= prev[next]) {
                        tail--;
                    }
                    deque[tail++] = next;
                    next++;
                }
                // 把窗口左边界之外的元素弹出
                while (tail > head && deque[head] < k - p.maxStep()) {
                    head++;
                }
                if (!allowed(p, i, y)) continue;
                if (tail == head) continue;     // 窗口内没有可达状态
                double best = prev[deque[head]];
                if (best == INF) continue;
                cur[k] = best + costAt(p, i, y);
                parent[i][k] = deque[head];
            }
            double[] tmp = prev;
            prev = cur;
            cur = tmp;
        }

        // ── 取终态最优 ──
        int bestK = -1;
        double bestCost = INF;
        for (int k = 0; k < width; k++) {
            if (prev[k] < bestCost) {
                bestCost = prev[k];
                bestK = k;
            }
        }
        if (bestK < 0) return Optional.empty();

        int[] profile = new int[n];
        int k = bestK;
        for (int i = n - 1; i >= 0; i--) {
            profile[i] = minH + k;
            k = parent[i][k];
            if (i > 0 && k < 0) {
                // 可达终态应有完整的前驱链，缺少父节点时无法还原完整剖面。
                return Optional.empty();
            }
        }
        return Optional.of(new Solution(profile, bestCost));
    }

    /**
     * 到达上一站的高差记作 p，本段高差记作 d。二者均在 [−N, N] 内且各自受相邻站上限约束。
     * 对固定的 d，满足 {@code |p + d| ≤ N} 的前驱高差构成前缀或后缀，因而可以线性扫描选优。
     * 首段尚无前驱高差，直接从首站的零高差占位状态转移。
     */
    private static Optional<Solution> solveWithTwoStationLimit(Problem p, int n, int minH, int width) {
        final double INF = Double.POSITIVE_INFINITY;
        final int lim = p.maxStepPerTwo();
        final int dCount = 2 * lim + 1;          // 高差 −lim..+lim
        final int zero = lim;                    // 高差 0 的下标

        // 单站：直接挑窗口内代价最小的合法高度
        if (n == 1) {
            int bestK = -1;
            double bestCost = INF;
            for (int k = 0; k < width; k++) {
                int y = minH + k;
                if (!allowed(p, 0, y)) continue;
                double c = costAt(p, 0, y);
                if (c < bestCost) {
                    bestCost = c;
                    bestK = k;
                }
            }
            if (bestK < 0) return Optional.empty();
            return Optional.of(new Solution(new int[]{minH + bestK}, bestCost));
        }

        int states = width * dCount;
        double[] prev = new double[states];
        double[] cur = new double[states];
        // 转移数组继续共用全局坐标；回溯只为每站合法高度窗口留父节点。
        var parent = new ProfileParentRow[n];

        // ── 第 0 站：高差未定义，统一放在 zero 下标 ──
        java.util.Arrays.fill(prev, INF);
        for (int k = 0; k < width; k++) {
            int idx = k * dCount + zero;
            int y = minH + k;
            if (!allowed(p, 0, y)) continue;
            prev[idx] = costAt(p, 0, y);
        }

        for (int i = 1; i < n; i++) {
            net.shiroha233.roadweaver.runtime.ThreadPoolManager.throttleSearch();
            java.util.Arrays.fill(cur, INF);
            parent[i] = new ProfileParentRow((p.lo()[i] - minH) * dCount,
                    (p.hi()[i] - p.lo()[i] + 1) * dCount, dCount);
            // 二站可行前驱是前缀或后缀；线性扫描替代高差两两枚举，父节点同价规则保留。
            ProfilePairTransitions.advance(p, i, minH, width, prev, cur, parent[i]);
            double[] tmp = prev;
            prev = cur;
            cur = tmp;
        }

        // ── 取终态最优 ──
        int bestState = -1;
        double bestCost = INF;
        for (int s = 0; s < states; s++) {
            if (prev[s] < bestCost) {
                bestCost = prev[s];
                bestState = s;
            }
        }
        if (bestState < 0) return Optional.empty();

        // ── 回溯 ──
        int[] profile = new int[n];
        int s = bestState;
        for (int i = n - 1; i >= 0; i--) {
            int k = s / dCount;
            profile[i] = minH + k;
            if (i > 0) {
                int previousDelta = parent[i].previousDelta(s);
                if (previousDelta < 0) return Optional.empty();
                // 同一高度可能来自不同高差；只重建父编号，不改变转移选优顺序。
                int previousHeight = k - (s % dCount - lim);
                s = previousHeight * dCount + previousDelta;
            }
        }
        return Optional.of(new Solution(profile, bestCost));
    }

    // 两类转移共用窗口和锁高判据，允许高度区间包含两端。
    static boolean allowed(Problem p, int i, int y) {
        if (y < p.lo()[i] || y > p.hi()[i]) return false;
        return !p.pinned(i) || p.pin()[i] == y;
    }

    static double costAt(Problem p, int i, int y) {
        double[][] cost = p.cost();
        if (cost == null || cost[i] == null) return 0.0;
        int idx = y - p.lo()[i];
        if (idx < 0 || idx >= cost[i].length) return 0.0;
        return cost[i][idx];
    }
}
