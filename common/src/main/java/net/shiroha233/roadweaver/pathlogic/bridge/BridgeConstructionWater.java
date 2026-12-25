/* 文件职责：从世界生成器读取不受区块施工影响的桥面水体。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.NoiseColumn;
import net.shiroha233.roadweaver.core.model.CoordKeys;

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
        var shared = OriginalColumnReadScope.current(level);
        if (shared != null) return shared;
        var chunks = level.getChunkSource();
        var generator = chunks.getGenerator();
        var random = chunks.getGeneratorState().randomState();
        return (x, z) -> generator.getBaseColumn(x, z, level, random);
    }

    static BridgeConstructionWater originalTerrain(ServerLevel level) {
        var columns = originalColumns(level);
        // 同一施工切片的曲桥、甲板与侧壳反复查询同列，生命周期随桥梁上下文结束。
        var retained = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<NoiseColumn>();
        return (column, deckY) -> {
            // 高原河湖和悬湖同样可能淹到桥面，按实际噪声柱检查甲板上下水体。
            int maxY = deckY + ScenicBridgeShell.SIDE_REACH;
            long key = CoordKeys.blockXz(column.getX(), column.getZ());
            var blocks = retained.computeIfAbsent(key, ignored -> columns.get(column.getX(), column.getZ()));
            for (int y = deckY; y <= maxY; y++) {
                if (blocks.getBlock(y).getFluidState().is(FluidTags.WATER)) return true;
            }
            return false;
        };
    }
}
