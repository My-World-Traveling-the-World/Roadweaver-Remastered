/* 文件职责：铺设道路段的基础路面。 */
package net.shiroha233.roadweaver.pathlogic.construction;

// 日志保留原诊断标记与字段以兼容分析工具；中文主说明使用编译期常量，避免热路径翻译开销。

import static net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance.*;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.PresetService;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.decoration.system.SurfacePlacementUtil;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelClearLedger;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.core.Road;

/**
 * 路面铺设器
 */
public final class SegmentPaver {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final AtomicLong UNSUPPORTED_STATIONS = new AtomicLong();
    /** 路肩支撑数量仅作诊断，路肩当前有意关闭，不能因计数为零自动启用。 */
    private static final AtomicLong SHOULDER_SUPPORTS = new AtomicLong();
    /**
     * 0.9.033：保留与定稿铺面完全匹配的受保护路基列数（O-14「单列保护漏单格洞」的取证计数）。
     *
     * <p>2026-11-13：读它的 getter {@code pavedOverProtectedRoadbed()} 全仓无人调用，已删。
     * 计数器本身保留 —— 它还在给日志做节流（{@code paved <= 8 || paved % 64 == 0}）。</p>
     */
    private static final AtomicLong PAVED_OVER_PROTECTED_ROADBED = new AtomicLong();
    private SegmentPaver() {}

    /** 一列路的三种处置；抽成纯枚举是为了让优先级能被单测钉住。 */
    public enum ColumnAction {
        /** 路面格本身受保护：必须跳过，跳过的是受保护方块自己那一格。 */
        SKIP,
        /** 只有路基受保护：先核对既有铺面材质与形状，匹配才保留并处理原定净空。 */
        PAVE_SURFACE_ONLY,
        /** 都不受保护：走原来的 placeOnSurface 全流程。 */
        PAVE_NORMAL
    }

    /**
     * 路面格和底层分开判定。底层受保护时，后续必须核对其材质与真实形状，
     * 符合定稿才保留，否则记录缺口并继续施工其它安全列。
     *
     * <p>优先级必须是「路面格 > 路基」：两者都受保护时跳过（不能动受保护方块本身）；
     * 只有路基受保护时进入既有铺面核验，该路径不许走 {@code placeOnSurface}，因为
     * {@code RoadBlockPlacer.placeRoadBlock} 会**无条件** {@code setBlock(pos.below(), chosen)}，
     * 正好会把受保护的那一格覆盖掉。</p>
     */
    static ColumnAction classifyProtectedColumn(boolean surfaceProtected, boolean roadbedProtected) {
        if (surfaceProtected) return ColumnAction.SKIP;
        if (roadbedProtected) return ColumnAction.PAVE_SURFACE_ONLY;
        return ColumnAction.PAVE_NORMAL;
    }

    public static SegmentGrade planGrade(WorldGenLevel world,
            RoadSegmentPlacement seg,
            int segmentIndex,
            List<BlockPos> centers,
            int[] targetY,
            boolean preserveTunnelGrade) {
        return planGrade(world, seg, segmentIndex, centers, targetY, preserveTunnelGrade, false);
    }

    public static SegmentGrade planGrade(WorldGenLevel world,
            RoadSegmentPlacement seg,
            int segmentIndex,
            List<BlockPos> centers,
            int[] targetY,
            boolean preserveTunnelGrade,
            boolean preserveCrossingGrade) {
        return planGrade(world, seg, segmentIndex, centers, targetY, preserveTunnelGrade, preserveCrossingGrade, null);
    }

