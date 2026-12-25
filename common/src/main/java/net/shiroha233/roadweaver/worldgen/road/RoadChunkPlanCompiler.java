/* 文件职责：将道路聚合数据一次性编译为区块局部世界生成计划。 */
package net.shiroha233.roadweaver.worldgen.road;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.persistence.chunk.RoadFingerprint;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionFootprint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongFunction;
import java.util.function.UnaryOperator;

/** 每次编译一个区块，按道路顺序收集施工切片、占地和地形填挖数据。 */
public final class RoadChunkPlanCompiler {
    static final UnaryOperator<List<RoadData>> PHYSICAL_NORMALIZER =
            RoadPhysicalReuseNormalizer::normalizePhysicalOverlaps;
    /** 读端口归属编译领域，门面只转发查询，避免为离线注入增加新的跨层类型依赖。 */
    @FunctionalInterface
    interface Rectangle { List<RoadData> read(int minX, int minZ, int maxX, int maxZ); }
    record Query(Rectangle rectangle, java.util.function.Function<ChunkPos, List<RoadData>> chunk,
                 LongFunction<RoadChunkSlice.Source> source) {
        Query(Rectangle rectangle, java.util.function.Function<ChunkPos, List<RoadData>> chunk) {
            this(rectangle, chunk, ignored -> null);
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int COLUMN_COUNT = 256;
    static final int BANK_WIDTH = 2;
    static final int BRIDGE_TEMPLATE_MARGIN_BLOCKS = 10;
    private static final int FILL_DEPTH = 6;
    private static final float MAX_FILL = 0.5F;
    private static final float MAX_CARVE = 0.6F;

    private final ChunkPos chunkPos;
    private final int chunkMinX;
    private final int chunkMinZ;
    private final int chunkMaxX;
    private final int chunkMaxZ;
    private final boolean includeBridgeSegments;
    private final LongFunction<RoadChunkSlice.Source> source;
    private final List<RasterSegment> rasterSegments = new ArrayList<>();
    private final List<RasterSegment> terrainStampExclusions = new ArrayList<>();
    private final List<RoadChunkSlice> slices = new ArrayList<>();
    private final boolean[] occupied = new boolean[COLUMN_COUNT];

    private RoadChunkPlanCompiler(ChunkPos chunkPos, boolean includeBridgeSegments,
                                  LongFunction<RoadChunkSlice.Source> source) {
        this.chunkPos = chunkPos;
        chunkMinX = chunkPos.getMinBlockX();
        chunkMinZ = chunkPos.getMinBlockZ();
        chunkMaxX = chunkPos.getMaxBlockX();
        chunkMaxZ = chunkPos.getMaxBlockZ();
        this.includeBridgeSegments = includeBridgeSegments;
        this.source = source;
    }

    @FunctionalInterface
    public interface TerrainStampColumn {
        void accept(int x, int z, int minY, int maxY);
    }

    /** 用同一投影访查能产生塑形密度的柱列，矩形四角和零权重边界不需要精采。 */
    public static void visitTerrainStampColumns(int width, BlockPos a, int y0, BlockPos b,
                                                int y1, int clearHeight, TerrainStampColumn visitor) {
        int halfWidth = halfWidth(width);
        int radius = halfWidth + BANK_WIDTH;
        double radiusSq = (double) radius * radius;
        double deckRadiusSq = (double) halfWidth * halfWidth;
        int clear = safeClearHeight(clearHeight);
        var segment = new RasterSegment(a.getX(), a.getZ(), y0, b.getX(), b.getZ(), y1, halfWidth);
        for (int z = Math.min(segment.z0, segment.z1) - radius; z <= Math.max(segment.z0, segment.z1) + radius; z++) {
            for (int x = Math.min(segment.x0, segment.x1) - radius; x <= Math.max(segment.x0, segment.x1) + radius; x++) {
                var projection = project(x, z, segment);
                if (projection.distanceSq() >= radiusSq) continue;
                int surface = surfaceAtProjection(segment, projection);
                int upper = projection.distanceSq() <= deckRadiusSq && clear >= 2
                        ? surface + clear - 1 : surface - 1;
                visitor.accept(x, z, surface - 1 - FILL_DEPTH, upper);
            }
        }
    }

    private static int halfWidth(int width) {
        return Math.max(1, (width + 1) / 2);
    }

    private static int safeClearHeight(int clearHeight) {
        return Math.max(0, Math.min(16, clearHeight));
    }

    public static RoadChunkPlan compile(ChunkPos chunkPos,
                                        Collection<RoadData> roads,
                                        boolean includeBridgeSegments,
                                        int clearHeight,
                                        long revision) {
        return compile(chunkPos, roads, includeBridgeSegments, clearHeight, revision, null);
    }

    static RoadChunkPlan compile(ChunkPos chunkPos, Collection<RoadData> roads, boolean includeBridgeSegments,
                                 int clearHeight, long revision, RoadChunkIntersection.GeometryCache geometry) {
        return compile(chunkPos, roads, includeBridgeSegments, clearHeight, revision, geometry,
                PHYSICAL_NORMALIZER);
    }

    static RoadChunkPlan compile(ChunkPos chunkPos, Collection<RoadData> roads, boolean includeBridgeSegments,
                                 int clearHeight, long revision, RoadChunkIntersection.GeometryCache geometry,
                                 UnaryOperator<List<RoadData>> normalize) {
        return compile(chunkPos, roads, includeBridgeSegments, clearHeight, revision, geometry, normalize,
                ignored -> null);
    }

    static RoadChunkPlan compile(ChunkPos chunkPos, Collection<RoadData> roads, boolean includeBridgeSegments,
                                 int clearHeight, long revision, RoadChunkIntersection.GeometryCache geometry,
                                 UnaryOperator<List<RoadData>> normalize,
                                 LongFunction<RoadChunkSlice.Source> source) {
        if (chunkPos == null) {
            throw new IllegalArgumentException("chunkPos must not be null");
        }
        int safeClearHeight = safeClearHeight(clearHeight);
        List<RoadData> candidates = validRoads(roads);
        // 归一化只改跨度，不改站位和宽度。全不相交才可跳过；有相交时保留其他路的归属与隧道路口证据。
        if (!touchesAnyRoad(candidates, chunkPos, geometry)) {
            return RoadChunkPlan.empty(chunkPos, safeClearHeight, revision);
        }
        CompilationGroup group = geometry == null ? null : geometry.latest;
        if (group == null || !group.matches(candidates, normalize)) {
            group = new CompilationGroup(candidates, normalize);
            if (geometry != null) geometry.latest = group;
        }
        var compiler = new RoadChunkPlanCompiler(chunkPos, includeBridgeSegments, source);
        compiler.collectRoads(group, geometry);
        return compiler.finish(safeClearHeight, revision);
    }

    /** 归属和外部洞口依赖整组有序道路，区块版本、配置及存档凭据仍在每次编译时读取。 */
    static final class CompilationGroup {
        private final List<RoadData> originals;
        private final UnaryOperator<List<RoadData>> normalizer;
        private final List<RoadData> roads;
        private final List<JunctionMarker> junctions;
        private final AtomicReferenceArray<StationMasks> masks;

        CompilationGroup(List<RoadData> candidates, UnaryOperator<List<RoadData>> normalize) {
            originals = candidates;
            normalizer = normalize;
            roads = normalize.apply(candidates);
            junctions = collectTunnelJunctions(roads);
            masks = new AtomicReferenceArray<>(roads.size());
        }

        boolean matches(List<RoadData> candidates, UnaryOperator<List<RoadData>> normalize) {
            if (normalize != normalizer || originals.size() != candidates.size()) return false;
            // 同指纹仍可改高、裁肩或新增保护缺口，必须是同一批冻结实例。
            for (int i = 0; i < originals.size(); i++) {
                if (originals.get(i) != candidates.get(i)) return false;
            }
            return true;
        }

        StationMasks masks(int index) {
            var ready = masks.get(index);
            if (ready != null) return ready;
            // 只展开碰到施工区块的道路。并发冷读允许重复纯计算，发布后各区块只读。
            var built = new StationMasks(roads.get(index), junctions);
            return masks.compareAndSet(index, null, built) ? built : masks.get(index);
        }
    }

    private void collectRoads(CompilationGroup group, RoadChunkIntersection.GeometryCache geometry) {
        for (int i = 0; i < group.roads.size(); i++) {
            RoadData road = group.roads.get(i);
            List<RoadSegmentPlacement> placements = road.roadSegmentList();
            if (placements == null || placements.size() < 2) continue;

            int halfWidth = halfWidth(road.width());
            // 预筛同时覆盖桥模板、洞壳、占地和边坡。切片与填挖共用筛出的站序范围。
            int margin = RoadChunkIntersection.queryMargin(halfWidth);
            var selection = geometry == null ? null : geometry.near(placements, chunkPos, margin);
            if (!RoadChunkIntersection.roadTouchesChunk(placements, chunkPos, margin,
                    bridgeColumnMargin(road), selection)) continue;

            var masks = group.masks(i);
            collectSlice(road, halfWidth, selection, masks);
            // 只有边坡伸进区块时也需要填挖，不能以切片为空跳过。
            collectTerrainEdges(road, halfWidth, selection, masks);
        }
    }

    /** 仅为预筛命中的道路展开掩码，切片和填挖共用本路与邻路合并后的洞内路口。 */
    private static final class StationMasks {
        final long fingerprint;
        final boolean[] bridge;
        final boolean[] bridgeCoverage;
        final boolean[] crossing;
        final boolean[] culvert;
        final boolean[] reuse;
        final boolean[] gap;
        final boolean[] ownJunction;
        final boolean[] tunnel;
        final int[] junctionIndices;
        final boolean[] junction;

        StationMasks(RoadData road, List<JunctionMarker> markers) {
            fingerprint = RoadFingerprint.compute(road);
            var spans = new ExactSpans(road.roadSegmentList(), road.spans());
            bridge = spans.mask(SpanType.BRIDGE);
            bridgeCoverage = spans.bridgeCoverage(bridge);
            crossing = spans.mask(SpanType.ROAD_CROSSING);
            culvert = spans.mask(SpanType.CULVERT);
            reuse = spans.mask(SpanType.NETWORK_REUSE);
            gap = spans.mask(SpanType.PROTECTED_GAP);
            ownJunction = spans.mask(SpanType.TUNNEL_JUNCTION);
            tunnel = spans.mask(SpanType.TUNNEL);
            var placements = road.roadSegmentList();
            int[] external = externalTunnelJunctionIndices(road, placements, tunnel, markers);
            junctionIndices = mergeMarkedIndices(ownJunction, external);
            junction = booleanMask(placements.size(), junctionIndices);
        }

        boolean occupies(int i) {
            return (gap == null || !gap[i]) && (reuse == null || !reuse[i] || junction[i]);
        }
    }

    private void collectSlice(RoadData road, int halfWidth, RoadStationBounds.Selection selection, StationMasks masks) {
        var placements = road.roadSegmentList();
        var footprint = masks.tunnel != null || masks.junctionIndices.length > 0
                ? TunnelConstructionFootprint.of(road) : null;
        List<Integer> localIndices = new ArrayList<>();
        for (int run = 0; run < RoadStationBounds.Selection.count(selection); run++) {
            int end = RoadStationBounds.Selection.end(selection, run, placements.size());
            for (int i = RoadStationBounds.Selection.start(selection, run); i < end; i++) {
                RoadSegmentPlacement placement = placements.get(i);
                if (placement == null || placement.middlePos() == null) continue;
                // 共用与缺口站即使跳过占地，仍须按触达范围进入切片。
                if (masks.occupies(i)) markOccupied(occupied, placement, chunkPos, halfWidth);
                if (touchesSlice(placements, i, masks, footprint)) localIndices.add(i);
            }
        }
        if (localIndices.isEmpty()) {
            if (LOGGER.isDebugEnabled()) logEmptySlice(road, masks);
            return;
        }
        addNeighborIndices(localIndices, placements.size(), masks.reuse);
        localIndices.sort(Comparator.naturalOrder());
        // 临时共用跨度不会改变指纹，用本次编译拿到的同一份索引找原施工输入。
        long fingerprint = masks.fingerprint;
        slices.add(new RoadChunkSlice(road, chunkPos, toIntArray(localIndices), masks.junctionIndices,
                source.apply(fingerprint), fingerprint));
    }

    private boolean touchesSlice(List<RoadSegmentPlacement> placements, int i, StationMasks masks,
                                 TunnelConstructionFootprint footprint) {
        RoadSegmentPlacement placement = placements.get(i);
        int margin = masks.bridgeCoverage != null && masks.bridgeCoverage[i] ? BRIDGE_TEMPLATE_MARGIN_BLOCKS : 0;
        if (RoadChunkIntersection.intersectsChunk(placement, chunkMinX, chunkMinZ, chunkMaxX, chunkMaxZ, margin)) {
            return true;
        }
        // 洞壳可独自跨进邻块，该块也必须拿到施工站，才能补齐侧壁和洞顶。
        if ((masks.tunnel != null && masks.tunnel[i]) || masks.junction[i]) {
            if (footprint.stationTouchesChunk(i, chunkPos, masks.junction[i])) return true;
        }
        // 站间连线可能穿过本区块，两个端点却都在外面。
        if (i > 0 && placements.get(i - 1) != null && RoadChunkIntersection.segmentIntersectsChunk(
                placements.get(i - 1).middlePos(), placement.middlePos(),
                chunkMinX - margin, chunkMinZ - margin, chunkMaxX + margin, chunkMaxZ + margin)) return true;
        return i + 1 < placements.size() && placements.get(i + 1) != null && RoadChunkIntersection.segmentIntersectsChunk(
                placement.middlePos(), placements.get(i + 1).middlePos(),
                chunkMinX - margin, chunkMinZ - margin, chunkMaxX + margin, chunkMaxZ + margin);
    }

    private void logEmptySlice(RoadData road, StationMasks masks) {
        var placements = road.roadSegmentList();
        LOGGER.debug("【区块计划编译未产生局部站点，记录掩码与相交判据】 RoadWeaver compile chunk={},{} road={} produced 0 localIndices; "
                        + "placements={} spans={} maskHits(reuse={},gap={},junction={},tunnel={},bridge={},crossing={}) "
                        + "chunkIntersects={}",
                chunkPos.x, chunkPos.z, masks.fingerprint, placements.size(),
                road.spans() == null ? 0 : road.spans().size(),
                RoadChunkIntersection.countMaskHits(placements, chunkPos, masks.reuse),
                RoadChunkIntersection.countMaskHits(placements, chunkPos, masks.gap),
                RoadChunkIntersection.countMaskHits(placements, chunkPos, masks.ownJunction),
                RoadChunkIntersection.countMaskHits(placements, chunkPos, masks.tunnel),
                RoadChunkIntersection.countMaskHits(placements, chunkPos, masks.bridge),
                RoadChunkIntersection.countMaskHits(placements, chunkPos, masks.crossing),
                RoadChunkIntersection.anyPlacementIntersectsChunk(placements, chunkPos));
    }

    private void collectTerrainEdges(RoadData road, int halfWidth, RoadStationBounds.Selection selection, StationMasks masks) {
        var placements = road.roadSegmentList();
        List<Integer> targetY = road.targetY();
        int radius = halfWidth + BANK_WIDTH;
        for (int run = 0; run < RoadStationBounds.Selection.count(selection); run++) {
            int end = RoadStationBounds.Selection.end(selection, run, placements.size() - 1);
            for (int i = RoadStationBounds.Selection.start(selection, run); i < end; i++) {
                if (!isRenderable(placements.get(i)) || !isRenderable(placements.get(i + 1))) continue;
                // 共用段和保护缺口两侧的过渡边也跳过填挖，洞身与路口留给隧道施工器开挖。
                if (coversEdge(masks.reuse, i)) continue;
                if (coversEdge(masks.gap, i)) {
                    // 相邻有效边的圆头和边坡也可能伸回缺口，须从最终列写入中扣除同一范围。
                    var a = placements.get(i).middlePos();
                    var b = placements.get(i + 1).middlePos();
                    terrainStampExclusions.add(new RasterSegment(a.getX(), a.getZ(),
                            targetAt(targetY, i, a.getY()), b.getX(), b.getZ(),
                            targetAt(targetY, i + 1, b.getY()), halfWidth));
                    continue;
                }
                if (!includeBridgeSegments && coversEdge(masks.bridge, i)) continue;
                if (coversEdge(masks.tunnel, i) || masks.junction[i] || masks.junction[i + 1]) continue;

                BlockPos a = placements.get(i).middlePos();
                BlockPos b = placements.get(i + 1).middlePos();
                int y0 = targetAt(targetY, i, a.getY());
                int y1 = targetAt(targetY, i + 1, b.getY());
                if (Math.max(a.getX(), b.getX()) + radius < chunkMinX
                        || Math.min(a.getX(), b.getX()) - radius > chunkMaxX
                        || Math.max(a.getZ(), b.getZ()) + radius < chunkMinZ
                        || Math.min(a.getZ(), b.getZ()) - radius > chunkMaxZ) continue;
                // 跨路与涵洞按同一边坡半径阻止其他路段填挖，保留净空和通水空间。
                boolean exclude = coversEdge(masks.crossing, i) || coversEdge(masks.culvert, i);
                var segment = new RasterSegment(a.getX(), a.getZ(), y0, b.getX(), b.getZ(), y1, halfWidth);
                (exclude ? terrainStampExclusions : rasterSegments).add(segment);
            }
        }
    }

    private static boolean coversEdge(boolean[] mask, int i) {
        return mask != null && (mask[i] || mask[i + 1]);
    }

    private RoadChunkPlan finish(int clearHeight, long revision) {
        RoadDensityStamp stamp = rasterSegments.isEmpty()
                ? RoadDensityStamp.empty(chunkPos, clearHeight, occupied)
                : compileStamp(chunkPos, rasterSegments, terrainStampExclusions, occupied, clearHeight);
        return RoadChunkPlan.of(chunkPos, slices, stamp, revision);
    }

    private static RoadDensityStamp compileStamp(ChunkPos chunkPos,
                                                  List<RasterSegment> segments,
                                                  List<RasterSegment> exclusions,
                                                  boolean[] occupied,
                                                  int clearHeight) {
        int[] fillTargetY = new int[COLUMN_COUNT];
        int[] carveTargetY = new int[COLUMN_COUNT];
        Arrays.fill(fillTargetY, Integer.MIN_VALUE);
        Arrays.fill(carveTargetY, Integer.MIN_VALUE);
        float[] fillLateral = new float[COLUMN_COUNT];
        float[] carveLateral = new float[COLUMN_COUNT];
        // 先在跨路段实际触及的列上取禁切填并集，避免让区块每一列都扫描所有跨路段。
        int minX = chunkPos.getMinBlockX();
        int minZ = chunkPos.getMinBlockZ();
        boolean[] excluded = exclusions.isEmpty() ? null : new boolean[COLUMN_COUNT];
        for (RasterSegment segment : exclusions) {
            int radius = segment.halfWidth + BANK_WIDTH;
            double radiusSq = (double) radius * radius;
            ColumnBounds bounds = columnBounds(segment, minX, minZ, radius);
            for (int z = bounds.minZ; z <= bounds.maxZ; z++) {
                for (int x = bounds.minX; x <= bounds.maxX; x++) {
                    int index = x | (z << 4);
                    if (!excluded[index] && project(minX + x, minZ + z, segment).distanceSq() <= radiusSq) {
                        excluded[index] = true;
                    }
                }
            }
        }

        // 按原路段顺序更新各列，保留填方等权或多个挖方候选时「先到者胜出」的语义。
        // 胶囊的投影不可能超出端点包围盒加半径，盒外无需计算投影。
        for (RasterSegment segment : segments) {
            int radius = segment.halfWidth + BANK_WIDTH;
            double inner = Math.max(0.0D, segment.halfWidth * 0.25D);
            ColumnBounds bounds = columnBounds(segment, minX, minZ, radius);
            for (int z = bounds.minZ; z <= bounds.maxZ; z++) {
                for (int x = bounds.minX; x <= bounds.maxX; x++) {
                    int index = x | (z << 4);
                    if (excluded != null && excluded[index]) continue;
                    Projection projection = project(minX + x, minZ + z, segment);
                    double distance = Math.sqrt(projection.distanceSq());
                    if (distance > radius) continue;
                    float lateral = (float) smoothFalloff(distance, inner, radius);
                    lateral *= lateral;
                    boolean replaceFill = lateral > fillLateral[index];
                    boolean setCarve = distance <= segment.halfWidth && carveLateral[index] == 0.0F;
                    if (!replaceFill && !setCarve) continue;
                    int surfaceY = surfaceAtProjection(segment, projection);
                    if (replaceFill) {
                        fillLateral[index] = lateral;
                        fillTargetY[index] = surfaceY;
                    }
                    if (setCarve) {
                        carveLateral[index] = 1.0F;
                        carveTargetY[index] = surfaceY;
                    }
                }
            }
        }

        float[] fillDepth = new float[FILL_DEPTH + 1];
        for (int i = 0; i < fillDepth.length; i++) {
            double depthT = Mth.clamp((i + 0.5D) / (FILL_DEPTH + 1.0D), 0.0D, 1.0D);
            fillDepth[i] = MAX_FILL * (float) Math.pow(1.0D - depthT, 2.2D);
        }
        float[] carveDepth = new float[clearHeight + 1];
        for (int i = 0; i < carveDepth.length; i++) {
            double clearT = Mth.clamp(i / (double) Math.max(1, clearHeight), 0.0D, 1.0D);
            carveDepth[i] = -MAX_CARVE * (float) Math.pow(1.0D - clearT, 1.8D);
        }

        // 数组均为本次编译独占且不再写入，直接移交给不可变的列数据。
        return new RoadDensityStamp(chunkPos, fillTargetY, carveTargetY,
                fillLateral, carveLateral, fillDepth, carveDepth, occupied, false);
    }

    private static ColumnBounds columnBounds(RasterSegment segment, int minX, int minZ, int radius) {
        return new ColumnBounds(
                Math.max(0, Math.min(segment.x0, segment.x1) - minX - radius),
                Math.min(15, Math.max(segment.x0, segment.x1) - minX + radius),
                Math.max(0, Math.min(segment.z0, segment.z1) - minZ - radius),
                Math.min(15, Math.max(segment.z0, segment.z1) - minZ + radius));
    }

    private record ColumnBounds(int minX, int maxX, int minZ, int maxZ) {
    }

    private static void markOccupied(boolean[] occupied,
                                     RoadSegmentPlacement placement,
                                     ChunkPos chunkPos,
                                     int halfWidth) {
        if (placement.positions() != null && !placement.positions().isEmpty()) {
            for (BlockPos position : placement.positions()) markOccupied(occupied, position, chunkPos);
        }
        BlockPos middle = placement.middlePos();
        if (middle == null) return;
        int radius = Math.min(16, Math.max(1, halfWidth + 1));
        int chunkMinX = chunkPos.getMinBlockX();
        int chunkMinZ = chunkPos.getMinBlockZ();
        int localCenterX = middle.getX() - chunkMinX;
        int localCenterZ = middle.getZ() - chunkMinZ;
        if (localCenterX < -radius || localCenterX >= 16 + radius
                || localCenterZ < -radius || localCenterZ >= 16 + radius) return;
        int radiusSquared = radius * radius;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                if (dx * dx + dz * dz <= radiusSquared) {
                    markOccupied(occupied, middle.getX() + dx, middle.getZ() + dz, chunkPos);
                }
            }
        }
    }

