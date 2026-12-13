/* 文件职责：按地形、物理跨度和地形模式生成旧式连续高程剖面。 */

package net.shiroha233.roadweaver.pathlogic.grade;

import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PlanningConfig;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSlopeLimits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;

/** 旧式连续求坡及显式DP模式共用的高程计算入口。 */
public final class RoadGradePlanner {
    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    // 求坡与施工共用 SurfaceGradeLimits 的地表预算，本类保留算法内部使用的常量名。
    static final int MAX_SURFACE_FILL = SurfaceGradeLimits.MAX_SURFACE_FILL;
    static final int MAX_SURFACE_CUT = SurfaceGradeLimits.MAX_SURFACE_CUT;
    static final int TUNNEL_CORE_OVERBURDEN = SurfaceGradeLimits.TUNNEL_CORE_OVERBURDEN;
    static final int TUNNEL_MOUTH_OVERBURDEN = 2;   // 旧式求坡专用的隧道口覆土阈值
    static final int TUNNEL_MIN_RUN = SurfaceGradeLimits.TUNNEL_MIN_RUN;
    /** 普通短地表挖方能承担的山段不改隧道，避免分类与施工挖深口径相冲突。 */
    static final int TUNNEL_SURFACE_CUT_BUDGET = 8;
    /** 山体搜索上下文有界，避免为确认一段山坡扫描全路。 */
    static final int TUNNEL_ANCHOR_SEARCH_STATIONS = 128;
    /** 允许山内端点成为隧道口，避免要求端点必须在露天地表。 */
    static final int ENDPOINT_TUNNEL_ANCHOR_WINDOW = 16;
    /** 长隧道分段锚点的站距。 */
    static final int TUNNEL_CHORD_SEGMENT_STATIONS = 48;

    private RoadGradePlanner() {
    }

    public static int[] constrainProfile(int[] planned, int[] terrain, boolean[] bridge) {
        if (planned == null || terrain == null || planned.length != terrain.length) {
            return planned == null ? new int[0] : planned.clone();
        }
        return constrainProfile(planned, terrain, bridge, SurfaceGradeLimits.capture());
    }

    static int[] constrainProfile(int[] planned, int[] terrain, boolean[] bridge,
                                          SurfaceGradeLimits limits) {
        int[] result = planned.clone();
        boolean[] tunnel = findTunnelCorridors(result, terrain, bridge, limits.tunnelCoreOverburden());
        for (int i = 0; i < result.length; i++) {
            if (isBridge(bridge, i) || tunnel[i]) {
                continue;
            }
            boolean mountain = !isBridge(bridge, i)
                    && terrain[i] - result[i] >= limits.tunnelCoreOverburden();
            int minimum = terrain[i] - limits.cut(mountain);
            int maximum = terrain[i] + limits.fill(mountain);
            result[i] = Math.max(minimum, Math.min(maximum, result[i]));
        }
        return result;
    }

    /** 用局部稳健地面高程抑制单列深沟，避免整段平路被孤立洞拖低。 */
    public static int robustWindowHeight(int[] terrain, int index, int radius) {
        return robustWindowHeight(terrain, index, radius, null);
    }

    /** 同一路线可逐站复用临时窗口。首尾站只排序本次覆盖的区间。 */
    public static int robustWindowHeight(int[] terrain, int index, int radius, int[] scratch) {
        if (terrain == null || terrain.length == 0) return 0;
        int safeIndex = Math.max(0, Math.min(terrain.length - 1, index));
        int safeRadius = Math.max(0, radius);
        int start = Math.max(0, safeIndex - safeRadius);
        int end = safeIndex + Math.min(terrain.length - 1 - safeIndex, safeRadius);
        int length = end - start + 1;
        int[] window = scratch != null && scratch != terrain && scratch.length >= length ? scratch : new int[length];
        System.arraycopy(terrain, start, window, 0, length);
        Arrays.sort(window, 0, length);
        int middle = length / 2;
        return (length & 1) == 0
                ? (int) Math.round((window[middle - 1] + window[middle]) / 2.0D)
                : window[middle];
    }

