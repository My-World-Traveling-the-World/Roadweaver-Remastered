/* 文件职责：从世界生成器读取不受区块施工影响的桥面水体。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.NoiseColumn;

/** 原始地形水体不会被先施工的区块清掉，可为跨块甲板和玻璃提供一致的证据。 */
@FunctionalInterface
public interface BridgeConstructionWater {
    boolean covers(BlockPos column, int deckY);

    @FunctionalInterface
    interface OriginalColumns {
        NoiseColumn get(int x, int z);
    }

    /** 桥隧共用生成器原始列入口，调用方限定自己的走廊与短期缓存。 */
    static OriginalColumns originalColumns(ServerLevel level) {
        var chunks = level.getChunkSource();
        var generator = chunks.getGenerator();
        var random = chunks.getGeneratorState().randomState();
        return (x, z) -> generator.getBaseColumn(x, z, level, random);
    }

    static BridgeConstructionWater originalTerrain(ServerLevel level) {
        var columns = originalColumns(level);
        int seaLevel = level.getSeaLevel();
        return (column, deckY) -> {
            // 常规河桥和跨海桥高于天然水面，不为这些站重采噪声柱。
            if (deckY >= seaLevel) return false;
            var blocks = columns.get(column.getX(), column.getZ());
            for (int y = deckY; y < seaLevel && y <= deckY + ScenicBridgeShell.SIDE_REACH; y++) {
                if (blocks.getBlock(y).getFluidState().is(FluidTags.WATER)) return true;
            }
            return false;
        };
    }
}