    private static void markOccupied(boolean[] occupied, BlockPos position, ChunkPos chunkPos) {
        if (position == null) return;
        markOccupied(occupied, position.getX(), position.getZ(), chunkPos);
    }

    private static void markOccupied(boolean[] occupied, int blockX, int blockZ, ChunkPos chunkPos) {
        int localX = blockX - chunkPos.getMinBlockX();
        int localZ = blockZ - chunkPos.getMinBlockZ();
        if ((localX | localZ) < 0 || localX >= 16 || localZ >= 16) return;
        occupied[localX | (localZ << 4)] = true;
    }

    private static boolean touchesAnyRoad(List<RoadData> roads, ChunkPos chunkPos,
                                          RoadChunkIntersection.GeometryCache geometry) {
        for (RoadData road : roads) {
            var stations = road.roadSegmentList();
            if (stations.size() < 2) continue;
            int margin = RoadChunkIntersection.queryMargin(Math.max(1, (road.width() + 1) / 2));
            var selection = geometry == null ? null : geometry.near(stations, chunkPos, margin);
            if (RoadChunkIntersection.roadTouchesChunk(stations, chunkPos, margin,
                    bridgeColumnMargin(road), selection)) return true;
        }
        return false;
    }

    private static int bridgeColumnMargin(RoadData road) {
        // 两次预筛都要包含编译循环对桥站的放宽。纯陆路仍按原占地筛选。
        for (RoadSpan span : road.spans()) {
            if (span.type() == SpanType.BRIDGE) return BRIDGE_TEMPLATE_MARGIN_BLOCKS;
        }
        return 0;
    }

