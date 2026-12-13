/* 文件职责：路径控制点简化和密度补点；只处理原始坐标子序列，不访问世界。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;

import net.minecraft.core.BlockPos;
import java.util.ArrayList;
import java.util.List;

/** 路径控制点简化和密度补点；只处理原始坐标子序列，不访问世界。 */
final class PathControlSimplifier {
    private PathControlSimplifier() {}

    /** 水平偏离容差上限，单位为格。 */
    static final double SIMPLIFY_TOLERANCE = 4.0D;

    /** 按原折线总长折算最低控制点数，局部相邻点间距仍可超过此值。 */
    static final double SIMPLIFY_MIN_POINTS_PER_BLOCK = 64.0D;

    /** 取推导步长的一半，限制在二至四格之间。 */
    static double toleranceForStep(int gridStep) {
        double half = Math.max(1, gridStep) * 0.5D;
        return Math.max(2.0D, Math.min(SIMPLIFY_TOLERANCE, half));
    }

    static List<BlockPos> simplifyPath(List<BlockPos> nodes) {
        return simplifyPath(nodes, 8);
    }

    /** 先按水平距离简化。控制点过少时依偏离量补回原点，保留原始站序和高程。 */
    static List<BlockPos> simplifyPath(List<BlockPos> nodes, int gridStep) {
        if (nodes == null || nodes.size() < 3) return nodes == null ? new ArrayList<>() : new ArrayList<>(nodes);
        double totalLength = 0.0D;
        for (int i = 1; i < nodes.size(); i++) {
            totalLength += Math.hypot((double) nodes.get(i).getX() - nodes.get(i - 1).getX(),
                    (double) nodes.get(i).getZ() - nodes.get(i - 1).getZ());
        }
        int minPoints = Math.max(2, (int) Math.ceil(totalLength / SIMPLIFY_MIN_POINTS_PER_BLOCK));
        double tolerance = toleranceForStep(gridStep);
        List<BlockPos> result = simplifyPath(nodes, tolerance);
        if (result.size() >= minPoints) return result;
        return reinstateUntilDense(nodes, result, minPoints);
    }

    static List<BlockPos> reinstateUntilDense(List<BlockPos> nodes, List<BlockPos> kept, int minPoints) {
        if (nodes == null || kept == null || kept.size() >= minPoints) return kept;
        int n = nodes.size();
        boolean[] keptFlag = new boolean[n];
        int cursor = 0;
        for (BlockPos point : kept) {
            int found = -1;
            for (int i = cursor; i < n; i++) {
                if (nodes.get(i).equals(point)) {
                    found = i;
                    break;
                }
            }
            if (found < 0) return kept;   // 对不上就放弃，绝不猜
            keptFlag[found] = true;
            cursor = found + 1;
        }
        int keptCount = kept.size();
        while (keptCount < minPoints) {
            int bestIndex = -1;
            double bestDeviation = -1.0D;
            int previousKept = -1;
            for (int i = 0; i < n; i++) {
                if (!keptFlag[i]) continue;
                if (previousKept >= 0 && i - previousKept > 1) {
                    BlockPos a = nodes.get(previousKept);
                    BlockPos b = nodes.get(i);
                    for (int k = previousKept + 1; k < i; k++) {
                        double deviation = perpendicularDistance(nodes.get(k), a, b);
                        if (deviation > bestDeviation) {
                            bestDeviation = deviation;
                            bestIndex = k;
                        }
                    }
                }
                previousKept = i;
            }
            if (bestIndex < 0 || bestDeviation <= 1.0E-9D) break;   // 已无可放回的点
            keptFlag[bestIndex] = true;
            keptCount++;
        }
        List<BlockPos> out = new ArrayList<>(keptCount);
        for (int i = 0; i < n; i++) {
            if (keptFlag[i]) out.add(nodes.get(i));
        }
        return out;
    }

    static double perpendicularDistance(BlockPos point, BlockPos a, BlockPos b) {
        double ax = a.getX();
        double az = a.getZ();
        double dx = b.getX() - ax;
        double dz = b.getZ() - az;
        double lenSq = dx * dx + dz * dz;
        double x = point.getX();
        double z = point.getZ();
        if (lenSq < 1.0E-9D) {
            return Math.hypot(x - ax, z - az);
        }
        double t = Math.max(0.0D, Math.min(1.0D, ((x - ax) * dx + (z - az) * dz) / lenSq));
        return Math.hypot(x - (ax + t * dx), z - (az + t * dz));
    }

    /**
     * Douglas-Peucker（迭代栈实现，避免深递归）。
     *
     * <p>只删「到保留折线的垂直距离 ≤ tolerance」的点，保留点的 XZ 与 Y 都是原始值，
     * 因此在容差内的几何变化有严格上界。</p>
     */
    static List<BlockPos> simplifyPath(List<BlockPos> nodes, double tolerance) {
        int n = nodes.size();
        if (n < 3) return new ArrayList<>(nodes);
        boolean[] keep = new boolean[n];
        keep[0] = true;
        keep[n - 1] = true;
        java.util.ArrayDeque<int[]> stack = new java.util.ArrayDeque<>();
        stack.push(new int[]{0, n - 1});
        while (!stack.isEmpty()) {
            int[] span = stack.pop();
            int from = span[0], to = span[1];
            if (to - from < 2) continue;
            double ax = nodes.get(from).getX(), az = nodes.get(from).getZ();
            double dx = (double) nodes.get(to).getX() - ax;
            double dz = (double) nodes.get(to).getZ() - az;
            double length2 = dx * dx + dz * dz;
            double worst = -1.0D;
            int worstIndex = -1;
            for (int i = from + 1; i < to; i++) {
                double px = (double) nodes.get(i).getX() - ax;
                double pz = (double) nodes.get(i).getZ() - az;
                double distance;
                if (length2 <= 1.0E-9D) {
                    distance = Math.hypot(px, pz);
                } else {
                    double t = (px * dx + pz * dz) / length2;
                    if (t < 0.0D) t = 0.0D; else if (t > 1.0D) t = 1.0D;
                    distance = Math.hypot(px - t * dx, pz - t * dz);
                }
                if (distance > worst) {
                    worst = distance;
                    worstIndex = i;
                }
            }
            if (worstIndex >= 0 && worst > tolerance) {
                keep[worstIndex] = true;
                stack.push(new int[]{worstIndex, to});
                stack.push(new int[]{from, worstIndex});
            }
        }
        List<BlockPos> simplified = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (keep[i]) simplified.add(nodes.get(i));
        }
        return simplified;
    }

}
