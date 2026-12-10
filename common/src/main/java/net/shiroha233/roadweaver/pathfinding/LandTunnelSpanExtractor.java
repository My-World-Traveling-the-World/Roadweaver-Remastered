/* 文件职责：以独立山体包络和全路幅采样提取陆地隧道，记录候选与覆土诊断。 */
package net.shiroha233.roadweaver.pathfinding;

import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class LandTunnelSpanExtractor {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private LandTunnelSpanExtractor() {}

    static final boolean BUMP_DIAG = Boolean.parseBoolean(
            System.getProperty("roadweaver.bumpDiag", "false"));

    static final int BUMP_PROMINENCE_THRESHOLD = Integer.getInteger(
            "roadweaver.bumpProminence", 8);

    static final int BUMP_WINDOW_STATIONS = Integer.getInteger(
            "roadweaver.bumpWindow", 12);

    /** 公共入口和离线集成夹具共用已采列判据，实服缺列不会转成中心地形猜测。 */
    static List<RoadSpan> refineTunnelSpansWithSamples(List<RoadSpan> existing, List<RoadSegmentPlacement> segments,
            List<Integer> targetY, Map<Long, AccurateHeightSample> footprintSamples, AccurateHeightSampler accurate) {
        return refineTunnelSpansWithSamples(existing, segments, targetY, footprintSamples, accurate, true);
    }

    static List<RoadSpan> refineTunnelSpansWithSamples(List<RoadSpan> existing, List<RoadSegmentPlacement> segments,
            List<Integer> targetY, Map<Long, AccurateHeightSample> footprintSamples, AccurateHeightSampler accurate,
            boolean offlineFixture) {
        List<RoadSpan> result = new ArrayList<>();
        if (existing != null) for (RoadSpan span : existing) if (span != null && span.type() != SpanType.TUNNEL) result.add(span);
        if (segments == null || targetY == null || segments.size() != targetY.size() || segments.size() < 3) return result;

        List<BlockPos> centers = new ArrayList<>(segments.size());
        for (RoadSegmentPlacement segment : segments) centers.add(segment.middlePos());
        double[] distance = horizontalDistances(centers);
        boolean[] bridge = PathSpanExtractor.crossingMask(result, centers);
        // 以独立地形包络识别山体，避免路面抬高后反过来缩小山体突起度。
        int[] terrainHeight = centerTerrainHeights(centers, footprintSamples, accurate);
        int[] prominence = TunnelEnvelopeCriterion.prominence(terrainHeight,
                TunnelEnvelopeCriterion.ENVELOPE_HALF_WINDOW_STATIONS,
                TunnelEnvelopeCriterion.ENVELOPE_QUANTILE);
        // 可选诊断比较前后窗口下沿，帮助解释包络候选与实际覆土的差异。
        int[] diagnosticProminence = BUMP_DIAG ? prominences(terrainHeight, BUMP_WINDOW_STATIONS) : null;
        boolean[] oldBuriedFlags = new boolean[centers.size()];
        // 包络先选连续候选，达到埋深门槛的站才参与洞身提取。
        boolean[] envelopeSealed = new boolean[centers.size()];
        TunnelEnvelopeCriterion.Costs tunnelCosts = tunnelCosts();
        TunnelEnvelopeCriterion.Params tunnelParams = TunnelEnvelopeCriterion.Params.defaults(tunnelCosts.softGradeLimit());
        // 复用纵断面限制和已经取到的列；显式要求隧道优先时，保留玩家的地形策略。
        var profileMode = ConfigService.get().planning().terrainProfileMode();
        SurfaceGradeLimits limits = SurfaceGradeLimits.capture(profileMode);
        int[] envelopeRuns = TunnelEnvelopeCriterion.runs(prominence,
                TunnelEnvelopeCriterion.SEED_PROMINENCE_BLOCKS);
        for (int envelopeRun = 0; envelopeRun + 1 < envelopeRuns.length; envelopeRun += 2) {
            TunnelEnvelopeCriterion.Candidate candidate = TunnelEnvelopeCriterion.evaluate(
                    terrainHeight, prominence, envelopeRuns[envelopeRun], envelopeRuns[envelopeRun + 1],
                    tunnelParams, tunnelCosts, distance);
            if (candidate == null) continue;
            // 只记录达到候选峰值门槛的地形，保留因其他判据被拒绝的原因。
            if (candidate.promMax() >= TunnelEnvelopeCriterion.MIN_PROMINENCE_BLOCKS) {
                LOGGER.info("【山体包络隧道候选判定】 {}", candidate.logLine());
                LOGGER.info("【山体包络路线选择结果】 {}", candidate.routeChoiceLine());
            }
            if (!candidate.elected()) continue;
            if (profileMode.prefersExistingSurface() && SurfaceTunnelPreference.canUseSurface(
                    centers, targetY, Math.max(0, candidate.start() - 1),
                    Math.min(centers.size() - 1, candidate.end() + 1), tunnelCosts.softGradeLimit(),
                    i -> !bridge[i] && !isWetStation(centers, footprintSamples, i)
                            && TunnelFootprintSampler.fullWidthSurfaceConnected(segments, centers, targetY, footprintSamples, accurate, i, limits))) {
                LOGGER.info("【已有缓坡地表可满足挖填预算，取消隧道候选】 [ROAD-TUNNEL-SURFACE] seg={}..{}",
                        candidate.start(), candidate.end());
                continue;
            }
            for (int i = candidate.start(); i <= candidate.end(); i++) {
                envelopeSealed[i] = prominence[i] >= TunnelEnvelopeCriterion.TARGET_BURIAL_BLOCKS;
            }
        }
        // 陆地开关控制包络判出的洞身，水下通道继续由独立链路处理。
        boolean landTunnelSwitch = ConfigService.get().roadAppearance().landTunnelEnabled();
        int sumStations = 0;
        int sumWater = 0;
        int waterOverMin = Integer.MAX_VALUE;
        int waterOverMax = Integer.MIN_VALUE;
        int landOverMin = Integer.MAX_VALUE;
        int landOverMax = Integer.MIN_VALUE;
        int runStart = -1;
        int runOld = 0;
        int runNew = 0;
        int runWater = 0;
        int runCenterMin = Integer.MAX_VALUE;
        int runCenterMax = Integer.MIN_VALUE;
        int runFootMax = Integer.MIN_VALUE;
        int runPromMin = Integer.MAX_VALUE;
        int runPromMax = Integer.MIN_VALUE;
        for (int i = 0; i < centers.size(); i++) {
            int footprintOver = TunnelFootprintSampler.maximumFootprintOverburden(
                    segments, centers, targetY, footprintSamples, accurate, i);
            int centerOver = centerStationOverburden(centers, targetY, footprintSamples, accurate, i);
            boolean wet = isWetStation(centers, footprintSamples, i);
            boolean oldBuried = !bridge[i] && footprintOver >= limits.tunnelCoreOverburden();
            // 新判据 = 包络突起度达到埋深（且所属候选段被选中、且不是桥/水面段）。
            // 「地形 − 规划路面 Y」口径的覆土只留给下面的取证日志（oldBuried / centerOver）。
            boolean envelopeBuried = envelopeSealed[i] && !bridge[i];
            boolean newBuried = envelopeBuried;
            oldBuriedFlags[i] = oldBuried;
            // 已入选的独立山体包络仍服从陆地隧道开关。
            boolean buried = landTunnelSwitch && newBuried;
            if (buried && runStart < 0) runStart = i;
            if (runStart >= 0) {
                runOld += oldBuried ? 1 : 0;
                runNew += newBuried ? 1 : 0;
                runWater += wet ? 1 : 0;
                runFootMax = Math.max(runFootMax, footprintOver);
                if (prominence != null && i < prominence.length && prominence[i] != Integer.MIN_VALUE) {
                    runPromMin = Math.min(runPromMin, prominence[i]);
                    runPromMax = Math.max(runPromMax, prominence[i]);
                }
                if (centerOver != Integer.MIN_VALUE) {
                    runCenterMin = Math.min(runCenterMin, centerOver);
                    runCenterMax = Math.max(runCenterMax, centerOver);
                    if (wet) {
                        waterOverMin = Math.min(waterOverMin, centerOver);
                        waterOverMax = Math.max(waterOverMax, centerOver);
                    } else {
                        landOverMin = Math.min(landOverMin, centerOver);
                        landOverMax = Math.max(landOverMax, centerOver);
                    }
                }
                sumStations++;
                if (wet) sumWater++;
            }
            if ((!buried || i == centers.size() - 1) && runStart >= 0) {
                int end = buried && i == centers.size() - 1 ? i : i - 1;
                LOGGER.info("【陆地隧道埋深与判定统计】 " + "[ROAD-LANDTUNNEL] seg={}-{} stations={} oldBuried={} newBuried={} "
                                + "centerOver={}..{} footprintMax={} waterStations={} bridgeMasked={} prom={}..{}",
                        runStart, end, end - runStart + 1, runOld, runNew,
                        runCenterMin == Integer.MAX_VALUE ? "n/a" : String.valueOf(runCenterMin),
                        runCenterMax == Integer.MIN_VALUE ? "n/a" : String.valueOf(runCenterMax),
                        runFootMax == Integer.MIN_VALUE ? "n/a" : String.valueOf(runFootMax),
                        runWater, bridge[runStart] ? "yes" : "no",
                        runPromMin == Integer.MAX_VALUE ? "n/a" : String.valueOf(runPromMin),
                        runPromMax == Integer.MIN_VALUE ? "n/a" : String.valueOf(runPromMax));
                TunnelFootprintSampler.appendTunnelWithSurfaceMouths(result, segments, centers, targetY, bridge,
                        footprintSamples, accurate, runStart, end, limits);
                runStart = -1;
                runOld = 0;
                runNew = 0;
                runWater = 0;
                runCenterMin = Integer.MAX_VALUE;
                runCenterMax = Integer.MIN_VALUE;
                runFootMax = Integer.MIN_VALUE;
                runPromMin = Integer.MAX_VALUE;
                runPromMax = Integer.MIN_VALUE;
            }
        }
        if (sumStations > 0) {
            LOGGER.info("【陆地隧道判据汇总】 " + "[ROAD-LANDTUNNEL-SUMMARY] stations={} waterStations={} "
                            + "waterCenterOverMin={} waterCenterOverMax={} "
                            + "landCenterOverMin={} landCenterOverMax={} threshold={} landTunnelEnabled={}",
                    sumStations, sumWater,
                    waterOverMin == Integer.MAX_VALUE ? "n/a" : String.valueOf(waterOverMin),
                    waterOverMax == Integer.MIN_VALUE ? "n/a" : String.valueOf(waterOverMax),
                    landOverMin == Integer.MAX_VALUE ? "n/a" : String.valueOf(landOverMin),
                    landOverMax == Integer.MIN_VALUE ? "n/a" : String.valueOf(landOverMax),
                    limits.tunnelCoreOverburden(), landTunnelSwitch);
        }
        if (diagnosticProminence != null) {
            logBumpRuns(terrainHeight, diagnosticProminence, targetY, bridge, oldBuriedFlags);
        }
        // 实服缺采样上下文时不新增低位许可，只有明确无世界的离线夹具可使用中心地形。
        if (landTunnelSwitch && (accurate != null || offlineFixture))
            TunnelFootprintSampler.appendLowProfileTunnels(result, segments, centers, targetY, bridge, footprintSamples, accurate, limits);
        return SpanConflictResolver.normalizeTunnelSpans(result, centers);
    }

    /** 读取中心站地表高度；缺列样本时使用中心高程，空中心保留无效标记。 */
    static int[] centerTerrainHeights(List<BlockPos> centers,
                                              Map<Long, AccurateHeightSample> samples,
                                              AccurateHeightSampler accurate) {
        int[] heights = new int[centers.size()];
        for (int i = 0; i < centers.size(); i++) {
            heights[i] = Integer.MIN_VALUE;
            BlockPos center = centers.get(i);
            if (center == null) continue;
            if (accurate != null && samples != null && !samples.isEmpty()) {
                AccurateHeightSample sample = samples.get(AccurateHeightSample.key(center.getX(), center.getZ()));
                if (sample != null) {
                    heights[i] = accurate.surfaceHeight(sample);
                    continue;
                }
            }
            heights[i] = center.getY();
        }
        return heights;
    }

    /**
     * 为凸起诊断计算中心高度与前后窗口较高下沿的差。
     * 由{@code roadweaver.bumpDiag}启用，正式候选使用{@link TunnelEnvelopeCriterion}的独立包络。
     */
    static int[] prominences(int[] terrainHeight, int window) {
        if (terrainHeight == null || terrainHeight.length == 0) return null;
        int[] prom = new int[terrainHeight.length];
        for (int i = 0; i < terrainHeight.length; i++) {
            prom[i] = Integer.MIN_VALUE;
            if (terrainHeight[i] == Integer.MIN_VALUE) continue;
            int back = lowQuantile(terrainHeight, i - window, i - 1);
            int forward = lowQuantile(terrainHeight, i + 1, i + window);
            if (back == Integer.MIN_VALUE || forward == Integer.MIN_VALUE) continue;
            prom[i] = terrainHeight[i] - Math.max(back, forward);
        }
        return prom;
    }

    /** 输出连续凸起与中心覆土覆盖情况；未覆盖仅供排查，选洞仍需完整候选判据。 */
    static void logBumpRuns(int[] terrainHeight,
                                    int[] prominence,
                                    List<Integer> targetY,
                                    boolean[] bridge,
                                    boolean[] oldBuriedFlags) {
        if (prominence == null || prominence.length == 0) return;
        int runs = 0;
        int missed = 0;
        int promMax = Integer.MIN_VALUE;
        int climbedOnMissed = 0;
        StringBuilder detail = new StringBuilder();
        int i = 0;
        while (i < prominence.length) {
            if (prominence[i] == Integer.MIN_VALUE
                    || prominence[i] < BUMP_PROMINENCE_THRESHOLD
                    || (bridge != null && i < bridge.length && bridge[i])) {
                i++;
                continue;
            }
            int start = i;
            int promLo = Integer.MAX_VALUE;
            int promHi = Integer.MIN_VALUE;
            int hLo = Integer.MAX_VALUE;
            int hHi = Integer.MIN_VALUE;
            int buriedInside = 0;
            while (i < prominence.length
                    && prominence[i] != Integer.MIN_VALUE
                    && prominence[i] >= BUMP_PROMINENCE_THRESHOLD
                    && (bridge == null || i >= bridge.length || !bridge[i])) {
                promLo = Math.min(promLo, prominence[i]);
                promHi = Math.max(promHi, prominence[i]);
                if (terrainHeight != null && i < terrainHeight.length
                        && terrainHeight[i] != Integer.MIN_VALUE) {
                    hLo = Math.min(hLo, terrainHeight[i]);
                    hHi = Math.max(hHi, terrainHeight[i]);
                }
                if (oldBuriedFlags != null && i < oldBuriedFlags.length && oldBuriedFlags[i]) buriedInside++;
                i++;
            }
            int end = i - 1;
            runs++;
            promMax = Math.max(promMax, promHi);
            int yStart = targetY != null && start < targetY.size() && targetY.get(start) != null
                    ? targetY.get(start) : 0;
            int yEnd = targetY != null && end < targetY.size() && targetY.get(end) != null
                    ? targetY.get(end) : 0;
            boolean covered = buriedInside > 0;
            if (!covered) {
                missed++;
                climbedOnMissed += Math.abs(yEnd - yStart);
            }
            if (detail.length() < 2400) {
                detail.append(String.format(
                        "%n  [ROAD-BUMP] seg=%d-%d stations=%d prom=%d..%d terrainH=%s..%s "
                                + "targetY=%d..%d climbed=%d oldBuriedInside=%d covered=%s",
                        start, end, end - start + 1, promLo, promHi,
                        hLo == Integer.MAX_VALUE ? "n/a" : String.valueOf(hLo),
                        hHi == Integer.MIN_VALUE ? "n/a" : String.valueOf(hHi),
                        yStart, yEnd, yEnd - yStart, buriedInside, covered ? "yes" : "NO"));
            }
        }
        LOGGER.info("【路面凸起识别与漏检统计】 " + "[ROAD-BUMP-SUMMARY] stations={} bumps={} bumpsMissed={} promMax={} "
                        + "threshold={} window={} climbedOnMissed={}{}",
                prominence.length, runs, missed,
                promMax == Integer.MIN_VALUE ? "n/a" : String.valueOf(promMax),
                BUMP_PROMINENCE_THRESHOLD, BUMP_WINDOW_STATIONS, climbedOnMissed, detail);
    }

    /**
     * 隧道判据的代价权重快照 —— 从当前配置取坡罚单价与阈值，
     * 「洞身/明挖 vs 平路」的倍数取 {@link TunnelEnvelopeCriterion} 里的常量。
     *
     * <p>读不到配置时退回出厂默认（离线单测 / 初始化早期走的都是这条）。</p>
     */
    static TunnelEnvelopeCriterion.Costs tunnelCosts() {
        try {
            var cfg = ConfigService.get().pathfindingCost();
            double step = Math.max(1, cfg.effectivePathGridStep());
            return new TunnelEnvelopeCriterion.Costs(
                    cfg.orthoStepCost() / step,
                    cfg.softGradePenalty(),
                    cfg.hardGradePenalty(),
                    cfg.softGradeLimit(),
                    cfg.hardGradeLimit(),
                    TunnelEnvelopeCriterion.TUNNEL_BLOCK_COST_FACTOR,
                    TunnelEnvelopeCriterion.PORTAL_BLOCK_COST_FACTOR);
        } catch (RuntimeException failure) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
            return TunnelEnvelopeCriterion.Costs.defaults();
        }
    }

    /** 中心站覆土按地面高度减计划路面高度计算，避免把水深当岩层。 */
    static int centerStationOverburden(List<BlockPos> centers, List<Integer> targetY,
                                               Map<Long, AccurateHeightSample> samples,
                                               AccurateHeightSampler accurate, int index) {
        if (index < 0 || index >= centers.size() || index >= targetY.size()) return Integer.MIN_VALUE;
        BlockPos center = centers.get(index);
        if (center == null) return Integer.MIN_VALUE;
        if (accurate != null && samples != null && !samples.isEmpty()) {
            AccurateHeightSample sample = samples.get(AccurateHeightSample.key(center.getX(), center.getZ()));
            if (sample != null) return accurate.surfaceHeight(sample) - targetY.get(index);
        }
        return TunnelFootprintSampler.overburden(centers, targetY, index);
    }

    /** 中心列是否水域由水面与海床高度关系判断，不能只认河流群系。 */
    static boolean isWetStation(List<BlockPos> centers,
                                        Map<Long, AccurateHeightSample> samples, int index) {
        if (index < 0 || index >= centers.size() || samples == null || samples.isEmpty()) return false;
        BlockPos center = centers.get(index);
        if (center == null) return false;
        AccurateHeightSample sample = samples.get(AccurateHeightSample.key(center.getX(), center.getZ()));
        return sample != null && sample.worldSurfaceWg() > sample.oceanFloorWg();
    }

    /** [from, to] 内高度的 25% 分位（稳健下沿，抗单格噪声）；全无效返回 MIN_VALUE。 */
    static int lowQuantile(int[] values, int from, int to) {
        if (values == null) return Integer.MIN_VALUE;
        int lo = Math.max(0, from);
        int hi = Math.min(values.length - 1, to);
        if (lo > hi) return Integer.MIN_VALUE;
        int[] copy = new int[hi - lo + 1];
        int n = 0;
        for (int i = lo; i <= hi; i++) {
            if (values[i] != Integer.MIN_VALUE) copy[n++] = values[i];
        }
        if (n == 0) return Integer.MIN_VALUE;
        java.util.Arrays.sort(copy, 0, n);
        return copy[Math.max(0, Math.min(n - 1, n / 4))];
    }

    /** 中心线累计水平里程不含高差，也不依赖粗网格的名义步长。 */
    static double[] horizontalDistances(List<BlockPos> centers) {
        double[] distance = new double[centers.size()];
        for (int i = 1; i < centers.size(); i++) {
            var previous = centers.get(i - 1);
            var current = centers.get(i);
            distance[i] = distance[i - 1] + Math.hypot(
                    (double) current.getX() - previous.getX(), (double) current.getZ() - previous.getZ());
        }
        return distance;
    }

}
