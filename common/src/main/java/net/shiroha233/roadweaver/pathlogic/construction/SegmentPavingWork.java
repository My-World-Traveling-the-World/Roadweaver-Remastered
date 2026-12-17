/* 文件职责：执行一站路面的预检、路基准备和按区块归属的逐列铺设。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.decoration.system.SurfacePlacementUtil;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.SegmentGrade;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelClearLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    SegmentPavingWork(WorldGenLevel world, SegmentPaver.PaveRequest request, Predicate<BlockPos> wallProtection) {
        this.world = world;
        this.road = request.road();
        this.centers = request.centers();
        this.targetY = request.targetY();
        this.cfg = request.config();
        this.random = request.random();
        this.materials = new PavingMaterials(request.roadType(), request.materials(), request.slabMaterials());
        this.wallProtection = wallProtection;
        this.currentChunk = request.chunk();
        this.refusalOut = request.refusals();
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
        return new StationPaving(seg, segmentIndex, grade, tunnelPavement, openCutStation).pave();
    }

    /** 本站的定高、跨度和台账共用状态，逐列选材仍发生在保护判断之后。 */
    private final class StationPaving {
        private final RoadSegmentPlacement segment;
        private final int segmentIndex;
        private final SegmentGrade grade;
        private final boolean tunnelPavement;
        private final List<BlockPos> positions;
        private final int[] heights;
        private final ConstructionSpanMasks.Masks spans;
        private final boolean directCrossing;
        private final int[] diagonal;
        private final boolean halfStepPaving;
        private final AboveColumnClearer.PavingClearance clearance;
        private BitSet unsafeShoulders;
        private TunnelClearLedger.Scope tunnelScope;
        private int tunnelTransitions;
        private int firstTunnelTransition = -1;

        StationPaving(RoadSegmentPlacement segment, int segmentIndex, SegmentGrade grade,
                boolean tunnelPavement, boolean openCutStation) {
            this.segment = segment;
            this.segmentIndex = segmentIndex;
            this.grade = grade;
            this.tunnelPavement = tunnelPavement;
            this.positions = segment.positions();
            this.heights = grade.heights();
            // 保高还包含旱岸引道，只有跨越本体跳过切填，保留干沟和水道。
            this.spans = road == null ? null : ConstructionSpanMasks.of(road, cfg.bridgeRampSegments());
            this.directCrossing = spans != null && spans.directCrossingAt(segmentIndex);
            this.diagonal = spans == null ? null : DiagonalPavement.transition(positions, segmentIndex, centers,
                    targetY, spans, grade.preserveTunnelGrade(), tunnelPavement);
            this.halfStepPaving = (!grade.preserveTunnelGrade() || tunnelPavement) && materials.halfSteps();
            boolean tunnel = grade.preserveTunnelGrade();
            this.clearance = new AboveColumnClearer.PavingClearance(cfg, road,
                    tunnel ? cfg.tunnelClearHeight() : cfg.roadClearHeight(), !tunnel,
                    SegmentPaver.tunnelBodyStation(tunnel, openCutStation));
            if (diagonal != null && !grade.preserveTunnelGrade()) {
                // 沿用原数组回写普通路逐列定高，隧道继续使用原整数断面。
                for (int i = 0; i < heights.length; i++) {
                    if (diagonal[i] != DiagonalPavement.UNCHANGED) heights[i] = DiagonalPavement.pavingHeight(diagonal[i]);
                }
            }
        }

        /** 全站流体和挖填检查先完成，再按输入列序铺装，最后报告本段洞身台账。 */
        boolean pave() {
            if (!checkFluids()) return false;
            int[] tunnelSpan = grade.preserveTunnelGrade()
                    ? PlannedSectionBuilder.tunnelScope(road, centers, segmentIndex) : null;
            tunnelScope = tunnelSpan == null ? null : new TunnelClearLedger.Scope(tunnelSpan[0], tunnelSpan[1]);
            if (clearance.tunnelBody()) TunnelClearLedger.noteBodyStation(tunnelScope);
            if (!grade.preserveTunnelGrade() && !directCrossing
                    && (road != null || !grade.preserveCrossingGrade())
                    && !prepareDryRoadbed()) return false;
            boolean protectedColumnsSkipped = unsafeShoulders != null;
            for (int i = 0; i < positions.size(); i++) {
                if (unsafeShoulders != null && unsafeShoulders.get(i)) continue;
                if (!ConstructionChunkBounds.contains(currentChunk, positions.get(i))) continue;
                if (!paveColumn(i)) protectedColumnsSkipped = true;
            }
            if (tunnelTransitions > 0) {
                LOGGER.info("【洞内稀疏斜坡采用定稿半格方案】 [ROAD-TUNNEL-GRADE] road={} segment={} columns={} first={} halfY={}",
                        road.hasOwnerPair() ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown",
                        segmentIndex, tunnelTransitions, positions.get(firstTunnelTransition).atY(heights[firstTunnelTransition]),
                        diagonal[firstTunnelTransition]);
            }
            if (tunnelScope != null && segmentIndex >= tunnelScope.spanLast()) TunnelClearLedger.report(tunnelScope);
            // 同站安全列照常施工，真实未铺列由区块事务结算为缺口。
            return !protectedColumnsSkipped;
        }

        /** 流体预检与实际清理共用净空高度，明挖洞口仍按隧道剖面检查。 */
        private boolean checkFluids() {
            boolean dryCenter = false;
            BlockPos center = segment.middlePos();
            for (int i = 0; i < positions.size(); i++) {
                BlockPos surface = positions.get(i).atY(heights[i]);
                if (wallProtection.test(surface)) continue;
                BlockPos fluid = RoadFluidClearance.firstHazard(world, surface, clearance.height());
                if (fluid != null) {
                    if (refusalOut != null) refusalOut.put(segmentIndex, RoadFluidClearance.REFUSAL);
                    // 岩浆及其相邻隔挡列一起保留。贴着中线的隔挡必须实心，不能让流体沿空腔灌入。
                    int distance = Math.abs(center.getX() - surface.getX()) + Math.abs(center.getZ() - surface.getZ());
                    BlockPos barrier = surface.atY(fluid.getY());
                    if (distance == 0 || clearance.tunnelBody() || directCrossing
                            || distance == 1 && !world.getBlockState(barrier).isCollisionShapeFullBlock(world, barrier)) {
                        logSkippedStation(road, segmentIndex, RoadFluidClearance.REFUSAL, fluid, 0);
                        return false;
                    }
                    if (unsafeShoulders == null) unsafeShoulders = new BitSet(positions.size());
                    unsafeShoulders.set(i);
                    continue;
                }
                if (surface.getX() == center.getX() && surface.getZ() == center.getZ()) dryCenter = true;
                if (grade.preserveTunnelGrade()) continue;
                var water = RoadFluidClearance.firstSurfaceWater(world, surface, clearance.height());
                if (water != null) {
                    logSkippedStation(road, segmentIndex, RoadFluidClearance.WATER_REFUSAL, water, 0);
                    if (refusalOut != null) refusalOut.put(segmentIndex, RoadFluidClearance.WATER_REFUSAL);
                    return false;
                }
            }
            return unsafeShoulders == null || dryCenter;
        }

        /** 挖填也须避开隔挡列，保留原列对应的定高和地形，铺面仍按原索引选材。 */
        private boolean prepareDryRoadbed() {
            if (unsafeShoulders == null) return prepareRoadbed(segment, segmentIndex, heights, grade.terrain());
            int size = positions.size() - unsafeShoulders.cardinality();
            var dry = new ArrayList<BlockPos>(size);
            int[] dryHeights = new int[size];
            int[] dryTerrain = new int[size];
            for (int i = 0; i < positions.size(); i++) {
                if (unsafeShoulders.get(i)) continue;
                dryHeights[dry.size()] = heights[i];
                dryTerrain[dry.size()] = grade.terrain()[i];
                dry.add(positions.get(i));
            }
            return prepareRoadbed(new RoadSegmentPlacement(segment.middlePos(), dry), segmentIndex, dryHeights, dryTerrain);
        }

        /** 先判保护，再选择本列材料与形状，支撑和上层半砖沿用相同的随机序列。 */
        private boolean paveColumn(int i) {
            BlockPos widthBlock = positions.get(i);
            int y = heights[i];
            BlockPos pos = new BlockPos(widthBlock.getX(), y, widthBlock.getZ());
            // 墙拥有整列，必须先于“只补路面”判断；下层写块守卫覆盖不到这条直接写入分支。
            if (wallProtection.test(pos)) {
                if (refusalOut != null) refusalOut.putIfAbsent(segmentIndex, "protected-column:great-wall");
                LOGGER.info("【长城保护列未铺，保留现场并交回缺口结算】 [ROAD-PROTECTED-COLUMN] road={} segment={} pos={} reason=great-wall",
                        road != null && road.hasOwnerPair()
                                ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown", segmentIndex, pos);
                return false;
            }

            // 逐列核对路面与路基保护，保留匹配的既有铺面并记录真实未铺列。
            SegmentPaver.ColumnAction columnAction = SegmentPaver.classifyProtectedColumn(
                    RoadConstructionSafety.isProtectedPreparedBlock(world, pos, road),
                    RoadConstructionSafety.isProtectedPreparedBlock(world, pos.below(), road));
            if (columnAction == SegmentPaver.ColumnAction.SKIP) {
                if (refusalOut != null) refusalOut.putIfAbsent(segmentIndex, "protected-column:surface");
                LOGGER.info("【施工列受保护，保留现场并记录未铺列】 [ROAD-PROTECTED-COLUMN] road={} segment={} pos={} block={} locationProtected={}",
                        road != null && road.hasOwnerPair()
                                ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown",
                        segmentIndex, pos, world.getBlockState(pos),
                        RoadConstructionSafety.isProtectedPreparedLocation(world, pos, road));
                return false;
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
            if (tunnelPavement && halfStepPaving && !pavement.baseSlab()
                    && SegmentPaver.sharesTunnelSurface(road, spans, centers, targetY,
                            segmentIndex, widthBlock, y - 1)) {
                pavement = new SegmentPaver.PavementShape(true, pavement.upperSlab());
            }
            if (!baseMats.isEmpty()) {
                if (!paveBase(pos, columnAction, material, pavement)) return false;
                supportLip(pos, columnAction, baseMats);
            }

            // 匹配的既有路基保留原位，半砖仍按定稿的同一零点放置。
            if (!baseMats.isEmpty() && slabs != null && !slabs.isEmpty()) {
                // 隧道保留逐列整数断面，只在低站自己的高度加半砖。
                if (pavement.upperSlab()
                        && !wallProtection.test(pos) && (!tunnelPavement || world.isEmptyBlock(pos))) {
                    BlockState slabState = slabs.get(random.nextInt(slabs.size()));
                    if (slabState.getBlock() instanceof SlabBlock) {
                        slabState = slabState.setValue(SlabBlock.TYPE, SlabType.BOTTOM);
                    }
                    world.setBlock(pos, slabState, 3);
                }
            }
            return true;
        }

        /** 既有保护铺面只核对并清理，普通列按原顺序选材与落块。 */
        private boolean paveBase(BlockPos pos, SegmentPaver.ColumnAction columnAction,
                PavingMaterials.Selection material, SegmentPaver.PavementShape pavement) {
            var baseMats = material.base();
            var slabs = material.slabs();
            if (columnAction == SegmentPaver.ColumnAction.PAVE_SURFACE_ONLY) {
                // 既有路基必须已经是定稿铺面，另铺整砖会抬高一格，不匹配时只留缺口。
                if (!SegmentPaver.protectedRoadbedFits(world.getBlockState(pos.below()), baseMats, slabs, pavement.baseSlab())) {
                    if (refusalOut != null) refusalOut.putIfAbsent(segmentIndex, "protected-column:roadbed");
                    LOGGER.info("【受保护路基与定稿铺面不符，保留缺口】 [ROAD-PROTECTED-COLUMN] road={} segment={} pos={}",
                            road != null && road.hasOwnerPair()
                                    ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown", segmentIndex, pos.below());
                    return false;
                }
                clearance.clear(world, pos, false);
                noteClear(tunnelScope, clearance.tunnelBody());
                long paved = PAVED_OVER_PROTECTED_ROADBED.incrementAndGet();
                if (paved <= 8 || paved % 64 == 0) {
                    LOGGER.info("【受保护既有铺面符合定稿，已保留】 road={} segment={} pos={} count={}",
                            road != null && road.hasOwnerPair()
                                    ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown",
                            segmentIndex, pos.below(), paved);
                }
            } else {
                // 半格列直接换铺面格材质，继续走正常保护和净空检查。
                List<BlockState> pavingMats = baseMats;
                if (pavement.baseSlab() && slabs != null && !slabs.isEmpty()) {
                    var slab = slabs.get(random.nextInt(slabs.size()));
                    if (slab.getBlock() instanceof SlabBlock) {
                        pavingMats = List.of(slab.setValue(SlabBlock.TYPE, SlabType.BOTTOM));
                    }
                }
                SurfacePlacementUtil.placeOnSurface(world, pos, pavingMats, random, clearance);
                noteClear(tunnelScope, clearance.tunnelBody());
            }
            return true;
        }

        /** 仅补下方已有实地的一格空腔，跨越本体与洞身保持原留空。 */
        private void supportLip(BlockPos pos, SegmentPaver.ColumnAction columnAction, List<BlockState> baseMats) {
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
