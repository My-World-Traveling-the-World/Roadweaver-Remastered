/* 文件职责：测量道路的局部横向振荡，为路形诊断和改善提供几何指标。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 依据局部横向偏移、反转次数和摆动间距识别道路路径的短周期往复。 */
public final class SawtoothMetric {
    /** 至少翻转这么多次才算振荡。 */
    public static final int MIN_FLIPS = 3;
    /** 横向峰值上限 = 步距 × 此系数。 */
    public static final double AMPLITUDE_FACTOR = 1.2D;
    /** 腿长中位数上限 = 步距 × 此系数。 */
    public static final double LEG_FACTOR = 2.0D;
    /** 弧长下限 = 步距 × 此系数（太短的点列没有统计意义）。 */
    public static final double MIN_ARC_FACTOR = 3.0D;

    /** 计算每站横向偏移时，局部弦向前后各取的最大站数。 */
    private static final int LOCAL_CHORD_HALF_WINDOW = 16;
    /** 相邻两次有效反转之间的最小弧长，相对于网格步距。 */
    private static final double MIN_LEG_ARC_FACTOR = 0.25D;
    /** 一次被接受的反转，其横向摆幅至少要这么大（格）；低于它的当作噪声。 */
    private static final double MIN_PROMINENCE = 0.75D;

    private SawtoothMetric() {
    }

    /**
     * 判定结果。
     *
     * @param zigzag            反转次数、峰值和腿长是否同时满足锯齿条件
     * @param flips             通过显著性与最小弧长筛选的横向反转次数
     * @param flipsPer100Stations 按相邻站间隔数折算的每百站反转次数
     * @param amplitudeP50      横向偏移绝对值的中位数
     * @param amplitudeP95      横向偏移绝对值的 95 分位
     * @param maxAmplitude      有效局部弦对应的横向偏移绝对值最大值
     * @param legLengthP50      相邻有效极值之间的弧长中位数
     * @param arcLength         点列总弧长（XZ）
     * @param chordLength       首末点直线距离（XZ）
     * @param reason            不成立时的原因短标签，成立时为 {@code "zigzag"}
     */
    public record Result(boolean zigzag,
                         int flips,
                         double flipsPer100Stations,
                         double amplitudeP50,
                         double amplitudeP95,
                         double maxAmplitude,
                         double legLengthP50,
                         double arcLength,
                         double chordLength,
                         String reason) {

        static Result none(String reason, int flips, double arcLength, double chordLength) {
            return new Result(false, flips, 0.0D, 0.0D, 0.0D, 0.0D, 0.0D, arcLength, chordLength, reason);
        }
    }

    /** 每站的局部弦偏移，以及该站局部弦是否足够长。 */
    private record LateralProfile(double[] offsets, boolean[] valid) {
    }

    /** 提取非空道路站点的中心坐标后测量，{@code gridStep} 为上游寻路的网格步距。 */
    public static Result measureStations(List<RoadSegmentPlacement> stations, double gridStep) {
        if (stations == null) return Result.none("null", 0, 0.0D, 0.0D);
        List<BlockPos> points = new ArrayList<>(stations.size());
        for (RoadSegmentPlacement station : stations) {
            if (station == null || station.middlePos() == null) continue;
            points.add(station.middlePos());
        }
        return measure(points, gridStep);
    }

    /** 对任意 XZ 点列测量锯齿程度，横向偏移按每站前后局部弦计算。 */
    public static Result measure(List<BlockPos> points, double gridStep) {
        return measure(points, gridStep, true);
    }

    /** 拉直候选只比较反转次数。仍按整路跟踪极值和接缝，省去振幅与腿长排序。 */
    public static int countFlips(List<BlockPos> points, double gridStep) {
        return measure(points, gridStep, false).flips();
    }

    private static Result measure(List<BlockPos> points, double gridStep, boolean includeDistribution) {
        if (points == null) return Result.none("null", 0, 0.0D, 0.0D);
        if (points.size() < 4) return Result.none("too-short", 0, 0.0D, 0.0D);

        int n = points.size();
        BlockPos first = points.get(0);
        BlockPos last = points.get(n - 1);
        double chord = Math.hypot(last.getX() - first.getX(), last.getZ() - first.getZ());
        double[] arcPrefix = measureArcPrefix(points);
        double arc = arcPrefix[n - 1];
        double step = gridStep > 0.0D ? gridStep : 8.0D;
        if (arc < MIN_ARC_FACTOR * step) return Result.none("arc-too-short", 0, arc, chord);
        if (chord < 1.0D) return Result.none("chord-degenerate", 0, arc, chord);

        int halfWindow = Math.min(LOCAL_CHORD_HALF_WINDOW, Math.max(2, (n - 1) / 2));
        LateralProfile profile = measureLateralProfile(points, halfWindow);
        List<Integer> extremes = findExtremes(profile, arcPrefix, step);
        if (!includeDistribution) return Result.none("flips-only", extremes.size(), arc, chord);
        double[] amplitudes = measureAmplitudes(profile);
        double[] legs = measureLegLengths(extremes, arcPrefix);
        return classify(n, arc, chord, step, extremes.size(), amplitudes, legs);
    }

