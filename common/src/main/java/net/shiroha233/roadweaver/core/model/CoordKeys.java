/* 文件职责：集中二维列与世界区块的坐标编码，明确旧存档区块键的兼容边界。 */
package net.shiroha233.roadweaver.core.model;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

/** 二维列的X在高32位，世界区块沿用原版X在低32位的布局。 */
public final class CoordKeys {
    private CoordKeys() {}

    public static long blockXz(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    public static long blockXz(BlockPos position) {
        return blockXz(position.getX(), position.getZ());
    }

    public static long chunkPos(int chunkX, int chunkZ) {
        return ChunkPos.asLong(chunkX, chunkZ);
    }

    /** 旧分片索引及路边结构文件使用X高位布局，读写时保留同一磁盘身份。 */
    public static long legacyChunkKey(int chunkX, int chunkZ) {
        return blockXz(chunkX, chunkZ);
    }

    /** 将世界队列的区块键转为旧文件键，转换只发生在存储边界。 */
    public static long legacyChunkKey(long worldChunkKey) {
        return legacyChunkKey(ChunkPos.getX(worldChunkKey), ChunkPos.getZ(worldChunkKey));
    }
}
