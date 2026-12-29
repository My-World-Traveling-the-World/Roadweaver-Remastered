/* 文件职责：把模板桥施工读写适配到当前世界，并持有本片段的配置快照。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.structures.registry.BridgeTemplateStructureRegistry;
import net.shiroha233.roadweaver.structures.registry.BridgeTemplateStructureRegistry.BridgeTemplate;

import java.util.List;

/** 世界查询与落块集中在此，模板几何和区块归属由模板桥施工器计算。 */
record WorldTemplateBridgeAccess(WorldGenLevel world, ModConfig config)
        implements BridgeSegmentPlannerNew.PlacementAccess {
    public BridgeTemplate template(int seed) {
        return BridgeTemplateStructureRegistry.chooseOriginal(world.getLevel(), seed);
    }

    /** 检查列顶开放流体，供桥口工法选择。 */
    public boolean isOpenWater(BlockPos pos) {
        if (world == null || pos == null) return false;
        int top = world.getHeight(Heightmap.Types.WORLD_SURFACE_WG, pos.getX(), pos.getZ()) - 1;
        if (top <= world.getMinBuildHeight()) return false;
        return !world.getBlockState(new BlockPos(pos.getX(), top, pos.getZ())).getFluidState().isEmpty();
    }

    public String dimensionId() {
        return world.getLevel().dimension().location().toString();
    }

    public boolean isProtected(BlockPos pos, RoadData road) {
        return RoadConstructionSafety.isProtectedExactConstructionBlock(world, pos, road);
    }

    public boolean clearHeadroom(List<BlockPos> surfaceColumns, RoadData road, ModConfig config) {
        return net.shiroha233.roadweaver.decoration.system.AboveColumnClearer
                .clearTemplateBridgeHeadroom(world, surfaceColumns, road, config);
    }

    public int minBuildHeight() {
        return world.getMinBuildHeight();
    }

    public int maxBuildHeight() {
        return world.getMaxBuildHeight();
    }

    public BlockState getBlockState(BlockPos pos) {
        return world.getBlockState(pos);
    }

    public boolean isFullBlock(BlockState state, BlockPos pos) {
        return state.isCollisionShapeFullBlock(world, pos);
    }

    public BlockState updateFromNeighbourShapes(BlockState state, BlockPos pos) {
        return Block.updateFromNeighbourShapes(state, world, pos);
    }

    public void setBlock(BlockPos pos, BlockState state) {
        world.setBlock(pos, state, 3);
    }
}
