/* 文件职责：按独立山体包络、实际引道长度和覆土条件判断陆地隧道候选。 */
package net.shiroha233.roadweaver.pathfinding;

import net.shiroha233.roadweaver.core.constants.RoadConstants;

import java.util.Arrays;

/**
 * 用沿线地形的低分位包络估算山脚，突起度与规划路面高程独立。
 * 突起度、覆土和引道决定是否入选，工程代价只用于路线选择诊断。
 * 生产调用提供中心线累计水平里程，等距纯函数输入可使用参数中的站距。
 */
public final class TunnelEnvelopeCriterion {
    /** 包络半窗按输入站数计，取低分位以保留宽山的独立突起。 */
    public static final int ENVELOPE_HALF_WINDOW_STATIONS = 24;
    /** 包络的地形高度分位，抑制孤立尖顶和深坑对基准的影响。 */
    public static final double ENVELOPE_QUANTILE = 0.10D;
    /** 连续突起度达到两格时建立候选段。 */
    public static final int SEED_PROMINENCE_BLOCKS = 2;
    /** 候选段突起度中位数的最低要求。 */
    public static final int MIN_PROMINENCE_BLOCKS = 4;
    /** 几何筛选使用的目标埋深，实际洞身施工另按配置净空与覆土复验。 */
    public static final int TARGET_BURIAL_BLOCKS = 7;
    /** 最高突起超出目标埋深的最小余量。 */
    public static final int MIN_OVERBURDEN_MARGIN_BLOCKS = 1;
    /** 扣除两端未达埋深的连续站后，候选中段至少保留的站数。 */
    public static final int MIN_SEALED_CORE_STATIONS = 3;
    /** 长候选分段时每次截取的站数，末段可多留几站以容纳洞身。 */
    public static final int MAX_TUNNEL_RUN_STATIONS = 256;
    /** 长候选分段之间保留的地表站数。 */
    public static final int TUNNEL_WINDOW_STATIONS = 8;
    /** 等距输入的兼容默认站距，生产精细中心线使用实际累计里程。 */
    public static final double STATION_SPACING_BLOCKS = 8.0D;
    /** 地形候选的默认引道坡度，生产使用本轮路径代价配置的软坡限。 */
    public static final double PORTAL_MAX_GRADE = 0.08D;
    /** 单位洞身工程相对平路的诊断代价。 */
    public static final double TUNNEL_BLOCK_COST_FACTOR = 5.0D;
    /** 单位洞口明挖相对平路的诊断代价。 */
    public static final double PORTAL_BLOCK_COST_FACTOR = 2.0D;

    /** 判据结果码。 */
    public enum Why {
        NO_PROMINENCE("no-prominence"),
        OVERBURDEN_LOW("overburden-low"),
        PORTAL_TOO_LONG("portal-too-long"),
        COST_LOSES_TO_DETOUR("cost-loses-to-detour"),
        ELECTED("elected");

        private final String logValue;

        Why(String logValue) {
            this.logValue = logValue;
        }

        /** 日志里用的短名（连字符），与 {@code [TUNNEL-CANDIDATE] why=} 的取值一一对应。 */
        public String logValue() {
            return logValue;
        }
    }

    /** 代价比较的三个选项（{@code [ROUTE-CHOICE] chosen=} 的取值）。 */
    public enum Choice {
        SWITCHBACK("switchback"),
        TUNNEL("tunnel"),
        CLIMB("climb");

        private final String logValue;

        Choice(String logValue) {
            this.logValue = logValue;
        }

        public String logValue() {
            return logValue;
        }
    }

    /** 判据参数快照（纯值，可离线构造）。 */
    public record Params(int minProminenceBlocks,
                         int targetBurialBlocks,
                         int minOverburdenMarginBlocks,
                         int envelopeHalfWindowStations,
                         double envelopeQuantile,
                         double seedProminenceBlocks,
                         double stationSpacingBlocks,
                         double portalMaxGrade) {

        /** 等距输入的出厂参数，生产适配器另传本轮实际里程与引道坡度。 */
        public static Params defaults() {
            return defaults(PORTAL_MAX_GRADE);
        }

        public static Params defaults(double portalMaxGrade) {
            return new Params(MIN_PROMINENCE_BLOCKS, TARGET_BURIAL_BLOCKS, MIN_OVERBURDEN_MARGIN_BLOCKS,
                    ENVELOPE_HALF_WINDOW_STATIONS, ENVELOPE_QUANTILE, SEED_PROMINENCE_BLOCKS,
                    STATION_SPACING_BLOCKS, portalMaxGrade);
        }
    }

