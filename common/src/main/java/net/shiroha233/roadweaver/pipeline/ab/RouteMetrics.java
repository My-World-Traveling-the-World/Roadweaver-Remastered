/* 文件职责：中立的路由度量 —— 只吃一串点，新旧两套算法用同一把尺子。 */
package net.shiroha233.roadweaver.pipeline.ab;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 通用路由度量，包含长度、重复平面位置、离散曲率能量及最大转角，供不同算法输出比较。
 * @param points          点数
 * @param length          折线弧长（格）
 * @param duplicateXz     重复 (x,z) 的个数
 * @param curvatureEnergy 离散曲率能量
 * @param maxTurnDegrees  相邻两段的最大转角（度）
 */
public record RouteMetrics(int points,
                           double length,
                           int duplicateXz,
                           double curvatureEnergy,
                           double maxTurnDegrees) {

    /**
     * 从点列计算。
     *
     * @param xs x 坐标序列
     * @param zs z 坐标序列
     */
    public static RouteMetrics from(int[] xs, int[] zs) {
        if (xs == null || zs == null || xs.length != zs.length) {
            throw new IllegalArgumentException("xs 与 zs 必须等长且非空");
        }
        int n = xs.length;
        if (n == 0) return new RouteMetrics(0, 0.0, 0, 0.0, 0.0);

        double length = 0.0;
        double curvature = 0.0;
        double maxTurn = 0.0;

        Set<Long> seen = new HashSet<>();
        int duplicate = 0;
        for (int i = 0; i < n; i++) {
            long key = (((long) xs[i]) << 32) ^ (zs[i] & 0xFFFFFFFFL);
            if (!seen.add(key)) duplicate++;
        }

        for (int i = 1; i < n; i++) {
            length += Math.hypot(xs[i] - xs[i - 1], zs[i] - zs[i - 1]);
        }

        for (int i = 1; i < n - 1; i++) {
            double ddx = (xs[i + 1] - 2.0 * xs[i]) + xs[i - 1];
            double ddz = (zs[i + 1] - 2.0 * zs[i]) + zs[i - 1];
            curvature += ddx * ddx + ddz * ddz;
        }

        for (int i = 1; i < n - 1; i++) {
            double ax = xs[i] - xs[i - 1];
            double az = zs[i] - zs[i - 1];
            double bx = xs[i + 1] - xs[i];
            double bz = zs[i + 1] - zs[i];
            double la = Math.hypot(ax, az);
            double lb = Math.hypot(bx, bz);
            if (la < 1e-9 || lb < 1e-9) continue;
            double cos = Math.max(-1.0, Math.min(1.0, (ax * bx + az * bz) / (la * lb)));
            maxTurn = Math.max(maxTurn, Math.toDegrees(Math.acos(cos)));
        }

        return new RouteMetrics(n, length, duplicate, curvature, maxTurn);
    }

    /** 从点列计算（{@code int[]{x,z}} 形式）。 */
    public static RouteMetrics fromPairs(List<int[]> points) {
        int n = points.size();
        int[] xs = new int[n];
        int[] zs = new int[n];
        for (int i = 0; i < n; i++) {
            xs[i] = points.get(i)[0];
            zs[i] = points.get(i)[1];
        }
        return from(xs, zs);
    }

    /** 便于日志。 */
    public String describe() {
        return String.format(java.util.Locale.ROOT,
                "points=%d length=%.1f dupXz=%d curvature=%.1f maxTurn=%.1f°",
                points, length, duplicateXz, curvatureEnergy, maxTurnDegrees);
    }
}
