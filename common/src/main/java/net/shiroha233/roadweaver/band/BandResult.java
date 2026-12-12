/* 文件职责：记录弹性带的平面点列、收敛情况与曲率变化。 */
package net.shiroha233.roadweaver.band;

import java.util.List;

/**
 * 曲率能量取相邻三点的二阶差分平方和。单路求解器补接真实端点时保留网格主线的诊断值。
 * @param points 最终点列，可包含两端的短接线
 * @param iterations 两轴共轭梯度迭代次数的较大值
 * @param residual 两轴最终相对残差的较大值
 * @param curvatureBefore 仅平滑时取原折线能量，执行障碍投影时取平滑取整后的能量
 * @param curvatureAfter 所选主线的最终能量，回退到网格原线时前后能量相同
 * @param projectedPoints 成功移点和移动线段的合计次数，同一点可能参与多次移动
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

    /** 无投影操作的求解结果。 */
    public BandResult(List<Point> points, int iterations, double residual,
                      double curvatureBefore, double curvatureAfter) {
        this(points, iterations, residual, curvatureBefore, curvatureAfter, 0);
    }

    /** 一个二维点（x, z）。 */
    public record Point(int x, int z) {}

    /** 点数。 */
    public int size() { return points.size(); }

    /** 在浮点容差内，曲率能量持平或下降均返回真。 */
    public boolean improved() {
        return curvatureAfter <= curvatureBefore + 1e-9;
    }

    /** 曲率能量下降比例，基准接近零时返回零，曲率增大时可为负。 */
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
