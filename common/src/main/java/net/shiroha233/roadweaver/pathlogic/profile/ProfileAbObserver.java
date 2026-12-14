/* 文件职责：按开关比较现行剖面与实验DP的指标，记录可行性、成本及模式统计。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import net.shiroha233.roadweaver.util.TaskFailures;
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

    // 当前进程内两种剖面的累计对照统计。
    private static final AtomicInteger DP_WINS = new AtomicInteger();
    private static final AtomicInteger LEGACY_WINS = new AtomicInteger();
    private static final AtomicInteger TIES = new AtomicInteger();
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> WORST =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** 接纳诊断样本前检查的数量阈值，样本按入队顺序保存。 */
    private static final int WORST_KEEP = 8;

    private ProfileAbObserver() {
    }

    /** 每次读取系统属性，支持运行期间切换观测开关。 */
    public static boolean enabled() {
        String v = System.getProperty(PROPERTY, "off");
        return "on".equalsIgnoreCase(v) || "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    /**
     * 观察一条路。
     *
     * @param legacyProfile 调用方给出的现行剖面，观测过程只读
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
     * @param maxStepPerTwo 任意相隔两站的高度差上限，直接传本轮配置值，负值表示使用一阶模型
     */
    public static void observe(int[] legacyProfile, int[] terrainY, boolean[] crossing,
                               int maxCut, int maxFill, int maxStep, int maxStepPerTwo, String tag) {
        observe(legacyProfile, terrainY, crossing, maxCut, maxFill, maxStep, maxStepPerTwo, tag,
                ProfileDpSource.Constraints.none());
    }

    /** 使用调用方给出的挖填、坡限和物理约束对照剖面，取消与致命错误继续传播。 */
    public static void observe(int[] legacyProfile, int[] terrainY, boolean[] crossing,
            int maxCut, int maxFill, int maxStep, int maxStepPerTwo, String tag,
            ProfileDpSource.Constraints constraints) {
        observeWithSolver(legacyProfile, terrainY, crossing, maxCut, maxFill, maxStep, tag,
                () -> ProfileDpSource.solve(terrainY, crossing, maxCut, maxFill, maxStep, maxStepPerTwo, constraints));
    }

    /**
     * 正式调用传入同一施工窗口下的求解动作，只有开启观测时才执行。
     * 跨越掩码用于两臂的台阶统计，长桥弦线及洞身约束由求解动作持有。
     */
    public static void observeWithSolver(int[] legacyProfile, int[] terrainY, boolean[] crossing,
            int maxCut, int maxFill, int maxStep, String tag, Supplier<Optional<int[]>> solve) {
        if (!enabled()) return;
        if (legacyProfile == null || terrainY == null || legacyProfile.length != terrainY.length) return;
        try {
            TaskFailures.throwIfInterrupted();
            Optional<int[]> dp = solve.get();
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
            TaskFailures.rethrowIfCancelledOrFatal(t);
            // 普通观测失败只影响统计，任务取消与致命错误继续向上传播。
            int bad = FAILED.incrementAndGet();
            if (bad <= 3) {
                LOGGER.warn("[PROFILE-AB] 观察失败（已忽略，不影响主流程）：{}", t.toString());
            }
        }
    }

    /** 模式对照采用的固定实验成本与高度窗口。 */
    private static final ModeDpSolver.Settings MODE_AB_SETTINGS = new ModeDpSolver.Settings(
            24, 12, 16, 48, 6,
            // 依次为桥梁单站、隧道单站、桥台和洞口成本。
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
            TaskFailures.rethrowIfCancelledOrFatal(t);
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

    /** 汇总当前进程内双方占优、持平、不可行及观测失败的次数。 */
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

    /** 输出已收集的现行剖面占优样本，顺序与入队次序一致。 */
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
