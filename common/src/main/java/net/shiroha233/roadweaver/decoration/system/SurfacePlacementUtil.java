/* 文件职责：读取单列路面下方材质，将表面铺装交给道路方块放置器。 */
package net.shiroha233.roadweaver.decoration.system;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;

import java.util.List;

/** 普通装饰入口使用配置净空，道路施工入口接收已确定的净空和洞身角色。 */
public final class SurfacePlacementUtil {
    private SurfacePlacementUtil() {}

    /** 自然模式当前铺装概率为一，仍消费一次概率随机数，保留后续装饰的随机序列。 */
    public static void placeOnSurface(WorldGenLevel world, BlockPos placePos, List<BlockState> material, int roadType, RandomSource random, ModConfig cfg) {
        double naturalBlockChance = 1.0;
        BlockPos surfacePos = placePos;
        BlockPos belowTop = surfacePos.below();
        BlockState blockStateAtPos = world.getBlockState(belowTop);
        boolean doPlace = (roadType == 0) || random.nextDouble() < naturalBlockChance;
        if (doPlace) {
            RoadBlockPlacer.placeRoadBlock(world, blockStateAtPos, surfacePos, material, random, cfg);
        } else {
            AboveColumnClearer.clearAboveColumn(world, surfacePos, cfg);
        }
    }

    public static void placeRoadBlock(WorldGenLevel world, BlockState blockBelow, BlockPos surfacePos, List<BlockState> materials, RandomSource random, ModConfig cfg) {
        RoadBlockPlacer.placeRoadBlock(world, blockBelow, surfacePos, materials, random, cfg);
    }

    public static void clearAboveColumn(WorldGenLevel world, BlockPos surfacePos, ModConfig cfg) {
        AboveColumnClearer.clearAboveColumn(world, surfacePos, cfg);
    }

    public static void placeOnSurface(WorldGenLevel world, BlockPos placePos, List<BlockState> material,
            int roadType, RandomSource random, ModConfig cfg, RoadData road, int clearHeight) {
        placeOnSurface(world, placePos, material, roadType, random, cfg, road, clearHeight, false);
    }

    public static void placeOnSurface(WorldGenLevel world, BlockPos placePos, List<BlockState> material,
            int roadType, RandomSource random, ModConfig cfg, RoadData road, int clearHeight,
            boolean stabilizeFallingCap) {
        placeOnSurface(world, placePos, material, roadType, random, cfg, road, clearHeight,
                stabilizeFallingCap, false);
    }

    /**
     * 已确定的道路施工列直接铺装。路型保留在公开入口中，实际材质已由调用方选定。
     * 洞身仅清指定净空，地表与洞口的凸起处理由放置器继续判断。
     */
    public static void placeOnSurface(WorldGenLevel world, BlockPos placePos, List<BlockState> material,
            int roadType, RandomSource random, ModConfig cfg, RoadData road, int clearHeight,
            boolean stabilizeFallingCap, boolean tunnelBody) {
        placeOnSurface(world, placePos, material, random,
                new AboveColumnClearer.PavingClearance(cfg, road, clearHeight, stabilizeFallingCap, tunnelBody));
    }

    /** 正式施工逐列读取现有路基，整站共用同一份净空设置。 */
    public static void placeOnSurface(WorldGenLevel world, BlockPos placePos, List<BlockState> material,
            RandomSource random, AboveColumnClearer.PavingClearance clearance) {
        RoadBlockPlacer.placePavement(world, world.getBlockState(placePos.below()), placePos,
                material, random, clearance);
    }
}