    /** 按完整路幅样本求稳健支撑高度。 */
    public static int robustFootprintSupport(int[] terrain) {
        if (terrain == null || terrain.length == 0) return 0;
        // 只需最小或次小值，线性扫描保留重复值语义，不为每站复制并排序整个宽度。
        int lowest=Integer.MAX_VALUE,second=Integer.MAX_VALUE;
        for(int value:terrain){
            if(value<=lowest){second=lowest;lowest=value;}
            else if(value<second)second=value;
        }
        return ignoredFootprintColumns(terrain.length)==0?lowest:second;
    }

    static int ignoredFootprintColumns(int width) {
        return width >= 4 ? 1 : 0;
    }

    /** 完整宽度支撑不足时只降普通站；跨越与已定隧道保留，邻站只降不升接坡。 */
    public static int[] constrainProfileToFootprintSupport(int[] planned,
                                                            int[] footprintSupport,
                                                            boolean[] protectedMask,
                                                            int maxStepPerTwoSegments) {
        if (planned == null || footprintSupport == null || planned.length != footprintSupport.length) {
            return planned == null ? new int[0] : planned.clone();
        }
        return constrainProfileToFootprintSupport(
                planned, footprintSupport, protectedMask, maxStepPerTwoSegments,
                SurfaceGradeLimits.capture(), null);
    }

    static int[] constrainProfileToFootprintSupport(int[] planned,
                                                            int[] footprintSupport,
                                                            boolean[] protectedMask,
                                                            int maxStepPerTwoSegments,
                                                            SurfaceGradeLimits limits, double[] spacing) {
        int[] result = planned.clone();
        for (int i = 0; i < result.length; i++) {
            if (!isBridge(protectedMask, i)) {
                result[i] = Math.min(result[i], footprintSupport[i] + limits.fill(false));
            }
        }
        return maxStepPerTwoSegments > 0
                ? SlopeContinuityEnforcer.enforceContinuousSlopePreferCut(result, protectedMask,
                        maxStepPerTwoSegments, null, spacing)
                : result;
    }

    /** 按施工预算稳定贴地剖面，保留后续局部修复所需偏差。 */
    public static int[] stabilizeSurfaceProfile(int[] planned,
                                                int[] centerTerrain,
                                                int[] footprintSupport,
                                                boolean[] crossing,
                                                boolean slopeEnabled,
                                                int maxStepPerTwoSegments) {
        return stabilizeSurfaceProfile(planned, centerTerrain, footprintSupport, crossing,
                slopeEnabled, maxStepPerTwoSegments, SurfaceGradeLimits.capture(), StationDistances.UNIT);
    }

    /** 显式有效模式由调用方传入，允许单连接AUTO倾向而不改全局配置。 */
    public static int[] stabilizeSurfaceProfile(int[] planned,
                                                int[] centerTerrain,
                                                int[] footprintSupport,
                                                boolean[] crossing,
                                                boolean slopeEnabled,
                                                int maxStepPerTwoSegments,
                                                PlanningConfig.TerrainProfileMode effectiveMode) {
        return stabilizeSurfaceProfile(planned, centerTerrain, footprintSupport, crossing,
                slopeEnabled, maxStepPerTwoSegments, SurfaceGradeLimits.capture(effectiveMode), StationDistances.UNIT);
    }

    /** 长坡窗口与定稿共用水平里程。相邻和隔站台阶另受弧长开关控制。 */
    public static int[] stabilizeSurfaceProfile(int[] planned, int[] centerTerrain, int[] footprintSupport,
                                                boolean[] crossing, RoadGenerationConfig cfg,
                                                PlanningConfig.TerrainProfileMode mode, double[] spacing) {
        return stabilizeSurfaceProfile(planned, centerTerrain, footprintSupport, crossing,
                cfg.slopeLimitEnabled(), cfg.maxSlopeStepPerTwoSegments(), SurfaceGradeLimits.capture(mode),
                new StationDistances(spacing, cfg.slopeByArcLength() ? spacing : null));
    }

    private record StationDistances(double[] window, double[] step) {
        static final StationDistances UNIT = new StationDistances(null, null);
    }

