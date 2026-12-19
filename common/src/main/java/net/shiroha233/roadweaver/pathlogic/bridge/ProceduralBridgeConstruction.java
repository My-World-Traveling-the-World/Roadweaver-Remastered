/* 文件职责：同步执行一站程序桥，共用映射后的断面、配置及区块写入归属。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.decoration.ScenicGlassShell;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.util.Line;

import java.util.List;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner.ConstructionResult;

import static net.shiroha233.roadweaver.pathlogic.bridge.BridgeBuilder.BODY_PERIOD;
import static net.shiroha233.roadweaver.pathlogic.bridge.BridgeBuilder.SUPPORT_PHASE;
import static net.shiroha233.roadweaver.pathlogic.bridge.BridgeBuilder.isWallOwned;
import static net.shiroha233.roadweaver.pathlogic.bridge.BridgeBuilder.mappedCenterLightPosition;
import static net.shiroha233.roadweaver.pathlogic.bridge.BridgeBuilder.plannedMappedDeckCells;
import static net.shiroha233.roadweaver.pathlogic.bridge.BridgeBuilder.widthSlot;

/** 每次调用持有一个站的世界边界和几何状态，预检及写入按原次序完成。 */
final class ProceduralBridgeConstruction {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("roadweaver");

    private final WorldGenLevel world;
    private final RoadData road;
    private final ModConfig cfg;
    private final BridgeSegmentPlanner.Context context;
    private final BridgeMaterialPalette palette;
    private final Line geometryLine;
    private final RoadSegmentPlacement seg;
    private final BlockPos middle;
    private final BlockPos prev;
    private final BlockPos next;
    private final int deckBlockY;
    private final int bridgePhase;
    private final int segmentIndex;
    private final List<BlockPos> joins;
    private final List<BlockPos> localJoins;

    private ProceduralBridgeConstruction(WorldGenLevel world, BridgeSegmentPlanner.SegmentRequest request,
            BridgeMaterialPalette palette) {
        this.world = world;
        road = request.road();
        cfg = request.config();
        context = request.context();
        this.palette = palette;
        geometryLine = request.geometryLine();
        joins = geometryLine == null ? List.of() : geometryLine.roadDeckJoins(request.segment().positions());
        localJoins = joins.isEmpty() ? joins : joins.stream().filter(context::writes).toList();
        boolean curved = geometryLine != null && geometryLine.isCurved();
        seg = curved ? new RoadSegmentPlacement(geometryLine.mapRoadPosition(request.segment().middlePos()),
                geometryLine.mapRoadPositions(request.segment().positions())) : request.segment();
        middle = curved ? geometryLine.mapRoadPosition(request.middle()) : request.middle();
        prev = curved ? geometryLine.mapRoadPosition(request.previous()) : request.previous();
        next = curved ? geometryLine.mapRoadPosition(request.next()) : request.next();
        // 纵断面给出脚底高度，实体甲板与普通整砖路共用其下一层。
        int deckSurfaceY = request.deckY();
        deckBlockY = deckSurfaceY - 1;
        bridgePhase = BridgeSegmentPlanner.phaseForSegment(request.station());
        segmentIndex = request.segmentIndex();
    }

