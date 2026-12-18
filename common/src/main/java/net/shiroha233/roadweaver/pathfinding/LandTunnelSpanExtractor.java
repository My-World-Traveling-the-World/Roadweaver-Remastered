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
import java.util.IntSummaryStatistics;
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

    /** 离线夹具允许用中心高程提供低位洞身地形。 */
    static List<RoadSpan> refineTunnelSpansWithSamples(List<RoadSpan> existing, List<RoadSegmentPlacement> segments,
            List<Integer> targetY, Map<Long, AccurateHeightSample> footprintSamples, AccurateHeightSampler accurate) {
        return refineTunnelSpansWithSamples(existing, segments, targetY, footprintSamples, accurate, true);
    }

    static List<RoadSpan> refineTunnelSpansWithSamples(List<RoadSpan> existing, List<RoadSegmentPlacement> segments,
            List<Integer> targetY, Map<Long, AccurateHeightSample> footprintSamples, AccurateHeightSampler accurate,
            boolean offlineFixture) {
        List<RoadSpan> result = new ArrayList<>();
        if (existing != null) {
            for (RoadSpan span : existing) {
                if (span != null && span.type() != SpanType.TUNNEL) result.add(span);
            }
        }
        if (segments == null || targetY == null || segments.size() != targetY.size() || segments.size() < 3) return result;

        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        boolean[] crossing = PathSpanExtractor.crossingMask(result, centers);
        var profileMode = ConfigService.routeSettings().planning().terrainProfileMode();
        var footprint = new TunnelFootprintSampler(segments, centers, targetY, footprintSamples, accurate,
                SurfaceGradeLimits.capture(profileMode));
        // 以独立地形包络识别山体，避免路面抬高后反过来缩小山体突起度。
        int[] terrainHeight = footprint.centerTerrainHeights();
        int[] prominence = TunnelEnvelopeCriterion.prominence(terrainHeight,
                TunnelEnvelopeCriterion.ENVELOPE_HALF_WINDOW_STATIONS,
                TunnelEnvelopeCriterion.ENVELOPE_QUANTILE);
        boolean[] sealed = selectEnvelopeCores(footprint, crossing, terrainHeight, prominence,
                profileMode.prefersExistingSurface());
        if (ConfigService.routeSettings().roadAppearance().landTunnelEnabled()) {
            appendEnvelopeTunnels(result, footprint, crossing, sealed, terrainHeight, prominence);
            // 实服低位洞身必须使用全幅采样，离线夹具才可直接提供中心列地形。
            if (accurate != null || offlineFixture) footprint.appendLowProfileTunnels(result, crossing, terrainHeight);
        }
        if (BUMP_DIAG) {
            boolean[] oldBuried = new boolean[centers.size()];
            for (int i = 0; i < oldBuried.length; i++) {
                oldBuried[i] = !crossing[i] && footprint.maximumFootprintOverburden(i) >= footprint.limits().tunnelCoreOverburden();
            }
            logBumpRuns(terrainHeight, prominences(terrainHeight, BUMP_WINDOW_STATIONS), targetY, crossing, oldBuried);
        }
        return SpanConflictResolver.normalizeTunnelSpans(result, centers);
    }

    /** 按山体选段。偏好地表时，整段引道和路幅都满足缓坡挖填要求才可取消候选。 */
    private static boolean[] selectEnvelopeCores(TunnelFootprintSampler footprint, boolean[] crossing,
                                                  int[] terrainHeight, int[] prominence, boolean preferSurface) {
        var centers = footprint.centers();
        double[] distance = horizontalDistances(centers);
        boolean[] envelopeSealed = new boolean[centers.size()];
        TunnelEnvelopeCriterion.Costs tunnelCosts = tunnelCosts();
        TunnelEnvelopeCriterion.Params tunnelParams = TunnelEnvelopeCriterion.Params.defaults(tunnelCosts.softGradeLimit());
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
            if (preferSurface && SurfaceTunnelPreference.canUseSurface(
                    distance, footprint.targetY(), Math.max(0, candidate.start() - 1),
                    Math.min(centers.size() - 1, candidate.end() + 1), tunnelCosts.softGradeLimit(),
                    i -> !crossing[i] && !footprint.isWetStation(i) && footprint.fullWidthSurfaceConnected(i))) {
                LOGGER.info("【已有缓坡地表可满足挖填预算，取消隧道候选】 [ROAD-TUNNEL-SURFACE] seg={}..{}",
                        candidate.start(), candidate.end());
                continue;
            }
            for (int i = candidate.start(); i <= candidate.end(); i++) {
                // 折返时下方的小山脊也有突起度。路面已高出山脊的站不能作为洞身向两侧延伸洞口。
                envelopeSealed[i] = !crossing[i] && terrainHeight[i] >= footprint.targetY().get(i)
                        && prominence[i] >= TunnelEnvelopeCriterion.TARGET_BURIAL_BLOCKS;
            }
        }
        return envelopeSealed;
    }

    /** 先确定连续洞身的闭区间，再统计覆土，避免将下一站的桥面或地表算入洞身。 */
    private static void appendEnvelopeTunnels(List<RoadSpan> result, TunnelFootprintSampler footprint,
                                               boolean[] crossing, boolean[] sealed, int[] terrain, int[] prominence) {
        var water = new IntSummaryStatistics();
        var land = new IntSummaryStatistics();
        for (int i = 0; i < sealed.length; i++) {
            if (!sealed[i]) continue;
            int start = i;
            while (i + 1 < sealed.length && sealed[i + 1]) i++;
            if (LOGGER.isInfoEnabled()) {
                logEnvelopeRun(footprint, terrain, prominence, start, i, water, land);
            }
            footprint.appendTunnelWithSurfaceMouths(result, crossing, start, i);
        }
        long stations = water.getCount() + land.getCount();
        if (stations > 0) {
            LOGGER.info("【陆地隧道判据汇总】 [ROAD-LANDTUNNEL-SUMMARY] stations={} waterStations={} "
                            + "waterCenterOverMin={} waterCenterOverMax={} "
                            + "landCenterOverMin={} landCenterOverMax={} threshold={} landTunnelEnabled=true",
                    stations, water.getCount(), water.getCount() == 0 ? "n/a" : water.getMin(),
                    water.getCount() == 0 ? "n/a" : water.getMax(), land.getCount() == 0 ? "n/a" : land.getMin(),
                    land.getCount() == 0 ? "n/a" : land.getMax(), footprint.limits().tunnelCoreOverburden());
        }
    }

    /** 旧判据按路幅最大挖方统计，中心覆土复用包络读取的地表高度。 */
    private static void logEnvelopeRun(TunnelFootprintSampler footprint, int[] terrain, int[] prominence,
                                       int start, int end, IntSummaryStatistics water, IntSummaryStatistics land) {
        var center = new IntSummaryStatistics();
        var peaks = new IntSummaryStatistics();
        int oldBuried = 0;
        int maximum = Integer.MIN_VALUE;
        long waterBefore = water.getCount();
        for (int i = start; i <= end; i++) {
            int cover = terrain[i] - footprint.targetY().get(i);
            center.accept(cover);
            peaks.accept(prominence[i]);
            if (footprint.isWetStation(i)) water.accept(cover);
            else land.accept(cover);
            int depth = footprint.maximumFootprintOverburden(i);
            maximum = Math.max(maximum, depth);
            if (depth >= footprint.limits().tunnelCoreOverburden()) oldBuried++;
        }
        int length = end - start + 1;
        LOGGER.info("【陆地隧道埋深与判定统计】 [ROAD-LANDTUNNEL] seg={}-{} stations={} oldBuried={} newBuried={} "
                        + "centerOver={}..{} footprintMax={} waterStations={} bridgeMasked=no prom={}..{}",
                start, end, length, oldBuried, length, center.getMin(), center.getMax(),
                maximum, water.getCount() - waterBefore, peaks.getMin(), peaks.getMax());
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
            var cfg = ConfigService.routeSettings().pathfindingCost();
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
