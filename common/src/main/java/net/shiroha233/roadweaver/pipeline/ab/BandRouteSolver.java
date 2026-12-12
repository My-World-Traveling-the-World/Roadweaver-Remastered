/* 文件职责：在给定两端点间求解网格路线，平滑主线并补接实际端点。 */
package net.shiroha233.roadweaver.pipeline.ab;

import java.util.ArrayList;
import java.util.List;

import net.shiroha233.roadweaver.band.BandEdgeClearance;
import net.shiroha233.roadweaver.band.BandResult;
import net.shiroha233.roadweaver.band.ElasticBandSolver;
import net.shiroha233.roadweaver.metric.ArrivalTimeField;
import net.shiroha233.roadweaver.metric.FastMarchingSolver;
import net.shiroha233.roadweaver.metric.FinslerMetric;
import net.shiroha233.roadweaver.topology.RoadNode;

/**
 * 路网规划由 {@code RoadPipeline} 根据测地边权选择最小生成森林。
 * 本类接收指定的端点对，完成单路平面几何求解，供生产寻路和离线对照使用。
 *
 * @see RouteSolver
 * @see net.shiroha233.roadweaver.pipeline.RoadPipeline
 */
public final class BandRouteSolver implements RouteSolver {
    private static final BandResult UNREACHABLE_BAND = new BandResult(List.of(), 0, 0.0, 0.0, 0.0);

    private final FinslerMetric metric;
    private final ElasticBandSolver bandSolver;

    public BandRouteSolver(FinslerMetric metric, ElasticBandSolver bandSolver) {
        if (metric == null) throw new IllegalArgumentException("metric 不能为 null");
        this.metric = metric;
        this.bandSolver = bandSolver == null ? ElasticBandSolver.defaults() : bandSolver;
    }

    @Override
    public SolverMode mode() {
        return SolverMode.BAND;
    }

    @Override
    public RouteSolution solve(RoadNode from, RoadNode to) {
        return solve(from, to, null);
    }

    /** 生产调用可传入精确禁行判据，补查粗采样遗漏的保护列。 */
    public RouteSolution solve(RoadNode from, RoadNode to, ElasticBandSolver.BlockedCheck exactBlock) {
        if (from == null || to == null) {
            throw new IllegalArgumentException("端点不能为 null");
        }
        if (!metric.terrain().contains(from.x(), from.z())
                || !metric.terrain().contains(to.x(), to.z())) {
            return RouteSolution.unreachable();
        }

        // 先尝试最近网格点，传播到目标格冻结即可回溯。
        // 端点偏离网格且接边失败时，精确禁行判据允许再检查周围可接入的格点。
        var marcher = new FastMarchingSolver(metric);
        var start = new BandResult.Point(from.x(), from.z());
        var end = new BandResult.Point(to.x(), to.z());
        var startGrid = nearestGrid(start);
        var endGrid = nearestGrid(end);
        boolean sameGrid = startGrid.equals(endGrid);
        List<BandResult.Point> points = List.of();
        if (sameGrid && clearConnector(start, end, metric, exactBlock)) {
            // 真实短边可能在村外，而两端吸附到的同一格点却在村内。
            points = start.equals(end) ? List.of(start) : List.of(start, end);
        } else if (canConnect(start, startGrid, exactBlock) && canConnect(end, endGrid, exactBlock)) {
            var field = marcher.solve(from.x(), from.z(), to.x(), to.z());
            points = trace(from, to, field, bandSolver, exactBlock).points();
        }
        if (points.isEmpty() && !sameGrid && exactBlock != null
                && (!start.equals(startGrid) || !end.equals(endGrid))) {
            points = traceThroughNearbyConnectors(from, to, start, end, marcher, exactBlock);
        }
        if (points.isEmpty()) return RouteSolution.unreachable();
        int n = points.size();
        int[] xs = new int[n];
        int[] zs = new int[n];
        for (int i = 0; i < n; i++) {
            xs[i] = points.get(i).x();
            zs[i] = points.get(i).z();
        }
        RouteMetrics metrics = RouteMetrics.from(xs, zs);
        return new RouteSolution(points.stream()
                .map(p -> new int[]{p.x(), p.z()})
                .toList(), metrics, true);
    }

