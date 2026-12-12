/* 文件职责：适配桥隧DP观测与可选跨度回写，分别管理两个独立开关。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 桥隧模式求解共用水域、结构与既有道路的禁地面掩码。观测和跨度回写可分别启用。
 * <p>观测比较两套桥隧判定，日志中的快照标识只表示当前线程绑定了快照对象。
 * 模式求解使用相邻站坡限，生产纵断面另有隔站约束，最终施工条件由后续阶段检查。</p>
 */
public final class ModeDpBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final String PROPERTY = "roadweaver.modeDp";

    /** 进程内缓存；{@code null} = 还没解析过。 */
    private static volatile Mode CURRENT = null;

    /** 观测开关。 */
    public enum Mode {
        /** 关闭观测，已启用的回写仍会求解。 */
        OFF,
        /** 启用桥隧模式对照日志。 */
        AB,
        /** 与AB一样启用观测；跨度回写由独立开关决定。 */
        ON
    }

    private ModeDpBridge() {
    }

    /** 读开关。默认关闭额外对照求解，显式 ab/on 才启用。 */
    public static Mode mode() {
        Mode cached = CURRENT;
        if (cached != null) return cached;
        String raw = System.getProperty(PROPERTY, "");
        Mode parsed;
        if ("on".equalsIgnoreCase(raw)) {
            parsed = Mode.ON;
        } else if ("ab".equalsIgnoreCase(raw)) {
            parsed = Mode.AB;
        } else {
            parsed = Mode.OFF;
        }
        CURRENT = parsed;
        return parsed;
    }

    /** 测试时清理两个开关的缓存、当前线程暂存结果及累计计数。 */
    public static void resetForTest() {
        CURRENT = null;
        WRITEBACK_ON = null;
        STASH.remove();
        STASH_SOLVED.set(0);
        STASH_CONSUMED.set(0);
        STASH_MISSED.set(0);
        WRITEBACK_APPLIED.set(0);
    }

    // 回写结果由当前线程持有。生成入口先清理，消费时移除，避免跨道路复用旧结果。

    /** 系统属性为 on 或 true 时启用回写，默认关闭。 */
    private static final String PROPERTY_WRITEBACK = "roadweaver.spanWriteback";
    private static volatile Boolean WRITEBACK_ON = null;

    /** 回写开关独立于观测，启用后可为当前线程暂存桥隧模式。 */
    public static boolean writebackEnabled() {
        Boolean cached = WRITEBACK_ON;
        if (cached != null) return cached;
        boolean on = "on".equalsIgnoreCase(System.getProperty(PROPERTY_WRITEBACK, ""))
                || "true".equalsIgnoreCase(System.getProperty(PROPERTY_WRITEBACK, ""));
        WRITEBACK_ON = on;
        return on;
    }

    /** 本轮桥隧模式及站序。观测按中心点列表和地形数组的引用身份判断是否复用。 */
    public record Stash(ModeDpSolver.Solution solution,
                        List<BlockPos> centers,
                        int stations,
                        int[] terrainY) {
    }

    private static final ThreadLocal<Stash> STASH = new ThreadLocal<>();
    private static final java.util.concurrent.atomic.AtomicInteger STASH_SOLVED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger STASH_CONSUMED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger STASH_MISSED =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger WRITEBACK_APPLIED =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 为回写求解并暂存本轮可行解，同一输入的观测可直接读取该解。 */
    public static void solveAndStash(int[] terrainY,
                                     GroundBanSources.Result bans,
                                     SurfaceGradeLimits gradeLimits,
                                     RoadGenerationConfig cfg,
                                     List<BlockPos> centers) {
        if (!writebackEnabled()) return;
        // 同一路线改线后可能再次求坡。先移除上轮结果，防止空输入、无解或异常时回写旧跨度。
        STASH.remove();
        if (terrainY == null || terrainY.length == 0 || centers == null) return;
        try {
            int n = terrainY.length;
            boolean[] groundBanned = bans == null ? new boolean[n] : bans.banned();
            var solved = ModeDpSolver.solve(terrainY, slopeStepPerStation(cfg), settingsFor(gradeLimits), groundBanned);
            if (solved.isEmpty()) {
                return;
            }
            STASH.set(new Stash(solved.get(), centers, n, terrainY));
            STASH_SOLVED.incrementAndGet();
        } catch (Throwable t) {
                net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(t);
            // 取消、中断和致命错误已向上传播，普通求解失败保留原有跨度。
            LOGGER.warn("[SPAN-WB] solve failed (不影响生产，按旧判定走): {}", t.toString());
        }
    }

    /** 开场清理：防止上一条路的快照残留到这一条。 */
    public static void clearStash() {
        if (!writebackEnabled()) return;
        STASH.remove();
    }

    /** 取出并移除本线程的暂存结果。启用回写时，每份结果只消费一次，未命中另计。 */
    public static Stash consumeStash() {
        if (!writebackEnabled()) return null;
        Stash s = STASH.get();
        STASH.remove();
        if (s == null) {
            STASH_MISSED.incrementAndGet();
            return null;
        }
        STASH_CONSUMED.incrementAndGet();
        return s;
    }

    /** 消费端合并完桥隧模式后增加一次计数。 */
    public static void noteWritebackApplied() {
        WRITEBACK_APPLIED.incrementAndGet();
    }

    /** 将隔站高差预算除以二并向上取整，作为模式求解的相邻站近似上限。 */
    static int slopeStepPerStation(RoadGenerationConfig cfg) {
        // 求解器以非负相邻高差表示约束，关闭坡限时覆盖完整合法高度域。
        if (cfg != null && !cfg.slopeLimitEnabled()) return Integer.MAX_VALUE / 4;
        int perTwo = Math.max(1, cfg == null ? 2 : cfg.maxSlopeStepPerTwoSegments());
        return Math.max(1, (perTwo + 1) / 2);
    }

    /** 回写健康度快照，供日志与测试读取。 */
    public static String writebackStats() {
        return "enabled=" + writebackEnabled()
                + " solved=" + STASH_SOLVED.get()
                + " consumed=" + STASH_CONSUMED.get()
                + " missed=" + STASH_MISSED.get()
                + " applied=" + WRITEBACK_APPLIED.get();
    }

    /**
     * 观测模式解与原跨度的差异。原跨水站掩码仅用于统计，禁地面约束取自独立的物理探针。
     * 观测复用暂存结果时保留该结果，供后续回写消费。
     */
    public static void observe(int[] terrainY,
                               GroundBanSources.Result bans,
                               boolean[] isCrossing,
                               SurfaceGradeLimits gradeLimits,
                               RoadGenerationConfig cfg,
                               List<BlockPos> centers,
                               List<RoadSpan> legacySpans,
                               String tag) {
        if (mode() == Mode.OFF) return;
        if (terrainY == null || terrainY.length == 0) return;
        try {
            int n = terrainY.length;

            // 探针缺失时使用全可通行的地面掩码，日志中相应的禁行站数为零。
            boolean[] groundBanned = bans == null ? new boolean[n] : bans.banned();
            int banned = bans == null ? 0 : bans.bannedStations();
            int legacyCrossing = 0;
            if (isCrossing != null) {
                for (int i = 0; i < Math.min(n, isCrossing.length); i++) {
                    if (isCrossing[i]) legacyCrossing++;
                }
            }

            int perTwo = Math.max(1, cfg == null ? 2 : cfg.maxSlopeStepPerTwoSegments());
            // 日志保留配置中的隔站预算，求解时还要应用坡限开关。
            int maxStep = slopeStepPerStation(cfg);

            // 重算可能保留站数但改变站位或地形，复用需同时匹配两份输入的引用。
            Stash shared = STASH.get();
            var solved = (shared != null && shared.solution() != null
                    && shared.stations() == n && shared.centers() == centers
                    && shared.terrainY() == terrainY)
                    ? java.util.Optional.of(shared.solution())
                    : ModeDpSolver.solve(terrainY, maxStep, settingsFor(gradeLimits), groundBanned);
            if (solved.isEmpty()) {
                LOGGER.info("【桥隧模式DP无可行解的对照证据】 " + "[SPAN-AB] tag={} dp=infeasible stations={} banned={}"
                                + "(water={} structure={} road={} snapshot={}) legacyCrossing={} legacy={}",
                        tag, n, banned, (bans == null ? 0 : bans.waterStations()), (bans == null ? 0 : bans.structureStations()),
                        (bans == null ? 0 : bans.roadStations()),
                        (bans != null && bans.structureSnapshotAvailable()) ? "ok" : "absent",
                        legacyCrossing, describe(legacySpans));
                return;
            }
            var solution = solved.get();
            List<RoadSpan> dpSpans = spansFrom(solution.modes(), centers, n);

            Counts lg = count(legacySpans, centers);
            Counts dp = count(dpSpans, centers);
            int differingStations = differingStations(solution.modes(), legacySpans, centers, n);

            LOGGER.info("[SPAN-AB] tag={} stations={} banned={}"
                            + "(water={} structure={} road={} snapshot={}) legacyCrossing={} perTwo={} "
                            + "legacy[bridge={}站/{}座 tunnel={}站/{}条] "
                            + "dp[bridge={}站/{}座 tunnel={}站/{}条] "
                            + "差异站={} dpCost={}",
                    tag, n, banned,
                    (bans == null ? 0 : bans.waterStations()), (bans == null ? 0 : bans.structureStations()),
                    (bans == null ? 0 : bans.roadStations()),
                    (bans != null && bans.structureSnapshotAvailable()) ? "ok" : "absent",
                    legacyCrossing, perTwo,
                    lg.bridgeStations, lg.bridgeRuns, lg.tunnelStations, lg.tunnelRuns,
                    dp.bridgeStations, dp.bridgeRuns, dp.tunnelStations, dp.tunnelRuns,
                    differingStations, String.format("%.1f", solution.totalCost()));
        } catch (Throwable t) {
                net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(t);
            // 取消、中断和致命错误已向上传播，普通观测错误只记日志。
            LOGGER.warn("[SPAN-AB] tag={} observation failed (不影响生产): {}", tag, t.toString());
        }
    }

    /** 挖填限额和覆土来自施工窗口，桥高、最大隧深及工程单价沿用模式求解器默认值。 */
    static ModeDpSolver.Settings settingsFor(SurfaceGradeLimits gradeLimits) {
        var base = ModeDpSolver.Settings.defaults();
        if (gradeLimits == null) return base;
        return new ModeDpSolver.Settings(
                Math.max(0, gradeLimits.plainCut()),
                Math.max(0, gradeLimits.plainFill()),
                base.maxBridgeHeight(),
                base.maxTunnelDepth(),
                // 覆土与旧链路同源；但 Settings 要求 maxTunnelDepth ≥ minTunnelCover。
                Math.max(1, Math.min(base.maxTunnelDepth(), gradeLimits.tunnelCoreOverburden())),
                base.bridgePerStation(),
                base.tunnelPerStation(),
                base.abutmentCost(),
                base.portalCost(),
                base.groundCost());
    }

    /** 将连续同模式的桥、隧道站分别合并成跨度，地面与缺失模式会断开连续段。 */
    public static List<RoadSpan> spansFrom(ModeDpSolver.Mode[] modes,
                                           List<BlockPos> centers, int n) {
        List<RoadSpan> out = new ArrayList<>();
        if (modes == null || centers == null) return out;
        int limit = Math.min(n, Math.min(modes.length, centers.size()));
        int i = 0;
        while (i < limit) {
            ModeDpSolver.Mode m = modes[i];
            if (m == null || m == ModeDpSolver.Mode.GROUND) {
                i++;
                continue;
            }
            int start = i;
            while (i < limit && modes[i] == m) i++;
            int end = i - 1;
            BlockPos a = centers.get(start);
            BlockPos b = centers.get(end);
            if (a == null || b == null) continue;
            out.add(new RoadSpan(a, b,
                    m == ModeDpSolver.Mode.BRIDGE ? SpanType.BRIDGE : SpanType.TUNNEL));
        }
        return out;
    }

    /**
     * 有模式结果时只重建普通桥和隧道，保留涵洞、短跨、隧道交汇、借道、锚点及保护缺口。
     * 合并后按起站稳定排序，未找到站号的跨度排在最后。模式数组为空引用时原序复制有效跨度。
     */
    public static List<RoadSpan> mergeByModes(List<RoadSpan> legacySpans,
                                              ModeDpSolver.Mode[] modes,
                                              List<BlockPos> centers, int n) {
        if (modes == null) {
            List<RoadSpan> copy = new ArrayList<>();
            if (legacySpans != null) {
                for (RoadSpan sp : legacySpans) {
                    if (sp != null && sp.type() != null
                            && sp.start() != null && sp.end() != null) {
                        copy.add(sp);
                    }
                }
            }
            return copy;
        }
        List<RoadSpan> out = new ArrayList<>();
        if (legacySpans != null) {
            for (RoadSpan sp : legacySpans) {
                if (sp == null || sp.type() == null || sp.start() == null || sp.end() == null) continue;
                if (isModeSpan(sp.type())) continue;   // 桥隧段交给 DP 重判
                out.add(sp);
            }
        }
        out.addAll(spansFrom(modes, centers, n));
        out.sort(java.util.Comparator.comparingInt(sp -> {
            int idx = indexOf(sp.start(), centers);
            return idx < 0 ? Integer.MAX_VALUE : idx;
        }));
        return out;
    }

    /** 这两种跨度由 DP 负责重判，其余类型一律保留。 */
    private static boolean isModeSpan(SpanType type) {
        return type == SpanType.BRIDGE || type == SpanType.TUNNEL;
    }

    /** 观测统计中短跨归入桥，隧道交汇归入隧道。每段按端点首次匹配的站号分别计数。 */
    private record Counts(int bridgeStations, int bridgeRuns,
                          int tunnelStations, int tunnelRuns) {
    }

    private static Counts count(List<RoadSpan> spans, List<BlockPos> centers) {
        int bStations = 0, bRuns = 0, tStations = 0, tRuns = 0;
        if (spans == null || centers == null) return new Counts(0, 0, 0, 0);
        for (RoadSpan sp : spans) {
            if (sp == null || sp.type() == null || sp.start() == null || sp.end() == null) continue;
            boolean isBridge = sp.type() == SpanType.BRIDGE
                    || sp.type() == SpanType.ROAD_CROSSING;
            boolean isTunnel = sp.type() == SpanType.TUNNEL
                    || sp.type() == SpanType.TUNNEL_JUNCTION;
            if (!isBridge && !isTunnel) continue;
            int span = spanStations(sp, centers);
            if (isBridge) {
                bRuns++;
                bStations += span;
            } else {
                tRuns++;
                tStations += span;
            }
        }
        return new Counts(bStations, bRuns, tStations, tRuns);
    }

    /** 起止坐标在 centers 里的站数（含两端）；任一端找不到则返回 0，宁可少算不乱算。 */
    private static int spanStations(RoadSpan sp, List<BlockPos> centers) {
        int a = indexOf(sp.start(), centers);
        int b = indexOf(sp.end(), centers);
        if (a < 0 || b < 0) return 0;
        return Math.abs(b - a) + 1;
    }

    private static int indexOf(BlockPos p, List<BlockPos> centers) {
        return net.shiroha233.roadweaver.core.model.RoadSpanStationIndex.firstCoordinateMatch(centers, p);
    }

    /** 统计两套判定对离地站覆盖意见不同的总数，两个方向的差异合并计数。 */
    private static int differingStations(ModeDpSolver.Mode[] modes,
                                         List<RoadSpan> legacySpans,
                                         List<BlockPos> centers, int n) {
        if (modes == null || centers == null) return 0;
        int diff = 0;
        int limit = Math.min(n, Math.min(modes.length, centers.size()));
        for (int i = 0; i < limit; i++) {
            boolean dpOffGround = modes[i] != ModeDpSolver.Mode.GROUND;
            boolean legacyCovered = coveredByLegacy(centers.get(i), legacySpans);
            if (dpOffGround != legacyCovered) diff++;
        }
        return diff;
    }

    /** 该站是否落在某个旧跨度的起止之间（按坐标矩形线性扫，观测专用）。 */
    private static boolean coveredByLegacy(BlockPos p, List<RoadSpan> spans) {
        if (p == null || spans == null || spans.isEmpty()) return false;
        for (RoadSpan sp : spans) {
            if (sp == null || sp.type() == null || sp.start() == null || sp.end() == null) continue;
            if (sp.type() != SpanType.BRIDGE && sp.type() != SpanType.ROAD_CROSSING
                    && sp.type() != SpanType.TUNNEL && sp.type() != SpanType.TUNNEL_JUNCTION) {
                continue;
            }
            if (between(p, sp.start(), sp.end())) return true;
        }
        return false;
    }

    /** 以端点平面包围矩形近似旧跨度覆盖范围，弯道与折返可能有偏差。 */
    private static boolean between(BlockPos p, BlockPos a, BlockPos b) {
        int minX = Math.min(a.getX(), b.getX());
        int maxX = Math.max(a.getX(), b.getX());
        int minZ = Math.min(a.getZ(), b.getZ());
        int maxZ = Math.max(a.getZ(), b.getZ());
        return p.getX() >= minX && p.getX() <= maxX && p.getZ() >= minZ && p.getZ() <= maxZ;
    }

    private static String describe(List<RoadSpan> spans) {
        Counts c = count(spans, List.of());
        return "bridge=" + c.bridgeRuns + "座 tunnel=" + c.tunnelRuns + "条";
    }
}
