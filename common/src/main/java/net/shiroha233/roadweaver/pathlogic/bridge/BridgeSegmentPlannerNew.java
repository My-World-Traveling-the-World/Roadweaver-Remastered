/* 文件职责：共享模板桥的几何投影与预测，实际施工仅写当前区块拥有的体素。 */
package net.shiroha233.roadweaver.pathlogic.bridge;
import net.shiroha233.roadweaver.core.model.CoordKeys;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.structures.registry.BridgeTemplateStructureRegistry;
import net.shiroha233.roadweaver.structures.registry.BridgeTemplateStructureRegistry.BridgeTemplate;
import net.shiroha233.roadweaver.util.Line;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** 沿道路站序铺设模板桥体，模板不可用时由调用方使用程序化桥。 */
public final class BridgeSegmentPlannerNew {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final Set<String> LOGGED_BRIDGES = ConcurrentHashMap.newKeySet();
    /** 诊断模板桥新增支撑列数量，不以计数决定建造行为。 */
    private static final java.util.concurrent.atomic.AtomicLong PIERS_PLACED =
            new java.util.concurrent.atomic.AtomicLong();
    /** 统计陆侧桥口通过桥身映射补齐甲板的次数。 */
    private static final java.util.concurrent.atomic.AtomicLong LANDING_MOUTHS_FILLED =
            new java.util.concurrent.atomic.AtomicLong();

    /** 返回本进程实际新增的模板桥支撑列数，不能当作某一条桥的完工证明。 */
    public static long piersPlaced() {
        return PIERS_PLACED.get();
    }

    /** 统计模板桥陆侧口部的体素补齐，便于定位入口缺块。 */
    public static long landingMouthsFilled() {
        return LANDING_MOUTHS_FILLED.get();
    }

    // 规划和施工共用模板与水线读口，才能离线复现桥口映射而不复制几何。
    interface PlanningAccess {
        BridgeTemplate template(int seed);
        boolean isOpenWater(BlockPos pos);
    }

    interface PlacementAccess extends PlanningAccess {
        ModConfig config();
        String dimensionId();
        boolean isProtected(BlockPos pos, RoadData road);
        boolean clearHeadroom(List<BlockPos> surfaceColumns, RoadData road, ModConfig config);
        int minBuildHeight();
        int maxBuildHeight();
        BlockState getBlockState(BlockPos pos);
        boolean isFullBlock(BlockState state, BlockPos pos);
        BlockState updateFromNeighbourShapes(BlockState state, BlockPos pos);
        void setBlock(BlockPos pos, BlockState state);
    }

    private BridgeSegmentPlannerNew() {
    }

    /** 保护拒建要传回施工台账，不能触发改用程序桥。 */
    public enum PlacementResult { PLACED, NO_DECK, OUTSIDE, BLOCKED }

    /** 本站模板桥输入，区块归属与定稿脚底高度随施工请求一起传递。 */
    public record PlacementRequest(ChunkPos chunk, RoadData road, Line line, RoadSegmentPlacement segment,
                                   BlockPos middle, BlockPos previous, int deckY, boolean landingStation,
                                   java.util.function.BooleanSupplier drySpan) {
        public PlacementRequest(ChunkPos chunk, RoadData road, Line line, RoadSegmentPlacement segment,
                                BlockPos middle, BlockPos previous, int deckY, boolean landingStation) {
            this(chunk, road, line, segment, middle, previous, deckY, landingStation, () -> true);
        }
    }

    /** 兼容入口沿用本路配置，独立调用时才复制当前全局配置。 */
    public static PlacementResult processSegment(
            WorldGenLevel world,
            ChunkPos currentChunk,
            RoadData road,
            Line line,
            RoadSegmentPlacement segment,
            BlockPos middle,
            BlockPos previous,
            int deckY,
            boolean landingStation) {
        return processSegment(world, currentChunk, road, line, segment, middle, previous,
                deckY, landingStation, ConfigService.captureRouteSettings());
    }

    /** 施工入口传入本片段的配置快照，净空、灯距和桥墩共同消费这份配置。 */
    public static PlacementResult processSegment(
            WorldGenLevel world, ChunkPos currentChunk, RoadData road, Line line,
            RoadSegmentPlacement segment, BlockPos middle, BlockPos previous,
            int deckY, boolean landingStation, ModConfig config) {
        return processSegment(world, config, new PlacementRequest(currentChunk, road, line,
                segment, middle, previous, deckY, landingStation));
    }