    public static SegmentGrade planGrade(WorldGenLevel world, RoadSegmentPlacement seg, int segmentIndex,
            List<BlockPos> centers, int[] targetY, boolean preserveTunnelGrade, boolean preserveCrossingGrade,
            ChunkPos currentChunk) {
        List<BlockPos> positions = seg.positions();
        if (positions.isEmpty()) return SegmentGrade.empty();
        int[] heights = preserveTunnelGrade
                ? RoadHeightInterpolator.batchInterpolate(positions, segmentIndex, centers, targetY)
                : RoadHeightInterpolator.stationPavingHeights(positions, segmentIndex, centers, targetY);
        // 普通路共列从同一站取高程，隧道保留原定稿断面的整数插值。
        // 普通路幅的实际脚下地面由定稿坡面定位。洞内仍保留原覆土采样口径。
        boolean localPavement = positions.stream().anyMatch(pos -> ConstructionChunkBounds.contains(currentChunk, pos));
        if (localPavement) for (var position : positions) {
            ConstructionChunkBounds.requireAvailable(world, currentChunk, position, segmentIndex);
        }
        int[] terrain = !localPavement ? heights.clone() : preserveTunnelGrade
                ? RoadConstructionSafety.sampleTerrain(world, positions)
                : RoadConstructionSafety.sampleRoadbed(world, positions, heights);
        int surfaceY = RoadConstructionSafety.representativeHeight(heights);
        int beforeY = neighborSurfaceY(targetY, segmentIndex - 1, surfaceY);
        int afterY = neighborSurfaceY(targetY, segmentIndex + 1, surfaceY);
        // 桥头旱岸也需要半格接坡；跨越本体由落块阶段按跨度排除。
        boolean slabTransition = !preserveTunnelGrade && isHalfStepStation(beforeY, surfaceY, afterY);
        return new SegmentGrade(heights, terrain, preserveTunnelGrade, preserveCrossingGrade, slabTransition);
    }

    public static boolean paveSegment(WorldGenLevel world,
            RoadData road,
            RoadSegmentPlacement seg,
            int segmentIndex,
            List<BlockPos> centers,
            int[] targetY,
            SegmentGrade grade,
            int roadType,
            List<BlockState> materials,
            List<BlockState> slabMaterials,
            RandomSource random,
            ModConfig cfg) {
        return paveSegment(world, road, seg, segmentIndex, centers, targetY, grade, roadType,
                materials, slabMaterials, random, cfg, null);
    }

    /**
     * T-24: 带施工拒绝收集器的变体。refusalOut(可为 null)在站点被
     * fill-too-deep / protected-* 终态性原因拒绝时记录 segmentIndex -> reason,
     * 供 PathFeature 把连续失败站落为施工期 PROTECTED_GAP 并原位替换道路,
     * 使该 chunk 按完成处理而不再进入 1-5 秒重试循环。
     */
    public static boolean paveSegment(WorldGenLevel world,
            RoadData road,
            RoadSegmentPlacement seg,
            int segmentIndex,
            List<BlockPos> centers,
            int[] targetY,
            SegmentGrade grade,
            int roadType,
            List<BlockState> materials,
            List<BlockState> slabMaterials,
            RandomSource random,
            ModConfig cfg,
            Map<Integer, String> refusalOut) {
        return paveSegment(world, road, seg, segmentIndex, centers, targetY, grade, roadType,
                materials, slabMaterials, random, cfg, refusalOut, false);
    }

    /**
     * 0.9.065：{@code openCutStation = true} 表示这一站被 {@link RoadTunnelBuilder} 判成
     * <b>洞口明挖段</b>（span 两端 Mouth / 端点洞口 / 头顶没岩石的那几站）。处置分两档：
     * <ul>
     *   <li>洞身站（隧道站且不是明挖段）：{@link AboveColumnClearer#clearTunnelBoreHeadroom}
     *       只清洞身净空，绝不越过洞顶向上清；</li>
     *   <li>洞口明挖站 / 普通路段：仍走 7 参 {@code clearAboveColumn}（含凸起削平），
     *       行为与 0.9.064 逐格一致。</li>
     * </ul>
     */
    public static boolean paveSegment(WorldGenLevel world,
            RoadData road,
            RoadSegmentPlacement seg,
            int segmentIndex,
            List<BlockPos> centers,
            int[] targetY,
            SegmentGrade grade,
            int roadType,
            List<BlockState> materials,
            List<BlockState> slabMaterials,
            RandomSource random,
            ModConfig cfg,
            Map<Integer, String> refusalOut,
            boolean openCutStation) {
        return paveSegment(world, road, seg, segmentIndex, centers, targetY, grade, roadType,
                materials, slabMaterials, random, cfg, refusalOut, openCutStation,
                openCutStation, SegmentPaver::isWallOwned);
    }