    /**
     * 工程方案的诊断权重。生产入口按正交移动代价除以有效网格步长，换算每格水平距离的平路代价。
     *
     * @param roadPerBlock 每格水平平路代价
     * @param softGradePenalty 每超出软限一格高差的附加代价
     * @param hardGradePenalty 每超出硬限一格高差的额外代价，与软限罚项累加
     * @param softGradeLimit 软限坡度，单位为每格水平距离允许的升高格数
     * @param hardGradeLimit 硬限坡度，与软限同单位
     * @param tunnelBlockFactor 洞身相对于平路的代价倍率
     * @param portalBlockFactor 洞口明挖相对于平路的代价倍率
     */
    public record Costs(double roadPerBlock,
                        double softGradePenalty,
                        double hardGradePenalty,
                        double softGradeLimit,
                        double hardGradeLimit,
                        double tunnelBlockFactor,
                        double portalBlockFactor) {

        /** 缺省权重沿用道路常量，洞身和洞口工程倍率由本类提供。 */
        public static Costs defaults() {
            double step = RoadConstants.DEFAULT_PATH_GRID_STEP;
            return new Costs(RoadConstants.DEFAULT_ORTHO_STEP_COST / step,
                    RoadConstants.DEFAULT_SOFT_GRADE_PENALTY,
                    RoadConstants.DEFAULT_HARD_GRADE_PENALTY,
                    RoadConstants.DEFAULT_SOFT_GRADE_LIMIT,
                    RoadConstants.DEFAULT_HARD_GRADE_LIMIT,
                    TUNNEL_BLOCK_COST_FACTOR,
                    PORTAL_BLOCK_COST_FACTOR);
        }
    }

    /** 一个候选段（{@code [start, end]} 含端点，单位=站）。 */
    public record Candidate(int start,
                            int end,
                            int stations,
                            int promP50,
                            int promMax,
                            int overburdenMax,
                            int portalLen,
                            boolean elected,
                            Why why,
                            double tunnelCost,
                            double switchbackCost,
                            double climbCost,
                            Choice chosen) {

        /** 生成隧道候选的诊断日志正文。 */
        public String logLine() {
            return "[TUNNEL-CANDIDATE] seg=" + start + "-" + end
                    + " stations=" + stations
                    + " promP50=" + promP50
                    + " promMax=" + promMax
                    + " overburdenMax=" + overburdenMax
                    + " portalLen=" + portalLen
                    + " elected=" + (elected ? "yes" : "no")
                    + " why=" + why.logValue();
        }

        /** 记录三种方案的估算代价及最低代价方案，供选址后复核。 */
        public String routeChoiceLine() {
            return "[ROUTE-CHOICE] connector=" + start + "-" + end
                    + " switchbackCost=" + fmt(switchbackCost)
                    + " tunnelCost=" + fmt(tunnelCost)
                    + " climbCost=" + fmt(climbCost)
                    + " chosen=" + chosen.logValue();
        }

        private static String fmt(double value) {
            return String.format(java.util.Locale.ROOT, "%.2f", value);
        }
    }

    private TunnelEnvelopeCriterion() {
    }

    /** 默认参数下的下包络。 */
    public static int[] lowerEnvelope(int[] terrain) {
        return lowerEnvelope(terrain, ENVELOPE_HALF_WINDOW_STATIONS, ENVELOPE_QUANTILE);
    }

    /** 在截断到路线范围内的滑动窗口取低分位地形高度，作为当地山脚基准。 */
    public static int[] lowerEnvelope(int[] terrain, int halfWindow, double quantile) {
        int n = terrain == null ? 0 : terrain.length;
        int[] envelope = new int[n];
        if (n == 0) {
            return envelope;
        }
        int window = Math.max(1, halfWindow);
        double q = Math.max(0.0D, Math.min(1.0D, quantile));
        int[] scratch = new int[n];
        for (int i = 0; i < n; i++) {
            int lo = Math.max(0, i - window);
            int hi = Math.min(n - 1, i + window);
            int count = 0;
            for (int j = lo; j <= hi; j++) {
                scratch[count++] = terrain[j];
            }
            Arrays.sort(scratch, 0, count);
            int index = (int) Math.floor(q * (count - 1));
            if (index < 0) index = 0;
            if (index >= count) index = count - 1;
            envelope[i] = scratch[index];
        }
        return envelope;
    }

    /** 默认参数下的突起度：{@code max(0, terrain − envelope)}。 */
    public static int[] prominence(int[] terrain) {
        return prominence(terrain, ENVELOPE_HALF_WINDOW_STATIONS, ENVELOPE_QUANTILE);
    }

