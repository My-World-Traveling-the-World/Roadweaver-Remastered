/* 文件职责：按开关比较现行剖面与实验DP的指标，记录可行性、成本及模式统计。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 现行剖面与实验DP的诊断比较，输入数组由调用方持有。
 * 系统属性roadweaver.profileAb决定本次调用是否执行观测，统计按当前进程累计。
 * 剖面观测使用给定挖填和坡限，模式观测另用固定实验成本及一阶坡限。
 * 普通观测失败记入失败数，取消与致命错误继续交回道路生成任务。
 */
public final class ProfileAbObserver {

    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver");
    private static final String PROPERTY = "roadweaver.profileAb";

    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final AtomicInteger INFEASIBLE = new AtomicInteger();
    private static final AtomicInteger FAILED = new AtomicInteger();

    // ── 聚合统计：让一次游戏会话就能给出结论，而不是让人去数散日志 ──
    private static final AtomicInteger DP_WINS = new AtomicInteger();
    private static final AtomicInteger LEGACY_WINS = new AtomicInteger();
    private static final AtomicInteger TIES = new AtomicInteger();
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> WORST =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** 只留最差的 8 条，便于回查「新解在哪类路上输」。 */
    private static final int WORST_KEEP = 8;

    private ProfileAbObserver() {
    }

    /** 是否启用（每次读系统属性，便于运行期开关；代价可忽略）。 */
    public static boolean enabled() {
        String v = System.getProperty(PROPERTY, "off");
        return "on".equalsIgnoreCase(v) || "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    /**
     * 观察一条路。
     *
     * @param legacyProfile 旧版算出来的剖面（本方法绝不修改它）
     * @param terrainY      每站地面高度
     * @param crossing      每站是否位于桥/跨水上
     * @param maxCut        DP 试验窗口：允许挖多深
     * @param maxFill       DP 试验窗口：允许填多高
     * @param maxStep       DP 试验约束：相邻站最大落差
     * @param tag           标识（连接端点），便于回查是哪条路
     */
    public static void observe(int[] legacyProfile, int[] terrainY, boolean[] crossing,
                               int maxCut, int maxFill, int maxStep, String tag) {
        observe(legacyProfile, terrainY, crossing, maxCut, maxFill, maxStep, -1, tag);
    }

    /**
     * 观察一条路（带二阶坡度约束）。
     *
     * @param maxStepPerTwo 「任意相隔两站的高度差上限」= 配置
     *                      {@code maxSlopeStepPerTwoSegments} 的原始值；
     *                      {@code < 0} 表示用一阶模型。
     *                      <p><b>★ 必须传原值</b>：折半近似会让 DP 拿到两倍坡度，
     *                      于是它靠「更陡」换「更少土方」，对比失去意义。</p>
     */
    public static void observe(int[] legacyProfile, int[] terrainY, boolean[] crossing,
                               int maxCut, int maxFill, int maxStep, int maxStepPerTwo, String tag) {
        observe(legacyProfile, terrainY, crossing, maxCut, maxFill, maxStep, maxStepPerTwo, tag,
                ProfileDpSource.Constraints.none());
    }

    public static void observe(int[] legacyProfile, int[] terrainY, boolean[] crossing,
            int maxCut, int maxFill, int maxStep, int maxStepPerTwo, String tag,
            ProfileDpSource.Constraints constraints) {
        if (!enabled()) return;
        if (legacyProfile == null || terrainY == null || legacyProfile.length != terrainY.length) return;
        try {
            Optional<int[]> dp = ProfileDpSource.solve(terrainY, crossing, maxCut, maxFill,
                    maxStep, maxStepPerTwo, constraints);
            int call = CALLS.incrementAndGet();
            if (dp.isEmpty()) {
                int bad = INFEASIBLE.incrementAndGet();
                if (bad <= 3 || bad % 32 == 0) {
                    LOGGER.info("[PROFILE-AB] infeasible stations={} window=-{}/+{} maxStep={} tag={} (累计不可行 {} 条)",
                            legacyProfile.length, maxCut, maxFill, maxStep, tag, bad);
                }
                return;
            }
            ProfileMetrics a = ProfileMetrics.of(legacyProfile, terrainY, crossing);
            ProfileMetrics b = ProfileMetrics.of(dp.get(), terrainY, crossing);
            int dpBetter = b.betterCount(a);
            int legacyBetter = a.betterCount(b);
            if (dpBetter > legacyBetter) {
                DP_WINS.incrementAndGet();
            } else if (legacyBetter > dpBetter) {
                LEGACY_WINS.incrementAndGet();
                if (WORST.size() < WORST_KEEP) {
                    WORST.add(tag + " legacy[" + a.line() + "] dp[" + b.line() + "]");
                }
            } else {
                TIES.incrementAndGet();
            }
            if (call <= 8 || call % 16 == 0) {
                LOGGER.info("【新旧纵断面诊断对照】 " + "[PROFILE-AB] #{} stations={} tag={} legacy[{}] dp[{}] {}",
                        call, legacyProfile.length, tag, a.line(), b.line(), a.versus(b));
            }
            if (call % 32 == 0) {
                LOGGER.info("【新旧纵断面对照汇总】 " + "[PROFILE-AB-SUMMARY] {}", summarize());
            }
        } catch (Throwable t) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(t);
            // 普通观测失败只影响统计，任务取消与致命错误继续向上传播。
            int bad = FAILED.incrementAndGet();
            if (bad <= 3) {
                LOGGER.warn("[PROFILE-AB] 观察失败（已忽略，不影响主流程）：{}", t.toString());
            }
        }
    }