    private static List<RoadData> validRoads(Collection<RoadData> roads) {
        if (roads == null || roads.isEmpty()) return List.of();
        List<RoadData> valid = new ArrayList<>(roads.size());
        for (RoadData road : roads) {
            if (road == null || road.roadSegmentList() == null || road.roadSegmentList().isEmpty()) continue;
            valid.add(road);
        }
        return List.copyOf(valid);
    }

    /** 地图复用施工物理归属归一，重开丢失规划内存后也不重复显示已让给主路的走廊。 */
    public static List<RoadData> normalizeForPhysicalOwnership(Collection<RoadData> roads) {
        List<RoadData> valid = validRoads(roads);
        return RoadPhysicalReuseNormalizer.normalizePhysicalOverlaps(valid);
    }


    private static List<JunctionMarker> collectTunnelJunctions(List<RoadData> roads) {
        List<JunctionMarker> markers = new ArrayList<>();
        for (RoadData road : roads) {
            List<RoadSegmentPlacement> placements = road.roadSegmentList();
            boolean[] mask = buildSpanMask(placements, road.spans(), SpanType.TUNNEL_JUNCTION);
            if (mask == null) continue;
            for (int i = 0; i < placements.size(); i++) {
                if (!mask[i]) continue;
                RoadSegmentPlacement placement = placements.get(i);
                if (placement == null || placement.middlePos() == null) continue;
                markers.add(new JunctionMarker(road, placement));
            }
        }
        return List.copyOf(markers);
    }

