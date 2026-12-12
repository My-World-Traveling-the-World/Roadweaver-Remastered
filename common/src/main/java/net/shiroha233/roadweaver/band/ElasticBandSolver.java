/* 文件职责：固定折线端点，平衡曲率与保形误差，按需执行障碍投影。 */
package net.shiroha233.roadweaver.band;

import java.util.ArrayList;
import java.util.List;

/**
 * 分别求解 X、Z 轴的对称正定五对角系统，使二阶差分平方和与加权位置偏差之和最小。
 * 坐标取整后可再按调用方的禁行判据移动内点。坡度和可施工性由其他阶段检查。
 * @see BandResult
 */
public final class ElasticBandSolver {

    /** 出厂保形权重。越大越贴近输入（曲率改善越少），越小越接近直线。 */
    public static final double DEFAULT_STIFFNESS = 1.0;
    /** 默认最大迭代次数。 */
    public static final int DEFAULT_MAX_ITERATIONS = 500;
    /** 默认收敛阈值（相对残差）。 */
    public static final double DEFAULT_TOLERANCE = 1e-9;

    private final double mu;
    private final int maxIterations;
    private final double tolerance;

    public ElasticBandSolver(double mu, int maxIterations, double tolerance) {
        if (mu <= 0.0) {
            // 权重为零会丢失对原折线内点的约束，固定端点的直线即可令曲率能量为零。
            throw new IllegalArgumentException("保形权重必须 > 0，实际 " + mu);
        }
        this.mu = mu;
        this.maxIterations = Math.max(1, maxIterations);
        this.tolerance = Math.max(1e-15, tolerance);
    }

    /** 用出厂参数构造。 */
    public static ElasticBandSolver defaults() {
        return new ElasticBandSolver(DEFAULT_STIFFNESS, DEFAULT_MAX_ITERATIONS, DEFAULT_TOLERANCE);
    }