    private static double[] measureArcPrefix(List<BlockPos> points) {
        double[] prefix = new double[points.size()];
        for (int i = 1; i < points.size(); i++) {
            BlockPos a = points.get(i - 1);
            BlockPos b = points.get(i);
            prefix[i] = prefix[i - 1] + Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
        }
        return prefix;
    }

    private static LateralProfile measureLateralProfile(List<BlockPos> points, int halfWindow) {
        double[] offsets = new double[points.size()];
        boolean[] valid = new boolean[points.size()];
        for (int i = 0; i < points.size(); i++) {
            int from = Math.max(0, i - halfWindow);
            int to = Math.min(points.size() - 1, i + halfWindow);
            if (to - from < 2) continue;
            BlockPos a = points.get(from);
            BlockPos b = points.get(to);
            double lx = b.getX() - a.getX();
            double lz = b.getZ() - a.getZ();
            double len = Math.hypot(lx, lz);
            if (len < 1.0D) continue;
            double lnx = -lz / len;
            double lnz = lx / len;
            BlockPos p = points.get(i);
            offsets[i] = (p.getX() - a.getX()) * lnx + (p.getZ() - a.getZ()) * lnz;
            valid[i] = true;
        }
        return new LateralProfile(offsets, valid);
    }

    /** 横向回摆达到显著性阈值时翻转追踪方向，距上个有效极值足够远时才计数。 */
    private static List<Integer> findExtremes(LateralProfile profile, double[] arcPrefix, double step) {
        double minLegArc = Math.max(2.0D, step * MIN_LEG_ARC_FACTOR);
        List<Integer> extremes = new ArrayList<>();
        int extremeIndex = -1;
        double extremeValue = 0.0D;
        int direction = 0;
        int lastAccepted = -1;
        for (int i = 0; i < profile.offsets().length; i++) {
            if (!profile.valid()[i]) continue;
            double value = profile.offsets()[i];
            if (direction == 0) {
                direction = 1;
                extremeIndex = i;
                extremeValue = value;
                continue;
            }
            boolean accept;
            if (direction > 0) {
                if (value > extremeValue) {
                    extremeValue = value;
                    extremeIndex = i;
                    continue;
                }
                accept = extremeValue - value >= MIN_PROMINENCE;
            } else {
                if (value < extremeValue) {
                    extremeValue = value;
                    extremeIndex = i;
                    continue;
                }
                accept = value - extremeValue >= MIN_PROMINENCE;
            }
            if (!accept) continue;
            if (lastAccepted < 0 || arcPrefix[extremeIndex] - arcPrefix[lastAccepted] >= minLegArc) {
                extremes.add(extremeIndex);
                lastAccepted = extremeIndex;
            }
            direction = -direction;
            extremeValue = value;
            extremeIndex = i;
        }
        return extremes;
    }

    private static double[] measureAmplitudes(LateralProfile profile) {
        double[] amplitudes = new double[profile.offsets().length];
        int amplitudeCount = 0;
        for (int i = 0; i < profile.offsets().length; i++) {
            if (profile.valid()[i]) amplitudes[amplitudeCount++] = Math.abs(profile.offsets()[i]);
        }
        if (amplitudeCount != amplitudes.length) {
            amplitudes = Arrays.copyOf(amplitudes, amplitudeCount);
        }
        return amplitudes;
    }

    private static double[] measureLegLengths(List<Integer> extremes, double[] arcPrefix) {
        double[] legs = new double[Math.max(0, extremes.size() - 1)];
        for (int i = 0; i < legs.length; i++) {
            legs[i] = arcPrefix[extremes.get(i + 1)] - arcPrefix[extremes.get(i)];
        }
        return legs;
    }

    private static Result classify(int stationCount, double arc, double chord, double step,
                                   int flips, double[] amplitudes, double[] legs) {
        // 两份数组均为本次测量独占，所有分位数共用同一排序结果。
        Arrays.sort(amplitudes);
        Arrays.sort(legs);
        double amplitudeP50 = sortedPercentile(amplitudes, 0.50D);
        double amplitudeP95 = sortedPercentile(amplitudes, 0.95D);
        double maxAmplitude = sortedPercentile(amplitudes, 1.0D);
        double legP50 = sortedPercentile(legs, 0.50D);
        double flipsPer100 = flips * 100.0D / (stationCount - 1);
        String reason;
        boolean zigzag;
        if (flips < MIN_FLIPS) {
            zigzag = false;
            reason = "few-flips";
        } else if (maxAmplitude > AMPLITUDE_FACTOR * step) {
            zigzag = false;
            reason = "amplitude-too-large";
        } else if (legP50 > LEG_FACTOR * step) {
            // 长周期缓弯不应只因横向幅值较小而被判为锯齿。
            zigzag = false;
            reason = "legs-too-long";
        } else {
            zigzag = true;
            reason = "zigzag";
        }
        return new Result(zigzag, flips, flipsPer100, amplitudeP50, amplitudeP95, maxAmplitude,
                legP50, arc, chord, reason);
    }

    private static double sortedPercentile(double[] values, double fraction) {
        if (values.length == 0) return 0.0D;
        double position = fraction * (values.length - 1);
        int lower = (int) Math.floor(position);
        int upper = (int) Math.ceil(position);
        if (lower == upper) return values[lower];
        double weight = position - lower;
        return values[lower] * (1.0D - weight) + values[upper] * weight;
    }
}
