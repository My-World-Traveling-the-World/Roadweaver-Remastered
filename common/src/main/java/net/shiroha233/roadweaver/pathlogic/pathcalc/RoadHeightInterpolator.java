/* 文件职责：在道路中心线局部窗口内插值路面高度，避免铺路热路径扫描整条道路。 */
package net.shiroha233.roadweaver.pathlogic.pathcalc;

import java.util.List;
import java.util.function.IntPredicate;
import net.minecraft.core.BlockPos;

/**
 * 道路高度插值器
 */
public final class RoadHeightInterpolator {
    private static final int LOCAL_SEGMENT_RADIUS = 2;

    private RoadHeightInterpolator() {}

    public static int getInterpolatedY(int x, int z, List<BlockPos> centers, int[] targetY) {
        if (centers == null || centers.isEmpty() || targetY == null || targetY.length == 0) {
            return 64;
        }
        
        int n = centers.size();
        if (n == 1 || targetY.length == 1) {
            return targetY[0];
        }
        
        if (targetY.length != n) {
            return targetY[0];
        }
        
        ProjectionResult proj = findNearestProjection(x, z, centers, 0, n - 2);
        return interpolateY(proj.segmentIndex, proj.t, targetY);
    }

    public static int getInterpolatedYNear(int x,
                                           int z,
                                           List<BlockPos> centers,
                                           int[] targetY,
                                           int segmentIndex,
                                           int radius) {
        if (centers == null || centers.isEmpty() || targetY == null || targetY.length == 0) {
            return 64;
        }
        int size = Math.min(centers.size(), targetY.length);
        if (size == 1) return targetY[0];
        if (size != centers.size() || size != targetY.length) return targetY[0];

        // 局修会为候选断面反复取高，直接插值以省去临时投影记录对象。
        int searchRadius = Math.max(1, radius);
        int anchor = Math.max(0, Math.min(size - 2, segmentIndex));
        int searchStart = Math.max(0, anchor - searchRadius);
        int searchEnd = Math.min(size - 2, anchor + searchRadius);
        int bestSegment = searchStart;
        double bestT = 0.0D;
        double bestDistSq = Double.MAX_VALUE;

        for (int index = searchStart; index <= searchEnd; index++) {
            BlockPos start = centers.get(index);
            BlockPos end = centers.get(index + 1);
            double dx = end.getX() - start.getX();
            double dz = end.getZ() - start.getZ();
            double lengthSquared = dx * dx + dz * dz;
            double t = lengthSquared < 1e-9D ? 0.0D
                    : ((x - start.getX()) * dx + (z - start.getZ()) * dz) / lengthSquared;
            t = Math.max(0.0D, Math.min(1.0D, t));

            double projectedX = start.getX() + t * dx;
            double projectedZ = start.getZ() + t * dz;
            double offsetX = x - projectedX;
            double offsetZ = z - projectedZ;
            double distanceSquared = offsetX * offsetX + offsetZ * offsetZ;
            if (distanceSquared < bestDistSq) {
                bestDistSq = distanceSquared;
                bestSegment = index;
                bestT = t;
            }
        }

        return interpolateY(bestSegment, bestT, targetY);
    }

    /** 洞壳争用要约束本列实际取高的两端，不能只固定报错站自身。 */
    public static int nearestProjectionEdgeNear(int x, int z, List<BlockPos> centers, int station, int radius) {
        if (centers == null || centers.size() < 2) return -1;
        return findNearestProjectionNear(x, z, centers, station, radius).segmentIndex();
    }

    private static ProjectionResult findNearestProjectionNear(int x, int z, List<BlockPos> centers,
            int station, int radius) {
        int searchRadius = Math.max(1, radius);
        int anchor = Math.max(0, Math.min(centers.size() - 2, station));
        return findNearestProjection(x, z, centers, Math.max(0, anchor - searchRadius),
                Math.min(centers.size() - 2, anchor + searchRadius));
    }

    /** 端点只取本站高度，边内插值同时受两站影响。 */
    public record ProjectionResult(int segmentIndex, double t) {
        public int firstStation() { return t == 1.0 ? segmentIndex + 1 : segmentIndex; }
        public int lastStation() { return t == 0.0 ? segmentIndex : segmentIndex + 1; }
    }

    /** 洞壁和路肩沿用路缘的投影，求坡与施工必须选择同一条局部边。 */
    public static ProjectionResult pavingProjection(BlockPos column, int station, List<BlockPos> centers) {
        return findNearestProjectionNear(column.getX(), column.getZ(), centers, station, LOCAL_SEGMENT_RADIUS);
    }

    private static ProjectionResult findNearestProjection(int x,
                                                          int z,
                                                          List<BlockPos> centers,
                                                          int searchStart,
                                                          int searchEnd) {
        int bestSegment = searchStart;
        double bestT = 0.0;
        double bestDistSq = Double.MAX_VALUE;
        
        for (int i = searchStart; i <= searchEnd; i++) {
            BlockPos a = centers.get(i);
            BlockPos b = centers.get(i + 1);
            
            double ax = a.getX();
            double az = a.getZ();
            double bx = b.getX();
            double bz = b.getZ();
            
            double dx = bx - ax;
            double dz = bz - az;
            double lenSq = dx * dx + dz * dz;
            
            double t;
            if (lenSq < 1e-9) {
                t = 0.0;
            } else {
                t = ((x - ax) * dx + (z - az) * dz) / lenSq;
                t = Math.max(0.0, Math.min(1.0, t));
            }
            
            double projX = ax + t * dx;
            double projZ = az + t * dz;
            double distSq = (x - projX) * (x - projX) + (z - projZ) * (z - projZ);
            
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                bestSegment = i;
                bestT = t;
            }
        }
        
