/* 文件职责：仅在道路原生结构试摆期间复用同一地形的列与高度。 */
package net.shiroha233.roadweaver.mixin.fabric;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.shiroha233.roadweaver.compat.StructureTerrainReads;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(NoiseBasedChunkGenerator.class)
public abstract class StructureTerrainMixin {
    @WrapOperation(method = "iterateNoiseColumn", at = @At(value = "NEW",
            target = "net/minecraft/world/level/levelgen/NoiseChunk"), require = 0)
    private NoiseChunk roadweaver$borrowCell(int size, RandomState random, int x, int z, NoiseSettings bounds,
            DensityFunctions.BeardifierOrMarker beardifier, NoiseGeneratorSettings settings,
            Aquifer.FluidPicker fluids, Blender blender, Operation<NoiseChunk> original, LevelHeightAccessor level,
            RandomState columnState, int columnX, int columnZ) {
        var reads = StructureTerrainReads.current(this, random, level);
        if (reads != null && random == columnState) {
            var cell = reads.noiseCell(size, random, x, z, bounds, beardifier, settings, fluids, blender, columnX, columnZ);
            if (cell != null) return cell;
        }
        return original.call(size, random, x, z, bounds, beardifier, settings, fluids, blender);
    }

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
        if (reads == null || result.getReturnValue() == null) return;
        var column = (NoiseColumnAccessor) (Object) result.getReturnValue();
        reads.rememberColumn(x, z, column.roadweaver$minY(), column.roadweaver$column());
    }
}
