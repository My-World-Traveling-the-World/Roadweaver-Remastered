/* 文件职责：在给定两端点间求解网格路线，平滑主线并补接实际端点。 */
package net.shiroha233.roadweaver.pipeline.ab;

import java.util.ArrayList;
import java.util.List;

import net.shiroha233.roadweaver.band.BandEdgeClearance;
import net.shiroha233.roadweaver.band.BandResult;
import net.shiroha233.roadweaver.band.ElasticBandSolver;
import net.shiroha233.roadweaver.band.FlatRouteFit;
import net.shiroha233.roadweaver.metric.ArrivalTimeField;
import net.shiroha233.roadweaver.metric.FastMarchingSolver;
import net.shiroha233.roadweaver.metric.FinslerMetric;
import net.shiroha233.roadweaver.metric.WaterExposure;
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
    private final ElasticBandSolver.BlockedCheck excludeFromFit;
    private final ElasticBandSolver.BlockedCheck water;

    public BandRouteSolver(FinslerMetric metric, ElasticBandSolver bandSolver) {
        this(metric, bandSolver, null);
    }

    /** 生产入口可用原地形补查粗格之间的水域、高差和建筑，限制直连范围。 */
    public BandRouteSolver(FinslerMetric metric, ElasticBandSolver bandSolver,
                           ElasticBandSolver.BlockedCheck excludeFromFit) {
        this(metric, bandSolver, excludeFromFit, null);
    }

    /** 过水复核仅比较两条已有曲线，不能把可达的桥位变成禁行边。 */
    public BandRouteSolver(FinslerMetric metric, ElasticBandSolver bandSolver,
                           ElasticBandSolver.BlockedCheck excludeFromFit, ElasticBandSolver.BlockedCheck water) {
        if (metric == null) throw new IllegalArgumentException("metric 不能为 null");
        this.metric = metric;
        this.bandSolver = bandSolver == null ? ElasticBandSolver.defaults() : bandSolver;
        this.excludeFromFit = excludeFromFit;
        this.water = water;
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
            points = trace(from, to, field, exactBlock, to.x(), to.z()).points();
        }
        // 同一粗格中的短接线被建筑截住时，也要允许从其它合法格角接出再返回。
        if (points.isEmpty() && exactBlock != null
                && (!start.equals(startGrid) || !end.equals(endGrid))) {
            points = traceThroughNearbyConnectors(from, to, start, end, marcher, exactBlock);
        }
        if (!sameGrid && exactBlock != null && excludeFromFit != null
                && canJoinShortDiagonal(start, end, points, exactBlock)) {
            points = List.of(start, end);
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

    private boolean canJoinShortDiagonal(BandResult.Point start, BandResult.Point end,
            List<BandResult.Point> route, ElasticBandSolver.BlockedCheck exactBlock) {
        long dx = Math.abs((long) end.x() - start.x()), dz = Math.abs((long) end.z() - start.z());
        // 至多一个拟合内点时，取整可能把铺面挤向村界，粗格边也可能全部错过窄口。
        if (dx == 0 || dz == 0 || FlatRouteFit.intervals(Math.max(dx, dz), metric.terrain().step()) > 2) return false;
        int height = metric.terrain().height(start.x(), start.z());
        // 已选路线上的接坡和借道优先。硬禁列按真实坐标查，避免把村外窄口吸附进村内。
        ElasticBandSolver.BlockedCheck excluded = (x, z) -> exactBlock.blocked(x, z)
                || !metric.isNeutralConnectorGround(x, z, height) || excludeFromFit.blocked(x, z);
        for (var point : route) {
            if (excluded.blocked(point.x(), point.z())) return false;
        }
        return clearConnector(start, end, metric, excluded);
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
        return best == null ? List.of() : trace(from, to, field, exactBlock, best[0], best[1]).points();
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
     * 从到达时间场回溯网格主线。平地优先按实际端点拟合，其他路线保留主线两端的短接线。
     * {@code exactBlock} 补查只采样粗格的生产障碍场看不见的保护列。
     */
    public static BandResult trace(RoadNode from, RoadNode to, ArrivalTimeField field,
                                   ElasticBandSolver bandSolver, ElasticBandSolver.BlockedCheck exactBlock) {
        return new BandRouteSolver(field.metric(), bandSolver).trace(from, to, field, exactBlock, to.x(), to.z());
    }

    private BandResult trace(RoadNode from, RoadNode to, ArrivalTimeField field,
            ElasticBandSolver.BlockedCheck exactBlock, int gridX, int gridZ) {
        List<BandResult.Point> grid = field.pathTo(gridX, gridZ).stream().map(p -> new BandResult.Point(p[0], p[1])).toList();
        if (grid.isEmpty()) return UNREACHABLE_BAND;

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

        var fitted = fitFlatRoute(grid, start, end, exactBlock);
        if (!fitted.isEmpty()) {
            return new BandResult(fitted, 0, 0, ElasticBandSolver.discreteCurvature(grid),
                    ElasticBandSolver.discreteCurvature(fitted));
        }

        // 投影同时检查粗格占用、真实边判据和生产入口传入的方块占用。
        ElasticBandSolver.BlockedCheck projectionBlock = (x, z) -> !metric.isPassable(x, z)
                || metric.blocksEdge(x, z, x, z) || exactBlock != null && exactBlock.blocked(x, z);
        BandResult band = bandSolver.smooth(grid, projectionBlock);
        if (crossesBlockedEdge(band.points(), metric, exactBlock) || cutsAcrossWater(grid, band.points())) {
            // 平滑可能切过窄禁带，回退到同次传播的网格路径并重置平滑诊断。
            double rawCurvature = ElasticBandSolver.discreteCurvature(grid);
            band = new BandResult(grid, 0, 0.0, rawCurvature, rawCurvature);
        }
        return attach(band, start, end, exactBlock);
    }

    private boolean cutsAcrossWater(List<BandResult.Point> grid, List<BandResult.Point> smoothed) {
        if (water == null || grid.equals(smoothed)) return false;
        var after = exposure(smoothed);
        if (after.wet() == 0) return false;
        var before = exposure(grid);
        double tolerance = metric.terrain().step() * 0.5;
        return after.wet() > before.wet() + tolerance || after.longest() > before.longest() + tolerance
                || after.penalty() > before.penalty() + 3 * tolerance;
    }

    private WaterExposure exposure(List<BandResult.Point> points) {
        var result = new WaterExposure();
        var start = points.getFirst();
        result.add(0, water.blocked(start.x(), start.z()));
        for (int i = 1; i < points.size(); i++) {
            var a = points.get(i - 1);
            var b = points.get(i);
            int dx = b.x() - a.x(), dz = b.z() - a.z();
            int divisions = Math.max(1, (int) Math.ceil(2.0 * Math.max(Math.abs(dx), Math.abs(dz))
                    / metric.terrain().step()));
            double distance = Math.hypot(dx, dz) / divisions;
            for (int j = 1; j <= divisions; j++) {
                double t = (double) j / divisions;
                result.add(distance, water.blocked((int) Math.round(a.x() + dx * t), (int) Math.round(a.z() + dz * t)));
            }
        }
        return result;
    }

    private List<BandResult.Point> fitFlatRoute(List<BandResult.Point> grid, BandResult.Point start,
            BandResult.Point end, ElasticBandSolver.BlockedCheck exactBlock) {
        if (grid.size() < 3) return List.of();
        var first = grid.getFirst();
        var last = grid.getLast();
        boolean aligned = start.equals(first) && end.equals(last);
        // 离网格端点只有在逐列核查真实走廊时才能替换接线。仅持有时间场的路网调用须保留接入格。
        if (!aligned && exactBlock == null) return List.of();
        if (aligned && (start.x() == end.x() || start.z() == end.z())) return List.of();
        int step = metric.terrain().step();
        long span = Math.max(Math.abs((long) last.x() - first.x()), Math.abs((long) last.z() - first.z()));
        if (span != (long) (grid.size() - 1) * step) return List.of();
        int height = metric.terrain().height(first.x(), first.z());
        ElasticBandSolver.BlockedCheck excluded = (x, z) -> !metric.isNeutralGround(x, z, height)
                || exactBlock != null && exactBlock.blocked(x, z)
                || excludeFromFit != null && excludeFromFit.blocked(x, z);
        // 原线可能主动绕向共桥优惠区。即使直线畅通，也不能覆盖这类选择。
        for (var point : grid) {
            if (excluded.blocked(point.x(), point.z())) return List.of();
        }
        var points = FlatRouteFit.fit(start, end, step, excluded);
        return crossesBlockedEdge(points, metric, null) ? List.of() : points;
    }

    private BandResult attach(BandResult band, BandResult.Point start, BandResult.Point end,
                              ElasticBandSolver.BlockedCheck exactBlock) {
        boolean addStart = !start.equals(band.points().getFirst());
        boolean addEnd = !end.equals(band.points().getLast());
        if (!addStart && !addEnd) return band;
        List<BandResult.Point> points = new ArrayList<>(band.size() + 2);
        if (addStart) points.add(start);
        points.addAll(band.points());
        if (addEnd) points.add(end);
        if (addStart) trimOvershoot(points, 0, 1, exactBlock);
        if (addEnd) trimOvershoot(points, points.size() - 1, -1, exactBlock);
        // 曲率诊断仍属于弹性带；短边与主线的步长口径不同，不能拿两者的能量直接比较。
        return new BandResult(points, band.iterations(), band.residual(),
                band.curvatureBefore(), band.curvatureAfter(), band.projectedPoints());
    }

    private void trimOvershoot(List<BandResult.Point> points, int index, int direction,
                               ElasticBandSolver.BlockedCheck exactBlock) {
        if (points.size() < 3) return;
        var endpoint = points.get(index);
        var grid = points.get(index + direction);
        var neighbor = points.get(index + 2 * direction);
        long gx = (long) grid.x() - endpoint.x(), gz = (long) grid.z() - endpoint.z();
        long nx = (long) neighbor.x() - endpoint.x(), nz = (long) neighbor.z() - endpoint.z();
        long dot = gx * nx + gz * nz;
        if (dot > 0) return;
        if (gx * nz != gz * nx) {
            // 只消除吸附到身后半步内平地的短折返。绕障、借道优惠和跨水接坡保留原线。
            if (dot == 0 || exactBlock == null || excludeFromFit == null
                    || Math.hypot(gx, gz) >= metric.terrain().step() * 0.5) return;
            int y = metric.terrain().height(grid.x(), grid.z());
            if (!metric.isNeutralGround(grid.x(), grid.z(), y) || excludeFromFit.blocked(grid.x(), grid.z())
                    || !clearConnector(endpoint, neighbor, metric, (x, z) -> exactBlock.blocked(x, z)
                    || !metric.isNeutralGround(x, z, y) || excludeFromFit.blocked(x, z))) return;
        }
        points.remove(index + direction);
        if (endpoint.equals(neighbor)) points.remove(direction > 0 ? 0 : points.size() - 1);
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