    private static int[] stabilizeSurfaceProfile(int[] planned,
                                                 int[] centerTerrain,
                                                 int[] footprintSupport,
                                                 boolean[] crossing,
                                                 boolean slopeEnabled,
                                                 int maxStepPerTwoSegments,
                                                 SurfaceGradeLimits limits, StationDistances distances) {
        if (planned == null || centerTerrain == null || footprintSupport == null
                || planned.length != centerTerrain.length || planned.length != footprintSupport.length) {
            return planned == null ? new int[0] : planned.clone();
        }
        int[] result = constrainProfile(planned, centerTerrain, crossing, limits);
        for (int pass = 0; pass < 6; pass++) {
            int[] before = result.clone();
            boolean[] tunnel = findTunnelCorridors(result, centerTerrain, crossing,
                    limits.tunnelCoreOverburden());
            boolean[] protectedMask = GradeOptimizer.mergeMasks(crossing, tunnel, result.length);
            result = constrainProfile(result, centerTerrain, protectedMask, limits);
            result = constrainProfileToFootprintSupport(result, footprintSupport, protectedMask,
                    slopeEnabled ? maxStepPerTwoSegments : 0, limits, distances.step());
            if (Arrays.equals(before, result)) break;
        }
        result = smoothProfileWithinBudget(result, centerTerrain, footprintSupport, crossing, limits);
        return applyConfiguredGradeCap(result, crossing, slopeEnabled, distances.window());
    }

    /** 表面平滑后按配置限坡，保护桥面与路口；山体内的自由站仍参与降高，日志统计实际降低站数。 */
    private static int[] applyConfiguredGradeCap(int[] profile, boolean[] crossing, boolean slopeEnabled,
                                                  double[] spacing) {
        int total = profile == null ? 0 : profile.length;
        GradeCap.Mode mode = GradeCap.current();
        int cappedStations = 0;
        int[] result = profile;
        if (total > 0 && slopeEnabled) {
            // 此阶段仅冻结跨越段，山地隧道候选随后依据降高后的剖面重新判定。
            result = enforceGradeCap(profile, crossing, null, spacing, mode);
            for (int i = 0; i < total; i++) {
                if (result[i] < profile[i]) cappedStations++;
            }
        }
        LOGGER.info("【道路纵坡规划诊断】 {}", GradeCap.summary(mode, cappedStations, total));
        return result;
    }

    /**
     * 只降低普通路候选，用真实里程窗口限制连续升降，既有跨越段原样保留。
     *
     * <p>两端原高程先给出整数台阶的起步上界，再由所有长坡边共同传播。
     * 单位施工站的各个窗口共同求解，前段平路不会给后段积攒连续抬高额度。
     * 相邻边仍允许一格台阶，起步上界保留既有按档位开阶的相位。</p>
     *
     * <p>稀疏长边按采样端距离折算，完整边内窗口在补齐单位施工站后约束。</p>
     *
     * <p>固定站始终保留调用方高度。本级候选仅能下切，固定站与坡限互斥时，
     * 后续带完整挖填上下界的施工投影负责填方接坡或报告真实冲突。</p>
     *
     * @param stationSpacing 相邻站真实水平距离，空值按每站一格计算
     */
    public static int[] enforceGradeCap(int[] source,
                                        boolean[] protectedMask,
                                        boolean[] pinnedMask,
                                        double[] stationSpacing,
                                        GradeCap.Mode mode) {
        return enforceGradeCap(source, protectedMask, pinnedMask, stationSpacing, mode, false);
    }

