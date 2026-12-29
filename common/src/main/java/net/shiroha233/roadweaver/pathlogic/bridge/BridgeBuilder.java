/* 文件职责：提供程序桥共用铺面几何，并完成模板桥接岸铺面收尾。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.shiroha233.roadweaver.util.Line;

import java.util.List;

/** 规划桥面单元、中心灯及接岸铺面，供施工与体积验收共用。 */
public final class BridgeBuilder {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("roadweaver");
    static final int BODY_PERIOD = 7;
    static final int SUPPORT_PHASE = 3;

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

    static List<PlannedDeckCell> plannedMappedDeckCells(RoadSegmentPlacement segment, BlockPos previous,
            BlockPos next, int deckY, int phase, BridgeMaterialPalette palette, List<BlockPos> joins) {
        int[] range = BridgeCrossSection.projectionRange(segment, previous, next);
        var result = new java.util.ArrayList<PlannedDeckCell>(segment.positions().size());
        for (var position : segment.positions()) {
            boolean join = joins.contains(position);
            int slot = widthSlot(BridgeCrossSection.projection(position, previous, next), range);
            result.add(new PlannedDeckCell(position.atY(deckY), join ? palette.deck() : deckState(phase, slot, palette), join));
        }
        return List.copyOf(result);
    }

    /** 桥口与桥身的定稿接坡在本块模板全部写完后统一铺，避免后落模板盖住半砖。 */
    public static boolean finishLandingPavement(WorldGenLevel world, ChunkPos chunk, RoadData road, ModConfig config,
            BridgeSegment geometry, java.util.BitSet built) {
        return finishLandingPavement(world, chunk, road, config, geometry, built, (station, reason) -> {});
    }