    /** 只替换跨模组列查询边界，离线测试仍执行真实铺设循环和写块分支。 */
    static boolean paveSegment(WorldGenLevel world, RoadData road, RoadSegmentPlacement seg,
            int segmentIndex, List<BlockPos> centers, int[] targetY, SegmentGrade grade, int roadType,
            List<BlockState> materials, List<BlockState> slabMaterials, RandomSource random,
            ModConfig cfg, Map<Integer, String> refusalOut, boolean openCutStation,
            java.util.function.Predicate<BlockPos> wallProtection) {
        return paveSegment(world, road, seg, segmentIndex, centers, targetY, grade, roadType,
                materials, slabMaterials, random, cfg, refusalOut, openCutStation, openCutStation, wallProtection);
    }

    static boolean paveSegment(WorldGenLevel world, RoadData road, RoadSegmentPlacement seg,
            int segmentIndex, List<BlockPos> centers, int[] targetY, SegmentGrade grade, int roadType,
            List<BlockState> materials, List<BlockState> slabMaterials, RandomSource random,
            ModConfig cfg, Map<Integer, String> refusalOut, boolean openCutStation, boolean tunnelPavement) {
        return paveSegment(world, road, seg, segmentIndex, centers, targetY, grade, roadType,
                materials, slabMaterials, random, cfg, refusalOut, openCutStation, tunnelPavement, SegmentPaver::isWallOwned);
    }

    private static boolean paveSegment(WorldGenLevel world, RoadData road, RoadSegmentPlacement seg,
            int segmentIndex, List<BlockPos> centers, int[] targetY, SegmentGrade grade, int roadType,
            List<BlockState> materials, List<BlockState> slabMaterials, RandomSource random,
            ModConfig cfg, Map<Integer, String> refusalOut, boolean openCutStation, boolean tunnelPavement,
            java.util.function.Predicate<BlockPos> wallProtection) {
        return paveSegment(world, road, seg, segmentIndex, centers, targetY, grade, roadType, materials,
                slabMaterials, random, cfg, refusalOut, openCutStation, tunnelPavement, wallProtection, null);
    }

    public static boolean paveSegment(WorldGenLevel world, RoadData road, RoadSegmentPlacement seg,
            int segmentIndex, List<BlockPos> centers, int[] targetY, SegmentGrade grade, int roadType,
            List<BlockState> materials, List<BlockState> slabMaterials, RandomSource random,
            ModConfig cfg, Map<Integer, String> refusalOut, boolean openCutStation, boolean tunnelPavement,
            ChunkPos currentChunk) {
        return paveSegment(world, road, seg, segmentIndex, centers, targetY, grade, roadType, materials,
                slabMaterials, random, cfg, refusalOut, openCutStation, tunnelPavement, SegmentPaver::isWallOwned, currentChunk);
    }

