/* 文件职责：让局部搜索比较窗口外路腿，草稿高度只影响造价，不能直接裁掉可调坡方案。 */
package net.shiroha233.roadweaver.planning.terrain;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;

final class ExteriorRouteContext implements AccurateGradeRepairPlanner.EdgeObstacle {
    private static final int TILE_SIZE = 16;
    private static final double CONFLICT_COST = 90.0D;

    private record Edge(BlockPos from, BlockPos to, boolean entry, double distanceToJoin) {}

    private final AccurateGradeRepairPlanner.EdgeObstacle obstacle;
    private final Long2ObjectOpenHashMap<List<Edge>> nearby = new Long2ObjectOpenHashMap<>();
    private final BlockPos start;
    private final BlockPos end;
    private final BlockPos beforeStart;
    private final BlockPos afterEnd;
    private final int sectionWidth;
    private final int clearance;
    private int edgeCount;
    private long queries;
    private long penalized;
    private double peakCost;

    ExteriorRouteContext(List<BlockPos> path, int from, int to, int width, boolean tunnel,
            AccurateGradeRepairPlanner.EdgeObstacle obstacle) {
        this.obstacle = obstacle;
        start = path.get(from);
        end = path.get(to);
        beforeStart = from > 0 ? path.get(from - 1) : null;
        afterEnd = to + 1 < path.size() ? path.get(to + 1) : null;
        sectionWidth = Math.max(1, width) + (tunnel ? 4 : 0);
        clearance = tunnel ? RoadTunnelBuilder.roofOffset() + 4 : CoarseHeightAwarePlanner.foldClearance();
        double distance = 0.0D;
        for (int i = from - 1; i >= 0; i--) {
            add(new Edge(path.get(i), path.get(i + 1), true, distance));
            distance += horizontal(path.get(i), path.get(i + 1));
        }
        distance = 0.0D;
        for (int i = to; i + 1 < path.size(); i++) {
            add(new Edge(path.get(i), path.get(i + 1), false, distance));
            distance += horizontal(path.get(i), path.get(i + 1));
        }
    }

    private void add(Edge edge) {
        int minX = Math.floorDiv(Math.min(edge.from().getX(), edge.to().getX()) - sectionWidth, TILE_SIZE);
        int maxX = Math.floorDiv(Math.max(edge.from().getX(), edge.to().getX()) + sectionWidth, TILE_SIZE);
        int minZ = Math.floorDiv(Math.min(edge.from().getZ(), edge.to().getZ()) - sectionWidth, TILE_SIZE);
        int maxZ = Math.floorDiv(Math.max(edge.from().getZ(), edge.to().getZ()) + sectionWidth, TILE_SIZE);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) nearby.computeIfAbsent(Bounds.key(x, z), ignored -> new ArrayList<>()).add(edge);
        }
        edgeCount++;
    }

    @Override
    public boolean blocked(BlockPos from, BlockPos to) {
        return obstacle.blocked(from, to);
    }

    @Override
    public double penalty(BlockPos from, BlockPos to) {
        return penalty(from, to, Double.NaN);
    }

    @Override
    public double penalty(BlockPos from, BlockPos to, double travelled) {
        queries++;
        // 后续折回入口不能继续借用起步豁免。只有尚未明显绕离起点直达走廊时视为初始接坡。
        boolean entryApproach = Double.isFinite(travelled)
                ? travelled <= horizontal(start, from) + 1.0D : from.equals(start);
        // 粗边中点也参与造价，避免两格或四格网格直接跨过窗口外路腿。
        double risk = Math.max(riskAt(from.getX(), from.getY(), from.getZ(), entryApproach),
                riskAt(to.getX(), to.getY(), to.getZ(), entryApproach));
        risk = Math.max(risk, riskAt((from.getX() + (double) to.getX()) / 2.0D,
                (from.getY() + (double) to.getY()) / 2.0D, (from.getZ() + (double) to.getZ()) / 2.0D, entryApproach));
        double added = CONFLICT_COST * horizontal(from, to) * risk;
        if (added > 0.0D) {
            penalized++;
            peakCost = Math.max(peakCost, added);
        }
        return obstacle.penalty(from, to, travelled) + added;
    }

    private double riskAt(double x, double y, double z, boolean entryApproach) {
        var edges = nearby.get(Bounds.key(Math.floorDiv((int) Math.floor(x), TILE_SIZE),
                Math.floorDiv((int) Math.floor(z), TILE_SIZE)));
        if (edges == null) return 0.0D;
        double risk = 0.0D;
        for (int i = 0; i < edges.size(); i++) {
            var edge = edges.get(i);
            if (continuesAtJoin(edge, x, z, entryApproach)) continue;
            double dx = edge.to().getX() - (double) edge.from().getX();
            double dz = edge.to().getZ() - (double) edge.from().getZ();
            double lengthSquared = dx * dx + dz * dz;
            double t = lengthSquared == 0.0D ? 0.0D
                    : Math.clamp(((x - edge.from().getX()) * dx + (z - edge.from().getZ()) * dz) / lengthSquared, 0.0D, 1.0D);
            double distance = Math.hypot(x - edge.from().getX() - t * dx, z - edge.from().getZ() - t * dz);
            if (distance >= sectionWidth) continue;
            double oldY = edge.from().getY() + t * (edge.to().getY() - (double) edge.from().getY());
            double separation = Math.abs(y - oldY);
            if (separation < 2.0D || separation >= clearance) continue;
            risk = Math.max(risk, (1.0D - distance / sectionWidth) * (clearance - separation) / clearance);
        }
        return risk;
    }

    private boolean continuesAtJoin(Edge edge, double x, double z, boolean entryApproach) {
        if (edge.distanceToJoin() > sectionWidth) return false;
        if (edge.entry() && !entryApproach) return false;
        BlockPos join = edge.entry() ? start : end;
        BlockPos neighbor = edge.entry() ? beforeStart : afterEnd;
        if (neighbor == null) return false;
        // 正常从接点向窗口内部延续时避免惩罚入口；折回到外腿一侧仍参与比选。
        double forwardX = edge.entry() ? join.getX() - (double) neighbor.getX() : neighbor.getX() - (double) join.getX();
        double forwardZ = edge.entry() ? join.getZ() - (double) neighbor.getZ() : neighbor.getZ() - (double) join.getZ();
        double projection = (x - join.getX()) * forwardX + (z - join.getZ()) * forwardZ;
        return edge.entry() ? projection >= 0.0D : projection <= 0.0D;
    }

    private static double horizontal(BlockPos from, BlockPos to) {
        return Math.hypot(to.getX() - (double) from.getX(), to.getZ() - (double) from.getZ());
    }

    int edgeCount() { return edgeCount; }
    long queries() { return queries; }
    long penalized() { return penalized; }
    double peakCost() { return peakCost; }
}
