/* 文件职责：阻止晚生成的邻块地物跨界复填已经落成的路面与净空。 */
package net.shiroha233.roadweaver.mixin.fabric;

import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.shiroha233.roadweaver.decoration.system.SurfacePlacementUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(WorldGenRegion.class)
abstract class WorldGenRegionPavementMixin {
    /** 沿用原版写入范围检查和目标块，拦截时一并取消后续方块实体及邻接更新。 */
    @Inject(method = "setBlock", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/chunk/ChunkAccess;setBlockState(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;"),
            cancellable = true)
    private void roadweaver$protectPavement(BlockPos pos, BlockState state, int flags, int recursionLeft,
            CallbackInfoReturnable<Boolean> result, @Local ChunkAccess chunk) {
        var region = (WorldGenRegion) (Object) this;
        if (SurfacePlacementUtil.blocksNeighborFeature(region.getCenter(), chunk, pos)) result.setReturnValue(false);
    }
}
