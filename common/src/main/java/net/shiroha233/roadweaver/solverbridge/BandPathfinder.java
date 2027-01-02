/* 文件职责：将地形场、避让快照和方向代价接入场求解及弹性带，输出单路中心线。 */
package net.shiroha233.roadweaver.solverbridge;
import net.shiroha233.roadweaver.pathlogic.structures.ObstacleJudge;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.BuildingObstacleMode;

import static net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.shouldAvoidPlanning;
import com.google.common.base.Suppliers;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.Supplier;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

import net.shiroha233.roadweaver.band.BandEdgeClearance;
import net.shiroha233.roadweaver.band.ElasticBandSolver;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.metric.FinslerMetric;
import net.shiroha233.roadweaver.metric.ObstacleField;
import net.shiroha233.roadweaver.metric.ObstaclePotential;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.Pathfinder;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;

import net.shiroha233.roadweaver.pipeline.ab.BandRouteSolver;
import net.shiroha233.roadweaver.pipeline.ab.RouteSolver;
import net.shiroha233.roadweaver.topology.RoadNode;

/**
 * 将预热地形、建筑快照、改道禁行和树木预留接入单路 BAND 求解。
 * 粗网格决定搜索分辨率，连续中心线由 {@link BandRouteSolver} 处理，纵断面与桥隧角色随后定稿。
 */
public final class BandPathfinder implements Pathfinder {

    // 只注入预留来源，测试与生产共享所有掩码、FMM 和弹性带逻辑。
    @FunctionalInterface
    interface TreeMaskSource {
        HugeTreeReservation.PlanningMask snapshot(ServerLevel level, int minX, int minZ, int maxX, int maxZ, int radius);
    }

    @FunctionalInterface
    interface WallMaskSource {
        ObstacleJudge.WallMask forArea(int minX, int minZ, int maxX, int maxZ, int radius);
    }

    private final TreeMaskSource treeMasks;
    private final Supplier<PlanningSnapshot> routingSnapshot;
    private final WallMaskSource wallMasks;

    public BandPathfinder() {
        this(HugeTreeReservation::planningMask);
    }

    BandPathfinder(TreeMaskSource treeMasks) {
        this(treeMasks, () -> ObstacleJudge.activeRoutingSnapshot());
    }

    // 保持两阶段走真实 BAND；离线只替换世界提供的保护快照。
    BandPathfinder(TreeMaskSource treeMasks, Supplier<PlanningSnapshot> routingSnapshot) {
        this(treeMasks, routingSnapshot, ObstacleJudge::planningWallMask);
    }

    BandPathfinder(TreeMaskSource treeMasks, Supplier<PlanningSnapshot> routingSnapshot, WallMaskSource wallMasks) {
        this.treeMasks = treeMasks;
        this.routingSnapshot = routingSnapshot;
        this.wallMasks = wallMasks;
    }

    /** 包围盒在起终点外侧额外留的余量（格）—— 给绕行留空间。 */
    private static final int MIN_BOUNDS_PADDING = 128;
    private static final int MAX_BOUNDS_PADDING = 1024;

    /** 补稿分组和正式搜索共用边距，长路即使不扩搜也可能超过短路的重试范围。 */
    public static int searchPadding(BlockPos start, BlockPos end, int minimum) {
        long distance = Math.abs((long) end.getX() - start.getX()) + Math.abs((long) end.getZ() - start.getZ());
        return Math.max(minimum, (int) Math.clamp(distance / 3, MIN_BOUNDS_PADDING, MAX_BOUNDS_PADDING));
    }
    /** 路幅净空已在采样时计入，额外的软避让沿用逐格网格的三格衰减距离。 */
    private static final double OBSTACLE_FALLOFF_BLOCKS = 3.0;

    /** 跨边禁行与格点邻接势分别注入所需的判据。 */
    @FunctionalInterface
    interface EdgeProbe {
        boolean hit(int x, int y, int z);
    }

