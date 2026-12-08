/* 文件职责：核对二维列、原版区块和历史文件键在负坐标及整数边界的身份。 */
package net.shiroha233.roadweaver.core.model;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class CoordKeysTest {
    @Test void columnsPreserveBothSignedCoordinates() {
        int[] values = {Integer.MIN_VALUE, -16, -1, 0, 1, 16, Integer.MAX_VALUE};
        for (int x : values) for (int z : values) {
            long key = CoordKeys.blockXz(x, z);
            assertEquals(x, (int) (key >> 32));
            assertEquals(z, (int) key);
            assertEquals(key, CoordKeys.blockXz(new BlockPos(x, 99, z)));
            assertEquals(key, AccurateHeightSample.key(x, z));
        }
    }

    @Test void worldAndLegacyChunkKeysRemainDistinctAtTheirBoundary() {
        for (int x : new int[]{Integer.MIN_VALUE, -16, -1, 0, 1, Integer.MAX_VALUE}) {
            for (int z : new int[]{Integer.MIN_VALUE, -16, -1, 0, 1, Integer.MAX_VALUE}) {
                long world = CoordKeys.chunkPos(x, z);
                assertEquals(ChunkPos.asLong(x, z), world);
                assertEquals(x, ChunkPos.getX(world));
                assertEquals(z, ChunkPos.getZ(world));
                assertEquals(((long) x << 32) | (z & 0xffffffffL), CoordKeys.legacyChunkKey(world));
            }
        }
    }
}
