/* 文件职责：将粗地形、测地距离与生成森林接成路网拓扑规划器。 */
package net.shiroha233.roadweaver.planning.impl;
import net.shiroha233.roadweaver.core.model.CoordKeys;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.shiroha233.roadweaver.solverbridge.SampledTerrainField;
import net.shiroha233.roadweaver.solverbridge.ConfiguredRouteSolvers;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.solverbridge.TiledTerrainField;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.metric.FinslerMetric;
import net.shiroha233.roadweaver.metric.ObstacleField;
import net.shiroha233.roadweaver.metric.TerrainField;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTopologyGrid;
import net.shiroha233.roadweaver.pipeline.QualityGate;
import net.shiroha233.roadweaver.pipeline.RoadPipeline;
import net.shiroha233.roadweaver.planning.NetworkPlanner;
import net.shiroha233.roadweaver.planning.RouteEvidenceId;
import net.shiroha233.roadweaver.topology.RoadNode;
import net.shiroha233.roadweaver.topology.TopologyPlan;

/**
 * 按粗地形的测地距离选择结构连接，单路实际走线由后续带状寻路负责。
 * <p>网络阶段尚未建立逐连接的结构避让快照，度量使用 {@link ObstacleField#NONE}，
 * 后续走线再应用实际避让。结构密集区域的网络距离因此可能偏乐观。</p>
 * <p>采样按区域规模选择整场或按需瓦片，拓扑质量指标用于报告。
 * 下发连接沿用最小生成森林的边集与端点代表坐标。</p>
 */
public final class PipelinePlanner implements NetworkPlanner {

    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver");
    private static final boolean BUILDABILITY_SHADOW =
            "on".equalsIgnoreCase(System.getProperty("roadweaver.buildabilityShadow"));

    /** 拓扑决策的采样步长（格）。 */
    public static final int DEFAULT_STEP = 8;

    /** 结构点包围盒外侧预留的绕行空间，单位为格。 */
    private static final int BOUNDS_PADDING = 64;

    private final java.util.function.Supplier<TiledTerrainField.GridSampler> samplerFactory;
    private final int step;
    private final String evidenceDimension;
    private final long evidenceSeed;

    public PipelinePlanner(ServerLevel level) {
        this(level, DEFAULT_STEP);
    }

    public PipelinePlanner(ServerLevel level, int step) {
        // 选边读取粗瓦片，同一步长的走廊粗规划可复用其采样结果。
        this(step, level == null ? null : () -> request -> CoarseTopologyGrid.sample(level, request),
                level == null ? "offline" : level.dimension().location().toString(), level == null ? 0 : level.getSeed());
    }

    PipelinePlanner(int step, java.util.function.Supplier<TiledTerrainField.GridSampler> samplerFactory) {
        this(step, samplerFactory, "offline", 0);
    }

    private PipelinePlanner(int step, java.util.function.Supplier<TiledTerrainField.GridSampler> samplerFactory,
                            String evidenceDimension, long evidenceSeed) {
        this.samplerFactory = samplerFactory;
        this.step = Math.max(1, step);
        this.evidenceDimension = evidenceDimension;
        this.evidenceSeed = evidenceSeed;
    }

    @Override
    public List<StructureConnection> plan(List<BlockPos> points, int maxEdgeLenBlocks) {
        if (points == null || points.size() < 2) {
            return List.of();
        }
        checkInterrupted();

        // 长采样开始前捕获偏好，玩家在菜单保存时不能让同一次拓扑中途换度量。
        var settings = ConfigService.routeSettings();
        int roadWidth = settings.roadAppearance().roadWidth();
        var routeConfig = settings.pathfindingCost().snapshot();
        routeConfig.sanitize();
        var sites = Sites.collect(points);
        if (sites.nodes().size() < 2) {
            return List.of();
        }
        if (samplerFactory == null) {
            // 缺世界读取器是前置失败，不能静默改用直线算法并持久化一张不同的路网。
            throw new IllegalStateException("测地规划缺少世界读取器，未生成替代路网");
        }

        var surface = sampleSurface(sites, points.size());
        checkInterrupted();
        // 建树和逐路寻路读取同一组主算法权重。
        FinslerMetric metric = ConfiguredRouteSolvers.metric(
                routeConfig, surface.terrain(), ObstacleField.NONE,
                ConfiguredRouteSolvers.shoulderCost(surface.terrain(), roadWidth), null);
        var topology = selectTopology(sites, metric, BUILDABILITY_SHADOW ? surface : null, maxEdgeLenBlocks);
        checkInterrupted();
        reportTerrain(surface.terrain());
        reportTopology(topology, sites.nodes());
        var connections = sites.connections(topology);
        checkInterrupted();
        return connections;
    }