    private static int[] externalTunnelJunctionIndices(RoadData road,
                                                        List<RoadSegmentPlacement> placements,
                                                        boolean[] tunnelMask,
                                                        List<JunctionMarker> markers) {
        if (tunnelMask == null || markers.isEmpty()) return new int[0];
        Set<Integer> indices = new HashSet<>();
        for (int i = 0; i < placements.size(); i++) {
            if (!tunnelMask[i]) continue;
            RoadSegmentPlacement placement = placements.get(i);
            if (placement == null || placement.middlePos() == null) continue;
            for (JunctionMarker marker : markers) {
                // 支洞与主洞有高差时仍须打开路口断面，使两个洞体连通。
                if (marker.owner() == road) continue;
                // 近距离已满足原路口判据，无需为精确占地比较临时构造集合；远处仍保留宽占地相交判断。
                if (horizontalDistance(placement.middlePos(), marker.placement().middlePos()) > 8
                        && !RoadPhysicalReuseNormalizer.footprintsIntersect(placement, marker.placement())) continue;
                for (int delta = -1; delta <= 1; delta++) {
                    int candidate = i + delta;
                    if (candidate >= 0 && candidate < placements.size() && tunnelMask[candidate]) {
                        indices.add(candidate);
                    }
                }
                break;
            }
        }
        return indices.stream().sorted().mapToInt(Integer::intValue).toArray();
    }

