/* 文件职责：为桥梁实际落块和净空回归提供只声明必要世界访问的内存边界。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

final class BridgePlacementWorld {
    int terrainHeight = 64;
    final Map<BlockPos, BlockState> writes = new HashMap<>();
    final java.util.Set<BlockPos> rejectedWrites = new java.util.HashSet<>();
    final Map<BlockPos, BlockState> initial = new HashMap<>();
    private final Holder<Biome> biome = Holder.direct(new Biome.BiomeBuilder()
            .hasPrecipitation(true).temperature(0.5F).downfall(0.5F)
            .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0)
                    .waterFogColor(0).skyColor(0).build())
            .generationSettings(BiomeGenerationSettings.EMPTY).mobSpawnSettings(MobSpawnSettings.EMPTY).build());

    BridgePlacementWorld(BlockPos water) {
        if (water != null) initial.put(water, Blocks.WATER.defaultBlockState());
    }

    BlockState state(BlockPos position) {
        return writes.getOrDefault(position, initial.getOrDefault(position, Blocks.AIR.defaultBlockState()));
    }

    WorldGenLevel world() {
        return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getLevel" -> null;
                    case "getBiome" -> biome;
                    case "getSeaLevel" -> 64;
                    case "getHeight" -> terrainHeight;
                    case "getMinBuildHeight" -> -64;
                    case "getMaxBuildHeight" -> 320;
                    case "isOutsideBuildHeight" -> {
                        int y = args[0] instanceof BlockPos pos ? pos.getY() : (int) args[0];
                        yield y < -64 || y >= 320;
                    }
                    case "getBlockState" -> state((BlockPos) args[0]);
                    case "getFluidState" -> state((BlockPos) args[0]).getFluidState();
                    case "setBlock" -> {
                        if (rejectedWrites.contains((BlockPos) args[0])) yield false;
                        writes.put(((BlockPos) args[0]).immutable(), (BlockState) args[1]);
                        yield true;
                    }
                    default -> throw new AssertionError("未声明的世界访问：" + method.getName());
                });
    }
}
