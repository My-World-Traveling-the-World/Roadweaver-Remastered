package net.shiroha233.roadweaver.persistence.files;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.zip.DeflaterOutputStream;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTile;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 新瓦片不再存储废弃底图颜色，旧格式仍须完整读取并识别尾部截断。 */
final class CoarseTerrainTileCodecTest {
    private final CoarseTerrainTileKey key = CoarseTerrainTileKey.forBlock(
            ResourceLocation.fromNamespaceAndPath("minecraft", "overworld"), -1, -1, 8, 1);
    private final short[] heights = {40, 41, 42, 43, 44, 45, 46, 47, 48};
    private final short[] floor = {30, 31, 32, 33, 34, 35, 36, 37, 38};
    private final byte[] flags = {0, 1, 2, 3, 0, 1, 2, 3, 0};

    @Test void currentFormatRoundTripsTheActualTerrainSamples() throws Exception {
        var tile = new CoarseTerrainTile(key, 63, 3, 3, heights, floor, flags);
        assertSamples(CoarseTerrainTileFileStorage.decode(key, CoarseTerrainTileFileStorage.encode(tile)));
    }

    @Test void legacyColorPayloadIsConsumedAndTruncationIsRejected() throws Exception {
        assertSamples(CoarseTerrainTileFileStorage.decode(key, legacy(9)));
        assertNull(CoarseTerrainTileFileStorage.decode(key, legacy(8)));
    }

    private void assertSamples(CoarseTerrainTile tile) {
        assertNotNull(tile);
        assertEquals(63, tile.seaLevel());
        assertArrayEquals(heights, tile.heights());
        assertArrayEquals(floor, tile.oceanFloors());
        assertArrayEquals(flags, tile.flags());
    }

    private byte[] legacy(int colors) throws Exception {
        var raw = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new DeflaterOutputStream(raw))) {
            out.writeInt(0x52575432);
            out.writeInt(3); out.writeInt(3); out.writeInt(63);
            for (short height : heights) out.writeShort(height);
            for (short height : floor) out.writeShort(height);
            out.write(flags);
            for (int i = 0; i < colors; i++) out.writeInt(0xff123456);
        }
        return raw.toByteArray();
    }
}
