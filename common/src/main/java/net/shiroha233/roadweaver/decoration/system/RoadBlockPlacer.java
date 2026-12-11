/* 文件职责：铺设单列路面，按洞身或地表范围清理净空，并处理路面下方草方块。 */
package net.shiroha233.roadweaver.decoration.system;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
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
        if (!PlacementRules.placeAllowedCheck(blockBelow.getBlock()))
            return;
        BlockState chosen = materials.get(random.nextInt(materials.size()));

        BlockPos below1 = surfacePos.below();
        if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.SURFACE, below1.getX(), below1.getY(), below1.getZ()))
            return;
        world.setBlock(below1, chosen, 3);

        AboveColumnClearer.clearAboveColumn(world, surfacePos, cfg);

        BlockPos belowPos1 = surfacePos.below(2);
        BlockState belowState1 = world.getBlockState(belowPos1);
        if (belowState1.is(Blocks.GRASS_BLOCK)) {
            world.setBlock(belowPos1, Blocks.DIRT.defaultBlockState(), 3);
        }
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
        if (!PlacementRules.placeAllowedCheck(blockBelow.getBlock())) return;
        BlockState chosen = materials.get(random.nextInt(materials.size()));
        BlockPos below1 = surfacePos.below();
        if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.SURFACE, below1.getX(), below1.getY(), below1.getZ()))
            return;
        world.setBlock(below1, chosen, 3);
        if (tunnelBody) {
            // 洞身只清净空范围，保留上方覆土。
            AboveColumnClearer.clearTunnelBoreHeadroom(world, surfacePos, cfg, road, clearHeight);
        } else {
            // 地表与洞口允许削平凸起，实际范围仍由传入配置和施工判据限制。
            AboveColumnClearer.clearAboveColumn(world, surfacePos, cfg, road, clearHeight,
                    stabilizeFallingCap, true);
        }

        BlockPos belowPos1 = surfacePos.below(2);
        BlockState belowState1 = world.getBlockState(belowPos1);
        if (belowState1.is(Blocks.GRASS_BLOCK)) {
            world.setBlock(belowPos1, Blocks.DIRT.defaultBlockState(), 3);
        }
    }
}