        return new ProjectionResult(bestSegment, bestT);
    }

    private static int interpolateY(int segmentIndex, double t, int[] targetY) {
        int y0 = targetY[segmentIndex];
        int y1 = targetY[segmentIndex + 1];
        double interpolated = y0 + t * (y1 - y0);
        return (int) Math.round(interpolated);
    }

    /** 判定本站是否值得逐列投影。搜索范围与半格取高共用，末站锚定最后一条边。 */
    public static boolean hasTransitionEdge(int station, int centerCount, IntPredicate eligibleEdge) {
        int anchor = Math.min(centerCount - 2, station);
        int last = Math.min(centerCount - 2, anchor + LOCAL_SEGMENT_RADIUS);
        for (int edge = Math.max(0, anchor - LOCAL_SEGMENT_RADIUS); edge <= last; edge++) {
            if (eligibleEdge.test(edge)) return true;
        }
        return false;
    }

    /** 沿整数铺面的同一局部投影取半格，调用方限定哪些边可以使用半砖。 */
    public static int getDiagonalTransitionHalfY(BlockPos column, int station,
            List<BlockPos> centers, int[] profile, IntPredicate eligibleEdge) {
        return getDiagonalTransitionHalfY(column, station, centers, profile, eligibleEdge, false);
    }

    public static int getDiagonalTransitionHalfY(BlockPos column, int station,
            List<BlockPos> centers, int[] profile, IntPredicate eligibleEdge, boolean includeEndpoints) {
        int anchor = Math.min(centers.size() - 2, station);
        var projection = findNearestProjection(column.getX(), column.getZ(), centers,
                Math.max(0, anchor - LOCAL_SEGMENT_RADIUS),
                Math.min(centers.size() - 2, anchor + LOCAL_SEGMENT_RADIUS));
        int edge = projection.segmentIndex();
        if (!eligibleEdge.test(edge)) return Integer.MIN_VALUE;
        double t = projection.t();
        // 稀疏普通坡的端点也按整格定稿落脚，额外抬半格会让下一列中间半砖落差达到一格。
        if (!includeEndpoints && (t <= 0 || t >= 1)) return Integer.MIN_VALUE;
        return (int) Math.round(2.0 * (profile[edge] + t * (profile[edge + 1] - profile[edge])));
    }

    /** 共列按同一路腿的最近定稿站取高程，防止按当前横断面压平后互相覆盖半砖。 */
    public static int[] stationPavingHeights(List<BlockPos> positions, int station,
            List<BlockPos> centers, int[] profile) {
        if (!usesStationPavingOwner(positions, station, centers, profile)) {
            return batchInterpolate(positions, station, centers, profile);
        }
        int[] heights = new int[positions.size()];
        for (int column = 0; column < positions.size(); column++) {
            int owner = findStationPavingOwner(positions.get(column), positions.size(), station, centers, profile);
            heights[column] = profile[owner];
        }
        return heights;
    }

    /** 普通铺面争用需约束真实取高站；已裁掉中心的片段仍走投影，返回 -1 交原投影支撑处理。 */
    public static int stationPavingOwner(BlockPos column, List<BlockPos> positions, int station,
            List<BlockPos> centers, int[] profile) {
        if (column == null || !usesStationPavingOwner(positions, station, centers, profile)) return -1;
        return findStationPavingOwner(column, positions.size(), station, centers, profile);
    }

    private static boolean usesStationPavingOwner(List<BlockPos> positions, int station,
            List<BlockPos> centers, int[] profile) {
        if (positions == null || positions.isEmpty() || profile == null || centers == null
                || profile.length != centers.size() || profile.length == 0) return false;
        var center = centers.get(Math.max(0, Math.min(station, centers.size() - 1)));
        // 中心列已裁给其它道路的片段沿用原逐列插值，避免更改已有路口的实际接驳高程。
        return positions.stream().anyMatch(p -> p.getX() == center.getX() && p.getZ() == center.getZ());
    }

    private static int findStationPavingOwner(BlockPos column, int columnCount, int station,
            List<BlockPos> centers, int[] profile) {
        int anchor = Math.max(0, Math.min(station, centers.size() - 1));
        int radius = Math.max(LOCAL_SEGMENT_RADIUS, columnCount);
        int first = Math.max(0, station - radius), last = Math.min(centers.size() - 1, station + radius);
        int owner = anchor;
        long nearest = Long.MAX_VALUE;
        for (int index = first; index <= last; index++) {
            // 共列只共享相邻铺面高程，同列上方或下方的独立路腿仍使用各自定稿层。
            if (Math.abs((long) profile[index] - profile[anchor]) > 2) continue;
            long dx = (long) centers.get(index).getX() - column.getX();
            long dz = (long) centers.get(index).getZ() - column.getZ();
            long distance = dx * dx + dz * dz;
            if (distance < nearest) {
                nearest = distance;
                owner = index;
            }
        }
        return owner;
    }

    public static int[] batchInterpolate(List<BlockPos> positions, 
                                         int segmentIndex,
                                         List<BlockPos> centers, 
                                         int[] targetY) {
        if (positions == null || positions.isEmpty()) {
            return new int[0];
        }
        if (centers == null || targetY == null || centers.size() < 2 || centers.size() != targetY.length) {
            return new int[positions.size()];
        }
        
        int[] results = new int[positions.size()];
        for (int i = 0; i < positions.size(); i++) {
            ProjectionResult projection = pavingProjection(positions.get(i), segmentIndex, centers);
            results[i] = interpolateY(projection.segmentIndex, projection.t, targetY);
        }
        
        return results;
    }
}