    private static boolean paveSegment(WorldGenLevel world, RoadData road, RoadSegmentPlacement seg,
            int segmentIndex, List<BlockPos> centers, int[] targetY, SegmentGrade grade, int roadType,
            List<BlockState> materials, List<BlockState> slabMaterials, RandomSource random,
            ModConfig cfg, Map<Integer, String> refusalOut, boolean openCutStation, boolean tunnelPavement,
            java.util.function.Predicate<BlockPos> wallProtection, ChunkPos currentChunk) {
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
                && (roadType == 1 || slabMaterials != null && !slabMaterials.isEmpty());
        if (diagonal != null && !grade.preserveTunnelGrade()) {
            // 普通填挖用逐列高度，终验据同一算法检查新体积。隧道沿用原整数断面。
            for (int i = 0; i < heights.length; i++) {
                if (diagonal[i] != DiagonalPavement.UNCHANGED) heights[i] = DiagonalPavement.pavingHeight(diagonal[i]);
            }
        }
        // 即使线路定稿时区块尚未生成，也不能在出现岩浆后落下铺面并把切片记成竣工。
        int fluidCheckHeight = grade.preserveTunnelGrade() ? cfg.tunnelClearHeight() : cfg.roadClearHeight();
        for (int i = 0; i < positions.size(); i++) {
            BlockPos surface = positions.get(i).atY(heights[i]);
            if (wallProtection.test(surface)) continue;
            BlockPos fluid = RoadFluidClearance.firstHazard(world, surface, fluidCheckHeight);
            if (fluid != null) {
                logSkippedStation(road, segmentIndex, RoadFluidClearance.REFUSAL, fluid, 0);
                if (refusalOut != null) refusalOut.put(segmentIndex, RoadFluidClearance.REFUSAL);
                return false;
            }
            if (!grade.preserveTunnelGrade()) {
                var water = RoadFluidClearance.firstSurfaceWater(world, surface, fluidCheckHeight);
                if (water != null) {
                    logSkippedStation(road, segmentIndex, RoadFluidClearance.WATER_REFUSAL, water, 0);
                    if (refusalOut != null) refusalOut.put(segmentIndex, RoadFluidClearance.WATER_REFUSAL);
                    return false;
                }
            }
        }
        // 0.9.065：洞身段禁止向上清空（岩体就是顶）；洞口明挖段与普通路段不受影响。
        boolean tunnelBody = tunnelBodyStation(grade.preserveTunnelGrade(), openCutStation);
        int[] tunnelSpan = grade.preserveTunnelGrade()
                ? PlannedSectionBuilder.tunnelScope(road, centers, segmentIndex) : null;
        TunnelClearLedger.Scope tunnelScope = tunnelSpan == null
                ? null : new TunnelClearLedger.Scope(tunnelSpan[0], tunnelSpan[1]);
        if (tunnelBody) TunnelClearLedger.noteBodyStation(tunnelScope);
        if (!grade.preserveTunnelGrade() && !directCrossing
                && (road != null || !grade.preserveCrossingGrade())) {
            int clearHeight = cfg.roadClearHeight();
            for (int i = 0; i < positions.size(); i++) {
                BlockPos widthBlock = positions.get(i);
                BlockPos surface = new BlockPos(widthBlock.getX(), heights[i], widthBlock.getZ());
                if (isVerifiedPreparedStructureBlock(world, surface, road)
                        || isVerifiedPreparedStructureBlock(world, surface.below(), road)) {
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
                            world, road, seg.middlePos(), positions, heights, grade.terrain(), currentChunk);
            if (!preparation.ready()) {
                logSkippedStation(road, segmentIndex, preparation.reason(),
                        preparation.position(), preparation.depth());
                if (refusalOut != null) refusalOut.put(segmentIndex, preparation.reason());
                // Planning normally lowers or smooths these before the road
                // reaches worldgen. If terrain changed after planning and the
                // remaining fill is still too deep, report a real construction
                // failure so the route cannot enter the completion ledger
                // while this station is still unbuilt.
                if ("fill-too-deep".equals(preparation.reason())
                        || "fill-too-deep-center".equals(preparation.reason())) {
                    LOGGER.warn("【地形施工深度不安全，拒绝该缺口】 " + "RoadWeaver rejected terrain construction gap road={} segment={} pos={} depth={}",
                            road != null && road.hasOwnerPair()
                                    ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown",
                            segmentIndex, preparation.position(), preparation.depth());
                    return false;
                }
                return false;
            }
        }
        Map<ResourceLocation, NaturalMaterials> naturalMaterials = roadType == 1 ? new HashMap<>() : Map.of();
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

            // A route-level collision is handled by planning.  This is only a
            // last-resort block guard: do not delete a block entity, a huge
            // tree, or sanctuary material while a route is being rebuilt.
            //
            // 0.9.033（O-14）：原来把「路面格受保护」与「路面**下一格**受保护」并成一个
            // 条件、两种都 continue —— 路面下只要有一个方块实体（isProtectedState 覆盖
            // hasBlockEntity），这一列路面就被整格跳过，而左右邻列照常铺，驾驶面上留下
            // 1×1 的坑。判定与处置见 classifyProtectedColumn。
            ColumnAction columnAction = classifyProtectedColumn(
                    RoadConstructionSafety.isProtectedPreparedBlock(world, pos, road),
                    RoadConstructionSafety.isProtectedPreparedBlock(world, pos.below(), road));
            if (columnAction == ColumnAction.SKIP) {
                protectedColumnsSkipped = true;
                if (refusalOut != null) refusalOut.putIfAbsent(segmentIndex, "protected-column:surface");
                LOGGER.info("【施工列受保护，保留现场并记录未铺列】 [ROAD-PROTECTED-COLUMN] road={} segment={} pos={} block={} locationProtected={}",
                        road != null && road.hasOwnerPair()
                                ? road.ownerA2dKey() + "->" + road.ownerB2dKey() : "unknown",
                        segmentIndex, pos, world.getBlockState(pos),
                        RoadConstructionSafety.isProtectedPreparedLocation(world, pos, road));
                continue;
            }

            List<BlockState> baseMats;
            List<BlockState> slabs;
            if (roadType == 1) {
                ResourceLocation biomeId = world.getBiome(pos).unwrapKey().map(key -> key.location()).orElse(null);
                NaturalMaterials selected = naturalMaterials.computeIfAbsent(
                        biomeId, ignored -> resolveNaturalMaterials(world, pos, biomeId));
                baseMats = selected.base();
                slabs = selected.slabs();
            } else if (materials != null && !materials.isEmpty()) {
                baseMats = materials;
                slabs = slabMaterials;
            } else {
                baseMats = List.of();
                slabs = List.of();
            }

            int diagonalY = diagonal == null ? DiagonalPavement.UNCHANGED : diagonal[i];
            // 洞内整数断面保持原位，半砖可在原路基格或其上方，二者均在已验收洞体内。
            if (tunnelPavement && diagonalY != DiagonalPavement.UNCHANGED) {
                if (firstTunnelTransition < 0) firstTunnelTransition = i;
                tunnelTransitions++;
            }
            boolean slabTransition = halfStepPaving && (road == null ? grade.slabTransition()
                    : isHalfStepColumn(road, spans, centers, targetY, segmentIndex, widthBlock, y));
            var pavement = pavementShape(diagonalY, y, slabTransition);
            if (!baseMats.isEmpty()) {
                int clearHeight = grade.preserveTunnelGrade() ? cfg.tunnelClearHeight() : cfg.roadClearHeight();
                if (columnAction == ColumnAction.PAVE_SURFACE_ONLY) {
                    // 既有路基必须已经是定稿铺面。向上另铺整砖会把这一列抬高一格，
                    // 还会让规划体积和竣工台账漏掉真实凸台，因此不匹配时只留缺口。
                    if (!protectedRoadbedFits(world.getBlockState(pos.below()), baseMats, slabs, pavement.baseSlab())) {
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
                    SurfacePlacementUtil.placeOnSurface(world, pos, pavingMats, roadType, random, cfg, road, clearHeight,
                            !grade.preserveTunnelGrade(), tunnelBody);
                    noteClear(tunnelScope, tunnelBody);
                }
                // A road block with exactly one cell of air under it is a lip over nothing: the edge of the
                // road hangs, and from the side it reads as a floating slab. Support it with the road's own
                // material. Only a one-cell pocket over solid ground qualifies, so this cannot cut a slope,
                // cannot fill a river and cannot build the parallel strips that made the old shoulder
                // grading a dead end.
                BlockPos under = pos.below(2);
                if (columnAction == ColumnAction.PAVE_NORMAL && !directCrossing && !grade.preserveTunnelGrade()
                        && world.getBlockState(pos.below()).blocksMotion()
                        && world.getBlockState(under).isAir()
                        && world.getBlockState(under.below()).blocksMotion()
                        && !wallProtection.test(under)
                        && !RoadConstructionSafety.isProtectedPreparedBlock(world, under, road)) {
                    world.setBlock(under, baseMats.get(random.nextInt(baseMats.size())), 3);
                    long supports = SHOULDER_SUPPORTS.incrementAndGet();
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
        // Road shoulders are intentionally disabled. Keep the planned road
        // grade and footprint only; extending side columns caused unwanted
        // parallel fill/cut strips on steep terrain.
        // 0.9.065：一段隧道一行 —— 在它的最后一站铺完之后打 [TUNNEL-CLEAR]。
        if (tunnelScope != null && segmentIndex >= tunnelScope.spanLast()) {
            TunnelClearLedger.report(tunnelScope);
        }
        // 先建完同站其它安全列，再让区块事务持久化受影响站的缺口，不能把跳列吞成整幅竣工。
        return !protectedColumnsSkipped;
    }

    /** 只保留真实材质及半砖形状相符的既有底层，禁止用受保护实体方块冒充定稿铺面。 */
    static boolean protectedRoadbedFits(BlockState existing, List<BlockState> materials,
            List<BlockState> slabs, boolean baseSlab) {
        if (!existing.getFluidState().isEmpty()) return false;
        boolean fullBlock = net.minecraft.world.level.block.Block.isShapeFullBlock(existing.getCollisionShape(
                net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
        if (!baseSlab || slabs == null || slabs.isEmpty()) return fullBlock && materials.contains(existing);
        for (var slab : slabs) {
            if (slab.getBlock() instanceof SlabBlock) {
                if (slab.setValue(SlabBlock.TYPE, SlabType.BOTTOM).equals(existing)) return true;
            } else if (fullBlock && materials.contains(existing)) {
                return true;
            }
        }
        return false;
    }
    /** 仅列出铺装实际占用的方块格，不能把洞身净空或整个共列都当作路面保护。 */
    public enum PavementMaterial { BASE, BASE_FALLBACK, BOTTOM_SLAB, SLAB_CHOICE }

    public record PavementCell(BlockPos position, int materialY, PavementMaterial material) {
        public BlockPos materialPosition() { return position.atY(materialY); }
    }

    /** 规划只携带会影响实际形状的用材特征，不必给尚未发布的剖面填入虚构材料。 */
    public record PavementMode(boolean natural, boolean halfSteps, boolean baseFallback) {}

    public static PavementMode pavementMode(int roadType, List<BlockState> slabs) {
        boolean natural = roadType == 1;
        boolean halfSteps = natural || slabs != null && !slabs.isEmpty();
        boolean baseFallback = natural || slabs != null && slabs.stream().anyMatch(s -> !(s.getBlock() instanceof SlabBlock));
        return new PavementMode(natural, halfSteps, baseFallback);
    }

    public static PavementMode pavementMode(RoadData road) {
        return pavementMode(road.roadType(), road.slabMaterials());
    }

    public static List<PavementCell> plannedTunnelPavement(RoadData road, int station,
            List<BlockPos> centers, int[] profile, ConstructionSpanMasks.Masks spans) {
        return plannedPavement(road, station, centers, profile, spans, true);
    }

    /** 普通接入段与洞身共用真实铺面形状，观景侧壳不能占据其半格或整格落脚净空。 */
    public static List<PavementCell> plannedOrdinaryPavement(RoadData road, int station,
            List<BlockPos> centers, int[] profile, ConstructionSpanMasks.Masks spans) {
        return plannedPavement(road, station, centers, profile, spans, false);
    }

    private static List<PavementCell> plannedPavement(RoadData road, int station,
            List<BlockPos> centers, int[] profile, ConstructionSpanMasks.Masks spans, boolean tunnel) {
        if (road == null || road.roadType() != 1 && road.materials().isEmpty()) return List.of();
        return plannedPavementGeometry(road, station, centers, profile, spans, tunnel, pavementMode(road));
    }

    /** 纯形状入口不读世界或材料是否存在，正式施工入口仍先执行无材料不铺的原约定。 */
    public static List<PavementCell> plannedPavementGeometry(RoadData road, int station,
            List<BlockPos> centers, int[] profile, ConstructionSpanMasks.Masks spans,
            boolean tunnel, PavementMode mode) {
        if (road == null) return List.of();
        var segment = road.roadSegmentList().get(station);
        var columns = segment.positions();
        int[] heights = tunnel ? RoadHeightInterpolator.batchInterpolate(columns, station, centers, profile)
                : RoadConstructionVolumePlanner.ordinaryRoadHeights(centers, profile, spans, segment, station);
        var diagonal = DiagonalPavement.transition(columns, station, centers, profile, spans, tunnel, tunnel);
        boolean halfSteps = mode.halfSteps();
        var result = new ArrayList<PavementCell>(columns.size() * 2);
        for (int i = 0; i < columns.size(); i++) {
            int y = heights[i];
            int halfY = diagonal == null ? DiagonalPavement.UNCHANGED : diagonal[i];
            boolean transition = halfSteps && isHalfStepColumn(road, spans, centers, profile, station, columns.get(i), y);
            var pavement = pavementShape(halfY, y, transition);
            var surface = columns.get(i).atY(y);
            // 自然路的群系材料在现场选择，无半砖的群系仍会在原格铺整砖。
            if (!halfSteps || !pavement.baseSlab() || mode.baseFallback()) {
                result.add(new PavementCell(surface.below(), y, halfSteps && pavement.baseSlab()
                        ? PavementMaterial.BASE_FALLBACK : PavementMaterial.BASE));
            }
            if (halfSteps && pavement.baseSlab()) result.add(new PavementCell(surface.below(), y, PavementMaterial.BOTTOM_SLAB));
            if (halfSteps && pavement.upperSlab()) result.add(new PavementCell(surface, y, PavementMaterial.SLAB_CHOICE));
        }
        return result;
    }

    /** 几何命中后才核对计划用材与半砖形状，净空里的同材质石块不会因此免挖。 */
    public static boolean matchesPavementCell(WorldGenLevel world, RoadData road, PavementCell cell, BlockState state) {
        if (state.isAir() || !state.getFluidState().isEmpty()) return false;
        var position = cell.materialPosition();
        var material = road.roadType() == 1
                ? resolveNaturalMaterials(world, position,
                        world.getBiome(position).unwrapKey().map(key -> key.location()).orElse(null))
                : new NaturalMaterials(road.materials(), road.slabMaterials());
        if (cell.material() == PavementMaterial.BASE || cell.material() == PavementMaterial.BASE_FALLBACK) {
            if (cell.material() == PavementMaterial.BASE_FALLBACK && material.slabs() != null && !material.slabs().isEmpty()
                    && material.slabs().stream().allMatch(s -> s.getBlock() instanceof SlabBlock)) return false;
            return material.base().stream().anyMatch(s -> s.equals(state));
        }
        if (material.slabs() == null) return false;
        return material.slabs().stream().anyMatch(candidate -> {
            if (candidate.getBlock() instanceof SlabBlock) {
                // 封水只去掉含水状态，其余半砖属性仍须与实际选材一致。
                return candidate.setValue(SlabBlock.TYPE, SlabType.BOTTOM)
                        .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED, false).equals(state);
            }
            return cell.material() == PavementMaterial.SLAB_CHOICE && candidate.equals(state);
        });
    }

    private record PavementShape(boolean baseSlab, boolean upperSlab) {}

    private static PavementShape pavementShape(int halfY, int y, boolean slabTransition) {
        boolean half = halfY != DiagonalPavement.UNCHANGED && (halfY & 1) != 0;
        return new PavementShape(half && y == DiagonalPavement.pavingHeight(halfY),
                halfY == DiagonalPavement.UNCHANGED && slabTransition
                        || half && DiagonalPavement.pavingHeight(halfY) == y + 1);
    }

    private static int neighborPavementY(List<RoadSegmentPlacement> segments, ConstructionSpanMasks.Masks spans,
            List<BlockPos> centers, int[] targetY, int index, int surfaceY) {
        if (index < 0 || index >= segments.size() || spans.protectedGapAt(index)) return surfaceY;
        var neighbor = segments.get(index);
        if (neighbor.positions().isEmpty()) return surfaceY;
        if (spans.tunnelAt(index) || spans.directCrossingAt(index)) {
            // 洞身及跨越本体有独立标高，不取它们坡侧的普通铺装插值。
            return neighborSurfaceY(targetY, index, surfaceY);
        }
        int nearest = RoadConstructionSafety.nearestColumnIndex(neighbor.positions(), neighbor.middlePos());
        var column = neighbor.positions().get(nearest);
        return RoadHeightInterpolator.getInterpolatedYNear(
                column.getX(), column.getZ(), centers, targetY, index, 2);
    }

    private static boolean isHalfStepColumn(RoadData road, ConstructionSpanMasks.Masks spans,
            List<BlockPos> centers, int[] profile, int station, BlockPos column, int surfaceY) {
        int owner = station;
        long nearest = Long.MAX_VALUE;
        int count = profile == null ? 0 : Math.min(profile.length, centers.size());
        // 一列可被相邻站反复铺设，半砖归属取同层最近站，避免后一站清掉前一站的接坡。
        for (int index = Math.max(0, station - 2); index <= Math.min(count - 1, station + 2); index++) {
            if (profile[index] != surfaceY) continue;
            var center = centers.get(index);
            long dx = (long) center.getX() - column.getX(), dz = (long) center.getZ() - column.getZ();
            long distance = dx * dx + dz * dz;
            if (distance < nearest) {
                owner = index;
                nearest = distance;
            }
        }
        int before = neighborPavementY(road.roadSegmentList(), spans, centers, profile, owner - 1, surfaceY);
        int after = neighborPavementY(road.roadSegmentList(), spans, centers, profile, owner + 1, surfaceY);
        if (wholeStepEdge(road.roadSegmentList(), spans, owner, owner - 1)) before = surfaceY;
        if (wholeStepEdge(road.roadSegmentList(), spans, owner, owner + 1)) after = surfaceY;
        return isHalfStepStation(before, surfaceY, after);
    }

    static boolean isHalfStepStation(int beforeY, int surfaceY, int afterY) {
        // 普通路面的整砖顶面是 surfaceY，底半砖写在 surfaceY 并升高半格，要放在相邻一格的低侧。
        return (long) beforeY - surfaceY == 1 || (long) afterY - surfaceY == 1;
    }

    public static boolean wholeStepEdge(List<RoadSegmentPlacement> segments, ConstructionSpanMasks.Masks spans,
            int station, int neighbor) {
        return neighbor >= 0 && neighbor < segments.size() && segments.get(station).steepGrade()
                && segments.get(neighbor).steepGrade() && !spans.preserveGradeAt(station)
                && !spans.preserveGradeAt(neighbor) && !spans.protectedGapAt(station) && !spans.protectedGapAt(neighbor)
                && !spans.networkReuseAt(station) && !spans.networkReuseAt(neighbor);
    }

    /** 统一主路面、支撑和半砖的查询，避免额外写块分支各自漏接跨模组保护。 */
    private static boolean isWallOwned(BlockPos pos) {
        return net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.SURFACE,
                pos.getX(), pos.getY(), pos.getZ());
    }

    /**
     * 0.9.065：洞身段判定 —— 隧道站（{@code preserveTunnelGrade}）且不是洞口明挖段。
     * 抽成纯函数，让「洞身 / 明挖 / 普通」三档能被单测钉住，而不是埋在施工流程里。
     */
    public static boolean tunnelBodyStation(boolean preserveTunnelGrade, boolean openCutStation) {
        return preserveTunnelGrade && !openCutStation;
    }

    /** 0.9.065：[TUNNEL-CLEAR] 台账记一列路面（洞身列 = 跳过向上清空，明挖列 = 照常清空）。 */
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

    private static int neighborSurfaceY(int[] targetY, int index, int fallback) {
        if (targetY == null || index < 0 || index >= targetY.length) {
            return fallback;
        }
        // 落块沿用定稿标高，邻站也使用同一口径才不会漏掉半格接坡。
        return targetY[index];
    }

    private static NaturalMaterials resolveNaturalMaterials(WorldGenLevel world,
                                                             BlockPos pos,
                                                             ResourceLocation biomeId) {
        PresetService.PresetDef preset = PresetService.findNaturalPresetForBiome(biomeId);
        if (preset != null) {
            return new NaturalMaterials(
                    PresetService.toBlockStatesFromIdsAllowEmpty(preset.materials()),
                    PresetService.toBlockStatesFromIdsAllowEmpty(preset.slabMaterials()));
        }
        return new NaturalMaterials(
                net.shiroha233.roadweaver.decoration.material.BiomeRoadMaterialSelector
                        .forBiome(world, pos),
                List.of());
    }

    private record NaturalMaterials(List<BlockState> base, List<BlockState> slabs) {
    }

    public record SegmentGrade(int[] heights,
                               int[] terrain,
                               boolean preserveTunnelGrade,
                               boolean preserveCrossingGrade,
                               boolean slabTransition) {
        private static SegmentGrade empty() {
            return new SegmentGrade(new int[0], new int[0], false, false, false);
        }
    }
}
