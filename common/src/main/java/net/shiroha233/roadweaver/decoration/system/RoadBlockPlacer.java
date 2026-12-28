/* 文件职责：铺设单列路面，按洞身或地表范围清理净空，并处理路面下方草方块。 */
package net.shiroha233.roadweaver.decoration.system;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.compat.SanctuaryRoadGuard;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;

import java.util.List;

/** 使用调用方提供的配置和随机源完成单列铺装，保护分流由上游施工入口执行。 */
public final class RoadBlockPlacer {
    private RoadBlockPlacer() {}

    /** 未传道路上下文时，净空与凸起清理由当前传入配置确定。 */
    public static void placeRoadBlock(WorldGenLevel world,
            BlockState blockBelow,
            BlockPos surfacePos,
            List<BlockState> materials,
            RandomSource random,
            ModConfig cfg) {
        if (!placeBase(world, blockBelow, surfacePos, materials, random)) return;
        AboveColumnClearer.clearAboveColumn(world, surfacePos, cfg);
        replaceGrassBelow(world, surfacePos);
    }

    public static void placeRoadBlock(WorldGenLevel world,
            BlockState blockBelow,
            BlockPos surfacePos,
            List<BlockState> materials,
            RandomSource random,
            ModConfig cfg,
            RoadData road,
            int clearHeight) {
        placeRoadBlock(world, blockBelow, surfacePos, materials, random, cfg, road, clearHeight, false);
    }

    public static void placeRoadBlock(WorldGenLevel world,
            BlockState blockBelow,
            BlockPos surfacePos,
            List<BlockState> materials,
            RandomSource random,
            ModConfig cfg,
            RoadData road,
            int clearHeight,
            boolean stabilizeFallingCap) {
        placeRoadBlock(world, blockBelow, surfacePos, materials, random, cfg, road, clearHeight,
                stabilizeFallingCap, false);
    }

    /**
     * 按实际施工角色清理。洞身只清指定净空，洞口明挖和普通路允许按配置削平凸起。
     * 材料抽取发生在长城保护检查之前，调用方复用随机源时沿用这一消费顺序。
     */
    public static void placeRoadBlock(WorldGenLevel world,
            BlockState blockBelow,
            BlockPos surfacePos,
            List<BlockState> materials,
            RandomSource random,
            ModConfig cfg,
            RoadData road,
            int clearHeight,
            boolean stabilizeFallingCap,
            boolean tunnelBody) {
        placePavement(world, blockBelow, surfacePos, materials, random,
                new AboveColumnClearer.PavingClearance(cfg, road, clearHeight, stabilizeFallingCap, tunnelBody));
    }

    static void placePavement(WorldGenLevel world, BlockState blockBelow, BlockPos surfacePos,
            List<BlockState> materials, RandomSource random, AboveColumnClearer.PavingClearance clearance) {
        if (!placeBase(world, blockBelow, surfacePos, materials, random)) return;
        clearance.clear(world, surfacePos, true);
        replaceGrassBelow(world, surfacePos);
    }

    /** 装饰与施工共用选材顺序。返回值决定是否继续清理本列，重复铺设相同方块也要清理。 */
    private static boolean placeBase(WorldGenLevel world, BlockState blockBelow, BlockPos surfacePos,
            List<BlockState> materials, RandomSource random) {
        if (!PlacementRules.placeAllowedCheck(blockBelow.getBlock())) return false;
        BlockState chosen = materials.get(random.nextInt(materials.size()));
        BlockPos base = surfacePos.below();
        if (SanctuaryRoadGuard.protects(world, base)) return false;
        if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.SURFACE,
                base.getX(), base.getY(), base.getZ())) return false;
        world.setBlock(base, chosen, 3);
        return true;
    }

    private static void replaceGrassBelow(WorldGenLevel world, BlockPos surfacePos) {
        BlockPos below = surfacePos.below(2);
        if (world.getBlockState(below).is(Blocks.GRASS_BLOCK) && !SanctuaryRoadGuard.protects(world, below)) {
            world.setBlock(below, Blocks.DIRT.defaultBlockState(), 3);
        }
    }
}