    /** 地形超出下包络的高度，低于下包络时取零。 */
    public static int[] prominence(int[] terrain, int halfWindow, double quantile) {
        int[] envelope = lowerEnvelope(terrain, halfWindow, quantile);
        int[] prominence = new int[envelope.length];
        for (int i = 0; i < envelope.length; i++) {
            prominence[i] = Math.max(0, terrain[i] - envelope[i]);
        }
        return prominence;
    }

    /** 按起止站对追加候选段。长山体分段间留出地表窗口，尾部太短时并入最后一段。 */
    private static int[] emitBoundedRun(int[] out, int[] sizeRef, int from, int to) {
        int size = sizeRef[0];
        int cursor = from;
        // 余量须超过地表窗口和最小洞身之和，避免切出无法独立成洞的短尾段。
        int worthSplitting = MAX_TUNNEL_RUN_STATIONS + TUNNEL_WINDOW_STATIONS + MIN_SEALED_CORE_STATIONS;
        while (to - cursor + 1 > worthSplitting) {
            out = ensureCapacity(out, size + 2);
            out[size++] = cursor;
            out[size++] = cursor + MAX_TUNNEL_RUN_STATIONS - 1;
            cursor += MAX_TUNNEL_RUN_STATIONS + TUNNEL_WINDOW_STATIONS;
        }
        if (cursor <= to) {
            out = ensureCapacity(out, size + 2);
            out[size++] = cursor;
            out[size++] = to;
        }
        sizeRef[0] = size;
        return out;
    }

    public static int[] runs(int[] prominence, int seedProminence) {
        if (prominence == null || prominence.length == 0) {
            return new int[0];
        }
        int seed = Math.max(1, seedProminence);
        int[] out = new int[8];
        int size = 0;
        int start = -1;
        for (int i = 0; i < prominence.length; i++) {
            boolean inRun = prominence[i] >= seed;
            if (inRun && start < 0) start = i;
            boolean closes = !inRun && start >= 0;
            boolean lastOpen = i == prominence.length - 1 && inRun && start >= 0;
            if (!closes && !lastOpen) continue;
            int end = closes ? i - 1 : i;
            int segmentStart = start;
            for (int j = start + 1; j < end; j++) {
                if (prominence[j] < prominence[j - 1] && prominence[j] < prominence[j + 1]) {
                    int[] sizeRef = new int[]{size};
                    out = emitBoundedRun(out, sizeRef, segmentStart, j);
                    size = sizeRef[0];
                    segmentStart = j + 1;
                }
            }
            int[] sizeRef = new int[]{size};
            out = emitBoundedRun(out, sizeRef, segmentStart, end);
            size = sizeRef[0];
            start = -1;
        }
        return Arrays.copyOf(out, size);
    }

    /** 满足追加一对起止站号的容量，扩容时至少翻倍。 */
    private static int[] ensureCapacity(int[] array, int needed) {
        return needed <= array.length ? array : Arrays.copyOf(array, Math.max(needed, array.length * 2));
    }

    /** 默认参数下评估一个突起段。 */
    public static Candidate evaluate(int[] terrain, int[] prominence, int start, int end) {
        return evaluate(terrain, prominence, start, end, Params.defaults(), Costs.defaults());
    }

    /** 以等距站评估突起段，起止站均包含在内。无有效输入区间时返回空引用。 */
    public static Candidate evaluate(int[] terrain,
                                     int[] prominence,
                                     int start,
                                     int end,
                                     Params params,
                                     Costs costs) {
        return evaluate(terrain, prominence, start, end, params, costs, null);
    }

