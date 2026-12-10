/* 文件职责：装饰的公共契约（基类/接口）。 */
package net.shiroha233.roadweaver.decoration.base;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.WorldGenLevel;
import net.shiroha233.roadweaver.decoration.compat.RoadFeatureCompat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.Direction;
import net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance;
import net.shiroha233.roadweaver.compat.GreatWallRoadGuard;

/**
 * 装饰基类
 */
public abstract class Decoration {
    private BlockPos placePos;
    private final WorldGenLevel world;
    private ChunkPos constructionChunk;

    public Decoration(BlockPos placePos, WorldGenLevel world) {
        this.placePos = placePos;
        this.world = world;
        this.constructionChunk = new ChunkPos(placePos);
    }

    public abstract void place();

    /** 区块施工入口限定装饰的完整写入范围，横臂也归本区块检查。 */
    public final void restrictToChunk(ChunkPos chunk) { constructionChunk = chunk; }

    protected final boolean canPlaceVolume(BlockPos... positions) {
        for (BlockPos pos : positions) {
            if (pos.getX() >> 4 != constructionChunk.x || pos.getZ() >> 4 != constructionChunk.z
                    || world.isOutsideBuildHeight(pos) || WorldgenAvoidance.shouldAvoid(world, pos)
                    || GreatWallRoadGuard.blocksFor(GreatWallRoadGuard.Ch.DECO, pos.getX(), pos.getY(), pos.getZ())) return false;
            BlockState state = world.getBlockState(pos);
            if (!state.canBeReplaced() || !state.getFluidState().isEmpty() || state.hasBlockEntity()
                    || state.is(BlockTags.FEATURES_CANNOT_REPLACE)) return false;
        }
        return true;
    }

    /** 只在确实缺少支撑时补基座，并与装饰主体使用同一保护和区块边界。 */
    protected final boolean prepareFoundation(BlockState fill) {
        BlockPos below = placePos.below();
        if (world.getBlockState(below).isFaceSturdy(world, below, Direction.UP)) return true;
        if (!canPlaceVolume(below)) return false;
        return world.setBlock(below, fill, 3);
    }

    public BlockPos computeSurfacePos() {
        return new BlockPos(placePos.getX(), world.getHeight(Heightmap.Types.WORLD_SURFACE_WG, placePos.getX(), placePos.getZ()), placePos.getZ());
    }

    public boolean isPlaceAllowedAt(BlockPos surfacePos) {
        BlockState below = world.getBlockState(surfacePos.below());
        boolean belowInvalid = below.is(Blocks.WATER) || below.is(Blocks.LAVA) || below.is(BlockTags.LOGS) || RoadFeatureCompat.dontPlaceHere(below.getBlock());
        return !belowInvalid;
    }

    protected final boolean placeAllowed() {
        BlockPos surfacePos = computeSurfacePos();
        this.placePos = surfacePos;
        return isPlaceAllowedAt(surfacePos);
    }

    public BlockPos getPos() { return placePos; }

    public WorldGenLevel getWorld() { return world; }
}
