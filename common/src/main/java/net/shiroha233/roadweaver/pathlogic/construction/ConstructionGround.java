/* 文件职责：统一规划与施工读取地表时对地基和流体的判定。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

public final class ConstructionGround {
    private ConstructionGround() {}

    /** 规划只读手上已有的区块，对尚未加载的区块不发起取块。 */
    public static int loadedHeight(LevelChunk chunk, int x, int z) {
        int top = Math.max(chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z),
                chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z));
        return height(chunk, x, z, top, chunk.getMinBuildHeight());
    }

    public static int height(BlockGetter reader, int x, int z, int top, int minY) {
        if (top < minY) return minY;
        // 地表水和岩浆也是明挖会碰到的边界。只有非流体才需继续区分植被与实底。
        var cursor = new BlockPos.MutableBlockPos(x, top, z);
        if (!reader.getBlockState(cursor).getFluidState().isEmpty()) return top + 1;
        for (int y = top, lower = Math.max(minY, top - 128); y >= lower; y--) {
            if (isGround(reader.getBlockState(cursor.setY(y)))) return y + 1;
        }
        return Math.max(minY, top + 1);
    }

    public static boolean isGround(BlockState state) {
        if (state.isAir() || !state.getFluidState().isEmpty() || state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES)) return false;
        var id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return state.blocksMotion() && (id == null || !"tanshugetrees".equals(id.getNamespace()));
    }

    /** 现场干洞已逐格复核结构和保护范围。预检与实际回填必须允许同一批非承重花草。 */
    public static boolean replaceableBoreFill(BlockState state) {
        return state.getFluidState().isEmpty() && !state.hasBlockEntity()
                && (state.canBeReplaced() || state.is(net.minecraft.world.level.block.Blocks.VINE)
                || !state.blocksMotion() && (state.is(BlockTags.FLOWERS)
                || state.getBlock() instanceof net.minecraft.world.level.block.BushBlock));
    }
}