    /** 正式施工直接传递站点请求，配置由本片段世界适配器持有。 */
    public static PlacementResult processSegment(WorldGenLevel world, ModConfig config, PlacementRequest request) {
        return processSegment(new WorldTemplateBridgeAccess(world, config), request);
    }

    static PlacementResult processSegment(PlacementAccess access, PlacementRequest request) {
        ChunkPos currentChunk = request.chunk();
        RoadData road = request.road();
        Line line = request.line();
        RoadSegmentPlacement segment = request.segment();
        BlockPos middle = request.middle(), previous = request.previous();
        int deckY = request.deckY();
        boolean landingStation = request.landingStation();
        ModConfig config = access.config();
        double bridgeLength = line.getTotalLength();
        BridgeTemplate bridge = access.template(line.bridgeTemplateSeed());
        if (!coversSpan(bridge, line) || !request.drySpan().getAsBoolean()) return PlacementResult.NO_DECK;
        String logKey = access.dimensionId() + "|" + Math.round(bridgeLength)
                + "|" + bridge.getId();
        if (LOGGED_BRIDGES.add(logKey)) {
            LOGGER.info("【本段选用的原始桥模板及桥面高度】 " + "RoadWeaver original bridge template={} lengthBlocks={} deckY={}",
                    bridge.getId(), Math.round(bridgeLength), deckY);
        }

        var bounds = ProjectionBounds.around(previous, middle).inside(currentChunk);

        List<TemplatePlacement> placements = new ArrayList<>();
        var omittedApproach = new ArrayList<BlockPos>();
        TemplateBlockConsumer collect = (pos, state) -> {
            if (!ownsTarget(currentChunk, pos)) {
                return false;
            }
            if (line.isApproachVolume(pos)) {
                omittedApproach.add(pos);
                return false;
            }
            if (state.getBlock() instanceof FenceBlock && line.isRoadWalkway(pos)) {
                LOGGER.debug("【模板桥护栏避让通行列】 [ROAD-BRIDGE-RAIL] pos={} result=walkway_reserved", pos);
                return false;
            }
            placements.add(new TemplatePlacement(pos, state));
            return true;
        };
        var footprint = deckFootprint(line, segment);
        boolean ownsDeck = footprint.contains(currentChunk);
        List<ProjectedColumn> projection = projectColumns(bridge, line, footprint.columns(), deckY, bounds);
        boolean hasAbutment = touchesAbutment(bridge, projection);
        // 桥身列全在重复区间，读站心水面不会改变投影，邻块也不用碰这列。
        boolean clampToBody = hasAbutment && access.isOpenWater(middle);
        TemplateVisit visit = visitTemplateBlocks(bridge, projection, deckY, landingStation, clampToBody, collect);

        // 干岸桥台或贴岸的桥身可能只有低半砖。再试一次桥身列，成功时仍保留原模板的材质。
        boolean repairedLanding = false;
        if (hasAbutment && !clampToBody && !visit.handles(ownsDeck, landingStation, line)) {
            placements.clear();
            omittedApproach.clear();
            visit = visitTemplateBlocks(
                    bridge, projection, deckY, landingStation, true, collect);
            repairedLanding = landingStation;
        }

        if (!omittedApproach.isEmpty()) {
            LOGGER.info("【桥模板避让定稿接坡体积】 [ROAD-BRIDGE-APPROACH] chunk={} first={} omitted={} result=filtered",
                    currentChunk, omittedApproach.getFirst(), omittedApproach.size());
        }
        if (!visit.handles(ownsDeck, landingStation, line)) {
            if (!line.hasRoadDeck()) return PlacementResult.NO_DECK;
            return ownsDeck ? PlacementResult.BLOCKED : PlacementResult.OUTSIDE;
        }
        // 投影也会收集站点前后及路幅外的模板件。保留其保护块，同时允许路幅内的甲板施工。
        for (var iterator = placements.iterator(); iterator.hasNext(); ) {
            BlockPos pos = iterator.next().pos();
            if (!isWallOwned(pos) && !access.isProtected(pos, road)) continue;
            if (footprint.columns().contains(CoordKeys.blockXz(pos.getX(), pos.getZ()))) return PlacementResult.BLOCKED;
            iterator.remove();
        }
        // 只接收模板外伸件的区块可能一个可写体素都不剩，仍应报告没有可施工模板。
        if (placements.isEmpty()) return line.hasRoadDeck() ? PlacementResult.OUTSIDE : PlacementResult.NO_DECK;

        // 曲桥与程序桥使用同一列映射。映射后再划归区块，避免清掉原弦线或邻区块的方块。
        if (segment != null && segment.positions() != null) {
            List<BlockPos> surfaceColumns = new ArrayList<>(segment.positions().size());
            for (BlockPos mapped : line.mapRoadPositions(segment.positions())) {
                if (mapped == null || !ownsTarget(currentChunk, mapped)) continue;
                int surfaceY = line.roadDeckHeight(mapped.getX(), mapped.getZ(), deckY);
                // 旧路的承托在脚底下一格。超出当前世界高度时，重试也无法落块。
                if (surfaceY <= access.minBuildHeight() || surfaceY > access.maxBuildHeight()) {
                    return PlacementResult.BLOCKED;
                }
                surfaceColumns.add(mapped.atY(surfaceY));
            }
            // 运行时出现保护也必须拒建，不能把堵住的甲板记为模板施工成功。
            if (!surfaceColumns.isEmpty() && !access.clearHeadroom(surfaceColumns, road, config)) return PlacementResult.BLOCKED;
        }

        var lights = templateLightPositions(line, currentChunk, deckY, placements, config.bridge().lightIntervalBlocks());
        for (TemplatePlacement placement : placements) {
            BlockPos pos = placement.pos();
            if (isWallOwned(pos)) continue;
            // 相邻站会重复投影同一列。状态已相同仍要重算护栏连接，落块后按世界实值更新。
            BlockState current = access.getBlockState(pos);
            // 灯距、桥板或邻灯变化时重走放灯判定，其余重叠投影保留已完成的灯位。
            if (current.is(Blocks.SEA_LANTERN) && lights.contains(pos)
                    && canReplaceWithLight(access, pos, placement.state())) continue;
            if (current != placement.state()) {
                access.setBlock(pos, placement.state());
                current = access.getBlockState(pos);
                // 只有本站承托写入失败才交回事务重试，外伸装饰不影响桥面完工。
                if (current != placement.state() && pos.getY() + 1 == line.roadDeckHeight(pos.getX(), pos.getZ(), deckY)
                        && footprint.columns().contains(CoordKeys.blockXz(pos.getX(), pos.getZ()))) {
                    BridgeBuilder.deferIncompleteDeck();
                }
            }
            BlockState updated = access.updateFromNeighbourShapes(current, pos);
            if (updated != current) access.setBlock(pos, updated);
        }

        placeTemplateCenterLight(access, road, lights);
        placeTemplatePiers(access, currentChunk, road, line, deckY, config);
        if (repairedLanding) {
            long filled = LANDING_MOUTHS_FILLED.incrementAndGet();
            if (filled <= 8 || filled % 32 == 0) {
                LOGGER.info("【模板桥台无桥面，使用桥身列映射补齐接岸】 RoadWeaver bridge landing mouth had no deck in the template abutment; "
                                + "used the body column mapping instead deckY={} placedBlocks={} coveredRoadColumns={} count={}",
                        deckY, visit.placedBlocks(), visit.coveredRoadColumns(), filled);
            }
        }

        return PlacementResult.PLACED;
    }