    /** 按累计水平里程评估引道和工程长度，等距输入可省略里程并使用参数中的站距。 */
    public static Candidate evaluate(int[] terrain, int[] prominence, int start, int end,
                                     Params params, Costs costs, double[] distance) {
        if (terrain == null || prominence == null) {
            return null;
        }
        int n = Math.min(terrain.length, prominence.length);
        if (n == 0) {
            return null;
        }
        Params p = params == null ? Params.defaults() : params;
        Costs c = costs == null ? Costs.defaults() : costs;
        int from = Math.max(0, Math.min(start, end));
        int to = Math.min(n - 1, Math.max(start, end));
        if (from > to) {
            return null;
        }
        int stations = to - from + 1;

        int[] sorted = new int[stations];
        System.arraycopy(prominence, from, sorted, 0, stations);
        Arrays.sort(sorted);
        int promMax = sorted[stations - 1];
        int promP50 = sorted[stations / 2];
        int overburdenMax = promMax - p.targetBurialBlocks();

        // 用最大突起度首末站的中点代表峰顶，避免平台的一端缩短估算坡长。
        int peakFirst = from;
        int peakLast = from;
        for (int i = from; i <= to; i++) {
            if (prominence[i] > prominence[peakFirst]) {
                peakFirst = i;
                peakLast = i;
            } else if (prominence[i] == prominence[peakFirst]) {
                peakLast = i;
            }
        }
        int peak = (peakFirst + peakLast) / 2;
        // 分别统计两端未达目标埋深的连续站，日志中的洞口长度取较大一侧的站数。
        int openLeft = 0;
        while (from + openLeft <= to && prominence[from + openLeft] < p.targetBurialBlocks()) openLeft++;
        int openRight = 0;
        while (to - openRight >= from && prominence[to - openRight] < p.targetBurialBlocks()) openRight++;
        int portalLen = Math.max(openLeft, openRight);

        // 取较短一侧的水平里程。该侧也能按软坡限爬升时，两侧都足以布置地表引道。
        double leftFlank = runLength(distance, from, peak, p.stationSpacingBlocks());
        double rightFlank = runLength(distance, peak, to, p.stationSpacingBlocks());
        double flankBlocks = Math.min(leftFlank, rightFlank);

        boolean elected;
        Why why;
        if (promP50 < p.minProminenceBlocks()) {
            elected = false;
            why = Why.NO_PROMINENCE;
        } else if (overburdenMax < p.minOverburdenMarginBlocks()) {
            elected = false;
            why = Why.OVERBURDEN_LOW;
        } else if (promMax <= p.portalMaxGrade() * flankBlocks
                || stations - openLeft - openRight < MIN_SEALED_CORE_STATIONS) {
            // 可沿地表爬升，或扣除两端明挖站后剩余空间不足。
            elected = false;
            why = Why.PORTAL_TOO_LONG;
        } else {
            elected = true;
            why = Why.ELECTED;
        }

        // 以下只比较工程代价并更新诊断原因，保留几何判据的入选结果。
        double lengthBlocks = runLength(distance, from, to, p.stationSpacingBlocks());
        double openBlocks = Math.min(lengthBlocks,
                runLength(distance, from, Math.min(to, from + openLeft), p.stationSpacingBlocks())
                + runLength(distance, Math.max(from, to - openRight), to, p.stationSpacingBlocks()));
        double sealedBlocks = Math.max(0.0D, lengthBlocks - openBlocks);
        double tunnelCost = sealedBlocks * c.tunnelBlockFactor() * c.roadPerBlock()
                + openBlocks * c.portalBlockFactor() * c.roadPerBlock();
        double switchbackBlocks = lengthBlocks + (2.0D * promMax) / Math.max(1.0E-6D, c.softGradeLimit());
        double switchbackCost = switchbackBlocks * c.roadPerBlock();
        // 用较短坡面的实际水平长度作为一个等效区间，避免把下坡里程计入上坡额度。
        double climbCost = lengthBlocks * c.roadPerBlock() + climbPenalty(promMax, 1, flankBlocks, c);

        Choice chosen;
        if (tunnelCost <= switchbackCost && tunnelCost <= climbCost) {
            chosen = Choice.TUNNEL;
        } else if (switchbackCost <= climbCost) {
            chosen = Choice.SWITCHBACK;
        } else {
            chosen = Choice.CLIMB;
        }
        if (elected && chosen != Choice.TUNNEL) {
            why = Why.COST_LOSES_TO_DETOUR;
        }
        return new Candidate(from, to, stations, promP50, promMax, overburdenMax, portalLen,
                elected, why, tunnelCost, switchbackCost, climbCost, chosen);
    }

    private static double runLength(double[] distance, int from, int to, double spacing) {
        return distance == null ? (to - from) * spacing : distance[to] - distance[from];
    }

    /**
     * 将总突起度均摊到指定数量的等距区间。每区间的允许升高为坡度乘水平距离，
     * 超过软限与硬限的高度分别乘对应单价，再累加全部区间。
     *
     * @param riseStations 爬升区间数。按实际里程评估时传一，站距参数取完整短坡长度。
     */
    public static double climbPenalty(int promMax, int riseStations, double stationSpacingBlocks, Costs c) {
        if (riseStations <= 0 || promMax <= 0) {
            return 0.0D;
        }
        double risePerStation = promMax / (double) riseStations;
        double overSoft = Math.max(0.0D, risePerStation - c.softGradeLimit() * stationSpacingBlocks);
        double overHard = Math.max(0.0D, risePerStation - c.hardGradeLimit() * stationSpacingBlocks);
        double perStation = c.softGradePenalty() * overSoft + c.hardGradePenalty() * overHard;
        return perStation * riseStations;
    }
}