    /** 布局与载荷估计先于世界读取，密集读取和延迟瓦片读取沿用相同采样入口。 */
    private SampledTerrainField.SurfaceGrid sampleSurface(Sites sites, int sourcePointCount) {
        int minX = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (BlockPos p : sites.representatives()) {
            minX = Math.min(minX, p.getX());
            maxX = Math.max(maxX, p.getX());
            minZ = Math.min(minZ, p.getZ());
            maxZ = Math.max(maxZ, p.getZ());
        }
        long width = (long) maxX - minX + 1;
        long depth = (long) maxZ - minZ + 1;
        try {
            var layout = SampledTerrainField.planningLayout(minX, minZ, maxX, maxZ, BOUNDS_PADDING, step);
            var work = SampledTerrainField.estimate(layout, BUILDABILITY_SHADOW, sites.nodes().size());
            // 分页访问比例事前未知，分别报告稠密参考和全访问上界。
            LOGGER.info("【规划工作集估计，不包含其他任务及完整对象开销】 " + "[PLANNING-WORKSET] grid={}x{} step={} cells={} samplingDenseHeightBytes={} "
                            + "retainedDenseHeightBytes={} solverDenseReferenceBytes={} solverPagedFullVisitBytes={} "
                            + "targetBytesUpper={} heapMaxBytes={} excludes=pageDirectories,frontier,objects,samplerCaches,otherTasks",
                    layout.columns(), layout.rows(), step, work.cells(), work.samplingHeightBytes(),
                    work.retainedHeightBytes(), work.solverFixedBytes(), work.pagedSolverFullVisitPayloadBytes(),
                    work.targetBytesUpperBound(),
                    Runtime.getRuntime().maxMemory());
            layout.arrayLength();
            width = layout.blockWidth(); depth = layout.blockDepth();
            return SampledTerrainField.planningSurface(layout, samplerFactory.get());
        } catch (RuntimeException samplingFailure) {
            // 取消保留原类型和中断位，其他失败交由区域规划的原重试协议处理。
            if (samplingFailure instanceof java.util.concurrent.CancellationException) throw samplingFailure;
            LOGGER.warn("测地规划地形采样失败，保留原故障且未改用其他算法（区域 {}x{} step={} points={}）",
                    width, depth, step, sourcePointCount, samplingFailure);
            throw samplingFailure;
        }
    }

    /** 水域影子仅补充候选证据，边准入仍按原三维端点距离执行。 */
    private TopologyPlan selectTopology(Sites sites, FinslerMetric metric,
            SampledTerrainField.SurfaceGrid shadowSurface, int maxEdgeLenBlocks) {
        try {
            // 空间桶先剪掉水平距离必然超限的对，高度继续参与端点准入。
            // 无上限时所有节点都合法，无需另外建候选掩码。
            var pipeline = new RoadPipeline(metric);
            if (shadowSurface != null) {
                return pipeline.planTopologyWithShadow(sites.nodes(), maxEdgeLenBlocks,
                        maxEdgeLenBlocks <= 0 ? null : (from, to) ->
                                sites.withinMaxEdge(from, to, maxEdgeLenBlocks),
                        shadowSurface::waterProxy, evidence -> LOGGER.info(
                                "【粗候选路网评分证据，尚未确认保护与可施工性】 " + "[ROUTE-EVIDENCE] id={} stage=coarse selected={} geodesic={} protection=unprepared detail={}",
                                RouteEvidenceId.of(evidenceDimension, evidenceSeed,
                                        RouteEvidenceId.endpoint(evidence.fromX(), evidence.fromZ()),
                                        RouteEvidenceId.endpoint(evidence.toX(), evidence.toZ())),
                                evidence.selected(), evidence.geodesic(), evidence.detail()));
            } else if (maxEdgeLenBlocks <= 0) {
                return pipeline.planTopology(sites.nodes());
            } else {
                return pipeline.planTopologyWithin(sites.nodes(), maxEdgeLenBlocks, (from, to) ->
                        sites.withinMaxEdge(from, to, maxEdgeLenBlocks));
            }
        } catch (RuntimeException pipelineFailure) {
            // 大域按需采样可能在求解期间失败，原故障与取消继续向上游传播。
            if (pipelineFailure instanceof java.util.concurrent.CancellationException) throw pipelineFailure;
            LOGGER.warn("测地拓扑求解失败，保留原故障且未改用其他算法（nodes={}）", sites.nodes().size(), pipelineFailure);
            throw pipelineFailure;
        }
    }

