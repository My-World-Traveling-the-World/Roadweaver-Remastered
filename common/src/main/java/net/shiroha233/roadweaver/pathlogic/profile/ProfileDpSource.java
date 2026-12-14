/* 文件职责：按施工站构造纵坡求解的高度窗口、锁高标记和土方代价。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.Optional;

/**
 * 普通路面按原地形限制挖填，桥面按水位和两岸高度接坡，干跨沿用地形弦线。
 * 隧道同时满足覆土和洞壳上界。固定站由独立标记识别，负高度也可锁定。
 */
public final class ProfileDpSource {

    private ProfileDpSource() {
    }

    /**
     * 求解必须同时满足端点锁高、隧道覆土和桥面下界，数组按施工站对齐。
     * @param pin 每站强制高度，仅在对应锁高标记为真时读取
     * @param mustBeCovered 每站是否必须保留覆土，空值表示没有覆土约束
     * @param minCover 最小覆土厚度
     * @param deckFloor 每站桥面高度下界，Integer.MIN_VALUE表示没有下界
     * @param pinnedStations 每站锁高标记，支持负高度
     * @param gradeWindow 按本次站序冻结的长坡窗口，空值保留纯数学调用的原坡限
     * @param ceilingY 已选洞身的物理高程上界，空值或最大整数表示没有额外上界
     */
    public record Constraints(int[] pin, boolean[] mustBeCovered, int minCover, int[] deckFloor,
                              boolean[] pinnedStations, ProfileGradeWindow gradeWindow, int[] ceilingY) {

        public Constraints(int[] pin, boolean[] mustBeCovered, int minCover, int[] deckFloor,
                           boolean[] pinnedStations, ProfileGradeWindow gradeWindow) {
            this(pin, mustBeCovered, minCover, deckFloor, pinnedStations, gradeWindow, null);
        }

        public Constraints(int[] pin, boolean[] mustBeCovered, int minCover, int[] deckFloor,
                           boolean[] pinnedStations) {
            this(pin, mustBeCovered, minCover, deckFloor, pinnedStations, null);
        }

        /** 无约束。 */
        public static Constraints none() {
            return new Constraints(null, null, 0, null, null);
        }

        /** 兼容旧调用（无桥面下界）。 */
        public Constraints(int[] pin, boolean[] mustBeCovered, int minCover) {
            this(pin, mustBeCovered, minCover, null);
        }

        /** 保留正高度夹具的省略写法；生产从明确的端点标记构造。 */
        public Constraints(int[] pin, boolean[] mustBeCovered, int minCover, int[] deckFloor) {
            this(pin, mustBeCovered, minCover, deckFloor, nonNegativePins(pin));
        }

        public Constraints {
            if (minCover < 0) throw new IllegalArgumentException("minCover 不能为负");
            if (pinnedStations != null && (pin == null || pinnedStations.length != pin.length)) {
                throw new IllegalArgumentException("锁高标记与高度长度必须一致");
            }
            if (pin != null && mustBeCovered != null && pin.length != mustBeCovered.length) {
                throw new IllegalArgumentException("pin 与 mustBeCovered 长度必须一致");
            }
            if (deckFloor != null && pin != null && deckFloor.length != pin.length) {
                throw new IllegalArgumentException("deckFloor 与 pin 长度必须一致");
            }
            if (ceilingY != null) {
                if (pin != null && ceilingY.length != pin.length
                        || mustBeCovered != null && ceilingY.length != mustBeCovered.length
                        || deckFloor != null && ceilingY.length != deckFloor.length) {
                    throw new IllegalArgumentException("物理高程上界与约束站数必须一致");
                }
                ceilingY = ceilingY.clone();
            }
        }

        @Override public int[] ceilingY() { return ceilingY == null ? null : ceilingY.clone(); }

        /** 某站是否被钉住。 */
        public boolean pinned(int i) {
            return pinnedStations != null && i < pinnedStations.length && pinnedStations[i];
        }

        /** 某站是否必须有覆土。 */
        public boolean covered(int i) {
            return mustBeCovered != null && i < mustBeCovered.length && mustBeCovered[i];
        }
    }