    /** 传播和回溯只需要禁行结论。软势已由正交边写入相邻格点。 */
    static boolean sampleEdge(int ax, int ay, int az, int bx, int by, int bz, EdgeProbe probe) {
        for (int k = 1; k <= 3; k++) {
            double t = k / 4.0;
            int px = (int) Math.round(ax + (bx - ax) * t);
            int py = (int) Math.round(ay + (by - ay) * t);
            int pz = (int) Math.round(az + (bz - az) * t);
            if (probe.hit(px, py, pz)) return true;
        }
        return false;
    }

    /**
     * {@inheritDoc}
     *
     * <p>FMM按受限网格求解，不再接收旧A*的扩展步数预算，避免提供无效控制。</p>
     */
    @Override
    public PathResult findPath(BlockPos start, BlockPos end, int width,
                               ServerLevel level,
                               TerrainSamplingCache cache, PathTerrainField terrain,
                               PathfindingCostConfig config) {
        return prepare(start, end, width, level, terrain, config).findRawPath();
    }

    /** 同一对出入口的硬避让和软避让共享地形。每次求解重新读取当前障碍模式。 */
    @FunctionalInterface
    public interface RawSearch {
        PathResult findRawPath();
    }

    public static RawSearch prepareRawSearch(Pathfinder finder, BlockPos start, BlockPos end, ServerLevel level,
                                              TerrainSamplingCache cache, PathTerrainField terrain, PathfindingCostConfig config) {
        if (finder instanceof BandPathfinder band) return band.prepare(start, end, 1, level, terrain, config);
        return () -> finder.findRawPath(start, end, level, cache, terrain, config);
    }

    private RawSearch prepare(BlockPos start, BlockPos end, int width, ServerLevel level,
                              PathTerrainField terrain, PathfindingCostConfig config) {
        if (start == null || end == null || terrain == null || config == null) {
            return PathResult::failure;
        }

        int step = Math.max(1, config.effectivePathGridStep());
        int padding = searchPadding(start, end, config.coarseSearchPadding());
        // 改道的 ThreadLocal 与快照显式字段都要兼容；空令不启动边检查或优惠查询。
        var ban = config.corridorBan();
        var attract = config.corridorAttract();
        boolean hasBan = ban != null && !ban.isEmpty();
        boolean hasAttract = attract != null && !attract.isEmpty();

        int paddingX = padding;
        int paddingZ = padding;
        if (config.coarseDetourDisk()) {
            // 只扩大圆伸出端点矩形的方向，避免同时给两个方向分配更大的 BAND 数组。
            double dx = Math.abs((double) end.getX() - start.getX());
            double dz = Math.abs((double) end.getZ() - start.getZ());
            double radius = Math.hypot(dx, dz) * 0.5;
            paddingX = Math.max(padding, (int) Math.ceil(radius - dx * 0.5));
            paddingZ = Math.max(padding, (int) Math.ceil(radius - dz * 0.5));
        }
        int minX = Math.min(start.getX(), end.getX()) - paddingX;
        int maxX = Math.max(start.getX(), end.getX()) + paddingX;
        int minZ = Math.min(start.getZ(), end.getZ()) - paddingZ;
        int maxZ = Math.max(start.getZ(), end.getZ()) + paddingZ;

        int blockWidth = maxX - minX + 1;
        int blockDepth = maxZ - minZ + 1;
        int columns = (blockWidth - 1) / step + 1;
        int rows = (blockDepth - 1) / step + 1;
        // findRawPath 传 1。建筑和巨树共用一次向上取整的半径，地形按实际铺面半宽取列。
        var footprint = new Footprint(Math.max(width, ConfigService.routeSettings().roadAppearance().roadWidth()));
        var trees = treeMasks.snapshot(level, minX, minZ, maxX, maxZ, footprint.clearance());
        var wall = wallMasks.forArea(minX, minZ, maxX, maxZ, footprint.width() / 2);
        var waterCost = WaterCost.from(config);
        var search = new Search(start, end, terrain, config,
                new Grid(minX, minZ, columns, rows, step), footprint, trees, wall, waterCost);
        // 两趟只共享同一走廊的列高、水域和路肩。端点直接被挡或命中整稿缓存时，无需铺采样网格。
        var samples = Suppliers.memoize(search::sampleTerrain);
        Supplier<PathResult> solve = () -> search.solve(samples);

        // 精采、隧道提示或共桥优惠会改求解输入；只复用开局重复调用的原始粗求解。
        var reuse = InitialBandSolveReuse.current();
        if (reuse != null && !hasBan && !hasAttract && !config.pinnedGradeRetry() && terrain == reuse.activeTerrain()) {
            var parameters = new InitialBandSolveReuse.Parameters(footprint.width(), footprint.clearance(), step,
                    paddingX, paddingZ, waterCost.wet(), waterCost.dry(), config.finslerGradeWeight(),
                    config.finslerObstacleWeight(), config.elasticBandStiffness());
            return () -> reuse.solve(new InitialBandSolveReuse.Key(start, end, ObstacleJudge.buildingObstacleMode()),
                    parameters, routingSnapshot.get(), trees, solve);
        }
        return solve::get;
    }