    private List<BandResult.Point> traceThroughNearbyConnectors(RoadNode from, RoadNode to,
            BandResult.Point start, BandResult.Point end, FastMarchingSolver marcher,
            ElasticBandSolver.BlockedCheck exactBlock) {
        // 最近格可能在村界里。取包围实际点的网格四角，让合法接边进入同一次传播。
        int[][] starts = connectors(start, exactBlock);
        int[][] goals = connectors(end, exactBlock);
        if (starts.length == 0 || goals.length == 0) return List.of();
        var field = marcher.solveBetweenConnectors(starts, goals);
        int[] best = null;
        double bestTime = Double.POSITIVE_INFINITY;
        for (int[] goal : goals) {
            double time = field.at(goal[0], goal[1]);
            if (time < bestTime) {
                best = goal;
                bestTime = time;
            }
        }
        // 首个冻结目标的时间不高于其余目标的临时值，所以直接按最小时间取回溯终点。
        return best == null ? List.of() : trace(from, to, field, bandSolver, exactBlock, best[0], best[1]).points();
    }

    private int[][] connectors(BandResult.Point point, ElasticBandSolver.BlockedCheck exactBlock) {
        var terrain = metric.terrain();
        int step = terrain.step();
        long floorX = (long) point.x() - Math.floorMod((long) point.x() - terrain.minX(), step);
        long floorZ = (long) point.z() - Math.floorMod((long) point.z() - terrain.minZ(), step);
        long ceilX = floorX == point.x() ? floorX : Math.min((long) terrain.maxX(), floorX + step);
        long ceilZ = floorZ == point.z() ? floorZ : Math.min((long) terrain.maxZ(), floorZ + step);
        var result = new ArrayList<int[]>(4);
        for (long x = floorX; x <= ceilX; x += step) {
            for (long z = floorZ; z <= ceilZ; z += step) {
                int blockX = (int) x, blockZ = (int) z;
                if (canConnect(point, new BandResult.Point(blockX, blockZ), exactBlock)) {
                    result.add(new int[]{blockX, blockZ});
                }
            }
        }
        return result.toArray(int[][]::new);
    }

    private BandResult.Point nearestGrid(BandResult.Point point) {
        var ground = metric.terrain();
        int step = ground.step();
        int ix = Math.clamp(Math.round(((long) point.x() - ground.minX()) / (float) step), 0, ground.columns() - 1);
        int iz = Math.clamp(Math.round(((long) point.z() - ground.minZ()) / (float) step), 0, ground.rows() - 1);
        return new BandResult.Point(ground.minX() + ix * step, ground.minZ() + iz * step);
    }

    private boolean canConnect(BandResult.Point point, BandResult.Point grid, ElasticBandSolver.BlockedCheck exactBlock) {
        return metric.terrain().contains(grid.x(), grid.z()) && metric.isPassable(grid.x(), grid.z())
                && clearConnector(point, grid, metric, exactBlock);
    }

    /**
     * 从到达时间场回溯网格主线。真实端点到网格的短接线按方块查障碍，单独接在平滑主线两端。
     * {@code exactBlock} 补查只采样粗格的生产障碍场看不见的保护列。
     */
    public static BandResult trace(RoadNode from, RoadNode to, ArrivalTimeField field,
                                   ElasticBandSolver bandSolver, ElasticBandSolver.BlockedCheck exactBlock) {
        return trace(from, to, field, bandSolver, exactBlock, to.x(), to.z());
    }