    /** 粗线精采仍不是施工站；长边的相邻高差要随水平距离折算。 */
    private static int[] enforceGradeCap(int[] source, boolean[] protectedMask, boolean[] pinnedMask,
            double[] stationSpacing, GradeCap.Mode mode, boolean sparsePath) {
        if (source == null || source.length == 0) return new int[0];
        int[] result = source.clone();
        int window = GradeCap.riseStations(mode);
        if (window <= 1 || GradeCap.riseBlocks(mode) <= 0 || result.length < 3) return result;
        double[] distance = new double[result.length];
        for (int i = 1; i < distance.length; i++) {
            double step = stationSpacing != null && i < stationSpacing.length ? stationSpacing[i] : 0.0D;
            distance[i] = distance[i - 1] + (step > 0.0D && Double.isFinite(step) ? step : 1.0D);
        }

        int index = 0;
        while (index < result.length) {
            while (index < result.length && isBridge(protectedMask, index)) index++;
            int start = index;
            while (index < result.length && !isBridge(protectedMask, index)) index++;
            int end = index - 1;
            if (start < end) {
                lowerRunToGradeCap(result, start, end, mode, pinnedMask, distance, sparsePath);
            }
        }
        return result;
    }

    private static void lowerRunToGradeCap(int[] profile, int start, int end, GradeCap.Mode mode,
                                           boolean[] pinnedMask, double[] distance, boolean sparsePath) {
        int size = end - start + 1;
        int[] upper = new int[size], adjacent = new int[size];
        double[] runDistance = Arrays.copyOfRange(distance, start, end + 1);
        for (int station = 0; station < size; station++) {
            int i = start + station;
            long fromStart = (long) profile[start] + GradeCap.maxRise(distance[i] - distance[start], mode);
            long fromEnd = (long) profile[end] + GradeCap.maxRise(distance[end] - distance[i], mode);
            upper[station] = (int) Math.min(profile[i], Math.min(fromStart, fromEnd));
            adjacent[station] = station > 0 && sparsePath
                    ? Math.max(1, GradeCap.maxRise(distance[i] - distance[i - 1], mode)) : 1;
        }
        var windows = ProfileGradeWindow.fromDistances(runDistance, null, null, mode);
        int[] capped = new ProfileSlopeLimits(adjacent, windows).upperEnvelope(upper);
        for (int station = 0; station < size; station++) {
            if (!isPinned(pinnedMask, start + station)) profile[start + station] = capped[station];
        }
    }

    /** 纵断面平滑轮数。 */
    static final int PROFILE_SMOOTH_PASSES = 4;

    /** 以1-2-1均值平滑自由站并钳回中心挖填和全幅支撑预算；端点与物理跨度冻结，不保证总土方单调下降。 */
    static int[] smoothProfileWithinBudget(int[] profile, int[] terrain, int[] footprintSupport, boolean[] crossing,
                                                   SurfaceGradeLimits limits) {
        int n = profile == null ? 0 : profile.length;
        if (n < 3 || terrain == null || terrain.length != n) return profile;
        boolean[] tunnel = findTunnelCorridors(profile, terrain, crossing, limits.tunnelCoreOverburden());
        boolean[] frozen = GradeOptimizer.mergeMasks(crossing, tunnel, n);
        int[] minimum = new int[n];
        int[] maximum = new int[n];
        for (int i = 0; i < n; i++) {
            boolean mountain = !isBridge(crossing, i)
                    && terrain[i] - profile[i] >= limits.tunnelCoreOverburden();
            minimum[i] = terrain[i] - limits.cut(mountain);
            maximum[i] = Math.min(terrain[i], footprintSupport[i]) + limits.fill(mountain);
        }
        int[] result = profile.clone();
        for (int pass = 0; pass < PROFILE_SMOOTH_PASSES; pass++) {
            int[] next = result.clone();
            boolean moved = false;
            for (int i = 1; i < n - 1; i++) {
                if (frozen[i]) continue;
                // 整数除法向零截断，负坐标剖面会比正坐标偏一格。
                // PathPostProcessor 的同款 1-2-1 平滑早已换成 Math.round，这里漏改了很久。
                int smoothed = (int) Math.round((result[i - 1] + 2 * result[i] + result[i + 1]) / 4.0D);
                smoothed = Math.min(maximum[i], Math.max(minimum[i], smoothed));
                if (smoothed != result[i]) moved = true;
                next[i] = smoothed;
            }
            result = next;
            if (!moved) break;
        }
        return result;
    }