    /** 收尾拒建回传实际站号与原因，由区块事务统一保存缺口和重试状态。 */
    public static boolean finishLandingPavement(WorldGenLevel world, ChunkPos chunk, RoadData road, ModConfig config,
            BridgeSegment geometry, java.util.BitSet built, java.util.function.BiConsumer<Integer, String> refusal) {
        var palette = BridgeMaterialPalette.forRange(road, 0, 0);
        var placements = new java.util.LinkedHashMap<BlockPos, BlockState>();
        var surfaces = new java.util.ArrayList<BlockPos>();
        var surfaceStations = new java.util.LinkedHashMap<BlockPos, Integer>();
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
                        || RoadConstructionSafety.isProtectedExactConstructionBlock(world, deck, road)) {
                    refusal.accept(entry.getKey(), "protected-bridge-landing");
                    return false;
                }
                if (pavement.halfStep()) {
                    BlockPos support = deck.below();
                    // 半砖下需要完整铺面。原模板没有盖到这列时补同一桥板材质。
                    if (!world.getBlockState(support).isCollisionShapeFullBlock(world, support)) {
                        if (world.isOutsideBuildHeight(support) || isWallOwned(support)
                                || RoadConstructionSafety.isProtectedExactConstructionBlock(world, support, road)) {
                            refusal.accept(entry.getKey(), "protected-bridge-landing-support");
                            return false;
                        }
                        placements.put(support, palette.deck());
                    }
                    placements.put(deck, palette.edgeDeck().setValue(SlabBlock.TYPE, SlabType.BOTTOM));
                } else {
                    BlockState existing = world.getBlockState(deck);
                    placements.put(deck, existing.isCollisionShapeFullBlock(world, deck) ? existing : palette.deck());
                }
                surfaces.add(surface);
                surfaceStations.put(surface, entry.getKey());
                firstStation = Math.min(firstStation, entry.getKey());
                lastStation = Math.max(lastStation, entry.getKey());
                if (pavement.halfStep()) halfSteps++;
            }
        }
        if (placements.isEmpty()) return true;
        // 栏杆、箱子和其它受保护净空仍交给正常桥梁预检。先全部验收，再写本区块的半格。
        for (var entry : surfaceStations.entrySet()) {
            if (!AboveColumnClearer.clearBridgeHeadroom(world, List.of(entry.getKey()), road, config)) {
                refusal.accept(entry.getValue(), "protected-bridge-landing-headroom");
                LOGGER.warn("【桥口定稿铺面净空受阻】 [ROAD-BRIDGE-LANDING] chunk={} first={} columns={} result=headroom_blocked",
                        chunk, surfaces.getFirst(), surfaces.size());
                return false;
            }
        }
        for (var entry : placements.entrySet()) {
            if (world.getBlockState(entry.getKey()) == entry.getValue()) continue;
            world.setBlock(entry.getKey(), entry.getValue(), 3);
            if (!world.getBlockState(entry.getKey()).equals(entry.getValue())) {
                deferIncompleteDeck();
            }
        }
        LOGGER.info("【桥梁定稿半格铺面已落实】 [ROAD-BRIDGE-LANDING] chunk={} stations={}..{} first={} columns={} halfSteps={} result=placed",
                chunk, firstStation, lastStation, surfaces.getFirst(), surfaces.size(), halfSteps);
        return true;
    }

    /** 桥口半格与模板承托都是必要铺面，临时未落块时一并交回区块事务重试。 */
    static void deferIncompleteDeck() {
        throw new net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan.Deferred();
    }

    public static BlockPos plannedCenterLightPosition(RoadSegmentPlacement segment, BlockPos middle,
            BlockPos previous, BlockPos next, int surfaceY, int segmentIndex, Line line) {
        if (line != null && line.isCurved()) {
            segment = new RoadSegmentPlacement(line.mapRoadPosition(segment.middlePos()), line.mapRoadPositions(segment.positions()));
            middle = line.mapRoadPosition(middle);
            previous = line.mapRoadPosition(previous);
            next = line.mapRoadPosition(next);
        }
        return mappedCenterLightPosition(segment, middle, previous, next, surfaceY - 1, segmentIndex, line,
                ConfigService.routeSettings().bridge().lightIntervalBlocks());
    }

    static BlockPos mappedCenterLightPosition(RoadSegmentPlacement seg, BlockPos middle, BlockPos prev,
            BlockPos next, int deckBlockY, int segmentIndex, Line geometryLine, int interval) {
        if (interval <= 0) return null;
        if (geometryLine != null) {
            double length = geometryLine.getTotalLength();
            if (!(length > 0.0D)) return null;
            Line.Frame frame = geometryLine.getFrame(new Vec3(middle.getX() + 0.5D, deckBlockY,
                    middle.getZ() + 0.5D));
            double distance = Math.max(0.0D, Math.min(length, frame.globalT * length));
            // 站点认领以自身为中心的距离区间，使桥身周期位置各被认领一次，短桥也能覆盖中部。

            double half = stationSpacingBlocks(middle, prev, next) * 0.5D;
            long lowest = (long) Math.ceil((distance - half) / interval);
            long highest = (long) Math.floor((distance + half) / interval);
            if (lowest > highest) return null;
        } else if (Math.floorMod(segmentIndex, interval) != 0) {
            // 旧调用缺少完整桥线时，按方块距离确定稳定周期。

            return null;
        }
        int[] range = BridgeCrossSection.projectionRange(seg, prev, next);
        BlockPos center = null;
        double best = Double.POSITIVE_INFINITY;
        for (BlockPos pos : seg.positions()) {
            if (widthSlot(BridgeCrossSection.projection(pos, prev, next), range) != 3) continue;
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

    /** 站点拥有邻站中点之间的里程窗口，避免相邻站同时认领同一灯位。 */
    private static double stationSpacingBlocks(BlockPos middle, BlockPos prev, BlockPos next) {
        double forward = horizontalDistance(middle, next);
        double backward = horizontalDistance(middle, prev);
        double spacing = Double.MAX_VALUE;
        if (forward > 0.0D) spacing = Math.min(spacing, forward);
        if (backward > 0.0D) spacing = Math.min(spacing, backward);
        if (spacing == Double.MAX_VALUE) return 1.0D;
        // 前后样本间隔两个站点，存档相邻站点距离至少一格。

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

    static int widthSlot(int projection, int[] range) {
        return BridgeCrossSection.widthSlot(projection, range);
    }

    static boolean isWallOwned(BlockPos pos) {
        return pos != null && net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.SURFACE,
                pos.getX(), pos.getY(), pos.getZ());
    }

}
