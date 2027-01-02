/* 文件职责：执行一站路面的预检、路基准备和按区块归属的逐列铺设。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.FallingBlock;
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
import net.shiroha233.roadweaver.pathlogic.structures.VillagePathConnector;
import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelClearLedger;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;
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
    private final java.util.function.IntBinaryOperator originalHeight;

    SegmentPavingWork(WorldGenLevel world, SegmentPaver.PaveRequest request, Predicate<BlockPos> wallProtection) {
        this(world, request, wallProtection, request.chunk() == null ? null
                : (x, z) -> OriginalConstructionTerrain.heightAt(world.getLevel(), x, z));
    }

    SegmentPavingWork(WorldGenLevel world, SegmentPaver.PaveRequest request, Predicate<BlockPos> wallProtection,
                      java.util.function.IntBinaryOperator originalHeight) {
        this.originalHeight = originalHeight;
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
        ConstructionChunkBounds.requireColumns(world, currentChunk, positions, segmentIndex, true);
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
        private final boolean fieldBore;
        private BitSet shelteredShoulders;
        private BitSet unsafeShoulders;
        private boolean dryCrossing;
        private BitSet dryShoulders;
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
            if (diagonal != null && !grade.preserveTunnelGrade()) {
                // 沿用原数组回写普通路逐列定高，隧道继续使用原整数断面。
                for (int i = 0; i < heights.length; i++) {
                    if (diagonal[i] != DiagonalPavement.UNCHANGED) heights[i] = DiagonalPavement.pavingHeight(diagonal[i]);
                }
            }
            fieldBore = needsFieldBore();
            boolean tunnel = grade.preserveTunnelGrade() || fieldBore;
            this.clearance = new AboveColumnClearer.PavingClearance(cfg, road,
                    tunnel ? cfg.tunnelClearHeight() : cfg.roadClearHeight(), !tunnel,
                    SegmentPaver.tunnelBodyStation(tunnel, openCutStation));
        }

        /** 精采之后新生成的山体或悬檐。定稿高程沿用原站，仅将现场超限断面改为干洞。 */
        private boolean needsFieldBore() {
            if (spans == null || directCrossing || grade.preserveTunnelGrade() || spans.fixedGradeAt(segmentIndex)
                    || !cfg.roadAppearance().landTunnelEnabled()) return false;
            for (int i = 0; i < heights.length; i++) {
                if (grade.terrain()[i] - heights[i] > RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH)
                    return true;
            }
            return false;
        }

        /** 全站流体和挖填检查先完成，再按输入列序铺装，最后报告本段洞身台账。 */
        boolean pave() {
            if (!checkFluids()) return false;
            int[] tunnelSpan = grade.preserveTunnelGrade()
                    ? PlannedSectionBuilder.tunnelScope(road, centers, segmentIndex) : null;
            tunnelScope = tunnelSpan == null ? null : new TunnelClearLedger.Scope(tunnelSpan[0], tunnelSpan[1]);
            if (tunnelScope != null && clearance.tunnelBody()) TunnelClearLedger.noteBodyStation(tunnelScope);
            if (!grade.preserveTunnelGrade() && !directCrossing
                    && (road != null || !grade.preserveCrossingGrade())
                    && !prepareDryRoadbed()) return false;
            boolean protectedColumnsSkipped = unsafeShoulders != null;
            int paved = 0;
            for (int i = 0; i < positions.size(); i++) {
                if (unsafeShoulders != null && unsafeShoulders.get(i)) continue;
                if (!ConstructionChunkBounds.contains(currentChunk, positions.get(i))) continue;
                if (!paveColumn(i)) protectedColumnsSkipped = true;
                else paved++;
            }
            if (fieldBore && !protectedColumnsSkipped) {
                LOGGER.info("【现场深挖转干洞】 [ROAD-FIELD-BORE] station={} pos={} height={} chunk={} columns={} ownsCenter={}",
                        segmentIndex, segment.middlePos(), clearance.height(), currentChunk, paved,
                        ConstructionChunkBounds.contains(currentChunk, segment.middlePos()));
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
            var fluids = new RoadFluidClearance.StationProbe(world);
            for (int i = 0; i < positions.size(); i++) {
                BlockPos surface = positions.get(i).atY(heights[i]);
                if (wallProtection.test(surface)) continue;
                BlockPos fluid = fluids.scan(surface, clearance.height());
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
                var water = fluids.water();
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
            if (unsafeShoulders == null) return prepareRoadbed(segment, heights, grade.terrain());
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
            return prepareRoadbed(new RoadSegmentPlacement(segment.middlePos(), dry), dryHeights, dryTerrain);
        }

        /** 普通路幅先确认净空，再按同一份逐列高程准备挖填。 */
        private boolean prepareRoadbed(RoadSegmentPlacement seg, int[] profile, int[] terrain) {
            // 悬檐顶面决定是否打洞，孔底实测高度只用于补撑，不能反过来授权明挖。
            int[] foundation = fieldBore ? terrain.clone() : terrain;
            for (int i = 0; i < seg.positions().size(); i++) {
                BlockPos surface = seg.positions().get(i).atY(profile[i]);
                if (fieldBore && !checkBoreColumn(surface, foundation, i)) return false;
                if (!fieldBore && (WorldgenAvoidance.isVerifiedPreparedStructureBlock(world, surface, road)
                        || WorldgenAvoidance.isVerifiedPreparedStructureBlock(world, surface.below(), road))) continue;
                var check = fieldBore
                        ? AboveColumnClearer.checkAboveColumnExact(world, surface, road, columnClearance(i).height(), false)
                        : AboveColumnClearer.checkAboveColumn(world, surface, road, cfg.roadClearHeight(), true);
                if (!check.ready()) {
                    if (fieldBore) return refuseBore(check.reason(), check.position());
                    logSkippedStation(road, segmentIndex, check.reason(), check.position(), 0);
                    if (refusalOut != null) refusalOut.put(segmentIndex, check.reason());
                    return false;
                }
            }
            var preparation = fieldBore
                    ? RoadConstructionSafety.prepareRoadGrade(world, road, seg.middlePos(), seg.positions(),
                            profile, foundation, currentChunk, true)
                    : RoadConstructionSafety.prepareRoadGrade(world, road, seg.middlePos(), seg.positions(),
                            profile, foundation, currentChunk, originalHeight);
            if (preparation.ready()) {
                if (fieldBore) {
                    // 生成器可能拒绝某次写入。实底到铺面之间每格都要读回，缺撑交回重试。
                    for (int i = 0; i < seg.positions().size(); i++) {
                        var column = seg.positions().get(i);
                        if (!ConstructionChunkBounds.contains(currentChunk, column)) continue;
                        for (int y = foundation[i]; y < profile[i] - 1; y++) {
                            if (!ConstructionGround.isGround(world.getBlockState(column.atY(y)))) return false;
                        }
                    }
                }
                return true;
            }
            if (fieldBore) return refuseBore(preparation.reason(), preparation.position());
            if ("fill-too-deep".equals(preparation.reason()) || "fill-too-deep-center".equals(preparation.reason())) {
                // 实际地形可能晚于精采开出短沟。整站预检未写块，此时才能换用同高短跨。
                if (canSpanDryNotch()) {
                    dryCrossing = true;
                    return true;
                }
                if ("fill-too-deep".equals(preparation.reason()) && prepareDryShoulders()) return true;
                LOGGER.warn("【地形施工深度不安全，拒绝该缺口】 RoadWeaver rejected terrain construction gap road={} segment={} pos={} depth={}",
                        road != null && road.hasOwnerPair()
                                ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown",
                        segmentIndex, preparation.position(), preparation.depth());
            }
            logSkippedStation(road, segmentIndex, preparation.reason(), preparation.position(), preparation.depth());
            if (refusalOut != null) refusalOut.put(segmentIndex, preparation.reason());
            return false;
        }

        /** 既有铺面和一格浮岩都不能自证有承托。沿真实列查到实底，填方上限仍由整幅预检判定。 */
        private boolean checkBoreColumn(BlockPos surface, int[] foundation, int index) {
            BlockPos cap = surface.above(clearance.height());
            if (world.getBlockState(cap).getBlock() instanceof FallingBlock) {
                // 相邻普通站与洞身共用的浅侧列可保留原路净空及实顶。真正的深挖列不缩减洞高。
                BlockPos roof = surface.above(cfg.roadClearHeight());
                var state = world.getBlockState(roof);
                if (surface.equals(segment.middlePos().atY(surface.getY()))
                        || foundation[index] - surface.getY() > RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH
                        || cfg.roadClearHeight() < 3 || cfg.roadClearHeight() >= clearance.height()
                        || !state.isCollisionShapeFullBlock(world, roof) || state.getBlock() instanceof FallingBlock)
                    return refuseBore("unsafe-field-bore:falling-cap", cap);
                if (shelteredShoulders == null) shelteredShoulders = new BitSet(positions.size());
                shelteredShoulders.set(index);
            }
            if (RoadConstructionSafety.isProtectedPreparedBlock(world, surface, road))
                return refuseBore("protected-column:surface", surface);
            int height = columnClearance(index).height();
            for (int dy = 0; dy < height; dy++) {
                var volume = surface.above(dy);
                if (wallProtection.test(volume)) return refuseBore("protected-column:great-wall", volume);
                if (WorldgenAvoidance.isVerifiedPreparedStructureBlock(world, volume, road))
                    return refuseBore("protected-tunnel-volume", volume);
            }
            for (int depth = 1; depth <= RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH + 1; depth++) {
                BlockPos below = surface.below(depth);
                var state = world.getBlockState(below);
                if (!state.getFluidState().isEmpty()) return refuseBore("unsafe-field-bore:fluid-in-support", below);
                if (wallProtection.test(below)) return refuseBore("protected-column:great-wall", below);
                if (RoadConstructionSafety.isProtectedPreparedBlock(world, below, road)
                        || WorldgenAvoidance.isVerifiedPreparedStructureBlock(world, below, road)) {
                    return refuseBore(depth == 1 ? "protected-column:roadbed" : "protected-fill-volume", below);
                }
                if (depth >= 2 && ConstructionGround.isGround(state)) {
                    foundation[index] = depth == 2 && ConstructionGround.isGround(world.getBlockState(surface.below()))
                            ? surface.getY() : below.getY() + 1;
                    return true;
                }
                if (!ConstructionGround.isGround(state) && !ConstructionGround.replaceableBoreFill(state))
                    return refuseBore("unsafe-field-bore:obstructed-support", below);
            }
            return refuseBore("unsafe-field-bore:missing-support",
                    surface.below(RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH + 1));
        }

        private AboveColumnClearer.PavingClearance columnClearance(int index) {
            if (shelteredShoulders == null || !shelteredShoulders.get(index)) return clearance;
            return new AboveColumnClearer.PavingClearance(cfg, road, cfg.roadClearHeight(), false, true);
        }

        /** 施工缺口保存稳定原因，日志保留否决列和责任块，避免把邻块的路肩误当作中心已铺。 */
        private boolean refuseBore(String reason, BlockPos pos) {
            if (refusalOut != null) refusalOut.put(segmentIndex, reason);
            LOGGER.warn("【现场干洞预检拒建】 [ROAD-FIELD-BORE-REJECTED] station={} center={} chunk={} reason={} pos={} block={}",
                    segmentIndex, segment.middlePos(), currentChunk, reason, pos, pos == null ? null : world.getBlockState(pos));
            return false;
        }

        /** 干沟仅复用相邻涵洞、短跨的端面。桥梁、借道、洞身及保护站不能充当岸。 */
        private boolean canSpanDryNotch() {
            if (spans == null || unsafeShoulders != null || spans.unmatchedCount() != 0
                    || targetY == null || targetY.length != centers.size() || spans.size() != centers.size()
                    || segmentIndex <= 0 || segmentIndex + 1 >= centers.size()) return false;
            boolean joinsDeck = spans.directCrossingAt(segmentIndex - 1) || spans.directCrossingAt(segmentIndex + 1);
            if (spans.fixedGradeAt(segmentIndex) && (!joinsDeck || reserved(segmentIndex))) return false;
            int depth = 0;
            for (int i = 0; i < positions.size(); i++) {
                if (grade.terrain()[i] > heights[i] && !(joinsDeck && sharedDeckSlab(i))) return false;
                depth = Math.max(depth, heights[i] - grade.terrain()[i]);
            }
            if (depth < cfg.planning().dryDepressionBridgeDepth()) return false;
            int width = cfg.planning().shortCrossingMaxWidthBlocks();
            int left = dryBank(-1, joinsDeck ? 1 : width, joinsDeck);
            if (left < 0) return false;
            int right = dryBank(1, joinsDeck ? 1 : width - (segmentIndex - left - 1), joinsDeck);
            int limit = RoadPlanConsistencyService.dryNotchDepthLimit(centers, targetY, left, right, width);
            if (depth > limit) return false;
            // 两侧找岸时已逐站核实区块可读，复查中间每站，避免只靠当前断面判断整条沟。
            for (int i = left + 1; i < right; i++) {
                if (!RoadConstructionSafety.hasDryFloorBelowDeck(world, centers.get(i).atY(targetY[i]), limit)) return false;
            }
            for (int i = 0; i < positions.size(); i++) {
                BlockPos surface = positions.get(i).atY(heights[i]);
                if (wallProtection.test(surface) || wallProtection.test(surface.below()) || wallProtection.test(surface.below(2))
                        || !RoadConstructionSafety.canLayDryDeck(world, road, surface, Math.min(heights[i], grade.terrain()[i]))
                        || materials.at(world, surface).base().isEmpty()) return false;
            }
            return true;
        }

        private boolean sharedDeckSlab(int i) {
            var surface = positions.get(i).atY(heights[i]);
            if (grade.terrain()[i] != heights[i] + 1 || !(world.getBlockState(surface).getBlock() instanceof SlabBlock))
                return false;
            for (int station : SharedPavementStations.at(road, surface)) {
                if (Math.abs(station - segmentIndex) == 1 && spans.directCrossingAt(station)
                        && targetY[station] == heights[i]) return true;
            }
            return false;
        }

        private boolean reserved(int station) {
            return spans.protectedGapAt(station) || spans.tunnelAt(station)
                    || spans.networkReuseAt(station) || spans.junctionAt(station);
        }

        /** 横坡一侧需要明挖时，只有临沟的短肩采用双层铺面，其余列仍须通过整坡预检。 */
        private boolean prepareDryShoulders() {
            if (spans == null || unsafeShoulders != null || spans.unmatchedCount() != 0
                    || spans.fixedGradeAt(segmentIndex) || targetY == null || targetY.length != centers.size()
                    || spans.size() != centers.size()) return false;
            var center = segment.middlePos();
            int middle = RoadConstructionSafety.nearestColumnIndex(positions, center);
            if (middle < 0 || !positions.get(middle).atY(center.getY()).equals(center)
                    || heights[middle] - grade.terrain()[middle] > RoadConstructionSafety.crossSectionFillLimit(0, 0)
                    || wallProtection.test(center.atY(heights[middle]))) return false;
            int width = cfg.planning().shortCrossingMaxWidthBlocks();
            int depthLimit = RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH;
            // 中心路堤会按普通填方逐层落地。路肩最多悬出两格，沿线不需要再跨过整段路堤找岸。
            if (heights[middle] - grade.terrain()[middle] <= RoadConstructionSafety.MAX_FILL_DEPTH) {
                int left = dryBank(-1, width, false);
                if (left < 0) return false;
                int right = dryBank(1, width - (segmentIndex - left - 1), false);
                depthLimit = Math.min(depthLimit,
                        RoadPlanConsistencyService.dryNotchDepthLimit(centers, targetY, left, right, width));
            }
            int sideLimit = RoadConstructionSafety.crossSectionFillLimit(0, 0);
            var deck = new BitSet(positions.size());
            var ordinary = new ArrayList<BlockPos>();
            int[] profile = new int[positions.size()];
            int[] terrain = new int[positions.size()];
            for (int i = 0; i < positions.size(); i++) {
                var pos = positions.get(i);
                int depth = heights[i] - grade.terrain()[i];
                if (depth <= sideLimit) {
                    profile[ordinary.size()] = heights[i];
                    terrain[ordinary.size()] = grade.terrain()[i];
                    ordinary.add(pos);
                    continue;
                }
                var surface = pos.atY(heights[i]);
                if (depth < cfg.planning().dryDepressionBridgeDepth() || depth > depthLimit
                        || Math.abs(pos.getX() - center.getX()) + Math.abs(pos.getZ() - center.getZ()) > 2
                        || heights[i] != heights[middle] || wallProtection.test(surface)
                        || wallProtection.test(surface.below()) || wallProtection.test(surface.below(2))
                        || !RoadConstructionSafety.canLayDryDeck(world, road, surface, grade.terrain()[i])
                        || materials.at(world, surface).base().isEmpty()) return false;
                deck.set(i);
            }
            if (deck.isEmpty() || deck.cardinality() > 2) return false;
            var result = RoadConstructionSafety.prepareRoadGrade(world, road, center, ordinary,
                    java.util.Arrays.copyOf(profile, ordinary.size()), java.util.Arrays.copyOf(terrain, ordinary.size()),
                    currentChunk, originalHeight);
            if (!result.ready()) return false;
            dryShoulders = deck;
            return true;
        }

        /** 铺面和单层承托不能自证为岸，继续检查承托下方是否仍有实地。 */
        private int dryBank(int direction, int limit, boolean joinsDeck) {
            int previous = segmentIndex;
            for (int step = 1; step <= limit; step++) {
                int index = previous + direction;
                if (index < 0 || index >= centers.size() || (joinsDeck ? reserved(index) : spans.fixedGradeAt(index))
                        || Math.abs(targetY[index] - targetY[previous]) > 1) return -1;
                var bank = centers.get(index).atY(targetY[index]);
                var prior = centers.get(previous);
                if (Math.abs(bank.getX() - prior.getX()) > 1 || Math.abs(bank.getZ() - prior.getZ()) > 1
                        || wallProtection.test(bank)) return -1;
                ConstructionChunkBounds.requireAvailable(world, currentChunk, bank, segmentIndex);
                if (RoadConstructionSafety.isProtectedPreparedBlock(world, bank, road)
                        || RoadConstructionSafety.isProtectedPreparedBlock(world, bank.below(), road)
                        || !world.getFluidState(bank).isEmpty() || !world.getFluidState(bank.below()).isEmpty()) return -1;
                if (joinsDeck && spans.directCrossingAt(index)) return index;
                if (ConstructionGround.isGround(world.getBlockState(bank.below(2)))
                        && ConstructionGround.isGround(world.getBlockState(bank.below(3)))) return index;
                previous = index;
            }
            return -1;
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
            // 原村道高一格时直接沿用现成铺面。低侧在本列原有净空内铺半砖，不跨块写入邻站。
            BlockState villageStep = null;
            if (spans != null && road.hasOwnerPair() && !spans.fixedGradeAt(segmentIndex)
                    && !grade.preserveTunnelGrade() && !grade.preserveCrossingGrade()
                    && !fieldBore && !dryCrossing && !tunnelPavement && !pavement.baseSlab()) {
                if (columnAction == SegmentPaver.ColumnAction.PAVE_SURFACE_ONLY && raisedVillagePath(pos)) {
                    SurfacePlacementUtil.protectPavement(world, pos.above(), clearance.height());
                    return true;
                }
                if (columnAction == SegmentPaver.ColumnAction.PAVE_NORMAL && !pavement.upperSlab()
                        && slabs != null && !slabs.isEmpty() && nextToRaisedPath(pos)) {
                    for (var slab : slabs) {
                        if (slab.getBlock() instanceof SlabBlock && slab.getFluidState().isEmpty()) {
                            villageStep = slab;
                            break;
                        }
                    }
                }
            }
            if (tunnelPavement && halfStepPaving && !pavement.baseSlab()
                    && SegmentPaver.sharesTunnelSurface(road, spans, centers, targetY,
                            segmentIndex, widthBlock, y - 1)) {
                pavement = new SegmentPaver.PavementShape(true, pavement.upperSlab());
            }
            if (!baseMats.isEmpty()) {
                boolean deck = dryCrossing || dryShoulders != null && dryShoulders.get(i);
                if (deck) {
                    // 先落承托，砂砾等会下坠的铺面才有落脚处。承托只占普通路已预检的下层格。
                    BlockPos beam = pos.below(2);
                    if (world.getBlockState(beam).canBeReplaced()) {
                        BlockState support = baseMats.getFirst();
                        if (support.getBlock() instanceof FallingBlock || !support.isCollisionShapeFullBlock(world, beam)) {
                            support = Blocks.STONE.defaultBlockState();
                        }
                        if (!world.setBlock(beam, support, 3)) return false;
                    }
                }
                var column = columnClearance(i);
                if (!paveBase(pos, columnAction, material, pavement, column)) return false;
                if (!deck) supportLip(pos, columnAction, baseMats);
                // 洞壳和跨越另有收尾工序。普通道路按实际落块验收，写入失败交回重试。
                if (!grade.preserveTunnelGrade() && !directCrossing) {
                    for (int dy = 0; dy < column.height(); dy++) {
                        if (!world.getBlockState(pos.above(dy)).isAir()) return false;
                    }
                }
            }

            // 匹配的既有路基保留原位，半砖仍按定稿的同一零点放置。
            if (!baseMats.isEmpty() && slabs != null && !slabs.isEmpty()) {
                // 隧道保留逐列整数断面，只在低站自己的高度加半砖。
                if ((pavement.upperSlab() || villageStep != null)
                        && !wallProtection.test(pos) && (!tunnelPavement || world.isEmptyBlock(pos))) {
                    BlockState slabState = villageStep != null ? villageStep : slabs.get(random.nextInt(slabs.size()));
                    if (slabState.getBlock() instanceof SlabBlock) {
                        slabState = slabState.setValue(SlabBlock.TYPE, SlabType.BOTTOM);
                    }
                    if (!world.setBlock(pos, slabState, 3) && !world.getBlockState(pos).equals(slabState)) return false;
                }
            }
            if (!baseMats.isEmpty() && !grade.preserveTunnelGrade() && !directCrossing) {
                SurfacePlacementUtil.protectPavement(world, pos, columnClearance(i).height());
            }
            return true;
        }

        /** 邻列已经由流体预检确认可读。两条路共用村口时均看原村道，重合的本路站须在同层。 */
        private boolean nextToRaisedPath(BlockPos pos) {
            if (targetY == null || targetY.length != spans.size()) return false;
            for (var side : Direction.Plane.HORIZONTAL) {
                var neighbor = pos.relative(side);
                if (!raisedVillagePath(neighbor)) continue;
                var stations = SharedPavementStations.at(road, neighbor);
                if (stations.isEmpty()) return true;
                for (int station : stations) {
                    if (targetY[station] == pos.getY() && !spans.fixedGradeAt(station)) return true;
                }
            }
            return false;
        }

        /** 先核对原村道、土基和实际通行高度。保留高侧全部方块，低草可穿行，屋檐或积水不能当净空。 */
        private boolean raisedVillagePath(BlockPos floor) {
            if (!SegmentPaver.isVillageSurface(world.getBlockState(floor))) return false;
            var base = floor.below();
            var soil = world.getBlockState(base);
            if (!isVillageSoil(soil) || soil.hasBlockEntity()
                    || !soil.getFluidState().isEmpty() || !soil.isCollisionShapeFullBlock(world, base)
                    || wallProtection.test(base) || wallProtection.test(floor)
                    || RoadConstructionSafety.isProtectedPreparedBlock(world, floor, road)
                    || !VillagePathConnector.hasVillageFoundation(world.getLevel(), road, base)) return false;
            for (int dy = 1; dy <= Math.max(2, clearance.height()); dy++) {
                var above = floor.above(dy);
                var state = world.getBlockState(above);
                if (wallProtection.test(above) || RoadConstructionSafety.isProtectedPreparedLocation(world, above, road)
                        || state.hasBlockEntity() || !state.getFluidState().isEmpty()
                        || !state.isAir() && (!(state.getBlock() instanceof BushBlock)
                        || !state.getCollisionShape(world, above).isEmpty())) return false;
            }
            return true;
        }

        private static boolean isVillageSoil(BlockState state) {
            return state.is(Blocks.DIRT) || state.is(Blocks.COARSE_DIRT) || state.is(BlockTags.DIRT);
        }

        /** 既有保护铺面只核对并清理，普通列按原顺序选材与落块。 */
        private boolean paveBase(BlockPos pos, SegmentPaver.ColumnAction columnAction,
                PavingMaterials.Selection material, SegmentPaver.PavementShape pavement,
                AboveColumnClearer.PavingClearance column) {
            var baseMats = material.base();
            var slabs = material.slabs();
            if (columnAction == SegmentPaver.ColumnAction.PAVE_SURFACE_ONLY) {
                // 既有路基必须已经是定稿铺面，另铺整砖会抬高一格，不匹配时只留缺口。
                var existing = world.getBlockState(pos.below());
                // 高侧未通过接坡检查时，即使下方砂土可平接，也不能清掉上层原路和屋檐。
                if (!SegmentPaver.protectedRoadbedFits(existing, baseMats, slabs, pavement.baseSlab())
                        || isVillageSoil(existing) && SegmentPaver.isVillageSurface(world.getBlockState(pos))) {
                    if (refusalOut != null) refusalOut.putIfAbsent(segmentIndex, "protected-column:roadbed");
                    LOGGER.info("【受保护路基与定稿铺面不符，保留缺口】 [ROAD-PROTECTED-COLUMN] road={} segment={} pos={} block={} above={} baseSlab={}",
                            road != null && road.hasOwnerPair()
                                    ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown", segmentIndex, pos.below(),
                            existing, world.getBlockState(pos), pavement.baseSlab());
                    return false;
                }
                column.clear(world, pos, false);
                noteClear(tunnelScope, column.tunnelBody());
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
                SurfacePlacementUtil.placeOnSurface(world, pos, pavingMats, random, column);
                if (!pavingMats.contains(world.getBlockState(pos.below()))) return false;
                noteClear(tunnelScope, column.tunnelBody());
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
