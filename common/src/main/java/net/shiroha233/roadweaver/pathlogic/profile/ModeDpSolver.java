/* 文件职责：联合求解道路逐站高度与地面、桥梁、隧道模式。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.Arrays;
import java.util.Optional;

/**
 * 模式感知的纵断面纯求解器，同时选择逐站高度和地面、桥梁、隧道模式。
 * 状态由站序、高度和模式组成，相邻站服从一阶坡限，桥隧间经地面过渡。
 * 地形、挖填窗口、覆土、单价与禁地面掩码均由调用方提供，代价累计包含模式进入成本。
 * 正式模式桥接和诊断观测分别准备其输入，解中保留高度、模式和总成本。
 */
public final class ModeDpSolver {

    /** 构造模式。 */
    public enum Mode {
        /** 普通路面：贴地，靠挖填。 */
        GROUND,
        /** 桥：桥面在地面之上。 */
        BRIDGE,
        /** 隧道：必须有覆土。 */
        TUNNEL
    }

    /** 高度窗口、桥隧单价、模式进入成本及地面挖填代价。 */
    public record Settings(
            /** 地面允许的最大挖方深度（格）。 */
            int maxCut,
            /** 地面允许的最大填方高度（格）。 */
            int maxFill,
            /** 桥面允许高出地面的上限（格）。 */
            int maxBridgeHeight,
            /** 隧道允许的最大埋深（格）。 */
            int maxTunnelDepth,
            /** 隧道必须的最小覆土厚度（格）。 */
            int minTunnelCover,
            /** 桥每站单价。 */
            double bridgePerStation,
            /** 隧道每站单价。 */
            double tunnelPerStation,
            /** 进入桥梁的一次性建造费（桥台）。 */
            double abutmentCost,
            /** 进入隧道的一次性建造费（洞口）。 */
            double portalCost,
            /** 地面挖填方的代价参数。 */
            CostModel.Settings groundCost) {

        public static Settings defaults() {
            // 默认桥梁单站与进入成本低于隧道，实际选择还受地形窗口和地面禁用掩码约束。
            return new Settings(8, 4, 12, 40, 6, 5.0, 14.0, 3.0, 6.0,
                    CostModel.Settings.defaults());
        }

        public Settings {
            if (maxCut < 0 || maxFill < 0 || maxBridgeHeight < 0
                    || maxTunnelDepth < 0 || minTunnelCover < 0) {
                throw new IllegalArgumentException("窗口参数不能为负");
            }
            if (maxTunnelDepth < minTunnelCover) {
                throw new IllegalArgumentException("maxTunnelDepth 必须 ≥ minTunnelCover（否则隧道没有可用高度）");
            }
            if (bridgePerStation < 0 || tunnelPerStation < 0
                    || abutmentCost < 0 || portalCost < 0) {
                throw new IllegalArgumentException("单价不能为负");
            }
            if (groundCost == null) throw new IllegalArgumentException("groundCost 不能为 null");
        }
    }

    /** 解。{@code profile[i]} 与 {@code modes[i]} 一一对应。 */
    public static final class Solution {
        private final int[] profile;
        private final Mode[] modes;
        private final double totalCost;

        Solution(int[] profile, Mode[] modes, double totalCost) {
            this.profile = profile;
            this.modes = modes;
            this.totalCost = totalCost;
        }

        public int[] profile() {
            return profile.clone();
        }

        public Mode[] modes() {
            return modes.clone();
        }

        public double totalCost() {
            return totalCost;
        }

        /** 某种模式覆盖的站数（诊断用）。 */
        public int stationCount(Mode m) {
            int n = 0;
            for (Mode x : modes) {
                if (x == m) n++;
            }
            return n;
        }

        /** 连续区间的个数（例如"桥有几座"）。 */
        public int runCount(Mode m) {
            int runs = 0;
            for (int i = 0; i < modes.length; i++) {
                if (modes[i] == m && (i == 0 || modes[i - 1] != m)) runs++;
            }
            return runs;
        }

        @Override
        public String toString() {
            return "Solution{" + "cost=" + String.format("%.2f", totalCost)
                    + " ground=" + stationCount(Mode.GROUND)
                    + " bridge=" + stationCount(Mode.BRIDGE) + "(" + runCount(Mode.BRIDGE) + "座)"
                    + " tunnel=" + stationCount(Mode.TUNNEL) + "(" + runCount(Mode.TUNNEL) + "条)"
                    + "}";
        }
    }