    /** 对持续山体超预算段生成隧道剖面。 */
    public static int[] applyProactiveTunnelProfile(int[] profile,
                                                    int[] terrain,
                                                    boolean[] crossing,
                                                    boolean slopeEnabled,
                                                    int maxStepPerTwoSegments) {
        return applyProactiveTunnelProfile(profile, terrain, crossing,
                slopeEnabled, maxStepPerTwoSegments, null);
    }

    /** 固定结构入口保留地表锁高，邻站承担进入隧道的坡度，避免入口被覆土上界压低。 */
    public static int[] applyProactiveTunnelProfile(int[] profile,
                                                    int[] terrain,
                                                    boolean[] crossing,
                                                    boolean slopeEnabled,
                                                    int maxStepPerTwoSegments,
                                                    boolean[] pinnedMask) {
        return applyProactiveTunnelProfile(profile, terrain, crossing, slopeEnabled,
                maxStepPerTwoSegments, pinnedMask, null);
    }

    /** 粗站用格/格坡限换算的升高预算，不能把 8 格采样边当成 1 格施工站。 */
    public static int[] planCoarseTerrainProfile(int[] terrain, boolean[] crossing, int[] coarseRise) {
        return applyProactiveTunnelProfile(terrain, terrain, crossing, true, 0, null, coarseRise);
    }

    private static int[] applyProactiveTunnelProfile(int[] profile, int[] terrain, boolean[] crossing,
            boolean slopeEnabled, int maxStepPerTwoSegments, boolean[] pinnedMask, int[] coarseRise) {
        if (profile == null || terrain == null || profile.length != terrain.length
                || profile.length < 5) {
            return profile == null ? new int[0] : profile.clone();
        }
        SurfaceGradeLimits limits = SurfaceGradeLimits.capture();
        int overburden = limits.tunnelCoreOverburden();
        int[] result = profile.clone();
        int size = result.length;
        int index = 1;
        while (index < size - 1) {
            if (isBridge(crossing, index)) {
                index++;
                continue;
            }
            int leftAnchor = GradeOptimizer.findLowerAnchorLeft(terrain, crossing, index, overburden);
            int rightAnchor = GradeOptimizer.findLowerAnchorRight(terrain, crossing, index, overburden);
            // 首尾站本身可作为山体开口锚点；仅向路端开放此回退，内部地形仍按正常隧道条件分类。

            if (leftAnchor < 0 && index <= ENDPOINT_TUNNEL_ANCHOR_WINDOW
                    && !isBridge(crossing, 0)) {
                leftAnchor = 0;
            }
            if (rightAnchor < 0 && index >= size - 1 - ENDPOINT_TUNNEL_ANCHOR_WINDOW
                    && !isBridge(crossing, size - 1)) {
                rightAnchor = size - 1;
            }
            if (leftAnchor < 0 || rightAnchor <= leftAnchor + 2) {
                index++;
                continue;
            }
            int runStart = index;
            int runEnd = index;
            while (runEnd + 1 < rightAnchor && !isBridge(crossing, runEnd + 1)
                    && GradeOptimizer.aboveAnchorChord(terrain, leftAnchor, rightAnchor, runEnd + 1, overburden)) {
                runEnd++;
            }
            if (runEnd - runStart + 1 < limits.tunnelMinRun()) {
                index++;
                continue;
            }
            // 限坡贴地剖面的挖方在短坡预算内时保留明挖；持续山包超出预算才转为隧道弦线。

            if (GradeOptimizer.surfaceCutFeasible(terrain, crossing, leftAnchor, rightAnchor,
                    slopeEnabled ? maxStepPerTwoSegments : 0, limits.tunnelCoreOverburden(), coarseRise)) {
                index = runEnd + 1;
                continue;
            }
            int anchorLeftY = terrain[leftAnchor];
            int anchorRightY = terrain[rightAnchor];
            int runLength = runEnd - runStart + 1;
            if (runLength > TUNNEL_CHORD_SEGMENT_STATIONS) {
                // 长隧道按固定站距设锚点，在一格站间坡限和局部覆土约束内随山势缓升，末锚重新接入右端。

                int segmentCount = (runLength + TUNNEL_CHORD_SEGMENT_STATIONS - 1)
                        / TUNNEL_CHORD_SEGMENT_STATIONS;
                int[] anchorY = new int[segmentCount + 1];
                anchorY[0] = anchorLeftY;
                for (int k = 1; k <= segmentCount; k++) {
                    int boundary = Math.min(runEnd, runStart + k * TUNNEL_CHORD_SEGMENT_STATIONS);
                    int cap = k == segmentCount
                            ? anchorRightY
                            : terrain[boundary] - limits.tunnelCoreOverburden();
                    anchorY[k] = Math.min(cap, anchorY[k - 1] + TUNNEL_CHORD_SEGMENT_STATIONS);
                }
                for (int j = runStart; j <= runEnd; j++) {
                    int k = (j - runStart) / TUNNEL_CHORD_SEGMENT_STATIONS;
                    int segStart = runStart + k * TUNNEL_CHORD_SEGMENT_STATIONS;
                    int segEnd = Math.min(runEnd, segStart + TUNNEL_CHORD_SEGMENT_STATIONS);
                    double ratio = (j - segStart) / (double) Math.max(1, segEnd - segStart);
                    int tunnelY = (int) Math.round(anchorY[k]
                            + (anchorY[k + 1] - anchorY[k]) * ratio);
                    if (isPinned(pinnedMask, j)) continue;
                    result[j] = Math.min(result[j],
                            Math.min(terrain[j] - limits.tunnelCoreOverburden(), tunnelY));
                }
            } else {
                for (int j = runStart; j <= runEnd; j++) {
                    if (isPinned(pinnedMask, j)) continue;
                    double ratio = (j - leftAnchor) / (double) (rightAnchor - leftAnchor);
                    int tunnelY = (int) Math.round(anchorLeftY
                            + (anchorRightY - anchorLeftY) * ratio);
                    result[j] = Math.min(result[j], tunnelY);
                }
            }
            index = runEnd + 1;
        }
        if (coarseRise != null) {
            // 两向坡限只传播于陆地；水列不参与压低剖面，留给精细桥面规划。
            for (int i = 1; i < size; i++) {
                if (!isBridge(crossing, i - 1) && !isBridge(crossing, i)) {
                    result[i] = Math.min(result[i], result[i - 1] + coarseRise[i]);
                }
            }
            for (int i = size - 1; i > 0; i--) {
                if (!isBridge(crossing, i - 1) && !isBridge(crossing, i)) {
                    result[i - 1] = Math.min(result[i - 1], result[i] + coarseRise[i]);
                }
            }
        } else if (slopeEnabled) {
            result = SlopeContinuityEnforcer.enforceContinuousSlopePreferCut(result, crossing, maxStepPerTwoSegments);
        }
        return result;
    }