    static ConstructionResult place(WorldGenLevel world, BridgeSegmentPlanner.SegmentRequest request,
            BridgeMaterialPalette palette, boolean placeRail) {
        boolean plannedSubmerged = request.context().plannedSubmerged(request.station(), request.segment(),
                request.geometryLine(), request.deckY());
        BlockPos middle = request.middle();
        if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.BRIDGE,
                middle.getX(), middle.getY(), middle.getZ())) {
            return refuseStation(request.road(), request.segmentIndex(), middle, "great-wall");
        }
        return new ProceduralBridgeConstruction(world, request, palette).place(placeRail, plannedSubmerged);
    }

    private ConstructionResult place(boolean placeRail, boolean plannedSubmerged) {
        boolean ownsPier = context.hasLocalPier(middle, cfg.bridgePierWidth());
        if (!context.hasLocalDeck(seg, null) && !context.writes(middle) && !plannedSubmerged) {
            if (ownsPier) placeStationPier();
            return ConstructionResult.PLACED;
        }
        for (var join : localJoins) {
            BlockPos deck = join.atY(deckBlockY);
            if (world.isOutsideBuildHeight(deck) || isWallOwned(deck)
                    || RoadConstructionSafety.isProtectedExactConstructionBlock(world, deck, road)) {
                LOGGER.warn("【弯桥接缝补列被保护阻挡】 [ROAD-BRIDGE-JOIN] owners={}->{} station={} chunk={} pos={} result=protected",
                        road.ownerA2dKey(), road.ownerB2dKey(), segmentIndex, new ChunkPos(deck), deck);
                return refuseStation(road, segmentIndex, deck, "join-protected-or-height");
            }
        }
        int[] edgeRange = BridgeCrossSection.projectionRange(seg, prev, next);

        // 桥面净空按「隧道净空」取（默认 5，可用 bridge.clearHeight 覆盖）。
        int headroom = AboveColumnClearer.bridgeHeadroom(cfg);
        int sideClear = cfg.roadAppearance().forcedClearProtected() ? cfg.bridge().sideClear() : 0;

        // 有定稿水体时，下一块即使只有玻璃也沿用相同的水廊判定。
        boolean submerged = plannedSubmerged || isSubmerged();
        List<BlockPos> glassBlocks = submerged
                ? scenicGlassBlocks(headroom) : List.of();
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
                writeScenicGlass(glassBlocks);
            } else if (ownsPier) {
                placeStationPier();
            }
            return ConstructionResult.PLACED;
        }
        if (!AboveColumnClearer.clearBridgeHeadroom(world, surfaceColumns, road, headroom, cfg.roadAppearance().bumpCutEnabled()
                && cfg.roadAppearance().forcedClearProtected())) {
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
            if (!world.getBlockState(deckPos).equals(cell.state())) {
                LOGGER.warn("【程序桥甲板写入待重试】 [ROAD-BRIDGE-JOIN] owners={}->{} station={} chunk={} pos={} result=missing_deck",
                        road.ownerA2dKey(), road.ownerB2dKey(), segmentIndex, new ChunkPos(deckPos), deckPos);
                return refuseStation(road, segmentIndex, deckPos, "deck-write-deferred");
            }
        }
        if (!localJoins.isEmpty()) {
            var first = localJoins.getFirst().atY(deckBlockY);
            LOGGER.info("【弯桥接缝桥板已补齐】 [ROAD-BRIDGE-JOIN] owners={}->{} station={} chunk={} first={} columns={} result=placed",
                    road.ownerA2dKey(), road.ownerB2dKey(), segmentIndex, new ChunkPos(first), first, localJoins.size());
        }
        // 水廊侧面要留出封水玻璃，不能沿用露天桥的削坡和支撑步骤。
        if (submerged) {
            BlockState glass = writeScenicGlass(glassBlocks);
            placeCorridorLights(glass);
            return ConstructionResult.PLACED;
        }
        if (sideClear > 0) {
            clearBridgeSides(headroom, sideClear, edgeRange);
        }

        placeCenterLightBlock();

        placeTemplateBodySupports(palette.support());

        if (placeRail) {
            BlockState rail = Math.floorMod(bridgePhase, BODY_PERIOD) == SUPPORT_PHASE
                    ? palette.accentRail()
                    : palette.rail();
            placeRails(rail);
        }

        if (ownsPier) placeStationPier();
        return ConstructionResult.PLACED;
    }

    private static ConstructionResult refuseStation(RoadData road, int station, BlockPos position, String reason) {
        LOGGER.warn("【程序桥必要体积拒建】 [ROAD-BRIDGE-REFUSAL] owners={}->{} station={} chunk={} pos={} reason={}",
                road.ownerA2dKey(), road.ownerB2dKey(), station, new ChunkPos(position), position, reason);
        return reason.equals("deck-write-deferred") ? ConstructionResult.RETRY : ConstructionResult.PROTECTED;
    }

    private void placeStationPier() {
        if (BridgePierPolicy.isEnabled(cfg.bridgePierMaxHeight())) {
            int interval = Math.max(3, cfg.bridgePierInterval());
            if (segmentIndex % interval == 0) {
                int pierWidth = RoadConstructionSafety.isWatercourse(world, middle) ? 1 : cfg.bridgePierWidth();
                placePierUnder(cfg.bridgePierMaxHeight(), pierWidth,
                        withAxis(palette.support(), Direction.Axis.Y));
            }
        }
    }

    private void clearBridgeSides(int headroom, int radius, int[] width) {
        context.visitSideColumns(seg.positions(), deckBlockY, radius, position -> {
            // 方形邻域只用来枚举。沿走向的前后列交给各自的桥站，削坡只发生在实际路幅外侧。
            int projection = BridgeCrossSection.projection(position, prev, next);
            if (projection < width[0] || projection > width[1]) {
                AboveColumnClearer.clearForcedHeadroom(world, position, road, headroom);
            }
        });
    }

    /** 只读取本块桥面及上方水体，识别淹没站和排水空腔。 */
    private boolean isSubmerged() {
        for (BlockPos pos : seg.positions()) {
            if (!context.writes(pos)) continue;
            for (int dy = 0; dy <= ScenicBridgeShell.SIDE_REACH; dy++) {
                BlockPos at = new BlockPos(pos.getX(), deckBlockY + dy, pos.getZ());
                if (world.getBlockState(at).getFluidState().is(FluidTags.WATER)) return true;
            }
        }
        return false;
    }

    /** 只列出本块玻璃，整站先验保护后才写入。 */
    private List<BlockPos> scenicGlassBlocks(int clearHeight) {
        var blocks = new java.util.ArrayList<BlockPos>();
        ScenicBridgeShell.visit(seg.positions(), prev, next, deckBlockY, clearHeight, (column, bottom, top) -> {
            if (context.writes(column)) {
                for (int y = bottom; y <= top; y++) blocks.add(column.atY(y));
            }
            return true;
        });
        return blocks;
    }

    private BlockState writeScenicGlass(List<BlockPos> blocks) {
        BlockState glass = ScenicGlassShell.glass(scenicProgress(geometryLine, middle));
        for (BlockPos at : blocks) {
            world.setBlock(at, glass, 3);
            if (!world.getBlockState(at).equals(glass)) {
                // 水下封护属于可通行断面，缺失时保留整站重试资格。
                throw new net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan.Deferred();
            }
        }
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

    /** 灯距和顶板高度读取同一本次施工配置。 */
    private void placeCorridorLights(BlockState glass) {
        int interval = cfg.bridge().lightIntervalBlocks();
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
        // 采用半开间隔，使每个周期位置仅归属一个站点。
        if (Math.floor(distance / interval) == Math.floor((distance - 1.0D) / interval)) return;
        int roofRise = ScenicBridgeShell.roofRise(AboveColumnClearer.bridgeHeadroom(cfg));
        BlockPos lamp = new BlockPos(middle.getX(), deckBlockY + roofRise - 1, middle.getZ());
        // 受保护的顶板可能没能落块。没有实际玻璃支撑时不要生成会掉下来的悬灯。
        if (!context.writes(lamp) || !world.getBlockState(lamp.above()).is(glass.getBlock())
                || RoadConstructionSafety.isProtectedExactConstructionBlock(world, lamp, road)
                || isWallOwned(lamp)) return;
        world.setBlock(lamp,
                Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, true), 3);
    }

    private void placeRails(BlockState rail) {
        int[] range = BridgeCrossSection.projectionRange(seg, prev, next);
        if (range[0] == range[1]) {
            return;
        }
        BlockState connectedRail = withRailConnections(rail, middle, prev, next);
        for (BlockPos pos : seg.positions()) {
            if (joins.contains(pos)) continue;
            int projection = BridgeCrossSection.projection(pos, prev, next);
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

    /** 中心灯复用发布前验收的桥面几何计算。 */
    private void placeCenterLightBlock() {
        BlockPos lightPos = mappedCenterLightPosition(seg, middle, prev, next, deckBlockY, segmentIndex, geometryLine);
        if (lightPos == null || !context.writes(lightPos)
                || RoadConstructionSafety.isProtectedExactConstructionBlock(world, lightPos, road)) return;
        if (isWallOwned(lightPos)) return;
        if (!world.getBlockState(lightPos).getFluidState().isEmpty()) return;
        world.setBlock(lightPos, Blocks.SEA_LANTERN.defaultBlockState(), 3);
    }

    private void placeTemplateBodySupports(BlockState support) {
        if (Math.floorMod(bridgePhase, BODY_PERIOD) != SUPPORT_PHASE) {
            return;
        }
        int[] range = BridgeCrossSection.projectionRange(seg, prev, next);
        BlockState verticalSupport = withAxis(support, Direction.Axis.Y);
        for (BlockPos pos : seg.positions()) {
            if (!context.writes(pos)) continue;
            int slot = widthSlot(BridgeCrossSection.projection(pos, prev, next), range);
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

    private void placePierUnder(int maxHeight, int pierWidth, BlockState pier) {
        int x = middle.getX(), z = middle.getZ();
        int fromY = deckBlockY - 1;
        int minY = world.getMinBuildHeight();
        int half = Math.max(0, pierWidth - 1);
        for (int dx = -half; dx <= half; dx++) {
            for (int dz = -half; dz <= half; dz++) {
                if (!context.writes(new BlockPos(x + dx, fromY, z + dz))) continue;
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

    private static BlockState withAxis(BlockState state, Direction.Axis axis) {
        if (state.hasProperty(RotatedPillarBlock.AXIS)) {
            return state.setValue(RotatedPillarBlock.AXIS, axis);
        }
        return state;
    }
}
