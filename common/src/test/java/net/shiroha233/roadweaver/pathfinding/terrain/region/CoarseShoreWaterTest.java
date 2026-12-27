package net.shiroha233.roadweaver.pathfinding.terrain.region;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

class CoarseShoreWaterTest {
    private static final CoarseTerrainTileKey KEY =
            CoarseTerrainTileKey.forBlock(ResourceLocation.withDefaultNamespace("overworld"), 0, 0, 8);

    @Test void oldDensityOnlyTilesAndSeparateSurfaceTilesGiveTheSameWaterColumn() {
        byte wet = CoarseTerrainTile.flags(true, true, true);
        var tile = new CoarseTerrainTile(KEY, 63, 2, 1,
                new short[]{48, 63}, new short[]{48, 48}, new byte[]{wet, wet});
        assertEquals(63, tile.height(0, 0));
        assertEquals(48, tile.oceanFloor(0, 0));
        assertEquals(15, tile.sampleBundle(0, 0).waterDepth());
        assertEquals(tile.sampleBundle(8, 0), tile.sampleBundle(0, 0));
        assertEquals(48, tile.heights()[0], "读旧瓦片时保留缓存中的原始密度面");
    }

    @Test void aDeepBankIsOnlyARoutingHintAndLowDryGroundStaysDry() {
        byte near = CoarseTerrainTile.flags(false, false, true);
        short[] y = {48, 56, 48};
        var tile = new CoarseTerrainTile(KEY, 63, 3, 1, y, y.clone(), new byte[]{near, near, 0});
        assertTrue(tile.isRoutingWater(0, 0));
        assertFalse(tile.isColumnWater(0, 0));
        assertEquals(0, tile.sampleBundle(0, 0).waterDepth());
        assertEquals(48, tile.height(0, 0));
        assertFalse(tile.isRoutingWater(8, 0));
        assertFalse(tile.isRoutingWater(16, 0));
    }
}