    /**
     * 以精采目标高度求坡，保留桥水边界及洞身期望高程。
     * @param targetY 每站期望高度，地表站取精采地面，洞身站取已确定的洞内高度
     * @param splitMask 求解分段边界，对应站固定为目标高度
     * @param maxStepPerTwoSegments 每两段允许的高差，零表示关闭对应坡限
     * @param slopeLimitEnabled 是否启用坡度限制
     */
    public static int[] planAccurateGradeProfile(int[] targetY,
                                                 boolean[] splitMask,
                                                 int maxStepPerTwoSegments,
                                                 boolean slopeLimitEnabled) {
        return planAccurateGradeProfile(targetY, splitMask, maxStepPerTwoSegments, slopeLimitEnabled, null);
    }

    public static int[] planAccurateGradeProfile(int[] targetY,
                                                 boolean[] splitMask,
                                                 int maxStepPerTwoSegments,
                                                 boolean slopeLimitEnabled,
                                                 boolean[] flatCostMask) {
        return planAccurateGradeProfile(targetY, splitMask, maxStepPerTwoSegments, slopeLimitEnabled,
                flatCostMask, null);
    }

    /**
     * 按真实水平距离执行配置坡限。
     *
     * @param stationSpacing 相邻站的真实水平距离（{@code null} = 按站号计，即旧行为）。
     *                       只有 {@code slopeByArcLength} 打开时调用方才会传非 null。
     */
    public static int[] planAccurateGradeProfile(int[] targetY,
                                                 boolean[] splitMask,
                                                 int maxStepPerTwoSegments,
                                                 boolean slopeLimitEnabled,
                                                 boolean[] flatCostMask,
                                                 double[] stationSpacing) {
        return planAccurateGradeProfile(targetY, splitMask, maxStepPerTwoSegments,
                slopeLimitEnabled, flatCostMask, stationSpacing, false);
    }

