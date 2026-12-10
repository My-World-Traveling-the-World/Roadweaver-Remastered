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
    /** 达到目标埋深的洞身至少连续三站。 */
    public static final int MIN_SEALED_CORE_STATIONS = 3;
    /** 连续候选的分段阈值，单位为当前输入站数。 */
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
     * 代价权重（与 A* 同量纲：1 格正交平路 = {@code orthoStepCost / step}）。
     *
     * @param roadPerBlock        1 格平路的 A* 代价（默认 1.0/8 = 0.125）
     * @param softGradePenalty    soft 档坡罚单价（格⁻¹）
     * @param hardGradePenalty    hard 档坡罚单价（格⁻¹）
     * @param softGradeLimit      soft 免罚坡度
     * @param hardGradeLimit      hard 免罚坡度
     * @param tunnelBlockFactor   每格洞身 × 平路
     * @param portalBlockFactor   每格明挖 × 平路
     */
    public record Costs(double roadPerBlock,
                        double softGradePenalty,
                        double hardGradePenalty,
                        double softGradeLimit,
                        double hardGradeLimit,
                        double tunnelBlockFactor,
                        double portalBlockFactor) {

        /** 出厂权重：单价取 {@link RoadConstants} 的新标定默认值，倍数取本类的「拍」值。 */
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

        /** {@code [TUNNEL-CANDIDATE]} 的完整一行（不含日志级别/time 前缀）。 */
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

        /** {@code [ROUTE-CHOICE]} 的完整一行（本版只打印，不参与选址）。 */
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

    // ── 纯函数 ─────────────────────────────────────────────────────────────

    /** 默认参数下的下包络。 */
    public static int[] lowerEnvelope(int[] terrain) {
        return lowerEnvelope(terrain, ENVELOPE_HALF_WINDOW_STATIONS, ENVELOPE_QUANTILE);
    }

    /**
     * 沿线地形高度的<b>下包络</b>：{@code envelope[i]} = {@code terrain[i±halfWindow]} 里的
     * {@code quantile} 分位（默认 10%）。窗口在路线两端会被截断（不做环形回绕）——
     * 端点本来也打不了隧道。
     */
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

    /** 突起度：{@code max(0, terrain[i] − envelope[i])}。谷地恒为 0。 */
    public static int[] prominence(int[] terrain, int halfWindow, double quantile) {
        int[] envelope = lowerEnvelope(terrain, halfWindow, quantile);
        int[] prominence = new int[envelope.length];
        for (int i = 0; i < envelope.length; i++) {
            prominence[i] = Math.max(0, terrain[i] - envelope[i]);
        }
        return prominence;
    }

    /**
     * 输出一段 run，必要时按 {@link #MAX_TUNNEL_RUN_STATIONS} 切分并留
     * {@link #TUNNEL_WINDOW_STATIONS} 站天窗。
     *
     * <p>{@code sizeRef[0]} 用来在方法间传递 {@code out} 的写入位置 —— 原地复用同一个
     * int 数组，避免为了一条 8 公里的 run 重新分配整个输出缓冲。</p>
     */
    private static int[] emitBoundedRun(int[] out, int[] sizeRef, int from, int to) {
        int size = sizeRef[0];
        int cursor = from;
        // 只有「切掉一段 + 天窗之后仍留得下最小洞身」才值得切。
        // 否则会为了多出的一两站硬切一刀，反而把队尾那几站吞掉（257 站切成 256 + 丢掉 1）。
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

    /** 容量不够就翻倍（{@code runs()} 里唯一的可变状态）。 */
    private static int[] ensureCapacity(int[] array, int needed) {
        return needed <= array.length ? array : Arrays.copyOf(array, Math.max(needed, array.length * 2));
    }

    /** 默认参数下评估一个突起段。 */
    public static Candidate evaluate(int[] terrain, int[] prominence, int start, int end) {
        return evaluate(terrain, prominence, start, end, Params.defaults(), Costs.defaults());
    }

    /**
     * 评估一个突起段（{@code [start, end]}，含端点）。
     *
     * <p>门的顺序：突起度 → 覆土 → 洞口引道 → 代价标签。前三条决定 {@code elected}，
     * 代价只决定 {@code why} 落到 {@code elected} 还是 {@code cost-loses-to-detour}。</p>
     *
     * @return 候选结果；输入为空或区间非法时返回 {@code null}
     */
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

        // 峰顶：取「最大突起度平台」的中点。整数地形在山顶天然有一段等高平台，
        // 取最左会把坡面站数（flank）压成 1，于是「这条山能不能按允许坡度开上去」永远判错。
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
        // 洞口明挖段（两端各数「突起度还不到埋深」的站）：按实际坡度算，替代固定的 14 站
        int openLeft = 0;
        while (from + openLeft <= to && prominence[from + openLeft] < p.targetBurialBlocks()) openLeft++;
        int openRight = 0;
        while (to - openRight >= from && prominence[to - openRight] < p.targetBurialBlocks()) openRight++;
        int portalLen = Math.max(openLeft, openRight);

        // 山脚到峰顶的实际水平距离决定是否能按允许坡度直接爬过。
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
            // ①山体坡面本身就够长：按允许坡度直接开上去就行，整座山都会变成明挖引道；
            // ②突起度够埋深的连续站不足 3 站：洞身摆不开，挖出来还是明挖。
            elected = false;
            why = Why.PORTAL_TOO_LONG;
        } else {
            elected = true;
            why = Why.ELECTED;
        }

        // ── 代价平衡（只打数，不参与选址）──────────────────────────────
        double lengthBlocks = runLength(distance, from, to, p.stationSpacingBlocks());
        double openBlocks = Math.min(lengthBlocks,
                runLength(distance, from, Math.min(to, from + openLeft), p.stationSpacingBlocks())
                + runLength(distance, Math.max(from, to - openRight), to, p.stationSpacingBlocks()));
        double sealedBlocks = Math.max(0.0D, lengthBlocks - openBlocks);
        double tunnelCost = sealedBlocks * c.tunnelBlockFactor() * c.roadPerBlock()
                + openBlocks * c.portalBlockFactor() * c.roadPerBlock();
        double switchbackBlocks = lengthBlocks + (2.0D * promMax) / Math.max(1.0E-6D, c.softGradeLimit());
        double switchbackCost = switchbackBlocks * c.roadPerBlock();
        // 硬爬：直接沿地表翻过去要付的坡罚。坡度必须按「峰顶到种子边界」这一段算 ——
        // 按整段平均会把下坡也算进分母，12 格高、30 站宽的山平均坡度才 0.06，罚额会被算成 0。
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
     * 直接把山「沿地表硬爬上去」要付的坡罚（A* 单位）。
     *
     * <p>每站抬升 {@code promMax / riseStations}（{@code riseStations} 取坡面站数，即峰顶到种子边界的
     * 最短一侧）。超出软、硬坡度额度的部分分别乘以对应单价，再按坡面站数累计。</p>
     *
     * @param riseStations 爬完 {@code promMax} 实际用了几个站（必须 &gt; 0）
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