    private static void reportTerrain(TerrainField terrain) {
        if (terrain instanceof TiledTerrainField tiled) {
            // 统计实际瓦片请求、驱逐和保留高度载荷。
            var stats = tiled.stats();
            LOGGER.info("【规划高度瓦片读取、驱逐及保留载荷】 " + "[PLANNING-HEIGHT-TILES] attempts={} loaded={} columns={} evictions={} "
                            + "retainedTiles={} retainedHeightPayloadBytes={} excludes=samplerCaches,objects,temporaryWork",
                    stats.loadAttempts(), stats.loadedTiles(), stats.loadedColumns(), stats.evictions(),
                    stats.retainedTiles(), stats.retainedHeightPayloadBytes());
        }
    }

    /** 拓扑轮报告连通性与加权绕行比，阈值为宽松档，报告结果不参与删边。 */
    private static void reportTopology(TopologyPlan topology, List<RoadNode> nodes) {
        QualityGate.Report report = QualityGate.evaluateTopology(
                topology, nodes, QualityGate.Thresholds.lenient());
        if (report.passed()) {
            LOGGER.info("【实际下发路网的拓扑指标】 " + "RoadWeaver network topology: {}", report.describe());
        } else {
            LOGGER.warn("【实际路网低于质量门限，仅报告并仍采用】 " + "RoadWeaver network topology below gate (REPORT-ONLY, still adopted): {}",
                    report.describe());
        }
    }

    /** 节点下标、首个三维代表点和下发连接共用同一顺序。 */
    private record Sites(List<RoadNode> nodes, List<BlockPos> representatives) {
        static Sites collect(List<BlockPos> points) {
            var nodes = new ArrayList<RoadNode>(points.size());
            var representatives = new ArrayList<BlockPos>(points.size());
            var seen = new HashSet<Long>();
            for (BlockPos point : points) {
                if (point == null || !seen.add(CoordKeys.blockXz(point.getX(), point.getZ()))) continue;
                nodes.add(new RoadNode("s" + nodes.size(), point.getX(), point.getZ()));
                representatives.add(point);
            }
            return new Sites(nodes, representatives);
        }

        boolean withinMaxEdge(int from, int to, int maxEdgeLenBlocks) {
            return maxEdgeLenBlocks <= 0 || representatives.get(from).distSqr(representatives.get(to))
                    <= (long) maxEdgeLenBlocks * maxEdgeLenBlocks;
        }

        List<StructureConnection> connections(TopologyPlan topology) {
            // 按源节点稳定排序，同源边沿用拓扑输出顺序。
            var ordered = new ArrayList<>(topology.edges());
            ordered.sort((a, b) -> Integer.compare(a.from(), b.from()));
            var connections = new ArrayList<StructureConnection>(ordered.size());
            for (var edge : ordered) {
                if (edge.from() < 0 || edge.from() >= representatives.size()
                        || edge.to() < 0 || edge.to() >= representatives.size()) continue;
                connections.add(new StructureConnection(representatives.get(edge.from()), representatives.get(edge.to()),
                        ConnectionStatus.PLANNED));
            }
            return connections;
        }
    }

    /** 保留中断位，让调用方能识别取消，已取消请求在采样或发布前终止。 */
    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new java.util.concurrent.CancellationException("测地规划已中断，未发布路网");
        }
    }
}