    /** 首轮走廊精采与加密后的施工精采共享算法，但只有施工站保留相邻一格限制。 */
    public static int[] planAccurateGradeProfile(int[] targetY, boolean[] splitMask, int maxStepPerTwoSegments,
            boolean slopeLimitEnabled, boolean[] flatCostMask, double[] stationSpacing, boolean sparsePath) {
        if (targetY == null || targetY.length < 3) {
            return targetY == null ? new int[0] : targetY.clone();
        }
        if (!slopeLimitEnabled) {
            return targetY.clone();
        }
        int[] result = GradeOptimizer.solveOptimalGradeProfile(targetY, splitMask, maxStepPerTwoSegments, flatCostMask,
                stationSpacing);
        // 坡度上限档位（每 N 站抬 1 格）。分层 DAG 的软坡度罚只看相邻站
        // （adjacentStep=(step2+1)/2），表达不了「8 站抬 1 格」这种窗口约束，
        // 所以这里再用一次硬窗口把它压进档位。只降不升，与 prefer-cut 的契约一致。
        result = enforceGradeCap(result, splitMask, null, stationSpacing, GradeCap.current(), sparsePath);
        int changed = 0;
        int cutStations = 0;
        int fillStations = 0;
        for (int i = 0; i < result.length; i++) {
            if (result[i] == targetY[i]) continue;
            changed++;
            if (result[i] < targetY[i]) {
                cutStations++;
            } else {
                fillStations++;
            }
        }
        if (changed > 0) {
            LOGGER.info("【精确纵断面挖填与修改站数】 " + "RoadWeaver accurate grade profile: stations={} changed={} cutStations={} fillStations={} step2={}",
                    result.length, changed, cutStations, fillStations, maxStepPerTwoSegments);
        }
        return result;
    }

    /**
     * 便捷入口：按当前配置（坡度限制开关 + 每两段允许高差）求解最优坡度剖面。
     * 供修复阶段复用，避免各处重复读取配置。
     */
    public static int[] planConfiguredGradeProfile(int[] targetY, boolean[] splitMask) {
        boolean enabled = true;
        int step2 = 2;
        try {
            enabled = ConfigService.routeSettings().slopeLimitEnabled();
            step2 = ConfigService.routeSettings().maxSlopeStepPerTwoSegments();
        } catch (Throwable ignored) {
        }
        return planAccurateGradeProfile(targetY, splitMask, step2, enabled);
    }

    /** 桥面下界通过坡度约束传到两侧，防止平滑把桥压进水里或把接坡切断。 */
    public static int[] planContinuousCrossingProfile(int[] target, boolean[] crossing, int step,
            boolean limit, boolean[] tunnel, double[] spacing, boolean sparse) {
        int[] profile = planAccurateGradeProfile(target, null, step, limit, tunnel, spacing, sparse);
        if (!limit) return profile;
        int[] negativeFloor = null;
        for (int i = 0; i < crossing.length; i++) {
            if (!crossing[i]) continue;
            if (negativeFloor == null) {
                negativeFloor = new int[target.length];
                Arrays.fill(negativeFloor, 1_000_000);
            }
            negativeFloor[i] = -target[i];
        }
        if (negativeFloor == null) return profile;
        negativeFloor = SlopeContinuityEnforcer.enforceContinuousSlopePreferCut(negativeFloor, null, step, null, spacing);
        negativeFloor = enforceGradeCap(negativeFloor, null, null, spacing, GradeCap.current(), sparse);
        for (int i = 0; i < profile.length; i++) profile[i] = Math.max(profile[i], -negativeFloor[i]);
        return profile;
    }