    /** 仅供未传标记的旧纯数学夹具转换，不能用于含负高度的生产锁高。 */
    static boolean[] nonNegativePins(int[] pin) {
        if (pin == null) return null;
        var present = new boolean[pin.length];
        for (int i = 0; i < pin.length; i++) present[i] = pin[i] >= 0;
        return present;
    }

    /** 一次翻译的产物：问题 + 用于回溯的边界信息。 */
    public record Prepared(ProfileDpSolver.Problem problem, int[] terrain, boolean[] crossing) {
    }

    /**
     * 构造问题。
     *
     * @param terrainY  每站地面高度
     * @param crossing  每站是否位于桥段（包括可能的旱岸与桥内干列）
     * @param maxCut    允许的最大挖方深度（格）
     * @param maxFill   允许的最大填方高度（格）
     * @param maxStep   相邻站最大高度差（格）
     */
    public static Prepared prepare(int[] terrainY, boolean[] crossing,
                                   int maxCut, int maxFill, int maxStep) {
        return prepare(terrainY, crossing, maxCut, maxFill, maxStep, Constraints.none());
    }

    /** 带硬契约的翻译。 */
    public static Prepared prepare(int[] terrainY, boolean[] crossing,
                                   int maxCut, int maxFill, int maxStep,
                                   Constraints constraints) {
        return prepare(terrainY, crossing, maxCut, maxFill, maxStep, -1, constraints);
    }

    /**
     * 相邻站与隔站高差分别受限。隔站限值为 1 时，连续两个上升一格的台阶会超限。
     * @param maxStepPerTwo 相隔两站的最大高差，负值表示只检查相邻站
     */
    public static Prepared prepare(int[] terrainY, boolean[] crossing,
                                   int maxCut, int maxFill, int maxStep,
                                   int maxStepPerTwo, Constraints constraints) {
        return prepare(terrainY, crossing, maxCut, maxFill, maxStep, maxStepPerTwo, constraints, null);
    }

    private static Prepared prepare(int[] terrainY, boolean[] crossing, int maxCut, int maxFill, int maxStep,
            int maxStepPerTwo, Constraints constraints, int[] tunnelReference) {
        var bounds = prepareBounds(terrainY, crossing, maxCut, maxFill, maxStep, maxStepPerTwo, constraints);
        double[][] cost = CostModel.fromTerrain(terrainY, bounds.lo(), bounds.hi(), CostModel.Settings.defaults(),
                constraints, tunnelReference);
        return new Prepared(new ProfileDpSolver.Problem(bounds.lo(), bounds.hi(), cost, maxStep,
                bounds.pin(), maxStepPerTwo, bounds.pinnedStations()), terrainY, crossing);
    }