    private static int horizontalDistance(BlockPos first, BlockPos second) {
        if (first == null || second == null) return Integer.MAX_VALUE;
        return Math.max(Math.abs(first.getX() - second.getX()), Math.abs(first.getZ() - second.getZ()));
    }

    private static int[] mergeMarkedIndices(boolean[] ownMask, int[] external) {
        Set<Integer> indices = new HashSet<>();
        if (ownMask != null) {
            for (int i = 0; i < ownMask.length; i++) {
                if (ownMask[i]) indices.add(i);
            }
        }
        if (external != null) {
            for (int index : external) indices.add(index);
        }
        return indices.stream().sorted().mapToInt(Integer::intValue).toArray();
    }

    private static boolean[] booleanMask(int size, int[] indices) {
        boolean[] mask = new boolean[Math.max(0, size)];
        if (indices != null) {
            for (int index : indices) {
                if (index >= 0 && index < mask.length) mask[index] = true;
            }
        }
        return mask;
    }

    private record JunctionMarker(RoadData owner, RoadSegmentPlacement placement) {
    }

    /** 保留直接命中的站位，向两侧各补两站施工邻域，跳过新增的共用站。 */
    private static void addNeighborIndices(List<Integer> indices, int size, boolean[] excluded) {
        Set<Integer> expanded = new HashSet<>(indices);
        for (int index : indices) {
            for (int delta = -2; delta <= 2; delta++) {
                int candidate = index + delta;
                if (candidate >= 0 && candidate < size
                        && (excluded == null || candidate >= excluded.length || !excluded[candidate])) {
                    expanded.add(candidate);
                }
            }
        }
        indices.clear();
        indices.addAll(expanded);
    }

