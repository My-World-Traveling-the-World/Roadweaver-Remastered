/* 文件职责：将水平折线按给定路宽落列，保持每站归属、并列提示和空站锚点。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.postprocess.SplineHelper.Vec2d;
import java.util.*;

import static net.shiroha233.roadweaver.pathlogic.postprocess.SplineHelper.distToSegmentSq;

/** 单站重建和整段铺设按相同的路幅和投影范围分配施工列。 */
public final class PathWidthRasterizer {
    private PathWidthRasterizer() { }

    public static List<RoadSegmentPlacement> rasterizeStations(List<BlockPos> stations, int width) {
        if (stations == null || stations.size() < 2) return new ArrayList<>();
        List<Vec2d> points = new ArrayList<>(stations.size());
        List<Double> centerDists = new ArrayList<>(stations.size());
        double distance = 0.0D;
        for (int index = 0; index < stations.size(); index++) {
            BlockPos station = stations.get(index);
            points.add(new Vec2d(station.getX(), station.getZ()));
            if (index > 0) distance += points.get(index).dist(points.get(index - 1));
            centerDists.add(distance);
        }
        return rasterizeSegments(points, stations, centerDists, width);
    }

    /** 只重建选定站的铺面列；搜索近折返不能为每个邻居重复栅格化整条父链。 */
    public static RoadSegmentPlacement rasterizeStation(List<BlockPos> stations, int width, int station) {
        if (stations == null || stations.size() < 2 || station < 0 || station >= stations.size()) return null;
        for (int i = 1; i < stations.size(); i++) {
            var before = stations.get(i - 1);
            var after = stations.get(i);
            // 零长边会让累计距离的 hint 停留在更早站，兼容入口按正式全量归属回退。
            // 搜索相邻节点必有水平位移，不承担这条罕见兼容分支的重栅成本。
            if (before.getX() == after.getX() && before.getZ() == after.getZ()) {
                return rasterizeStations(stations, width).get(station);
            }
        }
        Set<BlockPos> columns = new HashSet<>();
        double halfWidth = width / 2.0D;
        double halfWidthSquared = halfWidth * halfWidth;
        int reach = projectionReach(width);
        var center = stations.get(station);
        // 投影边的两个端点都可能成为归属站，向前取边时还要包含以本站为终点的边。
        for (int edge = Math.max(0, station - reach - 1); edge <= Math.min(stations.size() - 2, station + reach); edge++) {
            var from = stations.get(edge);
            var to = stations.get(edge + 1);
            var a = new Vec2d(from.getX(), from.getZ());
            var b = new Vec2d(to.getX(), to.getZ());
            int minX = (int) Math.ceil(Math.min(a.x(), b.x()) - halfWidth);
            int maxX = (int) Math.floor(Math.max(a.x(), b.x()) + halfWidth);
            int minZ = (int) Math.ceil(Math.min(a.z(), b.z()) - halfWidth);
            int maxZ = (int) Math.floor(Math.max(a.z(), b.z()) + halfWidth);
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (distToSegmentSq(x, z, a, b) <= halfWidthSquared
                            && nearestCenter(x, z, stations, edge, reach, station) == station) {
                        columns.add(new BlockPos(x, 0, z));
                    }
                }
            }
        }
        if (columns.isEmpty()) columns.add(new BlockPos(center.getX(), 0, center.getZ()));
        return new RoadSegmentPlacement(center, new ArrayList<>(columns));
    }

    static List<RoadSegmentPlacement> rasterizeSegments(List<Vec2d> splinePoints,
                                                                 List<BlockPos> centers,
                                                                 List<Double> centerDists,
                                                                 int width) {
        // 站号连续且按顺序访问，用列表避免每个落列查询的整数装箱和散列表节点。
        List<Set<BlockPos>> segmentedBlocks = new ArrayList<>(centers.size());
        for (int i = 0; i < centers.size(); i++) segmentedBlocks.add(new HashSet<>());

        double halfWidth = width / 2.0;
        int reach = projectionReach(width);
        double halfWidthSq = halfWidth * halfWidth;
        double pathDist = 0;
        int currentCenterIdx = 0;
        // 查询坐标只在本次调用内复用，集合仍持有不可变坐标，避免重复命中列也分配对象。
        BlockPos.MutableBlockPos lookup = new BlockPos.MutableBlockPos();

        for (int i = 0; i < splinePoints.size() - 1; i++) {
            Vec2d pStart = splinePoints.get(i), pEnd = splinePoints.get(i + 1);
            pathDist += pStart.dist(pEnd);
            while (currentCenterIdx < centerDists.size() - 1 && centerDists.get(currentCenterIdx + 1) < pathDist) {
                currentCenterIdx++;
            }

            int minX = (int) Math.floor(Math.min(pStart.x(), pEnd.x()) - halfWidth - 1);
            int maxX = (int) Math.ceil(Math.max(pStart.x(), pEnd.x()) + halfWidth + 1);
            int minZ = (int) Math.floor(Math.min(pStart.z(), pEnd.z()) - halfWidth - 1);
            int maxZ = (int) Math.ceil(Math.max(pStart.z(), pEnd.z()) + halfWidth + 1);

            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (distToSegmentSq(x, z, pStart, pEnd) <= halfWidthSq) {
                        int station = nearestCenter(x, z, centers, currentCenterIdx, reach);
                        Set<BlockPos> blocks = segmentedBlocks.get(station);
                        lookup.set(x, 0, z);
                        if (!blocks.contains(lookup)) blocks.add(new BlockPos(x, 0, z));
                    }
                }
            }
        }

        List<RoadSegmentPlacement> out = new ArrayList<>();
        for (int i = 0; i < centers.size(); i++) {
            BlockPos center = centers.get(i);
            Set<BlockPos> blocks = segmentedBlocks.get(i);
            // 重合站也要保持一站一段；无列归属时保留中心锚点，避免重建段数改变。
            if (blocks.isEmpty()) blocks.add(new BlockPos(center.getX(), 0, center.getZ()));
            out.add(new RoadSegmentPlacement(center, new ArrayList<>(blocks)));
        }
        return out;
    }

    static void assignToNearestCenter(int x, int z, List<BlockPos> centers,
                                               int hint, Map<Integer, Set<BlockPos>> segmentedBlocks) {
        // 保留原包内入口，外部夹具和调用方继续使用相同的归属算法。
        segmentedBlocks.get(nearestCenter(x, z, centers, hint, 2)).add(new BlockPos(x, 0, z));
    }

    private static int projectionReach(int width) {
        // 七格及更宽的路面会覆盖三站以外的列。固定只看两站会把直路同一列分给相邻两站。
        return Math.max(2, width / 2);
    }

    /** 本站能接收后方第 reach 条边的列，该边还会与再后方 reach 条边比较归属。 */
    public static int followingStationsForOwnership(int width) {
        return 2 * projectionReach(width) + 1;
    }

    private static int nearestCenter(int x, int z, List<BlockPos> centers, int hint, int reach) {
        return nearestCenter(x, z, centers, hint, reach, -1);
    }

    private static int nearestCenter(int x, int z, List<BlockPos> centers, int hint, int reach, int requestedStation) {
        int bestIdx = hint;
        double bestDistSq = Double.MAX_VALUE;
        int searchStart = Math.max(0, hint - reach);
        int searchEnd = Math.min(centers.size() - 2, hint + reach);

        for (int seg = searchStart; seg <= searchEnd; seg++) {
            BlockPos a = centers.get(seg), b = centers.get(seg + 1);
            double ax = a.getX(), az = a.getZ(), dx = b.getX() - ax, dz = b.getZ() - az;
            double lenSq = dx * dx + dz * dz;
            double t = (lenSq < 1e-9) ? 0.0
                    : Math.max(0.0, Math.min(1.0, ((x - ax) * dx + (z - az) * dz) / lenSq));
            double projX = ax + t * dx, projZ = az + t * dz;
            double dSq = (x - projX) * (x - projX) + (z - projZ) * (z - projZ);
            int candidateIndex = (t < 0.5) ? seg : Math.min(seg + 1, centers.size() - 1);
            int currentDistance = Math.abs(bestIdx - hint);
            int candidateDistance = Math.abs(candidateIndex - hint);
            // 等距交叉优先当前站序附近的归属，不能按全局索引抢走另一遍经过的路面。
            if (dSq < bestDistSq - 1.0E-9D
                    || (Math.abs(dSq - bestDistSq) <= 1.0E-9D && candidateDistance < currentDistance)) {
                bestDistSq = dSq;
                bestIdx = candidateIndex;
            }
            // 单站重建只关心本站是否获列。扫过其两侧的边后，后续投影只能把列分给更晚的站。
            if (requestedStation >= 0 && seg >= requestedStation && bestIdx != requestedStation) return -1;
        }
        return bestIdx;
    }

}