    /**
     * 只翻译硬约束，不创建代价矩阵。修复阶段先传播窗口再决定是否求解，
     * 提前分配每站每高度的代价只会被丢弃；正式优化仍通过prepare构造同一目标函数。
     */
    public static ProfileDpSolver.Problem prepareBounds(int[] terrainY, boolean[] crossing,
                                   int maxCut, int maxFill, int maxStep,
                                   int maxStepPerTwo, Constraints constraints) {
        int n = terrainY.length;
        if (n == 0) throw new IllegalArgumentException("至少一站");
        if (constraints == null) constraints = Constraints.none();
        int[] lo = new int[n];
        int[] hi = new int[n];
        int[] pin = new int[n];
        // 桥面弦线也可能低于零，修复时必须与端点一起保留。
        boolean[] fixed = new boolean[n];
        for (int i = 0; i < n; i++) {
            pin[i] = -1;
            lo[i] = terrainY[i] - maxCut;
            hi[i] = terrainY[i] + maxFill;
            int[] deck = constraints.deckFloor();
            if ((crossing == null || !crossing[i]) && deck != null && deck[i] != Integer.MIN_VALUE) {
                // 短跨是承空结构，不受沟底填方厚度限制；只给足通水和接坡的可行高度窗口。
                lo[i] = Math.max(lo[i], deck[i]);
                hi[i] = Math.max(hi[i], deck[i] + maxFill);
            }
        }
        // 洞身按覆土压低上界，普通路的挖方预算只约束明挖段。
        for (int i = 0; i < n; i++) {
            if (!constraints.covered(i)) continue;
            int cap = terrainY[i] - constraints.minCover();
            if (cap < hi[i]) hi[i] = cap;
            if (lo[i] > hi[i]) lo[i] = hi[i];
        }
        // 固定入口先锁高，随后与桥面净空和洞顶上界求交。
        for (int i = 0; i < n; i++) {
            if (!constraints.pinned(i)) continue;
            int v = constraints.pin()[i];
            if (constraints.covered(i) && v > terrainY[i] - constraints.minCover()) {
                throw new IllegalArgumentException("第 " + i + " 站既被钉在 " + v
                        + " 又要求覆土 ≥ " + constraints.minCover() + "（地表 " + terrainY[i]
                        + "）—— 这两个契约互相矛盾，调用方接线错了");
            }
            pin[i] = v;
            fixed[i] = true;
            lo[i] = v;
            hi[i] = v;
            if (constraints.deckFloor() != null) {
                // 入口锁高和桥面净空同时有效；互相冲突需要换接入方式。
                lo[i] = Math.max(v, constraints.deckFloor()[i]);
                hi[i] = lo[i]; // 固定值仍是 pin，落在窗口外会得到正常无解，而不是非法窗口异常。
            }
        }
        BridgeProfileWindows.apply(terrainY, crossing, maxFill, constraints, lo, hi, pin, fixed);
        int[] ceiling = constraints.ceilingY();
        if (ceiling != null) {
            if (ceiling.length != n) throw new IllegalArgumentException("物理高程上界与地形站数必须一致");
            for (int i = 0; i < n; i++) {
                if (ceiling[i] == Integer.MAX_VALUE) continue;
                hi[i] = Math.min(hi[i], ceiling[i]);
                // 已选洞身允许深挖，海床与洞壳上界不能被地表挖深下界顶回去。
                lo[i] = Math.min(lo[i], hi[i]);
                int[] deck = constraints.deckFloor();
                if (deck != null && deck[i] != Integer.MIN_VALUE && deck[i] > hi[i] && !fixed[i]) {
                    // 两个物理边界互斥时，用窗口外固定值保留正常无解，避免构造非法高度域。
                    pin[i] = deck[i];
                    fixed[i] = true;
                }
            }
        }
        return new ProfileDpSolver.Problem(lo, hi, null, maxStep, pin, maxStepPerTwo, fixed);
    }

    /** 只约束相邻站高差。地形窗口无法接通时返回空结果。 */
    public static Optional<int[]> solve(int[] terrainY, boolean[] crossing,
                                        int maxCut, int maxFill, int maxStep) {
        return solve(terrainY, crossing, maxCut, maxFill, maxStep, Constraints.none());
    }

    /** 从锁高站向两侧接坡，过渡长度不足时由调用方决定改线位置。 */
    public static Optional<int[]> solve(int[] terrainY, boolean[] crossing,
                                        int maxCut, int maxFill, int maxStep,
                                        Constraints constraints) {
        return solve(terrainY, crossing, maxCut, maxFill, maxStep, -1, constraints);
    }

    /** 同时检查相邻和隔站高差，隔站限值直接使用配置中的每两段最大高差。 */
    public static Optional<int[]> solve(int[] terrainY, boolean[] crossing,
                                        int maxCut, int maxFill, int maxStep,
                                        int maxStepPerTwo, Constraints constraints) {
        return solve(terrainY, crossing, maxCut, maxFill, maxStep, maxStepPerTwo, constraints, null);
    }

    public static Optional<int[]> solve(int[] terrainY, boolean[] crossing, int maxCut, int maxFill, int maxStep,
            int maxStepPerTwo, Constraints constraints, int[] tunnelReference) {
        // 先优化土方偏好，再在同一施工上下界内传播长坡；投影产物只保证可行性。
        var prepared = prepare(terrainY, crossing, maxCut, maxFill, maxStep, maxStepPerTwo, constraints, tunnelReference);
        var optimized = ProfileDpSolver.solve(prepared.problem()).map(ProfileDpSolver.Solution::profile);
        if (constraints == null || constraints.gradeWindow() == null) return optimized;
        var slopes = new ProfileSlopeLimits(terrainY.length, maxStep, maxStepPerTwo, null, constraints.gradeWindow());
        return optimized.flatMap(profile -> slopes.project(profile, prepared.problem().lo(), prepared.problem().hi()));
    }
}