    private static boolean isRenderable(RoadSegmentPlacement placement) {
        return placement != null && placement.middlePos() != null
                && placement.positions() != null && !placement.positions().isEmpty();
    }

    static int targetAt(List<Integer> targetY, int index, int fallback) {
        return targetY != null && index >= 0 && index < targetY.size() && targetY.get(index) != null
                ? targetY.get(index) : fallback;
    }

    static boolean[] buildSpanMask(List<RoadSegmentPlacement> segments,
                                           List<RoadSpan> spans,
                                           SpanType type) {
        return new ExactSpans(segments, spans).mask(type);
    }

    /** 编译器只接受精确XZ；未命中返回null，与施工4格近站规则严格分开。 */
    static final class ExactSpans {
        private final List<RoadSegmentPlacement> segments;
        private final List<RoadSpan> spans;
        private final Map<SpanType, boolean[]> masks = new java.util.EnumMap<>(SpanType.class);
        private final RoadReuseStationIndex indices;
        ExactSpans(List<RoadSegmentPlacement> segments, List<RoadSpan> spans) {
            this.segments = segments; this.spans = spans;
            this.indices = new RoadReuseStationIndex(segments);
        }
        boolean[] mask(SpanType type) {
            if (spans == null || spans.isEmpty()) return null;
            if (masks.containsKey(type)) return masks.get(type);
            // 无关类型不必建表。不同跨度共用同一份分层索引。
            if (spans.stream().noneMatch(span -> span != null && span.type() == type)) {
                masks.put(type, null); return null;
            }
            boolean[] mask = new boolean[segments.size()]; boolean found = false;
            for (RoadSpan span : spans) {
                if (span == null || span.type() != type || span.start() == null || span.end() == null) continue;
                int start = indices.last(span.start());
                int end = indices.last(span.end());
                if (start < 0 || end < 0) continue;
                int from = Math.max(0, Math.min(start, end)), to = Math.min(mask.length - 1, Math.max(start, end));
                for (int i = from; i <= to; i++) mask[i] = true;
                found = true;
            }
            masks.put(type, found ? mask : null);
            return found ? mask : null;
        }