    private ModeDpSolver() {
    }

    /** 按一阶相邻高度差及模式约束求解，不可行时返回空结果。 */
    public static Optional<Solution> solve(int[] terrain, int maxStep, Settings s) {
        return solve(terrain, maxStep, s, null);
    }

    /**
     * 在同一状态图中求解高度和施工模式，地面禁用站仍可选择满足窗口的桥梁或隧道。
     *
     * @param maxStep 相邻两站允许的最大高度差，单位为格
     * @param groundBanned 每站是否禁用地面模式，空掩码及掩码未覆盖的站均允许使用地面
     */
    public static Optional<Solution> solve(int[] terrain, int maxStep, Settings s,
                                           boolean[] groundBanned) {
        net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
        int n = terrain.length;
        if (n == 0) return Optional.empty();
        if (maxStep < 0) throw new IllegalArgumentException("maxStep 不能为负");
        return new Search(terrain, maxStep, s, groundBanned).solve();
    }

    /** 单次求解独占代价表、回溯表及滑动窗口，逐站复用窗口内存。 */
    private static final class Search {
        private final int[] terrain;
        private final int maxStep;
        private final Settings settings;
        private final boolean[] groundBanned;
        private final Mode[] modes = Mode.values();
        private final int minHeight;
        private final int heightCount;
        private final int[][][] parentMode;
        private final int[][][] parentHeight;
        private final int[] deque;
        private final double[][] windowCosts;
        private final int[][] windowHeights;
        private double[][] costs;

        private Search(int[] terrain, int maxStep, Settings settings, boolean[] groundBanned) {
            this.terrain = terrain;
            this.maxStep = maxStep;
            this.settings = settings;
            this.groundBanned = groundBanned;
            int low = Integer.MAX_VALUE;
            int high = Integer.MIN_VALUE;
            for (int height : terrain) {
                low = Math.min(low, height - Math.max(settings.maxCut(), settings.maxTunnelDepth()));
                high = Math.max(high, height + Math.max(settings.maxFill(), settings.maxBridgeHeight()));
            }
            minHeight = low;
            heightCount = high - low + 1;
            costs = new double[modes.length][heightCount];
            parentMode = new int[terrain.length][modes.length][heightCount];
            parentHeight = new int[terrain.length][modes.length][heightCount];
            deque = new int[heightCount];
            windowCosts = new double[modes.length][heightCount];
            windowHeights = new int[modes.length][heightCount];
        }

        private Optional<Solution> solve() {
            initialize();
            for (int station = 1; station < terrain.length; station++) {
                net.shiroha233.roadweaver.runtime.ThreadPoolManager.throttleSearch();
                updatePredecessorWindows();
                costs = advanceStation(station);
            }
            return recoverSolution();
        }

        private void initialize() {
            for (int mode = 0; mode < modes.length; mode++) {
                Arrays.fill(costs[mode], Double.POSITIVE_INFINITY);
                for (int height = 0; height < heightCount; height++) {
                    int y = minHeight + height;
                    parentMode[0][mode][height] = -1;
                    parentHeight[0][mode][height] = -1;
                    if (!allowed(terrain[0], y, modes[mode], settings, bannedAt(groundBanned, 0))) continue;
                    // 首站选择桥梁或隧道也计入模式进入费。
                    costs[mode][height] = perStationCost(terrain[0], y, modes[mode], settings)
                            + entryCost(modes[mode], settings);
                }
            }
        }

        /** 每种前驱模式分别取坡限窗口内的最低成本，等成本时保留较高的前驱高度。 */
        private void updatePredecessorWindows() {
            for (int mode = 0; mode < modes.length; mode++) {
                Arrays.fill(windowCosts[mode], Double.POSITIVE_INFINITY);
                Arrays.fill(windowHeights[mode], -1);
                int head = 0;
                int tail = 0;
                int next = 0;
                for (int height = 0; height < heightCount; height++) {
                    while (next < heightCount && next <= height + maxStep) {
                        while (tail > head && costs[mode][deque[tail - 1]] >= costs[mode][next]) tail--;
                        deque[tail++] = next;
                        next++;
                    }
                    while (tail > head && deque[head] < height - maxStep) head++;
                    if (tail == head) continue;
                    windowCosts[mode][height] = costs[mode][deque[head]];
                    windowHeights[mode][height] = deque[head];
                }
            }
        }

