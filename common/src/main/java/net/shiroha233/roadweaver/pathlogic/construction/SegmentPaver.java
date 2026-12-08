/* 文件职责：铺设道路段的基础路面。 */
package net.shiroha233.roadweaver.pathlogic.construction;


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
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

/**
 * 路面铺设器
 */
public final class SegmentPaver {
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

    /** 拒建原因按站交回区块事务，供缺口结算与后续补建使用。 */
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

    /** 明挖洞口采用开放净空清理，覆土洞身按计划高度保留洞顶。 */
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
        return new SegmentPavingWork(world, road, centers, targetY, cfg, random,
                new PavingMaterials(roadType, materials, slabMaterials), wallProtection, currentChunk, refusalOut)
                .pave(seg, segmentIndex, grade, openCutStation, tunnelPavement);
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
                ? PavingMaterials.forBiome(world, position,
                        world.getBiome(position).unwrapKey().map(key -> key.location()).orElse(null))
                : new PavingMaterials.Selection(road.materials(), road.slabMaterials());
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

    record PavementShape(boolean baseSlab, boolean upperSlab) {}

    static PavementShape pavementShape(int halfY, int y, boolean slabTransition) {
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

    static boolean isHalfStepColumn(RoadData road, ConstructionSpanMasks.Masks spans,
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

    /** 保留隧道断面且当前站属于覆土核心时，使用洞身净空规则。 */
    public static boolean tunnelBodyStation(boolean preserveTunnelGrade, boolean openCutStation) {
        return preserveTunnelGrade && !openCutStation;
    }

    private static int neighborSurfaceY(int[] targetY, int index, int fallback) {
        if (targetY == null || index < 0 || index >= targetY.length) {
            return fallback;
        }
        // 落块沿用定稿标高，邻站也使用同一口径才不会漏掉半格接坡。
        return targetY[index];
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
