/* 文件职责：弹性带求解的输出 —— 平滑后的曲线与收敛诊断。 */
package net.shiroha233.roadweaver.band;

import java.util.List;

/**
 * 弹性带求解结果携带输入和输出曲率能量，由调用方比较候选变化。
 * @param points        平滑后的点列（含两端，端点与输入相同）
 * @param iterations    CG 迭代次数
 * @param residual      最终相对残差
 * @param curvatureBefore 输入曲线的离散曲率能量 {@code Σ|γ_{i+1}−2γ_i+γ_{i-1}|²}
 * @param curvatureAfter  输出曲线的离散曲率能量
 * @param projectedPoints 被障碍投影推开的点数（0 表示没做投影或没有违例）
 */
public record BandResult(List<Point> points,
                         int iterations,
                         double residual,
                         double curvatureBefore,
                         double curvatureAfter,
                         int projectedPoints) {

    public BandResult {
        points = List.copyOf(points);
    }

    /** 不含障碍投影的老构造（投影点数为 0）。 */
    public BandResult(List<Point> points, int iterations, double residual,
                      double curvatureBefore, double curvatureAfter) {
        this(points, iterations, residual, curvatureBefore, curvatureAfter, 0);
    }

    /** 一个二维点（x, z）。 */
    public record Point(int x, int z) {}

    /** 点数。 */
    public int size() { return points.size(); }

    /** 曲率能量是否下降（质量门的最小判据）。 */
    public boolean improved() {
        return curvatureAfter <= curvatureBefore + 1e-9;
    }

    /** 曲率能量下降比例；输入为 0 时返回 0。 */
    public double curvatureReduction() {
        if (curvatureBefore <= 1e-12) return 0.0;
        return 1.0 - curvatureAfter / curvatureBefore;
    }

    /** 便于日志的一行摘要。 */
    public String describe() {
        return String.format(java.util.Locale.ROOT,
                "points=%d iters=%d residual=%.2e curvature %.1f -> %.1f (降 %.1f%%) projected=%d",
                points.size(), iterations, residual,
                curvatureBefore, curvatureAfter, curvatureReduction() * 100.0, projectedPoints);
    }
}
