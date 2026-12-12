package net.shiroha233.roadweaver.pathfinding.terrain.region;

import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.biome.Biomes;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 验证圆窗补采的实际端点与相邻网格的地形证据能分别读出。 */
final class AccurateTerrainRegionTest {
    @Test
    void offGridEndpointsKeepSeparateColumnsWhenBothRoundToTheSameGridNode() {
        var bounds = AccurateRegionBounds.aligned(-8, -8, 8, 8, 8);
        var start = new BlockPos(-2, 94, -1);
        var goal = new BlockPos(3, 95, 1);
        var biomes = VanillaRegistries.createLookup().lookupOrThrow(Registries.BIOME);
        var plain = biomes.getOrThrow(Biomes.PLAINS);
        var shore = biomes.getOrThrow(Biomes.BEACH);
        var samples = Map.of(
                AccurateHeightSample.key(0, 0), new AccurateHeightSample(71, 71, 71),
                AccurateHeightSample.key(-2, -1), new AccurateHeightSample(63, 56, 63),
                AccurateHeightSample.key(3, 1), new AccurateHeightSample(82, 82, 84));
        // 起点在圆内，终点由端点白名单补采。三列都吸附到原点，真实高程与原路路面高各不相同。
        var region = AccurateTerrainRegionSampler.buildMaskedRegion(bounds, BlockPos.ZERO, 3, start, goal,
                samples, 63, (x, z) -> x < 0 ? shore : plain);
        assertEquals(new PathTerrainField.SampleBundle(63, 56, true, false, 7), region.sampleBundle(-2, -1));
        assertEquals(63, region.height(-2, -1));
        assertEquals(56, region.oceanFloor(-2, -1));
        assertEquals(7, region.waterDepth(-2, -1));
        assertTrue(region.isColumnWater(-2, -1));
        assertTrue(region.isRoutingWater(-2, -1));
        assertSame(shore, region.biome(-2, -1));
        assertTrue(region.contains(3, 1));
        assertEquals(84, region.height(3, 1));
        assertFalse(region.isRoutingWater(3, 1));
        assertSame(plain, region.biome(3, 1));
        assertEquals(71, region.height(0, 0));
        assertEquals(71, region.height(-1, -1));
        assertFalse(region.contains(3, 2));
        region.dispose();
        assertTrue(region.isDisposed());
    }
}