    /**
     * 精采样优化的局部搜索窗口，允许向下八格、向上六格；超窗坡差交由局修与隧道处理，施工深度另行判断。
     */
    static final int ACCURATE_MAX_CUT = 8;
    static final int ACCURATE_MAX_FILL = 6;
    /** 坡度超限的软惩罚（每格）。远大于切方/填方单价，因此除极端地形外坡度约束实际是硬约束。 */
    static final int SLOPE_EXCESS_WEIGHT = 60;
    /** 端点偏离地表的软惩罚（每格）。可行时端点锚定地表，不可行时取最接近的剖面。 */
    static final int ENDPOINT_DEVIATION_WEIGHT = 200;

    /** 只消除同一隧道内两侧近齐平的孤立一格尖峰，不抹平正常持续坡度。 */
    public static int[] removeSingleStationSpikes(int[] profile, boolean[] tunnelMask) {
        if (profile == null || profile.length < 3 || tunnelMask == null
                || tunnelMask.length != profile.length) {
            return profile;
        }
        int[] result = profile.clone();
        for (int i = 1; i < result.length - 1; i++) {
            if (!tunnelMask[i] || !tunnelMask[i - 1] || !tunnelMask[i + 1]) continue;
            int previous = result[i - 1];
            int current = result[i];
            int next = result[i + 1];
            if (current > previous && current > next
                    && current - Math.max(previous, next) == 1
                    && Math.abs(previous - next) <= 2) {
                result[i] = Math.max(previous, next);
            }
        }
        return result;
    }

    static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    static boolean[] findTunnelCorridors(int[] planned, int[] terrain, boolean[] bridge,
                                         int tunnelCoreOverburden) {
        int length = planned == null ? 0 : planned.length;
        boolean[] tunnel = new boolean[length];
        if (terrain == null || terrain.length != length) {
            return tunnel;
        }

        int i = 0;
        while (i < length) {
            if (!isTunnelCore(planned, terrain, bridge, i, tunnelCoreOverburden)) {
                i++;
                continue;
            }
            int start = i;
            // 短山脊在收坡前就要保住设计高度，否则先抬成地表路，后续跨度提取看不到深挖。
            int deepest = overburden(planned, terrain, i);
            while (i + 1 < length && isTunnelCore(planned, terrain, bridge, i + 1, tunnelCoreOverburden)) {
                i++;
                deepest = Math.max(deepest, overburden(planned, terrain, i));
            }
            int end = i;
            if (end - start + 1 >= TUNNEL_MIN_RUN || deepest > RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH) {
                int mouthStart = start;
                while (mouthStart > 0 && !isBridge(bridge, mouthStart - 1)
                        && overburden(planned, terrain, mouthStart - 1) > TUNNEL_MOUTH_OVERBURDEN) {
                    mouthStart--;
                }
                int mouthEnd = end;
                while (mouthEnd + 1 < length && !isBridge(bridge, mouthEnd + 1)
                        && overburden(planned, terrain, mouthEnd + 1) > TUNNEL_MOUTH_OVERBURDEN) {
                    mouthEnd++;
                }
                for (int j = mouthStart; j <= mouthEnd; j++) {
                    tunnel[j] = true;
                }
            }
            i++;
        }
        return tunnel;
    }

    static boolean isTunnelCore(int[] planned, int[] terrain, boolean[] bridge, int index,
                                        int tunnelCoreOverburden) {
        return !isBridge(bridge, index)
                && overburden(planned, terrain, index) >= Math.min(tunnelCoreOverburden,
                        RoadConstructionSafety.MAX_LOCAL_CENTER_CUT_DEPTH + 1);
    }

    static int overburden(int[] planned, int[] terrain, int index) {
        return terrain[index] - planned[index];
    }

    static boolean isBridge(boolean[] bridge, int index) {
        return bridge != null && index >= 0 && index < bridge.length && bridge[index];
    }

    static boolean isPinned(boolean[] pinnedMask, int index) {
        return pinnedMask != null && index >= 0 && index < pinnedMask.length && pinnedMask[index];
    }
}
