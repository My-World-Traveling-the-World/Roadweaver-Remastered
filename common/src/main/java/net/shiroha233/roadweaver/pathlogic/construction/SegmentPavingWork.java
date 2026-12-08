/* 文件职责：执行一站路面的预检、路基准备和按区块归属的逐列铺设。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;


import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.decoration.system.SurfacePlacementUtil;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelClearLedger;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.SegmentGrade;
import java.util.function.Predicate;

/** 一次铺装持有同一份世界、定稿高程和选材状态，各阶段共用其拒建结果。 */
final class SegmentPavingWork {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final AtomicLong UNSUPPORTED_STATIONS = new AtomicLong();
    /** 仅统计下方有实地的一格空腔补撑。 */
    private static final AtomicLong LIP_SUPPORTS = new AtomicLong();
    private static final AtomicLong PAVED_OVER_PROTECTED_ROADBED = new AtomicLong();

    private final WorldGenLevel world;
    private final RoadData road;
    private final List<BlockPos> centers;
    private final int[] targetY;
    private final ModConfig cfg;
    private final RandomSource random;
    private final PavingMaterials materials;
    private final Predicate<BlockPos> wallProtection;
    private final ChunkPos currentChunk;
    private final Map<Integer, String> refusalOut;

    SegmentPavingWork(WorldGenLevel world, RoadData road, List<BlockPos> centers, int[] targetY,
            ModConfig cfg, RandomSource random, PavingMaterials materials, Predicate<BlockPos> wallProtection,
            ChunkPos currentChunk, Map<Integer, String> refusalOut) {
        this.world = world;
        this.road = road;
        this.centers = centers;
        this.targetY = targetY;
        this.cfg = cfg;
        this.random = random;
        this.materials = materials;
        this.wallProtection = wallProtection;
        this.currentChunk = currentChunk;
        this.refusalOut = refusalOut;
    }

