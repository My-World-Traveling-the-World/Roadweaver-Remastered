/* 文件职责：在当前生成区域采样地形、检查施工保护并实施路基整坡，缺少邻列交回施工调度。 */

package net.shiroha233.roadweaver.pathlogic.grade;

import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;


import net.shiroha233.roadweaver.pathlogic.construction.ConstructionGround;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.compat.GreatWallRoadGuard;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.decoration.system.PlacementRules;

import java.util.List;
import java.util.Arrays;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 最终世界施工只读当前生成区域，禁止为保护或地形检查请求新块。 */
public final class RoadConstructionSafety {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    public static final int MAX_CUT_DEPTH = 5;
    /**
     * 普通路堤单站填方上限，允许短程山坡填筑；挖方另用MAX_LOCAL_CENTER_CUT_DEPTH。
     */
    public static final int MAX_LOCAL_CENTER_GRADE_DEPTH = 8;
    /** 中心和两侧铺装列共用明挖上限，避免路肩削穿山体。 */
    public static final int MAX_LOCAL_CENTER_CUT_DEPTH = RoadConstants.MAX_OPEN_CUT_DEPTH;
    public static final int MAX_OPEN_CROSS_SECTION_CUT_DEPTH = RoadConstants.MAX_OPEN_CUT_DEPTH;
    public static final int MAX_FILL_DEPTH = 2;
    /** 横坡侧列可使用独立短挖填预算，避免中心可建却整站被侧坡否决。 */
    private static final int MAX_CROSS_SECTION_FILL_DEPTH = 5;

    private RoadConstructionSafety() {
    }

    @FunctionalInterface
    public interface SurfaceWaterLookup {
        boolean hasSurfaceWater(int x, int z);
    }

    public record GradePreparation(boolean ready, String reason, BlockPos position, int depth) {
        private static GradePreparation success() {
            return new GradePreparation(true, "ready", null, 0);
        }

        private static GradePreparation failure(String reason, BlockPos position, int depth) {
            return new GradePreparation(false, reason, position, Math.max(0, depth));
        }
    }