    /**
     * 平滑一条折线。
     *
     * @param input 输入折线，空引用按空列处理，少于三个点时保留原坐标
     * @return 结果（含端点不变、曲率前后对比、迭代诊断）
     */
    public BandResult smooth(List<BandResult.Point> input) {
        if (input == null || input.size() < 3) {
            List<BandResult.Point> copy = input == null ? List.of() : input;
            return new BandResult(copy, 0, 0.0,
                    discreteCurvature(copy), discreteCurvature(copy));
        }

        int n = input.size();
        double[] x = new double[n];
        double[] z = new double[n];
        for (int i = 0; i < n; i++) {
            x[i] = input.get(i).x();
            z[i] = input.get(i).z();
        }
        double before = discreteCurvature(input);

        // 两端固定，只解内点 1..n−2。
        CgStats statsX = solveAxis(x, n);
        CgStats statsZ = solveAxis(z, n);

        List<BandResult.Point> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(new BandResult.Point((int) Math.round(x[i]), (int) Math.round(z[i])));
        }
        double after = discreteCurvature(out);
        double residual = Math.max(statsX.residual, statsZ.residual);
        int iterations = Math.max(statsX.iterations, statsZ.iterations);
        return new BandResult(out, iterations, residual, before, after);
    }

    /** 单轴共轭梯度迭代次数与相对残差。 */
    private record CgStats(int iterations, double residual) {}

    /**
     * 解 {@code (DᵀD + μI) u = μ·g0} 的内点部分，两端固定不变。
     *
     * <p>矩阵不落地，每次迭代用五对角模板直接算 {@code A·v}，内存 O(n)。</p>
     */
    private CgStats solveAxis(double[] g0, int n) {
        int last = n - 2;                     // 内点范围 1..n−2
        if (last < 1) return new CgStats(0, 0.0);

        double[] x = g0.clone();              // 初值＝输入
        double[] r = new double[n];
        double[] z = new double[n];
        double[] p = new double[n];
        double[] ap = new double[n];

        // r = b − A·x，其中 b = μ·g0（只在内点）
        applyOperator(x, ap, n);
        for (int i = 1; i <= last; i++) {
            r[i] = mu * g0[i] - ap[i];
        }

        // 雅可比预条件统一用 6 + μ 近似对角元。镜像边界每侧减 1，
        // 因此首尾内点实际为 5 + μ，只有一个内点时两侧同时作用，实际为 4 + μ。
        double invDiag = 1.0 / (6.0 + mu);
        for (int i = 1; i <= last; i++) {
            z[i] = r[i] * invDiag;
            p[i] = z[i];
        }

        double rz = dot(r, z, n);
        double initialNorm = Math.sqrt(Math.max(0.0, rz));
        if (initialNorm < 1e-300) {
            // 初始残差已接近零，直线等输入可以直接返回。
            return new CgStats(0, 0.0);
        }

        double residual = 1.0;
        int iteration = 0;
        for (; iteration < maxIterations; iteration++) {
            applyOperator(p, ap, n);
            double pap = dot(p, ap, n);
            if (pap <= 1e-300) break;

            double alpha = rz / pap;
            for (int i = 1; i <= last; i++) {
                x[i] += alpha * p[i];
                r[i] -= alpha * ap[i];
            }

            for (int i = 1; i <= last; i++) z[i] = r[i] * invDiag;
            double rzNext = dot(r, z, n);
            residual = Math.sqrt(Math.max(0.0, rzNext) / (initialNorm * initialNorm));
            if (residual < tolerance) {
                iteration++;
                break;
            }

            double beta = rzNext / rz;
            for (int i = 1; i <= last; i++) {
                p[i] = z[i] + beta * p[i];
            }
            rz = rzNext;
        }

        for (int i = 1; i <= last; i++) g0[i] = x[i];
        return new CgStats(iteration, residual);
    }

    /**
     * 算 {@code (DᵀD + μI)·v}（只填内点，两端填 0）。
     *
     * <p>自然边界 {@code γ''=0} 用镜像虚点：{@code v_{−1} = 2v_0 − v_1}、
     * {@code v_n = 2v_{n−1} − v_{n−2}}。这一条是「直线输入保持直线」的关键。</p>
     */
    private void applyOperator(double[] v, double[] out, int n) {
        if (n >= 3) {
            for (int i = 1; i <= n - 2; i++) {
                double vm2 = (i >= 2) ? v[i - 2] : (2.0 * v[0] - v[1]);
                double vm1 = v[i - 1];
                double v0 = v[i];
                double vp1 = v[i + 1];
                double vp2 = (i + 2 <= n - 1) ? v[i + 2] : (2.0 * v[n - 1] - v[n - 2]);
                out[i] = vm2 - 4.0 * vm1 + 6.0 * v0 - 4.0 * vp1 + vp2 + mu * v0;
            }
        }
        out[0] = 0.0;
        out[n - 1] = 0.0;
    }

    private static double dot(double[] a, double[] b, int n) {
        double sum = 0.0;
        for (int i = 0; i < n; i++) sum += a[i] * b[i];
        return sum;
    }

    /** 离散曲率能量 {@code Σ|γ_{i+1}−2γ_i+γ_{i−1}|²}。 */
    public static double discreteCurvature(List<BandResult.Point> points) {
        if (points == null || points.size() < 3) return 0.0;
        double sum = 0.0;
        for (int i = 1; i < points.size() - 1; i++) {
            double dx = points.get(i + 1).x() - 2.0 * points.get(i).x() + points.get(i - 1).x();
            double dz = points.get(i + 1).z() - 2.0 * points.get(i).z() + points.get(i - 1).z();
            sum += dx * dx + dz * dz;
        }
        return sum;
    }

    /** 单路求解器把地形、边和精确保护列适配到此处，弹性带只查询给定格的禁行状态。 */
    public interface BlockedCheck {
        /** 该格是否绝对不可通行（硬障碍）。 */
        boolean blocked(int x, int z);
    }

    /**
     * 平滑后执行有界障碍投影，端点与站数保持输入约束。
     * 先检查内点，再沿相邻线段采样。未能避开障碍时仍返回几何结果，交由上层复核。
     * 执行投影时以平滑取整后的折线为基准，曲率变化只反映投影阶段。
     */
    public BandResult smooth(List<BandResult.Point> input, BlockedCheck blocked) {
        if (blocked == null || input == null || input.size() < 3) {
            return smooth(input);
        }

        BandResult base = smooth(input);
        var projected = BandObstacleProjection.project(base.points(), blocked, DEFAULT_PROJECTION_RADIUS);
        return new BandResult(projected.points(), base.iterations(), base.residual(),
                discreteCurvature(base.points()), discreteCurvature(projected.points()), projected.projected());
    }

    /** 障碍投影的默认搜索半径（格）。 */
    public static final int DEFAULT_PROJECTION_RADIUS = 16;

}
