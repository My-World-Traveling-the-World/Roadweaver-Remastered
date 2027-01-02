package net.shiroha233.roadweaver.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.junit.jupiter.api.Test;

class StructureTerrainReadsTest {
    @Test void onlyThePredictionCarriesThePublishedRiverSurveyMarker() {
        java.util.function.Predicate<String> allowed = "minecraft:plains"::equals;
        var prediction = StructureTerrainReads.surveyBiomes(allowed);
        assertTrue(dev.streamsreflowing.api.RiverPlanApi.isStructureSurvey(prediction));
        assertFalse(dev.streamsreflowing.api.RiverPlanApi.isStructureSurvey(allowed));
        assertTrue(prediction.test("minecraft:plains"));
        assertFalse(prediction.test("minecraft:ocean"));
    }

    @Test void sharingEndsAtTheCurrentLotteryEvenOnFailure() {
        Object generator = new Object(), random = new Object(), level = new Object();
        var type = Heightmap.Types.WORLD_SURFACE_WG;
        try (var reads = new StructureTerrainReads(generator, random, level, null)) {
            reads.rememberHeight(-1, 1, type, 0);
            assertEquals(0, reads.height(-1, 1, type));
            assertNull(reads.height(-1, 1, Heightmap.Types.OCEAN_FLOOR_WG));
            assertNull(StructureTerrainReads.current(generator, level, random));
            assertNull(CompletableFuture.supplyAsync(() -> StructureTerrainReads.current(generator, random, level)).join());
            assertThrows(IllegalArgumentException.class, () -> {
                try (var nested = new StructureTerrainReads(generator, random, level, null)) {
                    assertNull(nested.height(-1, 1, type));
                    throw new IllegalArgumentException();
                }
            });
            assertSame(reads, StructureTerrainReads.current(generator, random, level));
        }
        assertNull(StructureTerrainReads.current(generator, random, level));
    }

    @Test void clippedNegativeColumnsArePrivateToEachCandidate() {
        try (var reads = new StructureTerrainReads(this, this, this, null)) {
            var stone = Blocks.STONE.defaultBlockState();
            var column = new BlockState[]{stone, Blocks.WATER.defaultBlockState()};
            reads.rememberColumn(-3, -4, -21, column);
            column[0] = Blocks.DIRT.defaultBlockState();
            var a = reads.column(-3, -4);
            assertSame(stone, a.getBlock(-21));
            a.setBlock(-21, Blocks.AIR.defaultBlockState());
            assertSame(stone, reads.column(-3, -4).getBlock(-21));
            assertNull(reads.column(-4, -3));
            assertTrue(a.getBlock(-22).isAir());
        }
    }

    @Test void neighboringColumnsMatchVanillaAfterEarlyReturnEvictionAndReentry() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var registries = VanillaRegistries.createLookup();
        var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var biome = registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(biome), settings);
        var random = RandomState.create(settings.value(), registries.lookupOrThrow(Registries.NOISE), 42L);
        var level = LevelHeightAccessor.create(-48, 304);
        var bounds = settings.value().noiseSettings().clampToHeightAccessor(level);
        int width = bounds.getCellWidth();
        int height = bounds.getCellHeight();
        var marker = (DensityFunctions.BeardifierOrMarker) Class.forName(
                "net.minecraft.world.level.levelgen.DensityFunctions$BeardifierMarker").getEnumConstants()[0];
        var picker = NoiseBasedChunkGenerator.class.getDeclaredField("globalFluidPicker");
        picker.setAccessible(true);
        var fluids = (Aquifer.FluidPicker) ((java.util.function.Supplier<?>) picker.get(generator)).get();
        var sample = NoiseChunk.class.getDeclaredMethod("getInterpolatedState");
        sample.setAccessible(true);
        record Counts(int cellBuilds, int cellHits) {}
        var stats = new ArrayList<Counts>();
        try (var reads = new StructureTerrainReads(generator, random, level,
                (heights, heightHits, columns, columnHits, builds, hits) -> stats.add(new Counts(builds, hits)))) {
            assertNull(reads.noiseCell(4, random, 0, 0, bounds, marker, settings.value(), fluids, Blender.empty(), 0, 0));
            assertNull(reads.noiseCell(1, random, 0, 0, bounds, marker, settings.value(), fluids, Blender.empty(), -1, 0));
            for (int cx : new int[]{-1, 0, 1, -7, 13, 9, 14, -28, -49, -1}) {
                int originX = cx * width;
                int originZ = -2 * width;
                for (int step = 0; step <= width + 2; step++) {
                    int column = Math.max(0, step - 2) % width;
                    int x = originX + column;
                    int z = originZ + width - 1 - column;
                    var noise = reads.noiseCell(1, random, originX, originZ, bounds, marker, settings.value(),
                            fluids, Blender.empty(), x, z);
                    assertNotNull(noise);
                    assertNull(reads.noiseCell(1, random, originX, originZ, bounds, marker, settings.value(),
                            fluids, Blender.empty(), originX, originZ), "同线程嵌套调用不能改变未归还的列");
                    noise.initializeForFirstCellX();
                    noise.advanceCellX(0);
                    var expected = generator.getBaseColumn(x, z, level, random);
                    // 同列在插值层中间两次提前结束，再查到底。相邻列交错后回到首列。
                    int bottom = switch (step) {
                        case 0 -> 90;
                        case 1 -> 63;
                        default -> bounds.minY();
                    };
                    for (int y = bounds.minY() + bounds.height() - 1; y >= bottom; y--) {
                        int dy = Math.floorMod(y, height);
                        if (dy == height - 1) noise.selectCellYZ((y - bounds.minY()) / height, 0);
                        noise.updateForY(y, (double) dy / height);
                        noise.updateForX(x, (double) (x - originX) / width);
                        noise.updateForZ(z, (double) (z - originZ) / width);
                        var result = (BlockState) sample.invoke(noise);
                        assertSame(expected.getBlock(y), result == null ? settings.value().defaultBlock() : result);
                    }
                    noise.stopInterpolation();
                }
            }
            assertNull(reads.noiseCell(1, random, 0, 0, settings.value().noiseSettings(), marker,
                    settings.value(), fluids, Blender.empty(), 0, 0), "裁剪范围改变时不能复用");
        }
        assertEquals(10, stats.getFirst().cellBuilds());
        assertEquals(10 * (width + 2), stats.getFirst().cellHits());
    }
}