        private double[][] advanceStation(int station) {
            double[][] nextCosts = new double[modes.length][heightCount];
            for (int mode = 0; mode < modes.length; mode++) {
                Arrays.fill(nextCosts[mode], Double.POSITIVE_INFINITY);
                for (int height = 0; height < heightCount; height++) {
                    int y = minHeight + height;
                    if (!allowed(terrain[station], y, modes[mode], settings, bannedAt(groundBanned, station))) continue;
                    double best = Double.POSITIVE_INFINITY;
                    int bestFrom = -1;
                    for (int from = 0; from < modes.length; from++) {
                        if (!transitionAllowed(modes[from], modes[mode])) continue;
                        if (windowCosts[from][height] == Double.POSITIVE_INFINITY) continue;
                        double candidate = windowCosts[from][height] + transitionCost(modes[from], modes[mode], settings);
                        if (candidate < best) {
                            best = candidate;
                            bestFrom = from;
                        }
                    }
                    if (bestFrom < 0) continue;
                    nextCosts[mode][height] = best + perStationCost(terrain[station], y, modes[mode], settings);
                    parentMode[station][mode][height] = bestFrom;
                    parentHeight[station][mode][height] = windowHeights[bestFrom][height];
                }
            }
            return nextCosts;
        }

        private Optional<Solution> recoverSolution() {
            double bestCost = Double.POSITIVE_INFINITY;
            int bestMode = -1;
            int bestHeight = -1;
            for (int mode = 0; mode < modes.length; mode++) {
                for (int height = 0; height < heightCount; height++) {
                    if (costs[mode][height] < bestCost) {
                        bestCost = costs[mode][height];
                        bestMode = mode;
                        bestHeight = height;
                    }
                }
            }
            if (bestMode < 0) return Optional.empty();

            int[] profile = new int[terrain.length];
            Mode[] chosen = new Mode[terrain.length];
            int mode = bestMode;
            int height = bestHeight;
            for (int station = terrain.length - 1; station >= 0; station--) {
                profile[station] = minHeight + height;
                chosen[station] = modes[mode];
                if (station == 0) break;
                int fromMode = parentMode[station][mode][height];
                int fromHeight = parentHeight[station][mode][height];
                if (fromMode < 0 || fromHeight < 0) return Optional.empty();
                mode = fromMode;
                height = fromHeight;
            }
            return Optional.of(new Solution(profile, chosen, bestCost));
        }
    }

    private static boolean bannedAt(boolean[] mask, int i) {
        return mask != null && i < mask.length && mask[i];
    }

    /** 该高度在该模式下是否落在允许窗口内。 */
    static boolean allowed(int terrain, int y, Mode m, Settings s) {
        return allowed(terrain, y, m, s, false);
    }

    /** 该高度在该模式下是否落在允许窗口内（带「地面禁用」）。 */
    static boolean allowed(int terrain, int y, Mode m, Settings s, boolean groundBanned) {
        return switch (m) {
            case GROUND -> !groundBanned && y >= terrain - s.maxCut() && y <= terrain + s.maxFill();
            case BRIDGE -> y >= terrain && y <= terrain + s.maxBridgeHeight();
            case TUNNEL -> y >= terrain - s.maxTunnelDepth() && y <= terrain - s.minTunnelCover();
        };
    }

    /** 模式转移是否允许。桥与隧道不能直接相连 —— 必须先落地，否则是"悬空洞口"。 */
    static boolean transitionAllowed(Mode from, Mode to) {
        if (from == to) return true;
        return !((from == Mode.BRIDGE && to == Mode.TUNNEL)
                || (from == Mode.TUNNEL && to == Mode.BRIDGE));
    }

    /** 进入某个模式的一次性建造费；同模式内为 0。 */
    static double transitionCost(Mode from, Mode to, Settings s) {
        if (from == to) return 0.0;
        return entryCost(to, s);
    }

    private static double entryCost(Mode to, Settings s) {
        return switch (to) {
            case GROUND -> 0.0;
            case BRIDGE -> s.abutmentCost();
            case TUNNEL -> s.portalCost();
        };
    }

    private static double perStationCost(int terrain, int y, Mode m, Settings s) {
        return switch (m) {
            case GROUND -> {
                int d = y - terrain;
                yield d >= 0 ? CostModel.fillCost(d, s.groundCost())
                        : CostModel.cutCost(-d, s.groundCost());
            }
            case BRIDGE -> s.bridgePerStation();
            case TUNNEL -> s.tunnelPerStation();
        };
    }
}
