package net.shiroha233.roadweaver.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.CompletableFuture;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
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
}