    // ── S4：模式联合求解的 AB 观察 ─────────────────────────────

    /** 模式 AB 实验参数。单价是实验值，不是生产值 —— 见各字段注释。 */
    private static final ModeDpSolver.Settings MODE_AB_SETTINGS = new ModeDpSolver.Settings(
            24, 12, 16, 48, 6,
            // 桥每站 / 隧道每站 / 桥台 / 洞口：取「桥明显比隧道便宜」的真实直觉。
            5.0, 14.0, 3.0, 6.0,
            CostModel.Settings.defaults());

    private static final AtomicInteger MODE_CALLS = new AtomicInteger();
    private static final AtomicInteger MODE_INFEASIBLE = new AtomicInteger();
    private static final AtomicInteger MODE_FAILED = new AtomicInteger();

    /**
     * 以固定实验成本、一阶坡限和独立禁地面掩码比较桥隧站数，失败不回写正式剖面。
     * @param groundBanned 来自GroundBanSources的独立物理约束
     * @param legacyTunnel 现行隧道站，仅作统计展示
     */
    public static void observeModes(int[] legacyProfile, int[] terrainY, boolean[] groundBanned,
                                    boolean[] legacyTunnel, int maxStep, String tag) {
        if (!enabled()) return;
        if (terrainY == null || legacyProfile == null || legacyProfile.length != terrainY.length) return;
        try {
            java.util.Optional<ModeDpSolver.Solution> dp =
                    ModeDpSolver.solve(terrainY, Math.max(1, maxStep), MODE_AB_SETTINGS, groundBanned);
            int call = MODE_CALLS.incrementAndGet();
            if (dp.isEmpty()) {
                int bad = MODE_INFEASIBLE.incrementAndGet();
                if (bad <= 3 || bad % 32 == 0) {
                    LOGGER.info("[PROFILE-AB-MODE] infeasible stations={} tag={} (累计 {} 条)",
                            terrainY.length, tag, bad);
                }
                return;
            }
            ModeDpSolver.Solution s = dp.get();
            int legacyBridge = 0;
            int legacyTunnelCount = 0;
            for (int i = 0; i < legacyTunnel.length; i++) {
                if (legacyTunnel[i]) legacyTunnelCount++;
            }
            for (int i = 0; i < groundBanned.length; i++) {
                if (groundBanned[i]) legacyBridge++;
            }
            if (call <= 8 || call % 16 == 0) {
                LOGGER.info("[PROFILE-AB-MODE] #{} stations={} tag={} "
                                + "legacy[bannedGround={} tunnel={}] dp[bridge={}({}座) tunnel={}({}条) cost={}]",
                        call, terrainY.length, tag,
                        legacyBridge, legacyTunnelCount,
                        s.stationCount(ModeDpSolver.Mode.BRIDGE), s.runCount(ModeDpSolver.Mode.BRIDGE),
                        s.stationCount(ModeDpSolver.Mode.TUNNEL), s.runCount(ModeDpSolver.Mode.TUNNEL),
                        String.format("%.1f", s.totalCost()));
            }
        } catch (Throwable t) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(t);
            int bad = MODE_FAILED.incrementAndGet();
            if (bad <= 3) {
                LOGGER.warn("[PROFILE-AB-MODE] 观察失败（已忽略，不影响主流程）：{}", t.toString());
            }
        }
    }

    /** 模式观察的累计次数（诊断/测试用）。 */
    public static int modeCalls() {
        return MODE_CALLS.get();
    }

    /**
     * 会话总结：一句话说清「谁更好、好多少、新解输在哪类路」。
     *
     * <h2>为什么需要它</h2>
     * <p>散日志适合逐条排查，但回答不了「该不该切默认」这个决策问题。
     * 一次游戏会话跑完后，只要看这一行：dpWin 明显多于 legacyWin ⇒ 可以切；
     * legacyWin 更多 ⇒ 先看 {@link #worstCases()} 里输在哪。</p>
     */
    public static String summarize() {
        int dp = DP_WINS.get();
        int legacy = LEGACY_WINS.get();
        int tie = TIES.get();
        int total = dp + legacy + tie;
        String verdict = total == 0 ? "尚无数据"
                : dp > legacy ? "新解占优，可考虑切默认"
                : legacy > dp ? "旧解占优，先看 worstCases"
                : "旗鼓相当";
        return "总计=" + total + " dpWin=" + dp + " legacyWin=" + legacy + " tie=" + tie
                + " 不可行=" + INFEASIBLE.get() + " 失败=" + FAILED.get()
                + " → " + verdict;
    }

    /** 新解输得最明显的若干条（最多 8 条），用于回查原因。 */
    public static String worstCases() {
        if (WORST.isEmpty()) return "(无)";
        return String.join("\n  ", WORST);
    }

    /** 清空统计（测试用）。 */
    public static void resetStats() {
        CALLS.set(0);
        INFEASIBLE.set(0);
        FAILED.set(0);
        DP_WINS.set(0);
        LEGACY_WINS.set(0);
        TIES.set(0);
        WORST.clear();
        MODE_CALLS.set(0);
        MODE_INFEASIBLE.set(0);
        MODE_FAILED.set(0);
    }

    /** 累计调用次数（诊断/测试用）。 */
    public static int calls() {
        return CALLS.get();
    }
}
