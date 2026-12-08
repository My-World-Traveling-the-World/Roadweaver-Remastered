/* 文件职责：按显式材料或落列群系选取铺装材料，一站内复用相同群系的选择。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.config.PresetService;

final class PavingMaterials {
    private final int roadType;
    private final boolean halfSteps;
    private final Selection artificial;
    private final Map<ResourceLocation, Selection> natural;

    PavingMaterials(int roadType, List<BlockState> base, List<BlockState> slabs) {
        this.roadType = roadType;
        this.halfSteps = roadType == 1 || slabs != null && !slabs.isEmpty();
        this.artificial = base != null && !base.isEmpty() ? new Selection(base, slabs) : new Selection(List.of(), List.of());
        this.natural = roadType == 1 ? new HashMap<>() : Map.of();
    }

    int roadType() { return roadType; }

    boolean halfSteps() { return halfSteps; }

    Selection at(WorldGenLevel world, BlockPos position) {
        if (roadType == 1) {
            ResourceLocation biome = world.getBiome(position).unwrapKey().map(key -> key.location()).orElse(null);
            return natural.computeIfAbsent(biome, ignored -> forBiome(world, position, biome));
        }
        return artificial;
    }

    static Selection forBiome(WorldGenLevel world, BlockPos pos, ResourceLocation biomeId) {
        PresetService.PresetDef preset = PresetService.findNaturalPresetForBiome(biomeId);
        if (preset != null) {
            return new Selection(
                    PresetService.toBlockStatesFromIdsAllowEmpty(preset.materials()),
                    PresetService.toBlockStatesFromIdsAllowEmpty(preset.slabMaterials()));
        }
        return new Selection(
                net.shiroha233.roadweaver.decoration.material.BiomeRoadMaterialSelector
                        .forBiome(world, pos),
                List.of());
    }

    record Selection(List<BlockState> base, List<BlockState> slabs) {
    }

}
