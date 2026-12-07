/* 文件职责：沿路线造木桥 —— 不把模板地形向下投影，避免在桥下凭空造出一片地。
 *
 * 「模板地形不向下投影」是踩过的坑：桥模板自带地形块，
 * 无脑投影会在河床上堆出一根根柱子。
 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.decoration.ScenicGlassShell;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.shiroha233.roadweaver.util.Line;

import java.util.List;

/** 沿既有路线程序化建木桥，不把模板外围地形向下投影成填土。 */
public final class BridgeBuilder {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("roadweaver");
    private static final int BODY_PERIOD = 7;
    private static final int SUPPORT_PHASE = 3;

    private BridgeBuilder() {
    }

    public record PlannedDeckCell(BlockPos position, BlockState state, boolean join) {}

    /** 复用实际横断面和全局相位，返回程序桥基础铺面，供精确实块验收读取。 */
    public static List<PlannedDeckCell> plannedDeckCells(RoadSegmentPlacement segment, BlockPos previous,
            BlockPos next, int surfaceY, int roadStation, BridgeMaterialPalette palette, Line line) {
        var joins = line == null ? List.<BlockPos>of() : line.roadDeckJoins(segment.positions());
        if (line != null && line.isCurved()) {
            segment = new RoadSegmentPlacement(line.mapRoadPosition(segment.middlePos()), line.mapRoadPositions(segment.positions()));
            previous = line.mapRoadPosition(previous);
            next = line.mapRoadPosition(next);
        }
        return plannedMappedDeckCells(segment, previous, next, surfaceY - 1,
                BridgeSegmentPlanner.phaseForSegment(roadStation), palette, joins);
    }

    private static List<PlannedDeckCell> plannedMappedDeckCells(RoadSegmentPlacement segment, BlockPos previous,
            BlockPos next, int deckY, int phase, BridgeMaterialPalette palette, List<BlockPos> joins) {
        int[] range = edgeProjectionRange(segment, previous, next);
        var result = new java.util.ArrayList<PlannedDeckCell>(segment.positions().size());
        for (var position : segment.positions()) {
            boolean join = joins.contains(position);
            int slot = widthSlot(edgeProjection(position, previous, next), range);
            result.add(new PlannedDeckCell(position.atY(deckY), join ? palette.deck() : deckState(phase, slot, palette), join));
        }
        return List.copyOf(result);
    }

    /** 桥口与桥身的定稿接坡在本块模板全部写完后统一铺，避免后落模板盖住半砖。 */
    public static boolean finishLandingPavement(WorldGenLevel world, ChunkPos chunk, RoadData road, ModConfig config,
            BridgeSegment geometry, java.util.BitSet built) {
        var palette = BridgeMaterialPalette.forRange(road, 0, 0);
        var placements = new java.util.LinkedHashMap<BlockPos, BlockState>();
        var surfaces = new java.util.ArrayList<BlockPos>();
        int firstStation = Integer.MAX_VALUE, lastStation = -1, halfSteps = 0;
        for (var entry : geometry.landingPavements().entrySet()) {
            if (!built.get(entry.getKey())) continue;
            for (var pavement : entry.getValue()) {
                BlockPos deck = pavement.deck();
                if (ChunkPos.asLong(deck) != chunk.toLong()) continue;
                BlockPos surface = deck.above();
                // 水廊保留原桥面和玻璃。模板桥口可能在桥板下有水，不能用河床是否湿来筛选。
                if (world.getFluidState(deck).is(FluidTags.WATER) || world.getFluidState(surface).is(FluidTags.WATER)) continue;
                if (world.isOutsideBuildHeight(deck) || isWallOwned(deck)
                        || RoadConstructionSafety.isProtectedExactConstructionBlock(world, deck, road)) return false;
                if (pavement.halfStep()) {
                    BlockPos support = deck.below();
                    // 半砖下需要完整铺面。原模板没有盖到这列时补同一桥板材质。
                    if (!world.getBlockState(support).isCollisionShapeFullBlock(world, support)) {
                        if (world.isOutsideBuildHeight(support) || isWallOwned(support)
                                || RoadConstructionSafety.isProtectedExactConstructionBlock(world, support, road)) return false;
                        placements.put(support, palette.deck());
                    }
                    placements.put(deck, palette.edgeDeck().setValue(SlabBlock.TYPE, SlabType.BOTTOM));
                } else {
                    BlockState existing = world.getBlockState(deck);
                    placements.put(deck, existing.isCollisionShapeFullBlock(world, deck) ? existing : palette.deck());
                }
                surfaces.add(surface);
                firstStation = Math.min(firstStation, entry.getKey());
                lastStation = Math.max(lastStation, entry.getKey());
                if (pavement.halfStep()) halfSteps++;
            }
        }
        if (placements.isEmpty()) return true;
        // 栏杆、箱子和其它受保护净空仍交给正常桥梁预检。先全部验收，再写本区块的半格。
        if (!AboveColumnClearer.clearBridgeHeadroom(world, surfaces, road,
                AboveColumnClearer.bridgeHeadroom(config), false)) {
            LOGGER.warn("【桥口定稿铺面净空受阻】 [ROAD-BRIDGE-LANDING] chunk={} first={} columns={} result=headroom_blocked",
                    chunk, surfaces.getFirst(), surfaces.size());
            return false;
        }
        placements.forEach((pos, block) -> world.setBlock(pos, block, 3));
        LOGGER.info("【桥梁定稿半格铺面已落实】 [ROAD-BRIDGE-LANDING] chunk={} stations={}..{} first={} columns={} halfSteps={} result=placed",
                chunk, firstStation, lastStation, surfaces.getFirst(), surfaces.size(), halfSteps);
        return true;
    }