        /** 短间隔可能并入相邻桥段。这里只放宽站点查找，实际建桥与地形印章仍各用自己的掩码。 */
        boolean[] bridgeCoverage(boolean[] exact) {
            if (exact == null) return null;
            int maxGap = RoadConstants.BRIDGE_MERGE_GAP_MAX;
            boolean[] coverage = exact;
            int previous = -1;
            for (int i = 0; i < exact.length; i++) {
                if (!exact[i]) continue;
                if (previous >= 0 && i > previous + 1 && i - previous - 1 <= maxGap) {
                    BlockPos a = segments.get(previous).middlePos(), b = segments.get(i).middlePos();
                    long dx = (long) b.getX() - a.getX(), dz = (long) b.getZ() - a.getZ();
                    if (dx * dx + dz * dz <= maxGap * maxGap) {
                        if (coverage == exact) coverage = exact.clone();
                        Arrays.fill(coverage, previous + 1, i, true);
                    }
                }
                previous = i;
            }
            return coverage;
        }
    }

    // 保护验收必须使用和密度编译相同的标高舍入。
    private static int surfaceAtProjection(RasterSegment segment, Projection projection) {
        return (int) Math.round(segment.y0 + projection.t() * (segment.y1 - segment.y0));
    }

    private static Projection project(int x, int z, RasterSegment segment) {
        double dx = segment.x1 - segment.x0;
        double dz = segment.z1 - segment.z0;
        double lenSq = dx * dx + dz * dz;
        double t = lenSq < 1.0E-9D
                ? 0.0D
                : Mth.clamp(((x - segment.x0) * dx + (z - segment.z0) * dz) / lenSq, 0.0D, 1.0D);
        double px = segment.x0 + t * dx;
        double pz = segment.z0 + t * dz;
        double ddx = x - px;
        double ddz = z - pz;
        return new Projection(t, ddx * ddx + ddz * ddz);
    }

    private static double smoothFalloff(double distance, double fullRadius, double zeroRadius) {
        if (distance <= fullRadius) return 1.0D;
        if (distance >= zeroRadius) return 0.0D;
        double t = (distance - fullRadius) / (zeroRadius - fullRadius);
        double x = Mth.clamp(t, 0.0D, 1.0D);
        double smooth = x * x * x * (x * (x * 6.0D - 15.0D) + 10.0D);
        return 1.0D - smooth;
    }

    private record Projection(double t, double distanceSq) {
    }

    private record RasterSegment(int x0, int z0, int y0,
                                 int x1, int z1, int y1,
                                 int halfWidth) {
    }

    private static int[] toIntArray(List<Integer> values) {
        int[] result = new int[values.size()];
        for (int i = 0; i < values.size(); i++) result[i] = values.get(i);
        return result;
    }
}