    private static BandResult trace(RoadNode from, RoadNode to, ArrivalTimeField field,
            ElasticBandSolver bandSolver, ElasticBandSolver.BlockedCheck exactBlock, int gridX, int gridZ) {
        List<BandResult.Point> grid = field.pathTo(gridX, gridZ).stream().map(p -> new BandResult.Point(p[0], p[1])).toList();
        if (grid.isEmpty()) return UNREACHABLE_BAND;

        FinslerMetric metric = field.metric();
        BandResult.Point start = new BandResult.Point(from.x(), from.z()), end = new BandResult.Point(to.x(), to.z());
        BandResult.Point first = grid.getFirst(), last = grid.getLast();

        // 同一格的两个不同端点优先直连；被挡时仍可尝试两条合法短边经采样点绕开。
        if (grid.size() == 1 && clearConnector(start, end, metric, exactBlock)) {
            return new BandResult(start.equals(end) ? List.of(start) : List.of(start, end),
                    0, 0.0, 0.0, 0.0);
        }
        if (start.equals(end)) return UNREACHABLE_BAND; // 同坐标且被挡，没有可绕行的端点。
        if ((!start.equals(first) && !clearConnector(start, first, metric, exactBlock))
                || (!end.equals(last) && !clearConnector(last, end, metric, exactBlock))) {
            return UNREACHABLE_BAND;
        }

        // 投影同时检查粗格占用、真实边判据和生产入口传入的方块占用。
        ElasticBandSolver.BlockedCheck projectionBlock = (x, z) -> !metric.isPassable(x, z)
                || metric.blocksEdge(x, z, x, z) || exactBlock != null && exactBlock.blocked(x, z);
        BandResult band = bandSolver.smooth(grid, projectionBlock);
        if (crossesBlockedEdge(band.points(), metric, exactBlock)) {
            // 平滑可能切过窄禁带，回退到同次传播的网格路径并重置平滑诊断。
            double rawCurvature = ElasticBandSolver.discreteCurvature(grid);
            band = new BandResult(grid, 0, 0.0, rawCurvature, rawCurvature);
        }
        return attach(band, start, end);
    }

    private static BandResult attach(BandResult band, BandResult.Point start, BandResult.Point end) {
        boolean addStart = !start.equals(band.points().getFirst());
        boolean addEnd = !end.equals(band.points().getLast());
        if (!addStart && !addEnd) return band;
        List<BandResult.Point> points = new ArrayList<>(band.size() + 2);
        if (addStart) points.add(start);
        points.addAll(band.points());
        if (addEnd) points.add(end);
        // 实际端点已在线段上时，截去越过端点又原路折返的部分。非共线的绕障接点必须保留。
        if (addStart) trimOvershoot(points, 0, 1);
        if (addEnd) trimOvershoot(points, points.size() - 1, -1);
        // 曲率诊断仍属于弹性带；短边与主线的步长口径不同，不能拿两者的能量直接比较。
        return new BandResult(points, band.iterations(), band.residual(),
                band.curvatureBefore(), band.curvatureAfter(), band.projectedPoints());
    }

    private static void trimOvershoot(List<BandResult.Point> points, int index, int direction) {
        if (points.size() < 3) return;
        var endpoint = points.get(index);
        var grid = points.get(index + direction);
        var neighbor = points.get(index + 2 * direction);
        long gx = (long) grid.x() - endpoint.x(), gz = (long) grid.z() - endpoint.z();
        long nx = (long) neighbor.x() - endpoint.x(), nz = (long) neighbor.z() - endpoint.z();
        if (gx * nz == gz * nx && gx * nx + gz * nz <= 0) {
            points.remove(index + direction);
            if (endpoint.equals(neighbor)) points.remove(direction > 0 ? 0 : points.size() - 1);
        }
    }

    private static boolean crossesBlockedEdge(List<BandResult.Point> points, FinslerMetric metric,
                                               ElasticBandSolver.BlockedCheck exactBlock) {
        if (!metric.hasEdgeBlock() && exactBlock == null) return false;
        for (int i = 1; i < points.size(); i++) {
            BandResult.Point a = points.get(i - 1), b = points.get(i);
            if (metric.blocksEdge(a.x(), a.z(), b.x(), b.z())) return true;
            if (exactBlock != null && BandEdgeClearance.blocked(a.x(), a.z(), b.x(), b.z(), exactBlock)) return true;
        }
        return false;
    }

    private static boolean clearConnector(BandResult.Point a, BandResult.Point b, FinslerMetric metric,
                                          ElasticBandSolver.BlockedCheck exactBlock) {
        if (metric.blocksEdge(a.x(), a.z(), b.x(), b.z())) return false;
        // 实际短边不读取吸附到村内的粗格掩码。粗格接点已查自身，禁区和巨树另由边约束判定。
        return !BandEdgeClearance.blocked(a.x(), a.z(), b.x(), b.z(),
                exactBlock == null ? (x, z) -> !metric.isPassable(x, z) : exactBlock);
    }
}
