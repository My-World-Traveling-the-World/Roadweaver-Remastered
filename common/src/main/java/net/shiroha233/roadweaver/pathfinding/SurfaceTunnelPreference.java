/* 文件职责：整段可走缓坡地表时，不把山体突起直接当成隧道。 */
package net.shiroha233.roadweaver.pathfinding;

import java.util.List;
import java.util.function.IntPredicate;

final class SurfaceTunnelPreference {
    private static final double GRADE_WINDOW_BLOCKS = 16.0D;
    private SurfaceTunnelPreference() {}

    static boolean canUseSurface(double[] distance, List<Integer> targetY,
                                 int first, int last, double softGrade, IntPredicate landAndFits) {
        double grade = Math.max(0.0D, softGrade);
        for (int i = first; i <= last; i++) {
            if (!landAndFits.test(i)) return false;
            // 逐站回看至首个满十六格的区间，短山脊的上坡和下坡不能互相抵消。
            // 每段保留一格量化容差，使用包络判定已经计算的水平里程。
            for (int left = i - 1; left >= first; left--) {
                double length = distance[i] - distance[left];
                long rise = Math.abs((long) targetY.get(i) - targetY.get(left));
                if (rise > 1.0D + length * grade) return false;
                if (length >= GRADE_WINDOW_BLOCKS) break;
            }
        }
        return true;
    }
}