    /** 查询长城墙体归属，命中时保留受保护方块。 */
    private static boolean isWallOwned(BlockPos pos) {
        return pos != null && net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.SURFACE,
                pos.getX(), pos.getY(), pos.getZ());
    }

    /** 在本区块内为模板桥放置支撑墩。 */
    private static void placeTemplatePiers(PlacementAccess access, ChunkPos currentChunk, RoadData road,
                                           Line line, int deckY, ModConfig config) {
        var bridge = config.bridge();
        int minY = templatePierBottomY(deckY, bridge.pierMaxHeight(), access.minBuildHeight());
        int maxY = deckY - 2;
        if (minY > maxY) return;
        BlockState support = BridgeMaterialPalette.forRange(road, 0, 0).support();
        visitTemplatePierColumns(line, currentChunk, bridge.pierInterval(), (x, z) -> {
            boolean placed = false;
            for (int y = maxY; y >= minY; y--) {
                BlockPos pos = new BlockPos(x, y, z);
                BlockState existing = access.getBlockState(pos);
                if (existing.blocksMotion()) break;
                if (access.isProtected(pos, road)) break;
                if (isWallOwned(pos)) break;
                access.setBlock(pos, support);
                placed = true;
            }
            if (placed) {
                PIERS_PLACED.incrementAndGet();
            }
        });
    }

    /** 模板桥与程序桥共用开关，零或负值关闭支撑，返回空区间。 */
    public static int templatePierBottomY(int deckY, int configuredCap, int minBuildY) {
        if (!BridgePierPolicy.isEnabled(configuredCap)) return deckY;
        return Math.max(minBuildY + 1, deckY - 1 - configuredCap);
    }

    @FunctionalInterface
    public interface PierColumnVisitor {
        void visit(int x, int z);
    }

    /** 施工和审计共用曲线里程及区块归属，才不会在弯桥上核查原弦线。 */
    public static void visitTemplatePierColumns(Line line, ChunkPos chunk, int configuredInterval,
            PierColumnVisitor visitor) {
        int interval = Math.max(3, configuredInterval);
        double length = Math.max(1.0D, line.getTotalLength());
        var distances = samplesNearChunk(line, chunk, 0, length, interval * 0.5D, interval);
        for (double at = distances.first(); at <= distances.last() && at < length; at += interval) {
            Vec3 point = line.pointAt(at / length);
            int x = (int) Math.floor(point.x);
            int z = (int) Math.floor(point.z);
            if ((x >> 4) == chunk.x && (z >> 4) == chunk.z) visitor.visit(x, z);
        }
    }

    /** 海晶灯按桥自身跨度里程布置，使用本区块实际放出的模板列，不跨区块补灯。 */
    private static void placeTemplateCenterLight(PlacementAccess access, RoadData road, List<BlockPos> lights) {
        for (var lightPos : lights) {
            BlockState existing = access.getBlockState(lightPos);
            if (existing.is(Blocks.SEA_LANTERN)) continue;
            if (access.isProtected(lightPos, road) || isWallOwned(lightPos)) continue;
            if (!canReplaceWithLight(access, lightPos, existing)) continue;
            access.setBlock(lightPos, Blocks.SEA_LANTERN.defaultBlockState());
        }
    }

    /** 重投影和首次放灯共用整格桥板、无水和同层八邻格判定。 */
    private static boolean canReplaceWithLight(PlacementAccess access, BlockPos pos, BlockState state) {
        return !state.isAir() && state.getFluidState().isEmpty()
                && access.isFullBlock(state, pos) && !hasNearbySeaLantern(access, pos);
    }

    /** 只暴露正式允许替换为灯的准确格，现场保护、已有邻灯和完整承托继续由施工检查。 */
    public static List<BlockPos> plannedCenterLightPositions(Line line, ChunkPos chunk, int deckY,
                                                            List<PlannedBlock> cells) {
        return plannedCenterLightPositions(line, chunk, deckY, cells, ConfigService.routeSettings());
    }

    public static List<BlockPos> plannedCenterLightPositions(Line line, ChunkPos chunk, int deckY,
                                                            List<PlannedBlock> cells, ModConfig config) {
        var placements = cells.stream().filter(cell -> ChunkPos.asLong(cell.position()) == chunk.toLong())
                .map(cell -> new TemplatePlacement(cell.position(), cell.state())).toList();
        return templateLightPositions(line, chunk, deckY, placements, config.bridge().lightIntervalBlocks());
    }

    private static List<BlockPos> templateLightPositions(Line line, ChunkPos chunk, int deckY,
                                                         List<TemplatePlacement> placements, int interval) {
        if (interval <= 0 || placements == null || placements.isEmpty()) return List.of();
        double length = line.getTotalLength();
        if (!(length > 0.0D)) return List.of();
        var result = new ArrayList<BlockPos>();
        var distances = samplesNearChunk(line, chunk, 1, length, 0.0D, interval);
        for (double spanDistance = distances.first();
                spanDistance <= distances.last() && spanDistance <= length; spanDistance += interval) {
            var position = deckCenterColumn(line, spanDistance / length, deckY, placements);
            if (position != null) result.add(position);
        }
        return List.copyOf(result);
    }

    record SpanSamples(double first, double last) {}

    static SpanSamples samplesNearChunk(Line line, ChunkPos chunk, int margin, double length,
                                       double offset, int interval) {
        // 落列用 floor，最大边要再加一格。里程向外取到旧采样点，边界仍由原来的落列检查决定。
        var range = line.horizontalParameterRange(chunk.getMinBlockX() - margin, chunk.getMinBlockZ() - margin,
                (double) chunk.getMaxBlockX() + margin + 1.0D, (double) chunk.getMaxBlockZ() + margin + 1.0D);
        double first = Math.max(0.0D, Math.floor((range.first() * length - offset) / interval));
        double last = Math.ceil((range.last() * length - offset) / interval);
        return new SpanSamples(offset + first * interval, offset + last * interval);
    }

    /** 斜向投影去重时保留同层相邻海晶灯，包含原模板和其他来源放置的灯。 */
    private static boolean hasNearbySeaLantern(PlacementAccess access, BlockPos center) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                if (access.getBlockState(center.offset(dx, 0, dz)).is(Blocks.SEA_LANTERN)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 根据桥线里程取得桥面中心列。 */
    private static BlockPos deckCenterColumn(Line line,
                                             double t,
                                             int deckY,
                                             List<TemplatePlacement> placements) {
        Vec3 center = line.pointAt(Math.max(0.0D, Math.min(1.0D, t)));
        int columnX = (int) Math.floor(center.x);
        int columnZ = (int) Math.floor(center.z);
        BlockPos exact = null;
        double exactScore = Double.POSITIVE_INFINITY;
        BlockPos near = null;
        double nearScore = Double.POSITIVE_INFINITY;
        for (TemplatePlacement placement : placements) {
            BlockPos pos = placement.pos();
            int dx = pos.getX() - columnX;
            int dz = pos.getZ() - columnZ;
            if (dx == 0 && dz == 0) {
                double score = Math.abs(pos.getY() - deckY);
                if (score < exactScore) {
                    exactScore = score;
                    exact = pos;
                }
                continue;
            }
            double lateral = dx * dx + dz * dz;
            if (lateral > 2.25D) continue;
            double score = lateral + Math.abs(pos.getY() - deckY) * 0.25D;
            if (score < nearScore) {
                nearScore = score;
                near = pos;
            }
        }
        // 已定稿的桥面中心列只有一个区块负责。邻块不能抢先在边板补灯，令灯位随施工顺序漂移。
        if (line.hasRoadDeck()) return exact;
        return exact != null ? exact : near;
    }

    /** 同时返回模板几何与程序化主体抑制信息，使校验覆盖真正会写出的体积。 */
    public static PlannedBridge plannedBridge(
            ServerLevel level,
            Line line,
            RoadSegmentPlacement segment,
            BlockPos middle,
            BlockPos previous,
            int deckY,
            boolean landingStation,
            Predicate<BlockPos> openWater) {
        // 预热的区块可能尚未生成，水面由规划提供；世界句柄只用来选择模板。
        return plannedBridgeWithAccess(new PlanningAccess() {
            public BridgeTemplate template(int seed) {
                return BridgeTemplateStructureRegistry.chooseOriginal(level, seed);
            }

            public boolean isOpenWater(BlockPos pos) {
                return openWater.test(pos);
            }
        }, line, segment, middle, previous, deckY, landingStation);
    }

    static PlannedBridge plannedBridgeWithAccess(
            PlanningAccess access,
            Line line,
            RoadSegmentPlacement segment,
            BlockPos middle,
            BlockPos previous,
            int deckY,
            boolean landingStation) {
        if (access == null || line == null || segment == null || middle == null || previous == null) {
            return PlannedBridge.none();
        }
        BridgeTemplate bridge = access.template(line.bridgeTemplateSeed());
        if (!coversSpan(bridge, line)) return PlannedBridge.none();
        var footprint = deckFootprint(line, segment);
        var projection = projectColumns(bridge, line, footprint.columns(), deckY, ProjectionBounds.around(previous, middle));
        // 预测和施工用同一口径判断每个区块是否真正有甲板，再决定是否需要验收程序桥。
        boolean wetAbutment = touchesAbutment(bridge, projection) && access.isOpenWater(middle);
        ChunkPos centerChunk = new ChunkPos(middle);
        return new TemplateProjection(bridge, line, projection, deckY, footprint)
                .planChunks(wetAbutment, centerChunk, landingStation);
    }

    private static boolean touchesAbutment(BridgeTemplate bridge, List<ProjectedColumn> projection) {
        int start = bridge.getStartLength();
        double end = bodyEndX(bridge);
        for (ProjectedColumn column : projection) {
            if (column.templateX() < start || column.templateX() > end) return true;
        }
        return false;
    }

    /** 整跨选材后才裁出各区块的模板体积。 */
    private record TemplateProjection(BridgeTemplate bridge, Line line, List<ProjectedColumn> projection,
                                      int deckY, DeckFootprint footprint) {
        private PlannedBridge planChunks(boolean wetAbutment, ChunkPos centerChunk, boolean landingStation) {
            Map<Long, List<ProjectedColumn>> columnsByChunk = new HashMap<>();
            for (ProjectedColumn column : projection) {
                long chunk = ChunkPos.asLong(column.x() >> 4, column.z() >> 4);
                columnsByChunk.computeIfAbsent(chunk, ignored -> new ArrayList<>()).add(column);
            }
            var cells = new ArrayList<PlannedBlock>();
            TemplateBlockConsumer collectAll = (pos, state) -> {
                if (line.isApproachVolume(pos)) return false;
                if (state.getBlock() instanceof FenceBlock && line.isRoadWalkway(pos)) return false;
                cells.add(new PlannedBlock(pos, state));
                return true;
            };
            boolean centerChunkHandles = false;
            var handledChunks = new HashSet<Long>();
            for (var entry : columnsByChunk.entrySet()) {
                int before = cells.size();
                boolean ownsDeck = footprint.chunks().contains(entry.getKey());
                boolean hasAbutment = touchesAbutment(bridge, entry.getValue());
                boolean clampToBody = hasAbutment && wetAbutment;
                var visit = visitTemplateBlocks(bridge, entry.getValue(), deckY, landingStation, clampToBody, collectAll);
                if (!visit.handles(ownsDeck, landingStation, line) && hasAbutment && !clampToBody) {
                    cells.subList(before, cells.size()).clear();
                    visit = visitTemplateBlocks(bridge, entry.getValue(), deckY, landingStation, true, collectAll);
                }
                if (!visit.handles(ownsDeck, landingStation, line)) {
                    // 有路幅却无可走甲板时，预检要走程序桥的体积，舍弃模板候选体素。
                    cells.subList(before, cells.size()).clear();
                    continue;
                }
                if (entry.getKey() == centerChunk.toLong()) centerChunkHandles = true;
                handledChunks.add(entry.getKey());
            }
            if (columnsByChunk.size() > 1) {
                // 复原逐列体素顺序，多个冲突同时存在时仍从同一个方位开始验收。
                cells.sort(Comparator.comparingInt((PlannedBlock cell) -> cell.position().getX())
                        .thenComparingInt(cell -> cell.position().getZ()).thenComparingInt(cell -> -cell.position().getY()));
            }
            return new PlannedBridge(cells.stream().map(PlannedBlock::position).toList(), centerChunkHandles, cells, handledChunks);
        }
    }

    private static TemplateVisit visitTemplateBlocks(BridgeTemplate bridge, List<ProjectedColumn> projection,
            int deckY, boolean landingStation, boolean clampColumnToBody, TemplateBlockConsumer consumer) {
        int placedBlocks = 0;
        int coveredRoadColumns = 0;
        // 开放水域的桥台直接沿用桥身列。干岸桥口首次投影缺甲板时，调用方也用桥身列重试。
        // 夹取只改变模板横向里程，保留同一曲线帧和逐列定稿高程，下方支撑由桥墩步骤负责。
        double bodyLow = bridge.getStartLength();
        double bodyHigh = bodyEndX(bridge);
        int voxelHeight = bridge.voxelHeight();
        if (voxelHeight == 0) return new TemplateVisit(0, 0);
        double voxelMinY = bridge.voxelMinY();
        for (ProjectedColumn column : projection) {
            double localX = clampColumnToBody ? Math.max(bodyLow, Math.min(bodyHigh, column.templateX()))
                    : column.templateX();
            // 定稿甲板优先使用逐列高度。端点弦的插值原点会让模板和程序补板交替错一格。
            int plannedY = column.plannedY();
            boolean hasPlannedDeck = plannedY != Integer.MIN_VALUE;
            double templateY = hasPlannedDeck ? plannedY : column.centerY();
            int footY = hasPlannedDeck ? plannedY : landingStation ? deckY : (int) Math.ceil(templateY);
            boolean walkable = column.onRoad() && (hasPlannedDeck ? footY == deckY : Math.abs(footY - deckY) <= 1);
            // Line 的截面法线始终竖直。用曲线上该列的高度裁掉网格外的候选，
            // 多保留一格供非整数桥高取整，边界仍交给模板的原始浮点运算。
            double baseY = Math.floor(templateY) + voxelMinY;
            int firstY = (int) Math.max(deckY - 60, baseY);
            int lastY = (int) Math.min(deckY + 20, baseY + voxelHeight);
            for (int y = lastY; y >= firstY; y--) {
                double dy = y - templateY;
                BlockState state = bridge.getBlock(localX, dy, column.lateral());
                if (state == null || state.is(Blocks.AIR)) continue;
                if (!consumer.accept(new BlockPos(column.x(), y, column.z()), state)) continue;
                placedBlocks++;
                // 扫描自上而下，先判脚底与头部的栅栏，再判支撑。顶半砖本身可走，栏边不可走。
                if (walkable && y >= footY && y <= footY + 1 && !state.getCollisionShape(
                        net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
                    walkable = false;
                }
                if (walkable && isBridgeDeck(y, footY, state)) coveredRoadColumns++;
            }
        }
        return new TemplateVisit(placedBlocks, coveredRoadColumns);
    }

    /** 以同一边界判断是否需要读水面和夹取桥身，保持端点落在模板体素内。 */
    private static double bodyEndX(BridgeTemplate bridge) {
        return Math.max(bridge.getStartLength(), bridge.getTotalLength() - bridge.getEndLength() - 1.0E-4D);
    }

    private static boolean isBridgeDeck(int y, int surfaceY, BlockState state) {
        return y == surfaceY - 1 && state.isFaceSturdy(net.minecraft.world.level.EmptyBlockGetter.INSTANCE,
                BlockPos.ZERO, net.minecraft.core.Direction.UP);
    }

    /** 模板须在实际定稿路幅的每列有承托，中心和转角还要留两格净空。折线脱轴时整跨走程序桥。 */
    private static boolean coversSpan(BridgeTemplate bridge, Line line) {
        if (bridge == null) return false;
        return line.coversRoadDeck(bridge, surface -> {
            var column = projectColumn(bridge, line, surface.getX(), surface.getZ(), surface.getY(), true);
            if (column == null || line.isApproachVolume(surface.below())) return false;
            double z = column.lateral();
            var support = bridge.getBlock(column.templateX(), -1, z);
            if (support == null || !isBridgeDeck(-1, 0, support)) return false;
            if (!line.isRoadWalkway(surface)) return true;
            for (int dy = 0; dy <= 1; dy++) {
                var block = bridge.getBlock(column.templateX(), dy, z);
                if (block == null || block.isAir()) continue;
                if (block.getBlock() instanceof FenceBlock && line.isRoadWalkway(surface.above(dy))) continue;
                if (!block.getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
                    return false;
                }
            }
            return true;
        });
    }

    /** 只投影静态坐标；碰撞、实际水位、支撑和写方块仍由各自的入口负责。 */
    private static List<ProjectedColumn> projectColumns(BridgeTemplate bridge, Line line, Set<Long> roadColumns,
            int deckY, ProjectionBounds bounds) {
        List<ProjectedColumn> columns = new ArrayList<>();
        for (int x = bounds.minX(); x <= bounds.maxX(); x++) {
            for (int z = bounds.minZ(); z <= bounds.maxZ(); z++) {
                var column = projectColumn(bridge, line, x, z, deckY, roadColumns.contains(CoordKeys.blockXz(x, z)));
                if (column != null) columns.add(column);
            }
        }
        return columns;
    }

    private static ProjectedColumn projectColumn(BridgeTemplate bridge, Line line, int x, int z, int deckY,
                                                  boolean onRoad) {
        int plannedY = line.roadDeckHeight(x, z, Integer.MIN_VALUE);
        // 桥轴穿过方块中心。相邻站重复投影同一列时，用该列的定稿高度计算里程，避免坡面错位。
        double center = line.hasRoadDeck() ? 0.5D : 0.0D;
        var point = new Vec3(x + center, plannedY == Integer.MIN_VALUE ? deckY : plannedY, z + center);
        var frame = line.getFrame(point);
        var offset = point.subtract(frame.closestPoint);
        if (Math.abs(offset.dot(frame.tangent0)) > 2) return null;
        double lateral = offset.dot(frame.binormal0);
        if (!bridge.isInVoxelGrid(0, 0, lateral)) {
            // 弯桥取整处的补板可能越过最外侧模板列的中心，至多借用相邻的一格边板。
            if (plannedY == Integer.MIN_VALUE || !line.isCurved()) return null;
            lateral = Math.copySign(Math.floor(Math.abs(lateral)), lateral);
            if (!bridge.isInVoxelGrid(0, 0, lateral)) return null;
        }
        double length = line.getTotalLength();
        double along = Math.clamp(frame.globalT, 0.0D, 1.0D) * length;
        double localX = mapTemplateX(along, length, bridge.getStartLength(),
                bridge.getEndLength(), bridge.getDeckLength(), bridge.getTotalLength());
        // 定稿桥口直接用桥身列接到岸上，各块无需按施工后的水面重新选桥台。
        if (line.hasRoadDeck()) localX = Math.max(bridge.getStartLength(), Math.min(bodyEndX(bridge), localX));
        return new ProjectedColumn(x, z, localX, frame.closestPoint.y, lateral, onRoad, plannedY);
    }

    /** 模板外伸范围保留十格余量，施工再与当前区块求交。空交集由遍历边界自然跳过。 */
    public record ProjectionBounds(int minX, int maxX, int minZ, int maxZ) {
        public static ProjectionBounds around(BlockPos previous, BlockPos middle) {
            return new ProjectionBounds(Math.min(previous.getX(), middle.getX()) - 10,
                    Math.max(previous.getX(), middle.getX()) + 10, Math.min(previous.getZ(), middle.getZ()) - 10,
                    Math.max(previous.getZ(), middle.getZ()) + 10);
        }

        ProjectionBounds inside(ChunkPos chunk) {
            return new ProjectionBounds(Math.max(minX, chunk.getMinBlockX()), Math.min(maxX, chunk.getMaxBlockX()),
                    Math.max(minZ, chunk.getMinBlockZ()), Math.min(maxZ, chunk.getMaxBlockZ()));
        }
    }

    private record ProjectedColumn(int x, int z, double templateX, double centerY, double lateral,
                                   boolean onRoad, int plannedY) {}

    @FunctionalInterface
    private interface TemplateBlockConsumer {
        boolean accept(BlockPos pos, BlockState state);
    }

    private record TemplateVisit(int placedBlocks, int coveredRoadColumns) {
        private boolean handles(boolean ownsDeck, boolean landingStation, Line line) {
            // 已整跨验过承托与通行列，单独落在邻块的护栏边板也随同一模板施工。
            return placedBlocks > 0 && (line.hasRoadDeck() || !(ownsDeck || landingStation) || coveredRoadColumns > 0);
        }
    }

    private record TemplatePlacement(BlockPos pos, BlockState state) {
    }

    /** 模板投影保留准确状态，验收可以核对木种、半砖和属性，后续灯及接坡覆盖由其独立计划表达。 */
    public record PlannedBlock(BlockPos position, BlockState state) {}

    public record PlannedBridge(List<BlockPos> blocks, boolean centerChunkHandles, List<PlannedBlock> cells,
                                Set<Long> handledChunks) {
        public PlannedBridge(List<BlockPos> blocks, boolean centerChunkHandles) {
            this(blocks, centerChunkHandles, List.of(), Set.of());
        }

        public PlannedBridge {
            blocks = blocks == null || blocks.isEmpty() ? List.of() : List.copyOf(blocks);
            cells = cells == null || cells.isEmpty() ? List.of() : List.copyOf(cells);
            handledChunks = handledChunks == null || handledChunks.isEmpty() ? Set.of() : Set.copyOf(handledChunks);
        }

        public boolean handles(ChunkPos chunk) { return handledChunks.contains(chunk.toLong()); }

        public static PlannedBridge none() {
            return new PlannedBridge(List.of(), false);
        }
    }

    static double mapTemplateX(double localX,
                               double bridgeLength,
                               int startLength,
                               int endLength,
                               int deckLength,
                               int totalLength) {
        double mapped = localX;
        double repeatEnd = bridgeLength - endLength;
        if (mapped >= startLength && mapped < repeatEnd && deckLength > 0) {
            double offset = (mapped - startLength) % deckLength;
            if (offset < 0.0D) offset += deckLength;
            mapped = startLength + offset;
        } else if (mapped >= repeatEnd) {
            mapped = totalLength - (bridgeLength - mapped);
        }
        // 末端参数为1时也须落在模板最后一列，避免越界导致桥头缺列。

        double maximum = Math.max(0.0D, totalLength - 1.0E-4D);
        return Math.max(0.0D, Math.min(maximum, mapped));
    }

    private record DeckFootprint(Set<Long> columns, Set<Long> chunks) {
        private boolean contains(ChunkPos chunk) { return chunks.contains(chunk.toLong()); }
    }

    private static DeckFootprint deckFootprint(Line line, RoadSegmentPlacement segment) {
        Set<Long> columns = new HashSet<>();
        Set<Long> chunks = new HashSet<>();
        if (segment != null && segment.positions() != null) {
            // 只承认与程序桥和净空一致的弯后占地，原弦线不会落甲板。
            for (BlockPos mapped : line.mapRoadPositions(segment.positions())) {
                if (mapped == null) continue;
                columns.add(CoordKeys.blockXz(mapped.getX(), mapped.getZ()));
                chunks.add(ChunkPos.asLong(mapped));
            }
        }
        return new DeckFootprint(columns, chunks);
    }

    static boolean ownsTarget(ChunkPos chunk, BlockPos pos) {
        return pos.getX() >= chunk.getMinBlockX() && pos.getX() <= chunk.getMaxBlockX()
                && pos.getZ() >= chunk.getMinBlockZ() && pos.getZ() <= chunk.getMaxBlockZ();
    }
}
