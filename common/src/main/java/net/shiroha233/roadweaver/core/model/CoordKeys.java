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

    /** 地图增量与规划共用的无向连接键，端点高度不参与计算。 */
    public static long edgeKey(BlockPos a, BlockPos b) {
        return edgeKey(blockXz(a), blockXz(b));
    }

    public static long edgeKey(long ka, long kb) {
        long lo = Math.min(ka, kb);
        long hi = Math.max(ka, kb);
        long mixedLo = mix64(lo ^ 0x9E3779B97F4A7C15L);
        long mixedHi = mix64(hi ^ 0xC2B2AE3D27D4EB4FL);
        return mix64(mixedLo ^ Long.rotateLeft(mixedHi, 29));
    }

    private static long mix64(long value) {
        value ^= value >>> 33;
        value *= 0xff51afd7ed558ccdL;
        value ^= value >>> 33;
        value *= 0xc4ceb9fe1a85ec53L;
        return value ^ (value >>> 33);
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
