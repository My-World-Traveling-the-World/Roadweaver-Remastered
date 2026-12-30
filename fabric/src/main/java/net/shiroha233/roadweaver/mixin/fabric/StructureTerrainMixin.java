/* 文件职责：仅在道路原生结构试摆期间复用同一地形的列与高度。 */
package net.shiroha233.roadweaver.mixin.fabric;

import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.shiroha233.roadweaver.compat.StructureTerrainReads;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(NoiseBasedChunkGenerator.class)
public abstract class StructureTerrainMixin {
    @Inject(method = "getBaseHeight", at = @At("HEAD"), cancellable = true)
    private void roadweaver$readHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor level,
            RandomState random, CallbackInfoReturnable<Integer> result) {
        var reads = StructureTerrainReads.current(this, random, level);
        if (reads == null) return;
        var saved = reads.height(x, z, type);
        if (saved != null) result.setReturnValue(saved);
    }

    @Inject(method = "getBaseHeight", at = @At("RETURN"))
    private void roadweaver$rememberHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor level,
            RandomState random, CallbackInfoReturnable<Integer> result) {
        var reads = StructureTerrainReads.current(this, random, level);
        if (reads != null) reads.rememberHeight(x, z, type, result.getReturnValueI());
    }

    @Inject(method = "getBaseColumn", at = @At("HEAD"), cancellable = true)
    private void roadweaver$readColumn(int x, int z, LevelHeightAccessor level, RandomState random,
            CallbackInfoReturnable<NoiseColumn> result) {
        var reads = StructureTerrainReads.current(this, random, level);
        if (reads == null) return;
        var saved = reads.column(x, z);
        if (saved != null) result.setReturnValue(saved);
    }

    @Inject(method = "getBaseColumn", at = @At("RETURN"))
    private void roadweaver$rememberColumn(int x, int z, LevelHeightAccessor level, RandomState random,
            CallbackInfoReturnable<NoiseColumn> result) {
        var reads = StructureTerrainReads.current(this, random, level);
        if (reads == null) return;
        var column = (NoiseColumnAccessor) (Object) result.getReturnValue();
        reads.rememberColumn(x, z, column.roadweaver$minY(), column.roadweaver$column());
    }
}
