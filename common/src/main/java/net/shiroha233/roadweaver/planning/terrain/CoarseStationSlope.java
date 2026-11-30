/* 文件职责：一格网格的整数坡面与草图高程包络使用相同的舍入口径。 */
package net.shiroha233.roadweaver.planning.terrain;

final class CoarseStationSlope {
    private static final int UNIT = 1_000_000_000;

    private CoarseStationSlope() {}

    static int allowance(double grade, boolean byArc, boolean diagonal, int perTwo) {
        // 按弧长时斜边可以更长。两站的预算仍受最终整数坡限约束。
        double distance = byArc && diagonal ? Math.sqrt(2.0D) : 1.0D;
        double gradeLimit = perTwo > 0 ? Math.min(1.0D, perTwo * 0.5D) : 1.0D;
        return (int) Math.round(Math.min(gradeLimit, grade * distance) * UNIT);
    }

    static int advance(int excess, int delta, int allowance) {
        // 记录最吃紧窗口超出连续坡面的量，允许整数台阶向上取一格。反向一步会先抵消旧的同向高差。
        if (delta > 0) return Math.max(0, excess) + UNIT - allowance;
        if (delta < 0) return Math.min(0, excess) - UNIT + allowance;
        return excess > 0 ? Math.max(0, excess - allowance) : Math.min(0, excess + allowance);
    }

    static boolean isReachable(int excess) {
        return Math.abs(excess) < UNIT;
    }

    static void upperEnvelope(double[] heights, int start, int end, int[] allowances) {
        // 两次扫描等价于取所有「原上界＋距离×坡率」的最小值。只在整窗传播后向上取整。
        for (int i = start; i < end; i++) heights[i] *= UNIT;
        for (int i = start + 1; i < end; i++) heights[i] = Math.min(heights[i], heights[i - 1] + allowances[i]);
        for (int i = end - 2; i >= start; i--) heights[i] = Math.min(heights[i], heights[i + 1] + allowances[i + 1]);
        for (int i = start; i < end; i++) heights[i] = Math.ceil(heights[i] / UNIT);
    }

    static void constrainDryGrades(int[] heights, boolean[] wet, int[] allowances) {
        double[] envelope = new double[heights.length];
        for (int i = 0; i < heights.length; i++) envelope[i] = heights[i];
        // 水域自己决定跨越标高，地形坡面只在每个连续陆段内传播。
        for (int start = 0; start < heights.length; ) {
            if (wet[start]) {
                start++;
                continue;
            }
            int end = start + 1;
            while (end < heights.length && !wet[end]) end++;
            upperEnvelope(envelope, start, end, allowances);
            for (int i = start; i < end; i++) heights[i] = (int) envelope[i];
            start = end;
        }
    }
}
