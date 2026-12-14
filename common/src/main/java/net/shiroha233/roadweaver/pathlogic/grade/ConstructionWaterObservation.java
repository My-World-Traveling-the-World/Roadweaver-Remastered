/* 文件职责：读取施工水体证据，供路段水域判定复用。 */
package net.shiroha233.roadweaver.pathlogic.grade;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 水体观察与施工预算共用同一份判据，临时缺列保留调度语义。 */
record ConstructionWaterObservation(int surfaceY, int depth, int topY) {
    private static final int MAX_WATER_SCAN_DEPTH = 128;
    /** 留足水深观察余量，实际涵洞上限仍由涵洞判据限制。 */
    private static final int MAX_WATER_DEPTH_SCAN = 8;
    private static final int MAX_WATER_ROOF_THICKNESS = 8;
    private static final ConstructionWaterObservation NONE =
            new ConstructionWaterObservation(Integer.MIN_VALUE, 0, Integer.MIN_VALUE);

    static ConstructionWaterObservation observe(WorldGenLevel world, BlockPos pos) {
        try {
            int top = Math.max(
                    world.getHeight(Heightmap.Types.WORLD_SURFACE_WG, pos.getX(), pos.getZ()),
                    world.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, pos.getX(), pos.getZ())) - 1;
            int lower = Math.max(world.getMinBuildHeight(), top - MAX_WATER_SCAN_DEPTH);
            int roofThickness = 0;
            boolean openBelowRoof = false;
            for (int y = Math.min(top, world.getMaxBuildHeight() - 1); y >= lower; y--) {
                BlockState state = world.getBlockState(new BlockPos(pos.getX(), y, pos.getZ()));
                if (isWaterState(state)) {
                    int depth = 0;
                    // 观察上界独立于涵洞配置，避免把超深水道截短后误判成浅水。
                    for (int waterY = y; waterY >= world.getMinBuildHeight()
                            && depth <= MAX_WATER_DEPTH_SCAN; waterY--) {
                        if (!isWaterState(world.getBlockState(new BlockPos(pos.getX(), waterY, pos.getZ())))) break;
                        depth++;
                    }
                    return new ConstructionWaterObservation(y, depth, top);
                }
                if (state.isAir() || !state.getFluidState().isEmpty()) {
                    if (!state.getFluidState().isEmpty()) return NONE;
                    openBelowRoof = true;
                    continue;
                }
                if (state.blocksMotion()) {
                    if (openBelowRoof || ++roofThickness > MAX_WATER_ROOF_THICKNESS) return NONE;
                }
            }
            return NONE;
        } catch (net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan.Deferred unavailable) {
            // 缺列需要等待重入，不能当作无水后继续挖填。
            throw unavailable;
        } catch (RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            return NONE;
        }
    }

    static boolean isWaterState(BlockState state) {
        if (state == null) return false;
        var fluid = state.getFluidState();
        if (fluid.isEmpty()) return false;
        if (fluid.is(FluidTags.WATER)) return true;
        ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        ResourceLocation fluidId = BuiltInRegistries.FLUID.getKey(fluid.getType());
        return (blockId != null && blockId.getNamespace().contains("stream"))
                || (fluidId != null && fluidId.getNamespace().contains("stream"));
    }
}
