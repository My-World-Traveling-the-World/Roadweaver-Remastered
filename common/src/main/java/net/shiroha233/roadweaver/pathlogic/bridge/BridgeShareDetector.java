/* 文件职责：从桥段中心线识别可能共享跨越位置的平行桥。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;

/**
 * 按桥段各站中心的水平坐标检查三项条件。采样最近距离须在半径内，
 * 半径内的重叠站数须达到下限，整体方向的绝对点积须达到平行阈值。
 * 后两项分别排除只在桥头靠近和横向交叉的情形。此处只报告几何关系，忽略水体和桥面高差。
 */
public final class BridgeShareDetector {

    /** 默认水平距离上限（格），包含边界。 */
    public static final int DEFAULT_RADIUS = 24;
    /** 默认最小重叠站数，允许命中站不连续。 */
    public static final int DEFAULT_MIN_OVERLAP_STATIONS = 6;
    /** 对侧折线的采样上限，另一侧逐站扫描。 */
    private static final int MAX_SAMPLES = 64;

    /** 最小平行度，取单位方向向量的绝对点积，同向与反向等价。 */
    public static final double DEFAULT_MIN_PARALLEL_DOT = 0.90D;

    private BridgeShareDetector() {}

    /**
     * 两个方向的采样结果合并为一份报告。
     * @param shares 是否同时满足三项共享条件
     * @param minDistance 采样水平距离的最小值（格，四舍五入），未精判时为 {@link Integer#MAX_VALUE}
     * @param overlapStations 两次扫描中较大的命中站数，每次按未取整距离判断
     */
    public record Report(boolean shares, int minDistance, int overlapStations) {
        static Report none() {
            return new Report(false, Integer.MAX_VALUE, 0);
        }
    }

    public static Report detect(List<BlockPos> a, List<BlockPos> b) {
        return detect(a, b, DEFAULT_RADIUS, DEFAULT_MIN_OVERLAP_STATIONS);
    }

    public static Report detect(List<BlockPos> a, List<BlockPos> b, int radius, int minOverlapStations) {
        if (a == null || b == null || a.size() < 2 || b.size() < 2) return Report.none();
        if (!mayOverlap(a, b, radius)) return Report.none();
        return detectOverlapping(a, b, radius, minOverlapStations);
    }

    // 批合并已经用缓存的包围盒预筛；这里直接精判，避免再次扫描桥站。
    static Report detectOverlapping(List<BlockPos> a, List<BlockPos> b, int radius, int minOverlapStations) {
        int limit = Math.max(1, radius);
        List<BlockPos> bSamples = sample(b, MAX_SAMPLES);
        List<BlockPos> aSamples = sample(a, MAX_SAMPLES);

        // 轮流以一侧全量站点对另一侧样本，单次扫描同时收集最近距离和命中站数。
        DistanceScan forward = scanDistances(a, bSamples, limit);
        DistanceScan backward = scanDistances(b, aSamples, limit);
        int minDistance = Math.min(forward.minDistance(), backward.minDistance());
        int overlap = Math.max(forward.overlapStations(), backward.overlapStations());

        boolean shares = minDistance <= limit
                && overlap >= Math.max(1, minOverlapStations)
                && parallelDot(a, b) >= DEFAULT_MIN_PARALLEL_DOT;
        return new Report(shares, minDistance, overlap);
    }

    /**
     * 将两侧各自的有效相邻站水平位移累加、归一化，再取点积绝对值。
     * 站点齐全时位移和等于首尾弦向量，缺站时跳过与空站相邻的边。
     * 任一侧净位移接近零时返回零。
     */
    public static double parallelDot(List<BlockPos> a, List<BlockPos> b) {
        double[] da = averageHeading(a);
        double[] db = averageHeading(b);
        if (da == null || db == null) return 0.0D;
        return Math.abs(da[0] * db[0] + da[1] * db[1]);
    }

    private static double[] averageHeading(List<BlockPos> stations) {
        if (stations == null || stations.size() < 2) return null;
        double sx = 0.0D;
        double sz = 0.0D;
        for (int i = 1; i < stations.size(); i++) {
            BlockPos p = stations.get(i - 1);
            BlockPos q = stations.get(i);
            if (p == null || q == null) continue;
            sx += q.getX() - p.getX();
            sz += q.getZ() - p.getZ();
        }
        double len = Math.hypot(sx, sz);
        if (len < 1e-9D) return null;
        return new double[]{sx / len, sz / len};
    }

    /**
     * 水平包围盒在任一轴上的间隔大于半径时跳过精判。批次检查可复用预先计算的盒。
     */
    public static boolean mayOverlap(List<BlockPos> a, List<BlockPos> b, int radius) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        return overlapsPrepared(bbox(a), bbox(b), radius);
    }

    // 半径边界也参与精判，不能因改用包围盒缓存漏掉刚好相隔半径的桥。
    static boolean overlapsPrepared(Bounds a, Bounds b, int radius) {
        int expand = Math.max(0, radius);
        return a.minX() - expand <= b.maxX() && b.minX() - expand <= a.maxX()
                && a.minZ() - expand <= b.maxZ() && b.minZ() - expand <= a.maxZ();
    }

    record Bounds(int minX, int minZ, int maxX, int maxZ) {}

    static Bounds bbox(List<BlockPos> stations) {
        int minX = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (BlockPos p : stations) {
            if (p == null) continue;
            int x = p.getX();
            int z = p.getZ();
            if (x < minX) minX = x;
            if (z < minZ) minZ = z;
            if (x > maxX) maxX = x;
            if (z > maxZ) maxZ = z;
        }
        if (minX == Integer.MAX_VALUE) return new Bounds(0, 0, -1, -1);
        return new Bounds(minX, minZ, maxX, maxZ);
    }

    /** 等间隔取至多 {@code max} 个点，首末必取。 */
    static List<BlockPos> sample(List<BlockPos> stations, int max) {
        List<BlockPos> out = new ArrayList<>(Math.min(max, stations.size()));
        if (stations.size() <= max) {
            out.addAll(stations);
            return out;
        }
        for (int i = 0; i < max; i++) {
            int index = (int) Math.round((double) i * (stations.size() - 1) / (max - 1));
            out.add(stations.get(Math.min(stations.size() - 1, index)));
        }
        return out;
    }

    /** 同次扫描的几何统计，不携带世界对象或跨批次缓存。 */
    record DistanceScan(int minDistance, int overlapStations) {}

    /** 每站最近距离与全局最近距离共用一次遍历，保留原开方、四舍五入和闭区间判据。 */
    static DistanceScan scanDistances(List<BlockPos> whole, List<BlockPos> samples, int limit) {
        double best = Double.MAX_VALUE;
        int overlap = 0;
        for (BlockPos p : whole) {
            boolean touches = false;
            for (BlockPos q : samples) {
                double d = xzDistance(p, q);
                if (d < best) best = d;
                if (d <= limit) touches = true;
            }
            if (touches) overlap++;
        }
        int minimum = best == Double.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.round(best);
        return new DistanceScan(minimum, overlap);
    }

    private static double xzDistance(BlockPos a, BlockPos b) {
        double dx = (double) a.getX() - b.getX();
        double dz = (double) a.getZ() - b.getZ();
        return Math.sqrt(dx * dx + dz * dz);
    }
}