    /** 返回实地上方可施工高度，树冠不作为路基。 */
    public static int terrainHeight(WorldGenLevel world, int x, int z) {
        int top = Math.max(
                world.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z),
                world.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z)) - 1;
        return ConstructionGround.height(world, x, z, top, world.getMinBuildHeight());
    }

    /** 岩层覆土使用海床与实地判据，不把整段水深算成石头厚度。 */
    public static int rockSurfaceHeight(WorldGenLevel world, int x, int z) {
        int minY = world.getMinBuildHeight();
        int top = Math.max(
                world.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z),
                world.getHeight(Heightmap.Types.OCEAN_FLOOR, x, z)) - 1;
        if (top < minY) return minY;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos(x, top, z);
        for (int y = top, lower = Math.max(minY, top - 128); y >= lower; y--) {
            cursor.setY(y);
            if (ConstructionGround.isGround(world.getBlockState(cursor))) return y + 1;
        }
        return Math.max(minY, top + 1);
    }

    public static int[] sampleTerrain(WorldGenLevel world, List<BlockPos> positions) {
        int[] result = new int[positions == null ? 0 : positions.size()];
        if (positions == null) return result;
        for (int i = 0; i < positions.size(); i++) {
            BlockPos pos = positions.get(i);
            result[i] = pos == null ? world.getMinBuildHeight() : terrainHeight(world, pos.getX(), pos.getZ());
        }
        return result;
    }

    /** 普通道路认定稿坡面附近的地面。高处有隔空岩层时，不把整段空隙算成挖方。 */
    public static int[] sampleRoadbed(WorldGenLevel world, List<BlockPos> positions, int[] plannedY) {
        int[] result = sampleTerrain(world, positions);
        for (int i = 0; i < result.length; i++) {
            if (positions.get(i) == null) continue;
            boolean lowHeightmap = (long) plannedY[i] - result[i] > MAX_LOCAL_CENTER_GRADE_DEPTH;
            if (!lowHeightmap && (long) result[i] - plannedY[i] <= MAX_LOCAL_CENTER_CUT_DEPTH) continue;
            BlockPos column = positions.get(i);
            int cap = plannedY[i] + MAX_LOCAL_CENTER_CUT_DEPTH;
            int bottom = Math.max(world.getMinBuildHeight(), plannedY[i] - MAX_LOCAL_CENTER_GRADE_DEPTH - 1);
            var cursor = new BlockPos.MutableBlockPos(column.getX(), cap, column.getZ());
            // 空隙里的干树叶不连接上方悬岩和下层路基。上界有实岩、流体或保护方块时仍拒绝回落。
            var atCap = world.getBlockState(cursor);
            if (!atCap.isAir() && (!atCap.getFluidState().isEmpty() || isProtectedState(atCap)
                    || !(atCap.is(BlockTags.LEAVES) || atCap.getBlock() instanceof LeavesBlock))) continue;
            for (int y = cap - 1; y >= bottom; y--) {
                cursor.setY(y);
                var state = world.getBlockState(cursor);
                if (!state.getFluidState().isEmpty()) break;
                if (ConstructionGround.isGround(state)) {
                    if (lowHeightmap) LOGGER.warn("【路基读高偏低，已按定稿附近实块复核】 [ROAD-ROADBED-HEIGHT] pos={} plannedY={} sampledY={} actualGroundY={}",
                            column.atY(plannedY[i]), plannedY[i], result[i], y + 1);
                    result[i] = y + 1;
                    break;
                }
            }
        }
        return result;
    }




    /** 沿路目标高度属于持久契约，区块不能逐段改写中心纵断面。 */
    public static void resolveRoadCrossSection(int[] profile, int[] terrain) {
        resolveRoadCrossSection(profile, terrain, -1);
    }

    /** 横断面优先取中心列目标高程，未知中心才保留中位数，避免斜向相邻站交替抬一格。 */
    public static void resolveRoadCrossSection(int[] profile, int[] terrain, int centreIndex) {
        if (profile == null || terrain == null || profile.length == 0 || profile.length != terrain.length) return;
        resolveRoadCrossSection(profile, centreIndex);
    }

    /** 同一套压平算法也供尚未读取地形的施工预检使用。 */
    public static void resolveRoadCrossSection(int[] profile, int centreIndex) {
        int planned = centreIndex >= 0 && centreIndex < profile.length
                ? profile[centreIndex]
                : representativeHeight(profile);
        Arrays.fill(profile, planned);
    }

    public static int representativeHeight(int[] values) {
        if (values == null || values.length == 0) return 0;
        int[] sorted = values.clone();
        Arrays.sort(sorted);
        int middle = sorted.length / 2;
        return (sorted.length & 1) == 0
                ? (int) Math.round((sorted[middle - 1] + sorted[middle]) / 2.0D)
                : sorted[middle];
    }

    /** 跳过既有铺面和单层承托，从其下方重新确认槽底，避免邻站先铺后掩盖过深或有水的沟槽。 */
    public static boolean hasDryFloorBelowDeck(WorldGenLevel world, BlockPos surface, int depthLimit) {
        for (int offset = 1; offset <= depthLimit + 1; offset++) {
            var state = world.getBlockState(surface.below(offset));
            if (!state.getFluidState().isEmpty()) return false;
            if (offset >= 3 && ConstructionGround.isGround(state)) return true;
        }
        return false;
    }

    /** 短跨只装铺面和下方一层承托。逐列核实实底、干槽和占用体积，不能借跨越绕过挖方或保护。 */
    public static boolean canLayDryDeck(WorldGenLevel world, RoadData road, BlockPos surface, int groundY) {
        if (groundY > surface.getY() || groundY <= world.getMinBuildHeight()
                || !ConstructionGround.isGround(world.getBlockState(surface.atY(groundY - 1)))) return false;
        for (int y = groundY; y < surface.getY(); y++) {
            var state = world.getBlockState(surface.atY(y));
            if (!state.getFluidState().isEmpty() || !state.canBeReplaced()) return false;
        }
        for (int offset = 0; offset <= 2; offset++) {
            BlockPos cell = surface.below(offset);
            if (isProtectedPreparedBlock(world, cell, road) || !world.getFluidState(cell).isEmpty()) return false;
        }
        return PlacementRules.placeAllowedCheck(world.getBlockState(surface.below()).getBlock());
    }

    /** 原始中心列决定既有5/8格侧填许可，实地逐列预检和当前块写入仍按现状执行。 */
    public static GradePreparation prepareRoadGrade(WorldGenLevel world, RoadData road,
            BlockPos center, List<BlockPos> positions, int[] profile, int[] terrain) {
        return prepareRoadGrade(world, road, center, positions, profile, terrain, null);
    }

    /** 完整横断面保留中心挖填分类，落块只交给当前区块，避免侧列换块后改变施工上限。 */
    public static GradePreparation prepareRoadGrade(WorldGenLevel world, RoadData road,
            BlockPos center, List<BlockPos> positions, int[] profile, int[] terrain, ChunkPos currentChunk) {
        return prepareRoadGrade(world, road, center, positions, profile, terrain, currentChunk, false);
    }

    /** 现场浅埋洞由铺装器逐格开孔。路基和填方仍验实地，不按山顶高度开挖。 */
    public static GradePreparation prepareRoadGrade(WorldGenLevel world, RoadData road,
            BlockPos center, List<BlockPos> positions, int[] profile, int[] terrain, ChunkPos currentChunk,
            boolean bore) {
        var context = new GradePreparationContext(world, road, center, positions, profile, terrain,
                currentChunk, currentChunk == null ? null : (x, z) ->
                        net.shiroha233.roadweaver.pathlogic.construction.OriginalConstructionTerrain
                                .heightAt(world.getLevel(), x, z));
        context.bore = bore;
        return context.prepare();
    }

    /** 原始中心列决定既有5/8格侧填许可，实地逐列预检和当前块写入仍按现状执行。 */
    public static GradePreparation prepareRoadGrade(WorldGenLevel world, RoadData road,
            BlockPos center, List<BlockPos> positions, int[] profile, int[] terrain, ChunkPos currentChunk,
            java.util.function.IntBinaryOperator originalHeight) {
        return new GradePreparationContext(world, road, center, positions, profile, terrain,
                currentChunk, originalHeight).prepare();
    }

    /** 全幅先预检，未通过时不落块；通过后只写当前区块负责的列。 */
    private static final class GradePreparationContext {
        private final WorldGenLevel world;
        private final RoadData road;
        private final BlockPos center;
        private final List<BlockPos> positions;
        private final int[] profile;
        private final int[] terrain;
        private final ChunkPos currentChunk;
        private final java.util.function.IntBinaryOperator originalHeight;
        /** 只在本次同步预检与挖填中复用空间归属，方块状态仍在每次判断时现场读取。 */
        private final it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap sanctuaries =
                new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
        private final it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap verifiedStructures =
                new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
        private final it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap protectedLocations =
                new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
        /** 水面只在落块前观察；邻列被多次引用时复用，下一站重新读取。 */
        private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap waterSurfaces =
                new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
        private int centerIndex;
        private boolean[] skipEarthwork;
        private int fillLimit;
        private boolean bore;

        private GradePreparationContext(WorldGenLevel world, RoadData road, BlockPos center,
                List<BlockPos> positions, int[] profile, int[] terrain, ChunkPos currentChunk,
                java.util.function.IntBinaryOperator originalHeight) {
            this.world = world;
            this.road = road;
            this.center = center;
            this.positions = positions;
            this.profile = profile;
            this.terrain = terrain;
            this.currentChunk = currentChunk;
            this.originalHeight = originalHeight;
        }

        private GradePreparation prepare() {
            if (!matching(positions, profile, terrain)) {
                return GradePreparation.failure("invalid-cross-section", null, 0);
            }
            centerIndex = nearestColumnIndex(positions, center);
            if (centerIndex < 0) return GradePreparation.failure("missing-center-column", center, 0);

            skipEarthwork = findWallColumns();
            GradePreparation failure = validateCenterGrade();
            if (failure != null) return failure;
            fillLimit = resolveFillLimit();
            failure = validateCrossSection();
            if (failure != null) return failure;
            applyCrossSection();
            return GradePreparation.success();
        }

        private boolean[] findWallColumns() {
            boolean[] protectedColumns = new boolean[positions.size()];
            if (!GreatWallRoadGuard.isAvailable()) return protectedColumns;
            for (int i = 0; i < positions.size(); i++) {
                BlockPos column = positions.get(i);
                if (column == null) continue;
                protectedColumns[i] = GreatWallRoadGuard.blocksFor(GreatWallRoadGuard.Ch.CUT,
                        column.getX(), profile[i], column.getZ());
            }
            return protectedColumns;
        }

        /** 只有六至八格填方依赖原始中心列。检查完整横断面，跨区块施工顺序不能改变许可。 */
        private int resolveFillLimit() {
            if (skipEarthwork[centerIndex]) return MAX_CROSS_SECTION_FILL_DEPTH;
            for (int i = 0; i < positions.size(); i++) {
                int depth = profile[i] - terrain[i];
                if (skipEarthwork[i] || depth <= MAX_CROSS_SECTION_FILL_DEPTH || depth > MAX_LOCAL_CENTER_GRADE_DEPTH) continue;
                BlockPos center = positions.get(centerIndex);
                int ground = originalHeight == null ? terrain[centerIndex]
                        : originalHeight.applyAsInt(center.getX(), center.getZ());
                int cut = ground - profile[centerIndex];
                return crossSectionFillLimit(Math.max(0, cut), Math.max(0, -cut));
            }
            return MAX_CROSS_SECTION_FILL_DEPTH;
        }

        private GradePreparation validateCenterGrade() {
            if (skipEarthwork[centerIndex]) return null;
            int centerCutDepth = terrain[centerIndex] - profile[centerIndex];
            if (!bore && centerCutDepth > MAX_LOCAL_CENTER_CUT_DEPTH) {
                BlockPos centerColumn = positions.get(centerIndex);
                return GradePreparation.failure("cut-too-deep-center",
                        new BlockPos(centerColumn.getX(), profile[centerIndex], centerColumn.getZ()), centerCutDepth);
            }
            int centerFillDepth = -centerCutDepth;
            if (centerFillDepth > MAX_LOCAL_CENTER_GRADE_DEPTH) {
                BlockPos centerColumn = positions.get(centerIndex);
                return GradePreparation.failure("fill-too-deep-center",
                        new BlockPos(centerColumn.getX(), profile[centerIndex], centerColumn.getZ()), centerFillDepth);
            }
            return null;
        }

        private GradePreparation validateCrossSection() {
            for (int i = 0; i < positions.size(); i++) {
                GradePreparation failure = validateColumn(i);
                if (failure != null) return failure;
            }
            return null;
        }

        private GradePreparation validateColumn(int index) {
            BlockPos column = positions.get(index);
            if (column == null) return GradePreparation.failure("missing-column", null, 0);
            if (skipEarthwork[index]) return bore
                    ? GradePreparation.failure("protected-column:great-wall", column.atY(profile[index]), 0) : null;
            int target = profile[index];
            int original = terrain[index];
            // 邻列水面低于开挖底部时，保留的路基仍能挡水，旱岸上方的岩层要正常清除。
            skipEarthwork[index] = waterSurface(column.getX(), column.getZ()) >= world.getMinBuildHeight() || original > target
                    && hasSurfaceWaterNearby(column.getX(), column.getZ(), (x, z) ->
                    (x != column.getX() || z != column.getZ())
                            && waterSurface(x, z) >= target);
            if (skipEarthwork[index]) return bore && original < target
                    ? GradePreparation.failure("unsafe-field-bore:wet-support", column.atY(original), target - original)
                    : null;
            BlockPos construction = new BlockPos(column.getX(), target, column.getZ());
            BlockPos roadBlock = construction.below();
            // 已确认的建筑或受保护地基保留为施工缺口，邻列继续验收。
            if (verifiedStructure(roadBlock) || verifiedStructure(construction) || protectedBlock(roadBlock)) return null;

            BlockState predictedRoadbed = world.getBlockState(roadBlock);
            if (original < target && (predictedRoadbed.isAir() || bore && canFillBore(predictedRoadbed))) {
                predictedRoadbed = Blocks.DIRT.defaultBlockState();
            }
            if (!PlacementRules.placeAllowedCheck(predictedRoadbed.getBlock())) {
                return GradePreparation.failure("placement-rule-rejected-roadbed", roadBlock, 0);
            }
            if (original > target && !bore) return validateCut(column, construction, target, original);
            if (original < target) return validateFill(column, construction, original, target);
            return null;
        }

        private GradePreparation validateCut(BlockPos column, BlockPos construction, int target, int original) {
            int depth = original - target;
            if (depth > MAX_OPEN_CROSS_SECTION_CUT_DEPTH) {
                return GradePreparation.failure("cross-section-cut-too-deep", construction, depth);
            }
            for (int y = target; y < original; y++) {
                BlockPos volume = new BlockPos(column.getX(), y, column.getZ());
                // 已为空气的保护列没有切方写入，不能让预留范围阻断整站施工。
                if (world.getBlockState(volume).isAir()) continue;
                if (verifiedStructure(volume)) continue;
                if (protectedBlock(volume)) {
                    if (net.shiroha233.roadweaver.pathlogic.construction.RoadsideClearance
                            .removableLampDetector(world, volume, road)) continue;
                    LOGGER.warn("【切方命中实际保护，保留当次拒因】 [ROAD-CUT-PROTECTION] pos={} state={} tree={} sanctuary={} prepared={}",
                            volume, world.getBlockState(volume), HugeTreeReservation.isReserved(world.getLevel(), volume),
                            isSanctuary(world, volume),
                            WorldgenAvoidance.shouldAvoidPreparedExact(world, volume, road));
                    return GradePreparation.failure("protected-cut-volume", volume, depth);
                }
            }
            return null;
        }

        private GradePreparation validateFill(BlockPos column, BlockPos construction, int original, int target) {
            int depth = target - original;
            if (depth > fillLimit) {
                return GradePreparation.failure("fill-too-deep", construction, depth);
            }
            for (int y = original; y < target; y++) {
                BlockPos volume = new BlockPos(column.getX(), y, column.getZ());
                if (verifiedStructure(volume)) continue;
                BlockState state = world.getBlockState(volume);
                if (ConstructionWaterObservation.isWaterState(state)) {
                    return GradePreparation.failure("water-in-fill-volume", volume, depth);
                }
                if (protectedBlock(volume)) {
                    return GradePreparation.failure("protected-fill-volume", volume, depth);
                }
            }
            return null;
        }

        private void applyCrossSection() {
            for (int i = 0; i < positions.size(); i++) {
                BlockPos column = positions.get(i);
                if (skipEarthwork[i]) continue;
                if (currentChunk != null
                        && (column.getX() >> 4 != currentChunk.x || column.getZ() >> 4 != currentChunk.z)) continue;
                int target = profile[i];
                int original = terrain[i];
                if (protectedBlock(new BlockPos(column.getX(), target, column.getZ()).below())) {
                    continue;
                }
                if (original > target && !bore) {
                    clearColumn(column, target, original - 1);
                } else if (original < target) {
                    fillColumn(column, original, target, fillLimit);
                }
            }
        }

        private int waterSurface(int x, int z) {
            return waterSurfaces.computeIfAbsent(BlockPos.asLong(x, 0, z),
                    key -> waterSurfaceY(world, new BlockPos(x, 0, z)));
        }

        private boolean verifiedStructure(BlockPos position) {
            return verifiedStructures.computeIfAbsent(position.asLong(),
                    key -> WorldgenAvoidance.isVerifiedPreparedStructureBlock(world, position, road));
        }

        private boolean protectedBlock(BlockPos position) {
            return isProtectedState(world.getBlockState(position))
                    || protectedLocations.computeIfAbsent(position.asLong(), key ->
                    HugeTreeReservation.isReserved(world.getLevel(), position)
                            || sanctuaries.computeIfAbsent(CoordKeys.blockXz(
                                    position.getX() >> 2, position.getZ() >> 2), column -> isSanctuary(world, position))
                            || WorldgenAvoidance.shouldAvoidPreparedExact(world, position, road));
        }

        private void clearColumn(BlockPos column, int fromY, int toY) {
            if (toY < fromY || toY - fromY + 1 > MAX_OPEN_CROSS_SECTION_CUT_DEPTH) return;
            if (GreatWallRoadGuard.blocksFor(GreatWallRoadGuard.Ch.CUT,
                    column.getX(), fromY, column.getZ())) return;
            for (int y = fromY; y <= toY; y++) {
                var pos = new BlockPos(column.getX(), y, column.getZ());
                if (isProtectedState(world.getBlockState(pos)) || verifiedStructure(pos)) return;
            }
            for (int y = fromY; y <= toY; y++) {
                world.setBlock(new BlockPos(column.getX(), y, column.getZ()), Blocks.AIR.defaultBlockState(), 3);
            }
            AboveColumnClearer.clearUnsupportedSurfaceClutter(
                    world, new BlockPos(column.getX(), toY + 1, column.getZ()), road);
        }

        private void fillColumn(BlockPos column, int fromY, int targetY, int limit) {
            if (targetY <= fromY || targetY - fromY > limit) return;
            if (GreatWallRoadGuard.blocksFor(GreatWallRoadGuard.Ch.CUT,
                    column.getX(), fromY, column.getZ())) return;
            for (int y = fromY; y < targetY; y++) {
                var pos = new BlockPos(column.getX(), y, column.getZ());
                if (ConstructionWaterObservation.isWaterState(world.getBlockState(pos)) || verifiedStructure(pos)) return;
            }
            for (int y = fromY; y < targetY; y++) {
                var pos = new BlockPos(column.getX(), y, column.getZ());
                var state = world.getBlockState(pos);
                if (!state.isAir() && !(bore && canFillBore(state))) continue;
                // 由下往上补，遇到拒写立即停列，避免重试时把悬空填土误认成实底。
                if (!world.setBlock(pos, Blocks.DIRT.defaultBlockState(), 3) && bore) return;
            }
        }

        /** 悬檐下方可能垂落藤蔓。只替换已通过整幅保护和流体检查的干燥空隙。 */
        private boolean canFillBore(BlockState state) {
            return state.getFluidState().isEmpty() && (state.canBeReplaced() || state.is(Blocks.VINE));
        }
    }

    /** 中心超出普通挖填预算且仍可局部接坡时，允许侧列使用同一档路堤高度。 */
    static boolean isExtendedCenterGrade(int centerCutDepth, int centerFillDepth) {
        return centerCutDepth <= MAX_LOCAL_CENTER_CUT_DEPTH && centerFillDepth <= MAX_LOCAL_CENTER_GRADE_DEPTH
                && (centerCutDepth > MAX_CUT_DEPTH || centerFillDepth > MAX_FILL_DEPTH);
    }

    static boolean isCrossSectionFillAllowed(int centerCutDepth, int centerFillDepth, int columnFillDepth) {
        return columnFillDepth <= crossSectionFillLimit(centerCutDepth, centerFillDepth);
    }

    /** 规划预检和落块使用同一条边坡上限，避免平坦中心掩盖超深侧列。 */
    public static int crossSectionFillLimit(int centerCutDepth, int centerFillDepth) {
        return isExtendedCenterGrade(centerCutDepth, centerFillDepth)
                ? MAX_LOCAL_CENTER_GRADE_DEPTH : MAX_CROSS_SECTION_FILL_DEPTH;
    }

    /** 明挖改作地表路前用施工上限验收压平后的断面，侧列填方仍由中心的挖填量决定。 */
    public static boolean openRoadGradeFits(int targetY, int centerY, int minY, int maxY) {
        int centerCut = Math.max(0, centerY - targetY);
        int centerFill = Math.max(0, targetY - centerY);
        return centerCut <= MAX_LOCAL_CENTER_CUT_DEPTH
                && centerFill <= MAX_LOCAL_CENTER_GRADE_DEPTH
                && maxY - targetY <= MAX_OPEN_CROSS_SECTION_CUT_DEPTH
                && isCrossSectionFillAllowed(centerCut, centerFill, targetY - minY);
    }

    /** 查找最近中心列并返回索引，找不到为负；铺路与安全判定共用同一列。 */
    public static int nearestColumnIndex(List<BlockPos> positions, BlockPos center) {
        if (positions == null || positions.isEmpty() || center == null) return -1;
        int nearest = -1;
        long nearestDistance = Long.MAX_VALUE;
        for (int i = 0; i < positions.size(); i++) {
            BlockPos position = positions.get(i);
            if (position == null) continue;
            long dx = (long) position.getX() - center.getX();
            long dz = (long) position.getZ() - center.getZ();
            long distance = dx * dx + dz * dz;
            if (distance < nearestDistance) {
                nearestDistance = distance;
                nearest = i;
                if (distance == 0L) break;
            }
        }
        return nearest;
    }







    /** 写入前尊重结构与巨树保护，不能凭规划时安全跳过最终检查。 */
    public static boolean isProtectedColumn(WorldGenLevel world, BlockPos pos) {
        if (pos == null) return true;
        if (HugeTreeReservation.isReserved(world.getLevel(), pos)) return true;
        if (isSanctuary(world, pos)) return true;
        for (int y = pos.getY() - 1; y <= pos.getY() + 5; y++) {
            if (isProtectedState(world.getBlockState(new BlockPos(pos.getX(), y, pos.getZ())))) return true;
        }
        return false;
    }

    public static boolean isProtectedConstructionColumn(WorldGenLevel world, BlockPos pos, RoadData road) {
        return isProtectedColumn(world, pos) || WorldgenAvoidance.shouldAvoidConstruction(world, pos, road);
    }

    /** 桥和模板体积使用精确保护检查，避免桥侧件越出中心保护带。 */
    public static boolean isProtectedExactConstructionBlock(WorldGenLevel world, BlockPos pos, RoadData road) {
        if (world == null || pos == null) return true;
        return HugeTreeReservation.isReserved(world.getLevel(), pos)
                || isSanctuary(world, pos)
                || isProtectedState(world.getBlockState(pos))
                || WorldgenAvoidance.shouldAvoidPreparedExact(world, pos, road);
    }

    /** 只依据规划快照查询精确体积保护，不把未解码包围盒当作精确方块证据。 */
    public static boolean isProtectedPreparedBlock(WorldGenLevel world, BlockPos pos, RoadData road) {
        if (world == null || pos == null) return true;
        return isProtectedPreparedLocation(world, pos, road) || isProtectedState(world.getBlockState(pos));
    }

    /** 检查规划归属的空间保护，不以当前方块材质替代归属判据。 */
    public static boolean isProtectedPreparedLocation(WorldGenLevel world, BlockPos pos, RoadData road) {
        if (world == null || pos == null) return true;
        return HugeTreeReservation.isReserved(world.getLevel(), pos)
                || isSanctuary(world, pos)
                || WorldgenAvoidance.shouldAvoidPreparedExact(world, pos, road);
    }

    /** 隧道深处的普通岩石不受二维树干预留误拦；已确认结构、实体方块、基岩及硬保护仍在所有高度生效。 */
    public static boolean isProtectedTunnelVolume(WorldGenLevel world, BlockPos pos, RoadData road,
                                                  BlockState state, int columnTerrainY) {
        if (world == null || pos == null) return true;
        if (pos.getY() >= columnTerrainY && HugeTreeReservation.isReserved(world.getLevel(), pos)) return true;
        if (isSanctuary(world, pos)) return true;
        if (WorldgenAvoidance.shouldAvoidPreparedExact(world, pos, road)) return true;
        return isProtectedState(state);
    }

    /**
     * 洞身清障专用：**不重复判结构避让**。
     *
     * <p>隧道 span 是规划期的产物 —— `PathSpanExtractor` 判定隧道时路线本身已经过
     * `shouldAvoidPlanning` 的三维结构绕行，`Road` 构造阶段还会用 `protectedGapSpans`
     * 把真正压到建筑的站标成 PROTECTED_GAP。也就是说「洞身会不会碰到村庄」在规划期
     * 已经定论了；建造期再问一次 `shouldAvoidPreparedExact` 只会产生一个后果：
     * 清障循环在洞身中间 break，该列保留地形、上面还盖着顶板
     * ⇒ 玩家看到的「隧道里断断续续的柱子」。</p>
     *
     * <p>仍然保留的硬保护（规划期无法预知的运行时事实）：巨树保留区、圣域、
     * 以及 isProtectedState（基岩 / 方块实体 / FEATURES_CANNOT_REPLACE）——
     * 挖掉箱子、告示牌、基岩没有正当理由。</p>
     */
    public static boolean isProtectedTunnelVolumeWithoutStructures(WorldGenLevel world, BlockPos pos,
                                                                   int columnTerrainY) {
        if (world == null || pos == null) return true;
        if (pos.getY() >= columnTerrainY && HugeTreeReservation.isReserved(world.getLevel(), pos)) return true;
        if (isSanctuary(world, pos)) return true;
        return isProtectedState(world.getBlockState(pos));
    }

    /** 外部路口只放宽对方端点结构归属，不放宽巨树、圣地、实体方块或硬保护。 */
    public static boolean isClearableExternalJunctionStructureBlock(
            WorldGenLevel world, BlockPos pos, RoadData road) {
        if (world == null || pos == null
                || HugeTreeReservation.isReserved(world.getLevel(), pos)
                || isSanctuary(world, pos)
                || isProtectedState(world.getBlockState(pos))) {
            return false;
        }
        return WorldgenAvoidance.shouldAvoidPreparedExact(world, pos, road);
    }

    /** 读取当前生成区域最终水状态，供桥梁及挡水检查使用。 */
    public static boolean isWatercourse(WorldGenLevel world, BlockPos pos) {
        return pos != null && hasWatercourseNearby(world, pos);
    }

    private static boolean matching(List<BlockPos> positions, int[] profile, int[] terrain) {
        return positions != null && profile != null && terrain != null
                && positions.size() == profile.length && positions.size() == terrain.length;
    }

    private static boolean hasWatercourseNearby(WorldGenLevel world, BlockPos pos) {
        return pos != null && hasSurfaceWaterNearby(pos.getX(), pos.getZ(),
                (x, z) -> hasWaterSurface(world, new BlockPos(x, pos.getY(), z)));
    }

    public static boolean hasSurfaceWaterNearby(int x, int z, SurfaceWaterLookup lookup) {
        if (lookup == null) return false;
        return lookup.hasSurfaceWater(x, z)
                || lookup.hasSurfaceWater(x, z - 1)
                || lookup.hasSurfaceWater(x, z + 1)
                || lookup.hasSurfaceWater(x + 1, z)
                || lookup.hasSurfaceWater(x - 1, z);
    }

    public static boolean heightmapsContainSurfaceWater(int worldSurfaceY, int oceanFloorY) {
        return worldSurfaceY > oceanFloorY;
    }

    private static boolean hasWaterSurface(WorldGenLevel world, BlockPos pos) {
        return waterSurfaceY(world, pos) >= world.getMinBuildHeight();
    }

    static int waterSurfaceY(WorldGenLevel world, BlockPos pos) {
        return ConstructionWaterObservation.observe(world, pos).surfaceY();
    }

    static boolean isProtectedState(BlockState state) {
        if (state.isAir()) return false;
        return state.hasBlockEntity() || state.is(BlockTags.FEATURES_CANNOT_REPLACE) || state.is(Blocks.BEDROCK);
    }

    private static boolean isSanctuary(WorldGenLevel world, BlockPos position) {
        return world.getBiome(position).unwrapKey()
                .map(key -> "plaincraft_erdtree_sanctuary".equals(key.location().getNamespace())).orElse(false);
    }


}
