/* 文件职责：沿长跨水段铺设内置桥模板 —— 越界的模板坐标不向下投影，只写当前区块自己的方块。
 *
 * 「只写当前区块拥有的方块」是多区块并发生成的安全边界：
 * 跨区块写入会和另一个正在生成的区块抢同一列。
 */
package net.shiroha233.roadweaver.pathlogic.bridge;

// 日志保留原诊断标记与字段以兼容分析工具；中文主说明使用编译期常量，避免热路径翻译开销。

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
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

/** 模板桥仅投影已保存体素，并且每次只写当前区块拥有的方块，避免跨区块重复放置。
 *
 * Places the bundled RoadWeaver bridge template along a long water span.
 * Template coordinates outside the saved voxel volume are never projected
 * downward, and each invocation writes only blocks owned by the chunk that is
 * currently being generated.
 */
public final class BridgeSegmentPlannerNew {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final Set<String> LOGGED_BRIDGES = ConcurrentHashMap.newKeySet();
    /** 诊断模板桥新增支撑列数量，不以计数决定建造行为。 */
    private static final java.util.concurrent.atomic.AtomicLong PIERS_PLACED =
            new java.util.concurrent.atomic.AtomicLong();
    /** 0.9.033：陆侧桥口靠桥身映射补出甲板的次数（O-14「陆侧桥口缺甲板」的取证计数）。 */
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
        String dimensionId();
        boolean isProtected(BlockPos pos, RoadData road);
        boolean clearHeadroom(List<BlockPos> surfaceColumns, RoadData road);
        int minBuildHeight();
        BlockState getBlockState(BlockPos pos);
        boolean isFullBlock(BlockState state, BlockPos pos);
        BlockState updateFromNeighbourShapes(BlockState state, BlockPos pos);
        void setBlock(BlockPos pos, BlockState state);
    }

    private record WorldPlacementAccess(WorldGenLevel world) implements PlacementAccess {
        public BridgeTemplate template(int seed) {
            return BridgeTemplateStructureRegistry.chooseOriginal(world.getLevel(), seed);
        }

        public boolean isOpenWater(BlockPos pos) {
            return isOpenWaterColumn(world, pos);
        }

        public String dimensionId() {
            return world.getLevel().dimension().location().toString();
        }

        public boolean isProtected(BlockPos pos, RoadData road) {
            return RoadConstructionSafety.isProtectedExactConstructionBlock(world, pos, road);
        }

        public boolean clearHeadroom(List<BlockPos> surfaceColumns, RoadData road) {
            return net.shiroha233.roadweaver.decoration.system.AboveColumnClearer
                    .clearTemplateBridgeHeadroom(world, surfaceColumns, road, ConfigService.get());
        }

        public int minBuildHeight() {
            return world.getMinBuildHeight();
        }

        public BlockState getBlockState(BlockPos pos) {
            return world.getBlockState(pos);
        }

        public boolean isFullBlock(BlockState state, BlockPos pos) {
            return state.isCollisionShapeFullBlock(world, pos);
        }

        public BlockState updateFromNeighbourShapes(BlockState state, BlockPos pos) {
            return Block.updateFromNeighbourShapes(state, world, pos);
        }

        public void setBlock(BlockPos pos, BlockState state) {
            world.setBlock(pos, state, 3);
        }
    }

    private BridgeSegmentPlannerNew() {
    }

    /** 保护拒建要传回施工台账，不能触发改用程序桥。 */
    public enum PlacementResult { PLACED, NO_DECK, BLOCKED }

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
        return processSegment(new WorldPlacementAccess(world), currentChunk, road, line,
                segment, middle, previous, deckY, landingStation);
    }

    static PlacementResult processSegment(
            PlacementAccess access,
            ChunkPos currentChunk,
            RoadData road,
            Line line,
            RoadSegmentPlacement segment,
            BlockPos middle,
            BlockPos previous,
            int deckY,
            boolean landingStation) {
        // 补列需要完整桥板，模板曲线上的装饰体素不能替代这一列。
        if (line.roadDeckJoins(segment.positions()).stream().anyMatch(
                column -> ChunkPos.asLong(column) == currentChunk.toLong())) return PlacementResult.NO_DECK;
        double bridgeLength = line.getTotalLength();
        BridgeTemplate bridge = access.template(stableBridgeSeed(line));
        if (bridge == null) {
            return PlacementResult.NO_DECK;
        }
        String logKey = access.dimensionId() + "|" + Math.round(bridgeLength)
                + "|" + bridge.getId();
        if (LOGGED_BRIDGES.add(logKey)) {
            LOGGER.info("【本段选用的原始桥模板及桥面高度】 " + "RoadWeaver original bridge template={} lengthBlocks={} deckY={}",
                    bridge.getId(), Math.round(bridgeLength), deckY);
        }

        int minX = Math.max(currentChunk.getMinBlockX(), Math.min(previous.getX(), middle.getX()) - 10);
        int maxX = Math.min(currentChunk.getMaxBlockX(), Math.max(previous.getX(), middle.getX()) + 10);
        int minZ = Math.max(currentChunk.getMinBlockZ(), Math.min(previous.getZ(), middle.getZ()) - 10);
        int maxZ = Math.min(currentChunk.getMaxBlockZ(), Math.max(previous.getZ(), middle.getZ()) + 10);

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
            // Per-voxel wall veto: the bridge stops at the wall instead of overwriting it.
            if (isWallOwned(pos)) return false;
            placements.add(new TemplatePlacement(pos, state));
            return true;
        };
        var footprint = deckFootprint(line, segment);
        boolean ownsDeck = footprint.contains(currentChunk);
        List<ProjectedColumn> projection = projectColumns(bridge, line, footprint.columns(), deckY, minX, maxX, minZ, maxZ);
        boolean hasAbutment = touchesAbutment(bridge, projection);
        // 桥身列全在重复区间，读站心水面不会改变投影，邻块也不用碰这列。
        boolean clampToBody = hasAbutment && access.isOpenWater(middle);
        TemplateVisit visit = visitTemplateBlocks(bridge, projection, deckY, landingStation, clampToBody, collect);

        // 干岸桥台或贴岸的桥身可能只有低半砖。再试一次桥身列，成功时仍保留原模板的材质。
        boolean repairedLanding = false;
        if (hasAbutment && !clampToBody && !visit.handles(ownsDeck, landingStation)) {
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
        if (!visit.handles(ownsDeck, landingStation)) return PlacementResult.NO_DECK;
        // 投影也会收集站点前后及路幅外的模板件。保留其保护块，同时允许路幅内的甲板施工。
        for (var iterator = placements.iterator(); iterator.hasNext(); ) {
            BlockPos pos = iterator.next().pos();
            if (!access.isProtected(pos, road)) continue;
            if (footprint.columns().contains(columnKey(pos.getX(), pos.getZ()))) return PlacementResult.BLOCKED;
            iterator.remove();
        }
        // 只接收模板外伸件的区块可能一个可写体素都不剩，仍应报告没有可施工模板。
        if (placements.isEmpty()) return PlacementResult.NO_DECK;

        // 曲桥与程序桥使用同一列映射。映射后再划归区块，避免清掉原弦线或邻区块的方块。
        if (segment != null && segment.positions() != null) {
            List<BlockPos> surfaceColumns = new ArrayList<>(segment.positions().size());
            for (BlockPos position : segment.positions()) {
                if (position == null) continue;
                BlockPos mapped = line.mapRoadPosition(position);
                if (ownsTarget(currentChunk, mapped)) surfaceColumns.add(mapped.atY(deckY));
            }
            // 运行时出现保护也必须拒建，不能把堵住的甲板记为模板施工成功。
            if (!surfaceColumns.isEmpty() && !access.clearHeadroom(surfaceColumns, road)) return PlacementResult.BLOCKED;
        }

        for (TemplatePlacement placement : placements) {
            if (isWallOwned(placement.pos())) continue;
            access.setBlock(placement.pos(), placement.state());
            BlockState updatedState = access.updateFromNeighbourShapes(
                    access.getBlockState(placement.pos()), placement.pos());
            access.setBlock(placement.pos(), updatedState);
        }

        placeTemplateCenterLight(access, currentChunk, road, line, deckY, placements);
        placeTemplatePiers(access, currentChunk, road, line, deckY);
        if (repairedLanding) {
            long filled = LANDING_MOUTHS_FILLED.incrementAndGet();
            if (filled <= 8 || filled % 32 == 0) {
                LOGGER.info("【模板桥台无桥面，使用桥身列映射补齐接岸】 RoadWeaver bridge landing mouth had no deck in the template abutment; "
                                + "used the body column mapping instead deckY={} placedBlocks={} coveredRoadColumns={} count={}",
                        deckY, visit.placedBlocks(), visit.coveredRoadColumns(), filled);
            }
        }

        // A bridge block elsewhere in this chunk does not prove that the
        // current station reaches the bridge. Let the normal bridge fallback
        // pave an uncovered bank transition instead of leaving a one-block gap.
        return PlacementResult.PLACED;
    }

    /** 检查列顶是否为开放流体，避免把水上桥口当作普通陆基。 */
    private static boolean isWallOwned(BlockPos pos) {
        return pos != null && net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.SURFACE,
                pos.getX(), pos.getY(), pos.getZ());
    }

    private static boolean isOpenWaterColumn(WorldGenLevel world, BlockPos pos) {
        if (world == null || pos == null) return false;
        int top = world.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG,
                pos.getX(), pos.getZ()) - 1;
        if (top <= world.getMinBuildHeight()) return false;
        return !world.getBlockState(new BlockPos(pos.getX(), top, pos.getZ())).getFluidState().isEmpty();
    }

    /** 未显式限制时仍限制支撑向下探测范围，避免无限扫描。 */
    private static final int DEFAULT_PIER_DESCENT_CAP = 48;

    /** 按桥墩间隔向首个实地补支撑，遵守高度、当前区块及保护限制，避免模板自带短墩停在水面。
 *
     * Carries a template bridge down to solid ground under every pier interval.
     *
     * <p>The bundled templates are eight blocks tall: their piers are three logs that end on the template's
     * bottom row, which maps to roughly the water surface. Nothing below that row is ever placed, so a
     * template bridge over anything deeper than a ford has no support at all - the logs hang in the water
     * and stop exactly at the surface, which is what the measured renderings showed. This walks the span and
     * fills a support column from just under the deck down to the first solid block, honouring the configured
     * pier interval, the pier height cap, chunk ownership and protected blocks.
     */
    private static void placeTemplatePiers(PlacementAccess access, ChunkPos currentChunk, RoadData road,
                                           Line line, int deckY) {
        var bridge = ConfigService.get().bridge();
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

    /** 独立模板墩使用自身的默认探深，不能套用程序桥的开关和深度语义。 */
    public static int templatePierBottomY(int deckY, int configuredCap, int minBuildY) {
        int cap = configuredCap > 0 ? configuredCap : DEFAULT_PIER_DESCENT_CAP;
        return Math.max(minBuildY + 1, deckY - 1 - cap);
    }

    @FunctionalInterface
    public interface PierColumnVisitor {
        void visit(int x, int z);
    }

    /** 施工和审计共用曲线里程及区块归属，才不会在弯桥上核查原弦线。 */
    public static void visitTemplatePierColumns(Line line, ChunkPos chunk, int configuredInterval,
            PierColumnVisitor visitor) {
        int interval = Math.max(2, configuredInterval);
        double length = Math.max(1.0D, line.getTotalLength());
        var distances = samplesNearChunk(line, chunk, 0, length, interval * 0.5D, interval);
        for (double at = distances.first(); at <= distances.last() && at < length; at += interval) {
            Vec3 point = line.pointAt(at / length);
            int x = (int) Math.floor(point.x);
            int z = (int) Math.floor(point.z);
            if ((x >> 4) == chunk.x && (z >> 4) == chunk.z) visitor.visit(x, z);
        }
    }

    /** 海晶灯按桥自身跨度里程布置，使用本区块实际放出的模板列，不跨区块补灯。
 *
     * Replaces the template deck's center block with a sea lantern every
     * {@code DEFAULT_BRIDGE_LIGHT_INTERVAL_BLOCKS} blocks of bridge span:
     * one at 0, one at 16, one at 32, and so on up to the deck length. The
     * offset is measured along the bridge's own geometry line (0..span
     * length), not along the whole route, so short bridges get lanterns
     * across their entire length instead of only at the two landings.
     * Columns owned by another chunk are not present in {@code placements},
     * so every chunk place only its own share of the lanterns.
     */
    private static void placeTemplateCenterLight(
            PlacementAccess access,
            ChunkPos currentChunk,
            RoadData road,
            Line line,
            int deckY,
            List<TemplatePlacement> placements) {
        for (var lightPos : templateLightPositions(line, currentChunk, deckY, placements)) {
            if (access.isProtected(lightPos, road)) continue;
            if (isWallOwned(lightPos)) continue;
            BlockState existing = access.getBlockState(lightPos);
            if (existing.isAir() || !existing.getFluidState().isEmpty()) continue;
            if (existing.is(Blocks.SEA_LANTERN)) continue;
            // O-14（0.9.027）：「海晶灯抢栏杆」。
            // 这一格是**桥面中心列**上的模板体素，可能是桥板（整格实心），也可能是栏杆/栅栏/墙。
            // 原来只判「非空气且非流体」就把整块换成海晶灯 —— 撞上栏杆时等于把栏杆挖掉一段。
            // 栏杆类方块的碰撞体不是整格，用碰撞体是否填满整格来区分：只允许替换桥板。
            if (!access.isFullBlock(existing, lightPos)) continue;
            // 斜向桥:海晶灯沿桥中心线每 interval 格放一个,但斜向投影到世界
            // XZ 时相邻灯会紧挨(斜对角相邻)。放灯前查周围 3x3 是否已有海晶
            // 灯,有则跳过,避免斜向桥桥面出现紧挨/重叠的灯。海晶灯数量极少,
            // 每灯多查 8 格 getBlockState,O(1) 成本可忽略,且仅在 worldgen
            // 后台线程执行。
            if (hasNearbySeaLantern(access, lightPos)) continue;
            access.setBlock(lightPos, Blocks.SEA_LANTERN.defaultBlockState());
        }
    }

    /** 只暴露正式允许替换为灯的准确格，现场保护、已有邻灯和完整承托继续由施工检查。 */
    public static List<BlockPos> plannedCenterLightPositions(Line line, ChunkPos chunk, int deckY,
                                                            List<PlannedBlock> cells) {
        var placements = cells.stream().filter(cell -> ChunkPos.asLong(cell.position()) == chunk.toLong())
                .map(cell -> new TemplatePlacement(cell.position(), cell.state())).toList();
        return templateLightPositions(line, chunk, deckY, placements);
    }

    private static List<BlockPos> templateLightPositions(Line line, ChunkPos chunk, int deckY,
                                                         List<TemplatePlacement> placements) {
        int interval = ConfigService.get().bridge().lightIntervalBlocks();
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

    /**
     * 斜向桥海晶灯去重:检查中心格周围 3x3(上下左右+斜对角)是否已有海晶
     * 灯。桥面海晶灯只会是本模组放置(替换 deck 中心方块),周围若已有海晶灯
     * 即视为本模组已放,跳过当前灯以避免斜向紧挨。
     */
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

    /** 读取本次实际写入的中心甲板体素，避免忽略模板高度偏移而猜错灯Y。
 *
     * The template voxel at the deck center for one span offset, or null when
     * this invocation did not write that column. Uses the actual template
     * voxel written for the current chunk, which avoids guessing the deck Y
     * when a template has a height offset.
     */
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
        BridgeTemplate bridge = access.template(stableBridgeSeed(line));
        if (bridge == null) return PlannedBridge.none();
        int minX = Math.min(previous.getX(), middle.getX()) - 10;
        int maxX = Math.max(previous.getX(), middle.getX()) + 10;
        int minZ = Math.min(previous.getZ(), middle.getZ()) - 10;
        int maxZ = Math.max(previous.getZ(), middle.getZ()) + 10;
        var footprint = deckFootprint(line, segment);
        var projection = projectColumns(bridge, line, footprint.columns(), deckY, minX, maxX, minZ, maxZ);
        // 预测和施工用同一口径判断每个区块是否真正有甲板，再决定是否需要验收程序桥。
        boolean wetAbutment = touchesAbutment(bridge, projection) && access.isOpenWater(middle);
        ChunkPos centerChunk = new ChunkPos(middle);
        Set<Long> joins = new HashSet<>();
        for (var column : line.roadDeckJoins(segment.positions())) joins.add(ChunkPos.asLong(column));
        return planChunks(bridge, line, projection, deckY, wetAbutment, centerChunk, footprint, landingStation, joins);
    }

    private static boolean touchesAbutment(BridgeTemplate bridge, List<ProjectedColumn> projection) {
        int start = bridge.getStartLength();
        double end = bodyEndX(bridge);
        for (ProjectedColumn column : projection) {
            if (column.templateX() < start || column.templateX() > end) return true;
        }
        return false;
    }

    private static PlannedBridge planChunks(BridgeTemplate bridge, Line line, List<ProjectedColumn> projection, int deckY,
            boolean wetAbutment, ChunkPos centerChunk, DeckFootprint footprint, boolean landingStation, Set<Long> joins) {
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
            if (joins.contains(entry.getKey())) continue;
            int before = cells.size();
            boolean ownsDeck = footprint.chunks().contains(entry.getKey());
            boolean hasAbutment = touchesAbutment(bridge, entry.getValue());
            boolean clampToBody = hasAbutment && wetAbutment;
            var visit = visitTemplateBlocks(bridge, entry.getValue(), deckY, landingStation, clampToBody, collectAll);
            if (!visit.handles(ownsDeck, landingStation) && hasAbutment && !clampToBody) {
                cells.subList(before, cells.size()).clear();
                visit = visitTemplateBlocks(bridge, entry.getValue(), deckY, landingStation, true, collectAll);
            }
            if (!visit.handles(ownsDeck, landingStation)) {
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

    private static TemplateVisit visitTemplateBlocks(BridgeTemplate bridge, List<ProjectedColumn> projection,
            int deckY, boolean landingStation, boolean clampColumnToBody, TemplateBlockConsumer consumer) {
        int placedBlocks = 0;
        int coveredRoadColumns = 0;
        // The bundled templates put their deck body in the middle and their abutments at the ends; the
        // abutment layers are empty exactly where a deck would be, so the first and last few columns of every
        // template bridge have no surface at all. On land the abutment sits in the bank and nobody notices.
        // Over open water it is a hole straight into the river, so there the body is used all the way to the
        // mouth - the piers added by placeTemplatePiers are what carries it down.
        //
        // 0.9.033：同一件事在**陆侧**桥口也是缺口，只是被「邻接 chunk 不拥有该站就 continue」
        // 藏住了（见 processSegment 里的说明）。所以 clampColumnToBody 现在有两个来源：
        // 水上桥口，以及陆侧桥口第一次拿不到甲板时的重试。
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
                // 沿用点积原有运算顺序，模板恰好贴体素边界时也不能换格。
                double localY = column.normalX() + dy * column.normalY() + column.normalZ();
                double localZ = column.binormalX() + dy * column.binormalY() + column.binormalZ();
                BlockState state = bridge.getBlock(localX, localY, localZ);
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

    /** 只投影静态坐标；碰撞、实际水位、支撑和写方块仍由各自的入口负责。 */
    private static List<ProjectedColumn> projectColumns(BridgeTemplate bridge, Line line, Set<Long> roadColumns,
            int deckY, int minX, int maxX, int minZ, int maxZ) {
        double length = line.getTotalLength();
        List<ProjectedColumn> columns = new ArrayList<>();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                Vec3 testPos = new Vec3(x, deckY, z);
                Line.Frame frame = line.getFrame(testPos);
                Vec3 offset = testPos.subtract(frame.closestPoint);
                if (Math.abs(offset.dot(frame.tangent0)) > 2 || !bridge.isInVoxelGrid(0, 0, offset.dot(frame.binormal0))) {
                    continue;
                }
                double along = Math.min(Math.max(0, frame.globalT), 1) * length;
                double localX = mapTemplateX(along, length, bridge.getStartLength(),
                        bridge.getEndLength(), bridge.getDeckLength(), bridge.getTotalLength());
                // 陆侧桥头改用桥身时只改变 localX 的夹取，曲线帧与列坐标不应重新计算。
                columns.add(new ProjectedColumn(x, z, localX, frame.closestPoint.y,
                        offset.x * frame.normal0.x, frame.normal0.y, offset.z * frame.normal0.z,
                        offset.x * frame.binormal0.x, frame.binormal0.y, offset.z * frame.binormal0.z,
                        roadColumns.contains(columnKey(x, z)), line.roadDeckHeight(x, z, Integer.MIN_VALUE)));
            }
        }
        return columns;
    }

    private record ProjectedColumn(int x, int z, double templateX, double centerY,
                                   double normalX, double normalY, double normalZ,
                                   double binormalX, double binormalY, double binormalZ, boolean onRoad, int plannedY) {}

    @FunctionalInterface
    private interface TemplateBlockConsumer {
        boolean accept(BlockPos pos, BlockState state);
    }

    private record TemplateVisit(int placedBlocks, int coveredRoadColumns) {
        private boolean handles(boolean ownsDeck, boolean landingStation) {
            // 无路幅的桥侧区块仍可承接模板外伸件，避免裁去本来可保留的装饰。
            return placedBlocks > 0 && (!(ownsDeck || landingStation) || coveredRoadColumns > 0);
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
        // The endpoint at t=1 previously mapped to sizeX exactly, which is one
        // column outside the template and made the bridge stop before the bank.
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
                columns.add(columnKey(mapped.getX(), mapped.getZ()));
                chunks.add(ChunkPos.asLong(mapped));
            }
        }
        return new DeckFootprint(columns, chunks);
    }

    private static long columnKey(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    static boolean ownsTarget(ChunkPos chunk, BlockPos pos) {
        return pos.getX() >= chunk.getMinBlockX() && pos.getX() <= chunk.getMaxBlockX()
                && pos.getZ() >= chunk.getMinBlockZ() && pos.getZ() <= chunk.getMaxBlockZ();
    }

    /** 由桥端点生成稳定模板种子，避免各区块观察到的局部长度不同而选出不同桥体。
 *
     * Derives a stable template seed from the bridge's endpoints, independent of the bridge length
     * that a chunk happens to observe at generation time. The old seed was {@code (int) bridgeLength},
     * and because the runtime bridge range could grow differently per chunk, the same bridge could
     * pick different templates in different chunks ("two templates" across a chunk border). Endpoints
     * are fixed for a given bridge, so the seed is deterministic regardless of which chunk generates
     * first.
     */
    private static int stableBridgeSeed(Line line) {
        if (line == null) return 0;
        Vec3 start = line.pointAt(0.0D);
        Vec3 end = line.pointAt(1.0D);
        long minX = Math.round(Math.min(start.x, end.x));
        long minZ = Math.round(Math.min(start.z, end.z));
        long maxX = Math.round(Math.max(start.x, end.x));
        long maxZ = Math.round(Math.max(start.z, end.z));
        long h = minX * 3129871L ^ minZ * 116129781L ^ maxX * 42319L ^ maxZ * 97L;
        return (int) (h ^ (h >>> 32));
    }
}