    /** 延用旧版的分段超坡计费，首档跟随目标长坡档，第二档显著压低翻越陡坎的优先级。 */
    static double coarseGradePenalty(double rise, double length, double grade) {
        double excess = Math.max(0, rise - length * grade);
        double steep = Math.max(0, rise - length * (grade + 0.04));
        return 12.0 * excess + 48.0 * steep;
    }

    /** 同次求解的网格原点、维度与采样步长。 */
    private record Grid(int minX, int minZ, int columns, int rows, int step) {}

    private record Footprint(int width) {
        int clearance() { return (int) Math.ceil(width / 2.0); }
        boolean includesShoulder(int dx, int dz) {
            int distanceSq = dx * dx + dz * dz;
            return distanceSq != 0 && 4 * distanceSq <= width * width;
        }
    }

    /** 同一份列高及标记传入障碍补样和度量，避免阶段之间重复采地形。 */
    private record TerrainSamples(int[] heights, boolean[] outOfTerrain, byte[] surface,
                                  int[] shoulderFloor, boolean hasWater, BitSet wallCells) {}

    /** 一次实际搜索承担采样、约束组装及结果转换，复用命中时不会执行这些阶段。 */
    private record Search(BlockPos start, BlockPos end, PathTerrainField terrain, PathfindingCostConfig config,
                          Grid grid, Footprint footprint, HugeTreeReservation.PlanningMask trees,
                          ObstacleJudge.WallMask wall, WaterCost waterCost) {
        private static final byte DRY = 0, WATER = 1, EXCESS_EARTHWORK = 2;
        private static final int SHALLOW_CUT = 2;

        private PathResult solve(Supplier<TerrainSamples> survey) {
            int clearance = footprint.clearance();
            int minX = grid.minX();
            int minZ = grid.minZ();
            int step = grid.step();
            int columns = grid.columns();
            int rows = grid.rows();
            // 求解继续读取同一任务快照；优惠、禁令与树掩码只影响本次调用。
            var ban = config.corridorBan();
            boolean hasBan = ban != null && !ban.isEmpty();
            boolean hasTrees = !trees.isEmpty();
            boolean penaltyMode = ObstacleJudge.buildingObstacleMode() == BuildingObstacleMode.PENALTY;
            // 优先在群系外绕行。固定端点在群系内或两岸无法连通时，沿用外层已有的软避让重试。
            boolean avoidWall = wall != null && !penaltyMode;
            if (avoidWall && (wall.blocked(start.getX(), start.getZ()) || wall.blocked(end.getX(), end.getZ()))) {
                return PathResult.failure();
            }
            // 精确接边必经真实端点。已确认端点被挡时跳过这一趟铺网，外层仍可按原规则换口或软避让。
            var blockedEnd = blockedEndpoint(start, clearance) ? start : blockedEndpoint(end, clearance) ? end : null;
            if (blockedEnd != null) {
                org.slf4j.LoggerFactory.getLogger("roadweaver").info(
                        "【粗选端点命中硬障碍】 [ROAD-PLANAR-BLOCK] mode={} pos={} clearance={} step={}",
                        ObstacleJudge.buildingObstacleMode(), blockedEnd, clearance, step);
                return PathResult.failure();
            }
            var samples = survey.get();
            int[] heights = samples.heights();
            boolean[] outOfTerrain = samples.outOfTerrain();
            StridedTerrainField terrainField = StridedTerrainField.of(
                    minX, minZ, columns, rows, step, heights, outOfTerrain);

            // 建筑硬禁行服从降级模式，软势始终读取真实占用。树木与改道禁行保持硬约束。
            boolean[] blocked = new boolean[columns * rows];
            boolean[] penalized = new boolean[columns * rows];
            EdgeProbe hardProbe = (x, y, z) -> ObstacleJudge.blocksPlanningObstacle(new BlockPos(x, y, z), clearance);
            EdgeProbe occupied = (x, y, z) -> shouldAvoidPlanning(new BlockPos(x, y, z), clearance);
            for (int iz = 0; iz < rows; iz++) {
                net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
                for (int ix = 0; ix < columns; ix++) {
                    int index = ix + iz * columns;
                    if (outOfTerrain[index]) continue;
                    int x = minX + ix * step;
                    int z = minZ + iz * step;
                    int y = heights[index];
                    BlockPos pos = new BlockPos(x, y, z);
                    boolean hard = ObstacleJudge.blocksPlanningObstacle(pos, clearance);
                    // 改道禁行与建筑硬转软无关；只将建筑放进软势，避免把禁行带再膨胀一层。
                    // 巨树是硬禁列，不受建筑 PENALTY 模式的降级影响。
                    boolean inWall = wall != null && samples.wallCells().get(index);
                    blocked[index] = hard || (avoidWall && inWall) || (hasBan && ban.blocks(x, z)) || (hasTrees && trees.blocks(x, z));
                    penalized[index] = hard || inWall || (penaltyMode && shouldAvoidPlanning(pos, clearance));
                }
            }

            // 边上的软障碍形成邻接势，硬障碍由移动边判断，保留格点的其他出口。
            // 罚分模式下占用查询涵盖圣域，硬避让模式下禁行查询涵盖建筑与圣域。
            markEdgePenalties(samples, penalized, penaltyMode ? occupied : hardProbe);

            ObstacleField obstacles = new StridedObstacleField(
                    minX, minZ, columns, rows, step, blocked, penalized, outOfTerrain);

            // 树列可能恰好在两个粗格之间；让 FMM、回溯和弹性带共用精确跨边约束。
            FinslerMetric.EdgeBlock edgeBlock = (x0, z0, x1, z1) -> {
                if (hasBan && ban.intersectsSegment(x0, z0, x1, z1)) return true;
                if (hasTrees && trees.intersects(x0, z0, x1, z1)) return true;
                if (x0 < terrainField.minX() || x0 > terrainField.maxX()
                        || x1 < terrainField.minX() || x1 > terrainField.maxX()
                        || z0 < terrainField.minZ() || z0 > terrainField.maxZ()
                        || z1 < terrainField.minZ() || z1 > terrainField.maxZ()) return true;
                return sampleEdge(x0, terrainField.height(x0, z0), z0,
                        x1, terrainField.height(x1, z1), z1, hardProbe);
            };
            var costScale = terrainCost(samples, terrainField);
            ElasticBandSolver.BlockedCheck exactBlock = (x, z) -> !terrain.contains(x, z)
                    || avoidWall && wall.blocked(x, z)
                    || hardProbe.hit(x, terrain.height(x, z), z)
                    || (hasBan && ban.blocks(x, z)) || (hasTrees && trees.blocks(x, z));
            var from = new RoadNode("start", start.getX(), start.getZ());
            var to = new RoadNode("end", end.getX(), end.getZ());
            var smoother = ConfiguredRouteSolvers.smoother(config);
            var crossingCost = crossingCost(samples, terrainField);
            var metric = metric(terrainField, obstacles, costScale, edgeBlock, crossingCost);
            // 直连会经过网格之间的新列，按原地形判定干地与高差，软避让的建筑也不宜拉直切入。
            ElasticBandSolver.BlockedCheck excludeFromFit = (x, z) -> terrain.height(x, z) != start.getY()
                    || wall != null && wall.blocked(x, z)
                    || terrain.isRoutingWater(x, z) || occupied.hit(x, start.getY(), z)
                    || shoulderRisk(x, z, start.getY(), null, 0) != DRY;
            ElasticBandSolver.BlockedCheck wet = samples.hasWater() && waterCost.wet() > waterCost.dry()
                    ? (x, z) -> samples.surface()[terrainField.indexAt(x, z)] == WATER : null;
            var solution = new BandRouteSolver(metric, smoother, excludeFromFit, wet).solve(from, to, exactBlock);
            // 稀疏瓦片或窄障碍可能落在边内三个探点之间。只在原线也碰撞时才逐列查边重搜一次。
            if (solution.reachable() && crossesBlockedColumn(solution, exactBlock)) {
                FinslerMetric.EdgeBlock strict = (x0, z0, x1, z1) -> edgeBlock.blocks(x0, z0, x1, z1)
                        || BandEdgeClearance.blocked(x0, z0, x1, z1, exactBlock);
                var refined = metric(terrainField, obstacles, costScale, strict, crossingCost);
                solution = new BandRouteSolver(refined, smoother, excludeFromFit, wet).solve(from, to, exactBlock);
            }
            if (!solution.reachable()) {
                return PathResult.failure();
            }

            // 接入真实端点的短边已随曲线验证；本层只恢复地形高度，不修改坐标。
            List<BlockPos> path = new ArrayList<>(solution.points().size());
            for (int[] point : solution.points()) {
                path.add(new BlockPos(point[0], terrain.height(point[0], point[1]), point[1]));
            }
            return PathResult.raw(path);
        }

        private boolean blockedEndpoint(BlockPos endpoint, int clearance) {
            int x = endpoint.getX(), z = endpoint.getZ();
            return terrain.contains(x, z)
                    && ObstacleJudge.blocksPlanningObstacle(endpoint.atY(terrain.height(x, z)), clearance);
        }

        private FinslerMetric metric(StridedTerrainField field, ObstacleField obstacles,
                FinslerMetric.CostScale scale, FinslerMetric.EdgeBlock blocked, FinslerMetric.CrossingCost crossingCost) {
            return new FinslerMetric(field, obstacles, config.finslerGradeWeight(),
                    config.finslerObstacleWeight(), scale, blocked, crossingCost);
        }

        private FinslerMetric.CrossingCost crossingCost(TerrainSamples samples, StridedTerrainField field) {
            if (!config.coarseDetourDisk() || config.pinnedGradeRetry()) return null;
            var settings = ConfigService.routeSettings();
            double grade = GradeCap.gradePercent(GradeCap.current()) / 100.0;
            int clearance = Math.max(1, settings.bridgeDeckClearance());
            int quantization = Math.max(0, terrain.verticalSampleStep() - 1);
            double approach = 4 * Math.max(0, waterCost.wet() - waterCost.dry());
            return (x0, z0, x1, z1, length) -> {
                int from = field.indexAt(x0, z0), to = field.indexAt(x1, z1);
                int first = samples.heights()[from], last = samples.heights()[to];
                byte[] surface = samples.surface();
                boolean firstWet = surface != null && surface[from] == WATER;
                boolean lastWet = surface != null && surface[to] == WATER;
                // 把水上桥面标高计入接岸代价，防止先按水位选中陡岸再反复换桥位。
                double rise = Math.abs((double) first + (firstWet ? clearance : 0)
                        - last - (lastWet ? clearance : 0));
                if (firstWet == lastWet) return coarseGradePenalty(rise, length, grade);
                // 水位已知，岸边密度面仍按噪声单元向下取整。避免把量化台阶当作悬崖，
                // 同时对每个桥头单独计价，减少沿岸反复进出水。
                return approach + coarseGradePenalty(Math.max(0, rise - quantization), length, grade);
            };
        }

        /** 高端缓坡只用于选线，实际坡长、深挖转洞和建筑净空仍按拼接后的整路计算。 */
        private FinslerMetric.CostScale terrainCost(TerrainSamples samples, StridedTerrainField field) {
            var attract = config.corridorAttract();
            boolean hasAttract = attract != null && !attract.isEmpty();
            boolean pinned = config.pinnedGradeRetry();
            if (!pinned && samples.surface() == null) return hasAttract ? attract::factorAt : null;
            var high = start.getY() >= end.getY() ? start : end;
            int low = Math.min(start.getY(), end.getY());
            int run = pinned ? GradeCap.riseStations(GradeCap.current()) : 1;
            int[] floors = samples.shoulderFloor();
            int sideAllowance = RoadConstructionSafety.crossSectionFillLimit(0, 0) - RoadConstructionSafety.MAX_FILL_DEPTH;
            int cutAllowance = floors == null ? SHALLOW_CUT : RoadConstructionSafety.MAX_CUT_DEPTH;
            return (x, z) -> {
                int index = field.indexAt(x, z);
                byte kind = samples.surface() == null ? DRY : samples.surface()[index];
                double scale = 1;
                if (pinned) {
                    double distance = Math.hypot(x - high.getX(), z - high.getZ());
                    double target = Math.max(low, high.getY() - distance / run);
                    double fill = target - samples.heights()[index];
                    double cut = Math.max(0, -fill - cutAllowance);
                    // 外侧用横断面比中心多出的填方余量，内侧允许常规削坡，给穿山走廊留出位置。
                    if (floors != null) fill = Math.max(fill, target - floors[index] - sideAllowance);
                    if (fill > 0) scale += 5 * fill * fill;
                    scale += cut * cut;
                }
                // 侧坡挖填超限只提高选线代价。已有全幅接坡估价时取较大者，避免重复计价。
                if (kind == EXCESS_EARTHWORK) scale = floors == null ? 2 * scale : Math.max(2, scale);
                return scale * waterCost.scale(kind == WATER) * (hasAttract ? attract.factorAt(x, z) : 1.0);
            };
        }

        private boolean crossesBlockedColumn(RouteSolver.RouteSolution solution, ElasticBandSolver.BlockedCheck exactBlock) {
            var points = solution.points();
            for (int i = 1; i < points.size(); i++) {
                int[] a = points.get(i - 1), b = points.get(i);
                if (BandEdgeClearance.blocked(a[0], a[1], b[0], b[1], exactBlock)) return true;
            }
            return false;
        }

        /** 按网格顺序一次采集列高、越界与水域，取消在每行边界传播。 */
        private TerrainSamples sampleTerrain() {
            int columns = grid.columns();
            int rows = grid.rows();
            int step = grid.step();
            int minX = grid.minX();
            int minZ = grid.minZ();
            int[] heights = new int[columns * rows];
            boolean[] outOfTerrain = new boolean[columns * rows];
            BitSet wallCells = wall == null ? null : new BitSet(heights.length);
            byte[] surface = null;
            boolean hasWater = false;
            boolean coarse = terrain.verticalSampleStep() > 1;
            // 半幅超出浅挖范围时，沿一比一侧坡向内移线需要单独估算外缘支承。
            int[] floors = config.gradeGuide() == PathfindingCostConfig.GradeGuide.FOOTPRINT
                    && footprint.width() / 2 > SHALLOW_CUT ? new int[heights.length] : null;
            for (int iz = 0; iz < rows; iz++) {
                net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
                for (int ix = 0; ix < columns; ix++) {
                    int x = minX + ix * step;
                    int z = minZ + iz * step;
                    int index = ix + iz * columns;
                    if (terrain.contains(x, z)) {
                        if (wall != null && wall.blocked(x, z)) wallCells.set(index);
                        heights[index] = terrain.height(x, z);
                        if (floors != null) floors[index] = heights[index];
                        boolean water = waterCost.active() && terrain.isRoutingWater(x, z);
                        byte kind = water ? WATER : shoulderRisk(x, z, heights[index], floors, index);
                        if (water && coarse) heights[index] = Math.max(heights[index], terrain.seaLevel());
                        if (kind != DRY) {
                            if (kind == WATER) hasWater = true;
                            if (surface == null) surface = new byte[heights.length];
                            surface[index] = kind;
                        }
                    } else {
                        outOfTerrain[index] = true;
                    }
                }
            }
            return new TerrainSamples(heights, outOfTerrain, surface, floors, hasWater, wallCells);
        }

        /** 复用精采路肩提示绕行，超过明挖上限的走廊仍可交给隧道规划。 */
        private byte shoulderRisk(int x, int z, int y, int[] floors, int index) {
            if (footprint.width() < 2 || !terrain.hasAccurateSample(x, z)) return DRY;
            int radius = footprint.width() / 2;
            int lower = y - RoadConstructionSafety.crossSectionFillLimit(0, 0);
            int upper = y + RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH;
            byte risk = DRY;
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    if (!footprint.includesShoulder(dx, dz)) continue;
                    int sx = x + dx, sz = z + dz;
                    if (!terrain.hasAccurateSample(sx, sz)) continue;
                    int height = terrain.height(sx, sz);
                    if (floors != null) floors[index] = Math.min(floors[index], height);
                    if (height < lower || (height > upper && !terrain.isColumnWater(sx, sz))) {
                        if (floors == null) return EXCESS_EARTHWORK;
                        risk = EXCESS_EARTHWORK;
                    } else if (risk == DRY && waterCost.wet() > waterCost.dry() && terrain.isColumnWater(sx, sz)) {
                        risk = WATER;
                    }
                }
            }
            return risk;
        }

        /** 正向正交边只为邻接软势补样，硬禁行仍由实际移动边独立判断。 */
        private void markEdgePenalties(TerrainSamples samples, boolean[] penalized, EdgeProbe probe) {
            int columns = grid.columns();
            int rows = grid.rows();
            int step = grid.step();
            if (step == 1) return; // 两列之间没有未采样的方块。
            boolean[] outOfTerrain = samples.outOfTerrain();
            for (int iz = 0; iz < rows; iz++) {
                net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
                for (int ix = 0; ix < columns; ix++) {
                    int index = ix + iz * columns;
                    if (outOfTerrain[index]) continue;
                    int x = grid.minX() + ix * step;
                    int z = grid.minZ() + iz * step;
                    if (ix + 1 < columns && !outOfTerrain[index + 1]) {
                        markNearest(x, z, index, true, samples.heights(), penalized, probe);
                    }
                    if (iz + 1 < rows && !outOfTerrain[index + columns]) {
                        markNearest(x, z, index, false, samples.heights(), penalized, probe);
                    }
                }
            }
        }

        /** 边内占用只映射到最近的格点。正中等距时两端都保留，避免产生方向偏好。 */
        private void markNearest(int x, int z, int start, boolean alongX,
                                 int[] heights, boolean[] penalized, EdgeProbe probe) {
            int end = start + (alongX ? 1 : grid.columns());
            int step = grid.step();
            int divisions = Math.min(4, step);
            for (int i = 1; i < divisions; i++) {
                double t = (double) i / divisions;
                int offset = (int) Math.round(step * t);
                boolean nearStart = offset * 2 <= step && !penalized[start];
                boolean nearEnd = offset * 2 >= step && !penalized[end];
                if (!nearStart && !nearEnd) continue;
                int px = alongX ? x + offset : x;
                int pz = alongX ? z : z + offset;
                int y = (int) Math.round(heights[start] + (heights[end] - heights[start]) * t);
                if (probe.hit(px, y, pz)) {
                    if (nearStart) penalized[start] = true;
                    if (nearEnd) penalized[end] = true;
                }
            }
        }
    }

    private record WaterCost(double wet, double dry) {
        // 旧默认差价 36 × 权重 2；用它做半饱和点，避免将旧 A* 的绝对价当 FMM 单位代价。
        private static final double HALF_SCALE_COST = 72.0;

        static WaterCost from(PathfindingCostConfig config) {
            double delta = config.biomeCostWater() - config.biomeCostOther();
            int weight = config.biomeWeight();
            if (weight <= 0 || delta == 0.0 || Double.isNaN(delta)) return new WaterCost(1.0, 1.0);
            double amount = Math.abs(delta) * weight;
            double strength = 1.0 / (1.0 + HALF_SCALE_COST / amount);
            // 默认每格水面按八格平地计价，宽水优先绕岸，必要的短桥仍是有限代价。
            if (delta > 0) return new WaterCost(1.0 + 14.0 * strength, 1.0);
            // 显式偏好水路的配置沿用原来的陆地代价。
            return new WaterCost(1.0, 1.0 + strength);
        }

        boolean active() { return wet != dry; }
        double scale(boolean isWater) { return isWater ? wet : dry; }
    }

    /**
     * 带步长的障碍场：软势来自距离变换，硬挡来自避让判据。
     *
     * <p>{@code ObstaclePotential} 只认 1:1 网格，所以这里先按<b>网格坐标</b>
     * 建势场，再把方块坐标吸附进来 —— 与 {@link StridedTerrainField} 的吸附口径一致。</p>
     *
     * <p>软势读取真实建筑占用，硬禁行同时服从模式、改道和树木预留。</p>
     */
    private record StridedObstacleField(int minX, int minZ, int columns, int rows, int step,
                                        boolean[] blocked, boolean[] penalized,
                                        boolean[] outOfTerrain,
                                        ObstaclePotential soft) implements ObstacleField {

        StridedObstacleField(int minX, int minZ, int columns, int rows, int step,
                             boolean[] blocked, boolean[] penalized, boolean[] outOfTerrain) {
            this(minX, minZ, columns, rows, step, blocked, penalized, outOfTerrain,
                    ObstaclePotential.fromMask(0, 0, columns, rows, penalized, OBSTACLE_FALLOFF_BLOCKS / step));
        }

        @Override
        public double potential(int x, int z) {
            int ix = snapX(x);
            int iz = snapZ(z);
            // 网格坐标直接喂给 1:1 的势场
            return soft.potential(ix, iz);
        }

        @Override
        public boolean impassable(int x, int z) {
            int ix = snapX(x);
            int iz = snapZ(z);
            int index = ix + iz * columns;
            return outOfTerrain[index] || blocked[index];
        }

        private int snapX(int x) {
            int ix = Math.round((x - minX) / (float) step);
            return Math.max(0, Math.min(columns - 1, ix));
        }

        private int snapZ(int z) {
            int iz = Math.round((z - minZ) / (float) step);
            return Math.max(0, Math.min(rows - 1, iz));
        }
    }
}