    boolean pave(RoadSegmentPlacement seg, int segmentIndex, SegmentGrade grade,
            boolean openCutStation, boolean tunnelPavement) {
        List<BlockPos> positions = seg.positions();
        if (positions.isEmpty()) return true;
        if (grade == null || grade.heights().length != positions.size()) return false;
        if (positions.stream().noneMatch(pos -> ConstructionChunkBounds.contains(currentChunk, pos))) return true;
        for (var position : positions) {
            ConstructionChunkBounds.requireAvailable(world, currentChunk, position, segmentIndex);
            if (currentChunk != null) for (var side : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                ConstructionChunkBounds.requireAvailable(world, currentChunk, position.relative(side), segmentIndex);
            }
        }

        int[] heights = grade.heights();
        // 保高标记还包含旱岸引道。跨越本体跳过切填，避免把干沟和水道填死。
        var spans = road == null ? null : ConstructionSpanMasks.of(road, cfg.bridgeRampSegments());
        boolean directCrossing = spans != null && spans.directCrossingAt(segmentIndex);
        var diagonal = spans == null ? null : DiagonalPavement.transition(positions, segmentIndex, centers,
                targetY, spans, grade.preserveTunnelGrade(), tunnelPavement);
        // 自然路按落列群系取半砖，存档的全路材料列表可以为空。
        boolean halfStepPaving = (!grade.preserveTunnelGrade() || tunnelPavement)
                && materials.halfSteps();
        if (diagonal != null && !grade.preserveTunnelGrade()) {
            // 普通填挖用逐列高度，终验据同一算法检查新体积。隧道沿用原整数断面。
            for (int i = 0; i < heights.length; i++) {
                if (diagonal[i] != DiagonalPavement.UNCHANGED) heights[i] = DiagonalPavement.pavingHeight(diagonal[i]);
            }
        }
        if (!checkFluids(positions, heights, grade.preserveTunnelGrade(), segmentIndex)) return false;
        // 洞身只清计划净空，洞口明挖段使用普通清理规则。
        boolean tunnelBody = SegmentPaver.tunnelBodyStation(grade.preserveTunnelGrade(), openCutStation);
        int[] tunnelSpan = grade.preserveTunnelGrade()
                ? PlannedSectionBuilder.tunnelScope(road, centers, segmentIndex) : null;
        TunnelClearLedger.Scope tunnelScope = tunnelSpan == null
                ? null : new TunnelClearLedger.Scope(tunnelSpan[0], tunnelSpan[1]);
        if (tunnelBody) TunnelClearLedger.noteBodyStation(tunnelScope);
        if (!grade.preserveTunnelGrade() && !directCrossing
                && (road != null || !grade.preserveCrossingGrade())
                && !prepareRoadbed(seg, segmentIndex, heights, grade.terrain())) return false;
        int tunnelTransitions = 0, firstTunnelTransition = -1;
        boolean protectedColumnsSkipped = false;

        for (int i = 0; i < positions.size(); i++) {
            BlockPos widthBlock = positions.get(i);
            if (!ConstructionChunkBounds.contains(currentChunk, widthBlock)) continue;
            int y = heights[i];
            BlockPos pos = new BlockPos(widthBlock.getX(), y, widthBlock.getZ());
            // 墙拥有整列，必须先于“只补路面”判断；下层写块守卫覆盖不到这条直接写入分支。
            if (wallProtection.test(pos)) {
                protectedColumnsSkipped = true;
                if (refusalOut != null) refusalOut.putIfAbsent(segmentIndex, "protected-column:great-wall");
                LOGGER.info("【长城保护列未铺，保留现场并交回缺口结算】 [ROAD-PROTECTED-COLUMN] road={} segment={} pos={} reason=great-wall",
                        road != null && road.hasOwnerPair()
                                ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown", segmentIndex, pos);
                continue;
            }

            // 逐列核对路面与路基保护，保留匹配的既有铺面并记录真实未铺列。
            SegmentPaver.ColumnAction columnAction = SegmentPaver.classifyProtectedColumn(
                    RoadConstructionSafety.isProtectedPreparedBlock(world, pos, road),
                    RoadConstructionSafety.isProtectedPreparedBlock(world, pos.below(), road));
            if (columnAction == SegmentPaver.ColumnAction.SKIP) {
                protectedColumnsSkipped = true;
                if (refusalOut != null) refusalOut.putIfAbsent(segmentIndex, "protected-column:surface");
                LOGGER.info("【施工列受保护，保留现场并记录未铺列】 [ROAD-PROTECTED-COLUMN] road={} segment={} pos={} block={} locationProtected={}",
                        road != null && road.hasOwnerPair()
                                ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown",
                        segmentIndex, pos, world.getBlockState(pos),
                        RoadConstructionSafety.isProtectedPreparedLocation(world, pos, road));
                continue;
            }

            var material = materials.at(world, pos);
            List<BlockState> baseMats = material.base();
            List<BlockState> slabs = material.slabs();

            int diagonalY = diagonal == null ? DiagonalPavement.UNCHANGED : diagonal[i];
            // 洞内整数断面保持原位，半砖可在原路基格或其上方，二者均在已验收洞体内。
            if (tunnelPavement && diagonalY != DiagonalPavement.UNCHANGED) {
                if (firstTunnelTransition < 0) firstTunnelTransition = i;
                tunnelTransitions++;
            }
            boolean slabTransition = halfStepPaving && (road == null ? grade.slabTransition()
                    : SegmentPaver.isHalfStepColumn(road, spans, centers, targetY, segmentIndex, widthBlock, y));
            var pavement = SegmentPaver.pavementShape(diagonalY, y, slabTransition);
            if (!baseMats.isEmpty()) {
                int clearHeight = grade.preserveTunnelGrade() ? cfg.tunnelClearHeight() : cfg.roadClearHeight();
                if (columnAction == SegmentPaver.ColumnAction.PAVE_SURFACE_ONLY) {
                    // 既有路基必须已经是定稿铺面。向上另铺整砖会把这一列抬高一格，
                    // 还会让规划体积和竣工台账漏掉真实凸台，因此不匹配时只留缺口。
                    if (!SegmentPaver.protectedRoadbedFits(world.getBlockState(pos.below()), baseMats, slabs, pavement.baseSlab())) {
                        protectedColumnsSkipped = true;
                        if (refusalOut != null) refusalOut.putIfAbsent(segmentIndex, "protected-column:roadbed");
                        LOGGER.info("【受保护路基与定稿铺面不符，保留缺口】 [ROAD-PROTECTED-COLUMN] road={} segment={} pos={}",
                                road != null && road.hasOwnerPair()
                                        ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown", segmentIndex, pos.below());
                        continue;
                    }
                    if (tunnelBody) {
                        AboveColumnClearer.clearTunnelBoreHeadroom(world, pos, cfg, road, clearHeight);
                    } else {
                        AboveColumnClearer.clearAboveColumn(world, pos, cfg, road, clearHeight);
                    }
                    noteClear(tunnelScope, tunnelBody);
                    long paved = PAVED_OVER_PROTECTED_ROADBED.incrementAndGet();
                    if (paved <= 8 || paved % 64 == 0) {
                        LOGGER.info("【受保护既有铺面符合定稿，已保留】 road={} segment={} pos={} count={}",
                                road != null && road.hasOwnerPair()
                                        ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown",
                                segmentIndex, pos.below(), paved);
                    }
                } else {
                    // 半格列直接换铺面格材质，继续走正常保护和净空检查。洞口不可迁移原铺面格。
                    List<BlockState> pavingMats = baseMats;
                    if (pavement.baseSlab() && slabs != null && !slabs.isEmpty()) {
                        var slab = slabs.get(random.nextInt(slabs.size()));
                        if (slab.getBlock() instanceof SlabBlock) {
                            pavingMats = List.of(slab.setValue(SlabBlock.TYPE, SlabType.BOTTOM));
                        }
                    }
                    SurfacePlacementUtil.placeOnSurface(world, pos, pavingMats, materials.roadType(), random, cfg, road, clearHeight,
                            !grade.preserveTunnelGrade(), tunnelBody);
                    noteClear(tunnelScope, tunnelBody);
                }
                // 仅用道路材质支撑下方有实地的一格空腔，消除悬空薄边，避免向河道或长坡扩展填方。

                BlockPos under = pos.below(2);
                if (columnAction == SegmentPaver.ColumnAction.PAVE_NORMAL && !directCrossing && !grade.preserveTunnelGrade()
                        && world.getBlockState(pos.below()).blocksMotion()
                        && world.getBlockState(under).isAir()
                        && world.getBlockState(under.below()).blocksMotion()
                        && !wallProtection.test(under)
                        && !RoadConstructionSafety.isProtectedPreparedBlock(world, under, road)) {
                    world.setBlock(under, baseMats.get(random.nextInt(baseMats.size())), 3);
                    long supports = LIP_SUPPORTS.incrementAndGet();
                    if (supports <= 16 || supports % 256 == 0) {
                        LOGGER.debug("【道路边缘已补充支撑】 " + "RoadWeaver supported a road lip segment={} pos={} count={}",
                                segmentIndex, under, supports);
                    }
                }
            }

            // 匹配的既有路基保留原位，半砖仍按定稿的同一零点放置。
            if (!baseMats.isEmpty() && slabs != null && !slabs.isEmpty()) {
                // 隧道保留逐列整数断面。只在低站自己的高度加半砖，避免已插值到高侧的列再抬半格。
                if (pavement.upperSlab()
                        && !wallProtection.test(pos) && (!tunnelPavement || world.isEmptyBlock(pos))) {
                    BlockState slabState = slabs.get(random.nextInt(slabs.size()));
                    if (slabState.getBlock() instanceof SlabBlock) {
                        slabState = slabState.setValue(SlabBlock.TYPE, SlabType.BOTTOM);
                    }
                    world.setBlock(pos, slabState, 3);
                }
            }
        }
        if (tunnelTransitions > 0) {
            LOGGER.info("【洞内稀疏斜坡采用定稿半格方案】 [ROAD-TUNNEL-GRADE] road={} segment={} columns={} first={} halfY={}",
                    road.hasOwnerPair() ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown",
                    segmentIndex, tunnelTransitions, positions.get(firstTunnelTransition).atY(heights[firstTunnelTransition]),
                    diagonal[firstTunnelTransition]);
        }
        // 在隧道最后一站汇总本段净空处理台账。
        if (tunnelScope != null && segmentIndex >= tunnelScope.spanLast()) {
            TunnelClearLedger.report(tunnelScope);
        }
        // 先建完同站其它安全列，再让区块事务持久化受影响站的缺口，不能把跳列吞成整幅竣工。
        return !protectedColumnsSkipped;
    }

    /** 铺面写入前检查本轮整幅净空流体，保留实际拒建位置。 */
    private boolean checkFluids(List<BlockPos> positions, int[] heights, boolean tunnel, int segmentIndex) {
        // 即使线路定稿时区块尚未生成，也不能在出现岩浆后落下铺面并把切片记成竣工。
        int fluidCheckHeight = tunnel ? cfg.tunnelClearHeight() : cfg.roadClearHeight();
        for (int i = 0; i < positions.size(); i++) {
            BlockPos surface = positions.get(i).atY(heights[i]);
            if (wallProtection.test(surface)) continue;
            BlockPos fluid = RoadFluidClearance.firstHazard(world, surface, fluidCheckHeight);
            if (fluid != null) {
                logSkippedStation(road, segmentIndex, RoadFluidClearance.REFUSAL, fluid, 0);
                if (refusalOut != null) refusalOut.put(segmentIndex, RoadFluidClearance.REFUSAL);
                return false;
            }
            if (!tunnel) {
                var water = RoadFluidClearance.firstSurfaceWater(world, surface, fluidCheckHeight);
                if (water != null) {
                    logSkippedStation(road, segmentIndex, RoadFluidClearance.WATER_REFUSAL, water, 0);
                    if (refusalOut != null) refusalOut.put(segmentIndex, RoadFluidClearance.WATER_REFUSAL);
                    return false;
                }
            }
        }
        return true;
    }

    /** 普通路幅先确认净空，再按同一份逐列高程准备挖填。 */
    private boolean prepareRoadbed(RoadSegmentPlacement seg, int segmentIndex, int[] heights, int[] terrain) {
        int clearHeight = cfg.roadClearHeight();
        for (int i = 0; i < seg.positions().size(); i++) {
            BlockPos widthBlock = seg.positions().get(i);
            BlockPos surface = new BlockPos(widthBlock.getX(), heights[i], widthBlock.getZ());
            if (WorldgenAvoidance.isVerifiedPreparedStructureBlock(world, surface, road)
                    || WorldgenAvoidance.isVerifiedPreparedStructureBlock(world, surface.below(), road)) {
                continue;
            }
            AboveColumnClearer.ClearanceCheck clearance = AboveColumnClearer.checkAboveColumn(
                    world, surface, road, clearHeight, true);
            if (!clearance.ready()) {
                logSkippedStation(road, segmentIndex, clearance.reason(), clearance.position(), 0);
                if (refusalOut != null) refusalOut.put(segmentIndex, clearance.reason());
                return false;
            }
        }
        RoadConstructionSafety.GradePreparation preparation =
                RoadConstructionSafety.prepareRoadGrade(
                        world, road, seg.middlePos(), seg.positions(), heights, terrain, currentChunk);
        if (!preparation.ready()) {
            logSkippedStation(road, segmentIndex, preparation.reason(),
                    preparation.position(), preparation.depth());
            if (refusalOut != null) refusalOut.put(segmentIndex, preparation.reason());
            // 规划后地形变化若仍造成过深填方，应返回真实施工失败，保证完工账与实际铺面一致。

            if ("fill-too-deep".equals(preparation.reason())
                    || "fill-too-deep-center".equals(preparation.reason())) {
                LOGGER.warn("【地形施工深度不安全，拒绝该缺口】 " + "RoadWeaver rejected terrain construction gap road={} segment={} pos={} depth={}",
                        road != null && road.hasOwnerPair()
                                ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown",
                        segmentIndex, preparation.position(), preparation.depth());
            }
            return false;
        }
        return true;
    }

    /** 累计洞身受限清理与洞口向上清理的列数。 */
    private static void noteClear(TunnelClearLedger.Scope scope, boolean tunnelBody) {
        if (scope == null) return;
        if (tunnelBody) {
            TunnelClearLedger.noteSkippedClear(scope, 1);
        } else {
            TunnelClearLedger.notePortalClear(scope, 1);
        }
    }

    private static void logSkippedStation(RoadData road, int segmentIndex,
            String reason, BlockPos position, int depth) {
        long count = UNSUPPORTED_STATIONS.incrementAndGet();
        if (count <= 16 || count % 128 == 0) {
            LOGGER.warn("【普通道路站点不安全，本次跳过】 " + "RoadWeaver skipped unsafe ordinary road station road={} segment={} reason={} pos={} depth={} count={}",
                    road != null && road.hasOwnerPair()
                            ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown",
                    segmentIndex, reason, position, depth, count);
        }
    }

}