    static boolean placeSegment(
            WorldGenLevel world,
            RoadData road,
            RoadSegmentPlacement seg,
            BlockPos middle,
            BlockPos prev,
            BlockPos next,
            int roadWidth,
            int deckSurfaceY,
            int bridgePhase,
            int segmentIndex,
            RandomSource random,
            ModConfig cfg,
            boolean placePier,
            boolean placeRail,
            BridgeMaterialPalette palette,
            Line geometryLine,
            BridgeSegmentPlanner.Context context,
            boolean plannedSubmerged
    ) {
        if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.BRIDGE, middle.getX(), middle.getY(), middle.getZ()))
            return refuseStation(road, segmentIndex, middle, "great-wall");
        // 宽墩仍由原中心块布置一次。把它和甲板一起裁列会丢失伸出路幅的支撑。
        boolean ownsPier = placePier && context.writes(middle);
        var joins = geometryLine == null ? List.<BlockPos>of() : geometryLine.roadDeckJoins(seg.positions());
        var localJoins = joins.isEmpty() ? joins : joins.stream().filter(context::writes).toList();
        if (geometryLine != null && geometryLine.isCurved()) {
            seg = new RoadSegmentPlacement(
                    geometryLine.mapRoadPosition(seg.middlePos()),
                    geometryLine.mapRoadPositions(seg.positions()));
            middle = geometryLine.mapRoadPosition(middle);
            prev = geometryLine.mapRoadPosition(prev);
            next = geometryLine.mapRoadPosition(next);
        }
        int deckBlockY = deckSurfaceY - 1;
        for (var join : localJoins) {
            BlockPos deck = join.atY(deckBlockY);
            if (world.isOutsideBuildHeight(deck) || isWallOwned(deck)
                    || RoadConstructionSafety.isProtectedExactConstructionBlock(world, deck, road)) {
                LOGGER.warn("【弯桥接缝补列被保护阻挡】 [ROAD-BRIDGE-JOIN] owners={}->{} station={} chunk={} pos={} result=protected",
                        road.ownerA2dKey(), road.ownerB2dKey(), segmentIndex, new ChunkPos(deck), deck);
                return refuseStation(road, segmentIndex, deck, "join-protected-or-height");
            }
        }
        int[] edgeRange = edgeProjectionRange(seg, prev, next);

        // 0.9.005：桥面净空按「隧道净空」取（默认 5，可用 bridge.clearHeight 覆盖）。
        int headroom = AboveColumnClearer.bridgeHeadroom(cfg);
        boolean forced = cfg == null || cfg.roadAppearance().forcedClearProtected();
        int sideClear = cfg == null ? 0 : cfg.bridge().sideClear();

        // 有定稿水体时，下一块即使只有玻璃也沿用相同的水廊判定。
        boolean submerged = plannedSubmerged || isSubmerged(world, seg, deckBlockY, context);
        List<BlockPos> glassBlocks = submerged
                ? scenicGlassBlocks(seg, prev, next, deckBlockY, headroom, context) : List.of();
        for (BlockPos at : glassBlocks) {
            if (world.isOutsideBuildHeight(at) || isWallOwned(at)
                    || RoadConstructionSafety.isProtectedExactConstructionBlock(world, at, road))
                return refuseStation(road, segmentIndex, at, "seal-protected-or-height");
        }
        var surfaceColumns = new java.util.ArrayList<BlockPos>(seg.positions().size());
        for (BlockPos widthPos : seg.positions()) {
            BlockPos deckPos = new BlockPos(widthPos.getX(), deckBlockY, widthPos.getZ());
            if (!context.writes(deckPos)) continue;
            if (RoadConstructionSafety.isProtectedExactConstructionBlock(world, deckPos, road)) {
                return refuseStation(road, segmentIndex, deckPos, "deck-protected");
            }
            surfaceColumns.add(deckPos.above());
        }
        // 同一区块的整站净空一起验收。不读取邻块方块，也不把邻块的失败计为本块的失败。
        if (surfaceColumns.isEmpty()) {
            if (submerged) {
                writeScenicGlass(world, glassBlocks, middle, geometryLine);
            } else if (ownsPier) {
                placeStationPier(world, road, middle, deckBlockY, segmentIndex, cfg, palette);
            }
            return true;
        }
        if (!AboveColumnClearer.clearBridgeHeadroom(world, surfaceColumns, road, headroom, forced)) {
            if (!localJoins.isEmpty()) {
                var first = localJoins.getFirst().atY(deckBlockY);
                LOGGER.warn("【弯桥接缝净空拒建】 [ROAD-BRIDGE-JOIN] owners={}->{} station={} chunk={} first={} columns={} result=headroom_blocked",
                        road.ownerA2dKey(), road.ownerB2dKey(), segmentIndex, new ChunkPos(first), first, localJoins.size());
            }
            return refuseStation(road, segmentIndex, surfaceColumns.getFirst(), "headroom-blocked");
        }

        for (var cell : plannedMappedDeckCells(seg, prev, next, deckBlockY, bridgePhase, palette, joins)) {
            BlockPos deckPos = cell.position();
            // 材质仍用完整横断面计算。先裁列再计算会在中间造出额外的边栏。
            if (!context.writes(deckPos) || isWallOwned(deckPos)) continue;
            world.setBlock(deckPos, cell.state(), 3);
            if (cell.join() && !world.getBlockState(deckPos).isFaceSturdy(world, deckPos, Direction.UP)) {
                LOGGER.warn("【弯桥接缝桥板未落块】 [ROAD-BRIDGE-JOIN] owners={}->{} station={} chunk={} pos={} result=missing_deck",
                        road.ownerA2dKey(), road.ownerB2dKey(), segmentIndex, new ChunkPos(deckPos), deckPos);
                return refuseStation(road, segmentIndex, deckPos, "join-deck-missing");
            }
        }
        if (!localJoins.isEmpty()) {
            var first = localJoins.getFirst().atY(deckBlockY);
            LOGGER.info("【弯桥接缝桥板已补齐】 [ROAD-BRIDGE-JOIN] owners={}->{} station={} chunk={} first={} columns={} result=placed",
                    road.ownerA2dKey(), road.ownerB2dKey(), segmentIndex, new ChunkPos(first), first, localJoins.size());
        }
        // 水廊侧面要留出封水玻璃，不能沿用露天桥的削坡和支撑步骤。
        if (submerged) {
            BlockState glass = writeScenicGlass(world, glassBlocks, middle, geometryLine);
            placeCorridorLights(world, road, deckBlockY, middle, geometryLine, ScenicBridgeShell.roofRise(headroom), glass, context);
            return true;
        }
        if (forced && sideClear > 0) {
            clearBridgeSides(world, road, seg, prev, next, deckBlockY, headroom, sideClear, edgeRange, context);
        }

        placeCenterLightBlock(world, road, seg, middle, prev, next, deckBlockY, segmentIndex, geometryLine, context);

        placeTemplateBodySupports(world, road, seg, prev, next, deckBlockY, bridgePhase, palette.support(), context);

        if (placeRail) {
            BlockState rail = Math.floorMod(bridgePhase, BODY_PERIOD) == SUPPORT_PHASE
                    ? palette.accentRail()
                    : palette.rail();
            placeRails(world, road, seg, middle, prev, next, deckBlockY, rail, context, joins, geometryLine);
        }

        if (ownsPier) placeStationPier(world, road, middle, deckBlockY, segmentIndex, cfg, palette);
        return true;
    }

    private static boolean refuseStation(RoadData road, int station, BlockPos position, String reason) {
        LOGGER.warn("【程序桥必要体积拒建】 [ROAD-BRIDGE-REFUSAL] owners={}->{} station={} chunk={} pos={} reason={}",
                road.ownerA2dKey(), road.ownerB2dKey(), station, new ChunkPos(position), position, reason);
        return false;
    }

    private static void placeStationPier(WorldGenLevel world, RoadData road, BlockPos middle, int deckBlockY,
                                         int segmentIndex, ModConfig cfg, BridgeMaterialPalette palette) {
        if (BridgePierPolicy.isEnabled(cfg.bridgePierMaxHeight())) {
            int interval = Math.max(3, cfg.bridgePierInterval());
            if (segmentIndex % interval == 0) {
                int pierWidth = RoadConstructionSafety.isWatercourse(world, middle) ? 1 : cfg.bridgePierWidth();
                placePierUnder(
                        world,
                        road,
                        middle.getX(),
                        middle.getZ(),
                        deckBlockY - 1,
                        cfg.bridgePierMaxHeight(),
                        pierWidth,
                        withAxis(palette.support(), Direction.Axis.Y));
            }
        }
    }

    private static void clearBridgeSides(WorldGenLevel world, RoadData road, RoadSegmentPlacement segment,
            BlockPos previous, BlockPos next, int deckY, int headroom, int radius, int[] width,
            BridgeSegmentPlanner.Context context) {
        context.visitSideColumns(segment.positions(), deckY, radius, position -> {
            // 方形邻域只用来枚举。沿走向的前后列交给各自的桥站，削坡只发生在实际路幅外侧。
            int projection = edgeProjection(position, previous, next);
            if (projection < width[0] || projection > width[1]) {
                AboveColumnClearer.clearForcedHeadroom(world, position, road, headroom);
            }
        });
    }

    /** 在桥面及其上方检查水体，识别淹没或排水空腔中的桥站，避免水下走廊两端开口。
 *
     * Whether this deck station sits under water rather than in open air.
     *
     * <p>Sampled at the deck itself and just above it. A station whose own block is already
     * wet is clearly submerged; a station in a drained pocket under a flooded column is
     * treated as submerged too, because the vault is what keeps the sea out. Checking only
     * the deck block would leave the first and last stations of a crossing open, and checking
     * too high would glaze a deck that merely passes under an arch.</p>
     */
    private static boolean isSubmerged(WorldGenLevel world, RoadSegmentPlacement seg, int deckBlockY,
                                      BridgeSegmentPlanner.Context context) {
        for (BlockPos pos : seg.positions()) {
            if (!context.writes(pos)) continue;
            for (int dy = 0; dy <= ScenicBridgeShell.SIDE_REACH; dy++) {
                BlockPos at = new BlockPos(pos.getX(), deckBlockY + dy, pos.getZ());
                if (world.getBlockState(at).getFluidState().is(FluidTags.WATER)) return true;
            }
        }
        return false;
    }

    /** 只列出本块玻璃，整站先验保护，避免缺一块玻璃仍将区块结案。 */
    private static List<BlockPos> scenicGlassBlocks(RoadSegmentPlacement seg, BlockPos prev, BlockPos next,
                                                    int deckBlockY, int clearHeight,
                                                    BridgeSegmentPlanner.Context context) {
        var blocks = new java.util.ArrayList<BlockPos>();
        ScenicBridgeShell.visit(seg.positions(), prev, next, deckBlockY, clearHeight, (column, bottom, top) -> {
            if (context.writes(column)) {
                for (int y = bottom; y <= top; y++) blocks.add(column.atY(y));
            }
            return true;
        });
        return blocks;
    }

    private static BlockState writeScenicGlass(WorldGenLevel world, List<BlockPos> blocks, BlockPos middle, Line line) {
        BlockState glass = ScenicGlassShell.glass(scenicProgress(line, middle));
        for (BlockPos at : blocks) world.setBlock(at, glass, 3);
        return glass;
    }

    /** 沿跨越进度计算共用玻璃渐变，避免各区块各自重新起色。 */
    private static double scenicProgress(Line geometryLine, BlockPos middle) {
        if (geometryLine == null || middle == null) return 0.0D;
        double length = geometryLine.getTotalLength();
        if (!(length > 0.0D)) return 0.0D;
        Line.Frame frame = geometryLine.getFrame(new Vec3(middle.getX() + 0.5D,
                middle.getY() + 0.5D, middle.getZ() + 0.5D));
        return Math.max(0.0D, Math.min(1.0D, frame.globalT));
    }

    /** 灯从圆拱中心悬挂，复用桥灯间隔，保持水上与水下节奏一致。
 *
     * Hanging lights along the corridor centre, on the same interval the bridge uses.
     *
     * <p>Reuses the bridge light spacing so a crossing does not change rhythm when it becomes
     * submerged, and hangs each lantern from the crown so it lights the tube from above.</p>
     */
    private static void placeCorridorLights(WorldGenLevel world,
                                            RoadData road,
                                            int deckBlockY,
                                            BlockPos middle,
                                            Line geometryLine,
                                            int roofRise,
                                            BlockState glass,
                                            BridgeSegmentPlanner.Context context) {
        int interval = RoadConstants.DEFAULT_BRIDGE_LIGHT_INTERVAL_BLOCKS;
        if (interval <= 0) return;
        double distance;
        if (geometryLine != null) {
            double length = geometryLine.getTotalLength();
            if (!(length > 0.0D)) return;
            Line.Frame frame = geometryLine.getFrame(new Vec3(middle.getX() + 0.5D, deckBlockY,
                    middle.getZ() + 0.5D));
            distance = Math.max(0.0D, Math.min(length, frame.globalT * length));
        } else {
            distance = Math.abs(middle.getX()) + Math.abs(middle.getZ());
        }
        // Half-open interval, so exactly one station claims each spacing window.
        if (Math.floor(distance / interval) == Math.floor((distance - 1.0D) / interval)) return;
        BlockPos lamp = new BlockPos(middle.getX(), deckBlockY + roofRise - 1, middle.getZ());
        // 受保护的顶板可能没能落块。没有实际玻璃支撑时不要生成会掉下来的悬灯。
        if (!context.writes(lamp) || !world.getBlockState(lamp.above()).is(glass.getBlock())
                || RoadConstructionSafety.isProtectedExactConstructionBlock(world, lamp, road)
                || isWallOwned(lamp)) return;
        world.setBlock(lamp,
                Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, true), 3);
    }

    private static void placeRails(
            WorldGenLevel world,
            RoadData road,
            RoadSegmentPlacement seg,
            BlockPos middle,
            BlockPos prev,
            BlockPos next,
            int deckBlockY,
            BlockState rail,
            BridgeSegmentPlanner.Context context,
            List<BlockPos> joins,
            Line geometryLine
    ) {
        int[] range = edgeProjectionRange(seg, prev, next);
        if (range[0] == range[1]) {
            return;
        }
        BlockState connectedRail = withRailConnections(rail, middle, prev, next);
        for (BlockPos pos : seg.positions()) {
            if (joins.contains(pos)) continue;
            int projection = edgeProjection(pos, prev, next);
            if (projection != range[0] && projection != range[1]) {
                continue;
            }
            BlockPos railPos = new BlockPos(pos.getX(), deckBlockY + 1, pos.getZ());
            if (geometryLine != null && geometryLine.isRoadWalkway(railPos)) {
                if (context.writes(railPos)) {
                    LOGGER.debug("【程序桥护栏避让通行列】 [ROAD-BRIDGE-RAIL] pos={} result=walkway_reserved", railPos);
                }
                continue;
            }
            if (context.writes(railPos) && !RoadConstructionSafety.isProtectedExactConstructionBlock(world, railPos, road)
                    && !isWallOwned(railPos)) {
                world.setBlock(railPos, connectedRail, 3);
            }
        }
    }

    /** 按稳定路线里程替换桥面中心灯，避免区块顺序改变灯位。 */
    private static void placeCenterLightBlock(
            WorldGenLevel world,
            RoadData road,
            RoadSegmentPlacement seg,
            BlockPos middle,
            BlockPos prev,
            BlockPos next,
            int deckBlockY,
            int segmentIndex,
            Line geometryLine,
            BridgeSegmentPlanner.Context context
    ) {
        BlockPos lightPos = mappedCenterLightPosition(seg, middle, prev, next, deckBlockY, segmentIndex, geometryLine);
        if (lightPos == null || !context.writes(lightPos)
                || RoadConstructionSafety.isProtectedExactConstructionBlock(world, lightPos, road)) return;
        if (isWallOwned(lightPos)) return;
        if (!world.getBlockState(lightPos).getFluidState().isEmpty()) return;
        world.setBlock(lightPos, Blocks.SEA_LANTERN.defaultBlockState(), 3);
    }

    public static BlockPos plannedCenterLightPosition(RoadSegmentPlacement segment, BlockPos middle,
            BlockPos previous, BlockPos next, int surfaceY, int segmentIndex, Line line) {
        if (line != null && line.isCurved()) {
            segment = new RoadSegmentPlacement(line.mapRoadPosition(segment.middlePos()), line.mapRoadPositions(segment.positions()));
            middle = line.mapRoadPosition(middle);
            previous = line.mapRoadPosition(previous);
            next = line.mapRoadPosition(next);
        }
        return mappedCenterLightPosition(segment, middle, previous, next, surfaceY - 1, segmentIndex, line);
    }

    private static BlockPos mappedCenterLightPosition(RoadSegmentPlacement seg, BlockPos middle, BlockPos prev,
            BlockPos next, int deckBlockY, int segmentIndex, Line geometryLine) {
        int interval = RoadConstants.DEFAULT_BRIDGE_LIGHT_INTERVAL_BLOCKS;
        if (interval <= 0) return null;
        if (geometryLine != null) {
            double length = geometryLine.getTotalLength();
            if (!(length > 0.0D)) return null;
            Line.Frame frame = geometryLine.getFrame(new Vec3(middle.getX() + 0.5D, deckBlockY,
                    middle.getZ() + 0.5D));
            double distance = Math.max(0.0D, Math.min(length, frame.globalT * length));
            // Claim the span interval this station owns instead of matching
            // one multiple of the interval: stations are about one block
            // apart, so each station covers [distance - half,
            // distance + half] and every 16-block span point across the whole
            // bridge is claimed by exactly one station. Matching a single
            // multiple lit short bridges only at their two landings.
            double half = stationSpacingBlocks(middle, prev, next) * 0.5D;
            long lowest = (long) Math.ceil((distance - half) / interval);
            long highest = (long) Math.floor((distance + half) / interval);
            if (lowest > highest) return null;
        } else if (Math.floorMod(segmentIndex, interval) != 0) {
            // Legacy callers do not provide the complete bridge line. Keep a
            // deterministic block-scale fallback instead of the old every-2
            // segment rule.
            return null;
        }
        int[] range = edgeProjectionRange(seg, prev, next);
        BlockPos center = null;
        double best = Double.POSITIVE_INFINITY;
        for (BlockPos pos : seg.positions()) {
            if (widthSlot(edgeProjection(pos, prev, next), range) != 3) continue;
            double dx = pos.getX() - middle.getX();
            double dz = pos.getZ() - middle.getZ();
            double distance = dx * dx + dz * dz;
            if (distance < best) {
                best = distance;
                center = pos;
            }
        }
        return center == null ? null : new BlockPos(center.getX(), deckBlockY, center.getZ());
    }

    /** 站点拥有邻站中点之间的里程窗口，避免相邻站同时认领同一灯位。
 *
     * Local station spacing in blocks. A station owns the interval between the
     * midpoints to its neighbours, so the claim window is half of the distance
     * to the nearest neighbour. prev/next are two stations away.
     */
    private static double stationSpacingBlocks(BlockPos middle, BlockPos prev, BlockPos next) {
        double forward = horizontalDistance(middle, next);
        double backward = horizontalDistance(middle, prev);
        double spacing = Double.MAX_VALUE;
        if (forward > 0.0D) spacing = Math.min(spacing, forward);
        if (backward > 0.0D) spacing = Math.min(spacing, backward);
        if (spacing == Double.MAX_VALUE) return 1.0D;
        // prev/next are +-2 stations, and a station is never closer than one
        // block to the next one in the persisted route.
        return Math.max(1.0D, spacing * 0.5D);
    }

    private static double horizontalDistance(BlockPos first, BlockPos second) {
        if (first == null || second == null) return 0.0D;
        double dx = second.getX() - first.getX();
        double dz = second.getZ() - first.getZ();
        return Math.sqrt(dx * dx + dz * dz);
    }

    static BlockState deckState(int bridgePhase, int widthSlot, BridgeMaterialPalette palette) {
        if (widthSlot == 0 || widthSlot == 6) {
            return palette.edgeDeck();
        }
        int phase = Math.floorMod(bridgePhase, BODY_PERIOD);
        if (phase == SUPPORT_PHASE) {
            return widthSlot == 2 || widthSlot == 4 ? palette.accentDeck() : palette.deck();
        }
        return widthSlot == 3 ? palette.accentDeck() : palette.deck();
    }

    private static void placeTemplateBodySupports(
            WorldGenLevel world,
            RoadData road,
            RoadSegmentPlacement seg,
            BlockPos prev,
            BlockPos next,
            int deckBlockY,
            int bridgePhase,
            BlockState support,
            BridgeSegmentPlanner.Context context
    ) {
        if (Math.floorMod(bridgePhase, BODY_PERIOD) != SUPPORT_PHASE) {
            return;
        }
        int[] range = edgeProjectionRange(seg, prev, next);
        BlockState verticalSupport = withAxis(support, Direction.Axis.Y);
        for (BlockPos pos : seg.positions()) {
            if (!context.writes(pos)) continue;
            int slot = widthSlot(edgeProjection(pos, prev, next), range);
            if (slot != 1 && slot != 4) {
                continue;
            }
            for (int depth = 1; depth <= 3; depth++) {
                BlockPos supportPos = new BlockPos(pos.getX(), deckBlockY - depth, pos.getZ());
                BlockState existing = world.getBlockState(supportPos);
                if (!existing.isAir() && existing.getFluidState().isEmpty()) {
                    break;
                }
                if (RoadConstructionSafety.isProtectedExactConstructionBlock(world, supportPos, road)
                        || isWallOwned(supportPos)) {
                    break;
                }
                world.setBlock(supportPos, verticalSupport, 3);
            }
        }
    }

    static int widthSlot(int projection, int[] range) {
        if (range[0] >= range[1]) {
            return 3;
        }
        double normalized = (projection - range[0]) / (double) (range[1] - range[0]);
        return Math.max(0, Math.min(6, (int) Math.round(normalized * 6.0)));
    }

    private static boolean isWallOwned(BlockPos pos) {
        return pos != null && net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.SURFACE,
                pos.getX(), pos.getY(), pos.getZ());
    }

    private static BlockState withRailConnections(
            BlockState rail,
            BlockPos middle,
            BlockPos prev,
            BlockPos next
    ) {
        BlockState state = rail;
        if (state.hasProperty(CrossCollisionBlock.NORTH)) state = state.setValue(CrossCollisionBlock.NORTH, false);
        if (state.hasProperty(CrossCollisionBlock.EAST)) state = state.setValue(CrossCollisionBlock.EAST, false);
        if (state.hasProperty(CrossCollisionBlock.SOUTH)) state = state.setValue(CrossCollisionBlock.SOUTH, false);
        if (state.hasProperty(CrossCollisionBlock.WEST)) state = state.setValue(CrossCollisionBlock.WEST, false);
        state = connectToward(state, middle, prev);
        return connectToward(state, middle, next);
    }

    private static BlockState connectToward(BlockState state, BlockPos from, BlockPos toward) {
        int dx = toward.getX() - from.getX();
        int dz = toward.getZ() - from.getZ();
        if (dx == 0 && dz == 0) {
            return state;
        }
        if (Math.abs(dx) >= Math.abs(dz)) {
            if (dx > 0 && state.hasProperty(CrossCollisionBlock.EAST)) {
                return state.setValue(CrossCollisionBlock.EAST, true);
            }
            if (dx < 0 && state.hasProperty(CrossCollisionBlock.WEST)) {
                return state.setValue(CrossCollisionBlock.WEST, true);
            }
        }
        if (dz > 0 && state.hasProperty(CrossCollisionBlock.SOUTH)) {
            return state.setValue(CrossCollisionBlock.SOUTH, true);
        }
        if (dz < 0 && state.hasProperty(CrossCollisionBlock.NORTH)) {
            return state.setValue(CrossCollisionBlock.NORTH, true);
        }
        return state;
    }

    private static void placePierUnder(
            WorldGenLevel world,
            RoadData road,
            int x,
            int z,
            int fromY,
            int maxHeight,
            int pierWidth,
            BlockState pier
    ) {
        int minY = world.getMinBuildHeight();
        int half = Math.max(0, pierWidth - 1);
        for (int dx = -half; dx <= half; dx++) {
            for (int dz = -half; dz <= half; dz++) {
                int y = fromY;
                int placed = 0;
                while (y >= minY && placed < maxHeight) {
                    BlockPos cur = new BlockPos(x + dx, y, z + dz);
                    if (world.getBlockState(cur).isFaceSturdy(world, cur, Direction.UP)) {
                        break;
                    }
                    if (RoadConstructionSafety.isProtectedExactConstructionBlock(world, cur, road)
                            || isWallOwned(cur)) {
                        break;
                    }
                    world.setBlock(cur, pier, 3);
                    y--;
                    placed++;
                }
            }
        }
    }

    private static int[] edgeProjectionRange(RoadSegmentPlacement seg, BlockPos prev, BlockPos next) {
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (BlockPos pos : seg.positions()) {
            int projection = edgeProjection(pos, prev, next);
            min = Math.min(min, projection);
            max = Math.max(max, projection);
        }
        return new int[]{min, max};
    }

    private static int edgeProjection(BlockPos pos, BlockPos prev, BlockPos next) {
        // Project pos onto the axis perpendicular to the road direction. The old code reduced
        // dx/dz to their sign (-1/0/1), which pinned the normal to a fixed 45 degree direction
        // for any diagonal road, misclassifying width slots and misplacing deck, piers and rails.
        // Use the true unit normal and scale by 256 so widthSlot keeps fixed-point precision.
        double dx = next.getX() - prev.getX();
        double dz = next.getZ() - prev.getZ();
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len < 1e-6) return 0;
        double normalX = -dz / len;
        double normalZ = dx / len;
        return (int) Math.round((pos.getX() * normalX + pos.getZ() * normalZ) * 256.0);
    }

    private static BlockState withAxis(BlockState state, Direction.Axis axis) {
        if (state.hasProperty(RotatedPillarBlock.AXIS)) {
            return state.setValue(RotatedPillarBlock.AXIS, axis);
        }
        return state;
    }
}
