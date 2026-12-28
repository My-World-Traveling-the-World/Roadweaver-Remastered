/* 文件职责：从世界生成器读取不受区块施工影响的桥面水体。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.function.LongToIntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.NoiseColumn;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.pathlogic.construction.OriginalConstructionTerrain;

/** 原始地形水体不会被先施工的区块清掉，可为跨块甲板和玻璃提供一致的证据。 */
@FunctionalInterface
public interface BridgeConstructionWater {
    boolean covers(BlockPos column, int deckY);

    @FunctionalInterface
    interface OriginalColumns {
        NoiseColumn get(int x, int z);

        /** 切片内重复检查同列的不同高度，只保留相邻断面，避免整次遍历持有全部天然列。 */
        default OriginalColumns nearby() {
            var recent = new Long2ObjectLinkedOpenHashMap<NoiseColumn>();
            return (x, z) -> {
                long key = CoordKeys.blockXz(x, z);
                var column = recent.getAndMoveToLast(key);
                if (column != null) return column;
                column = java.util.Objects.requireNonNull(get(x, z), "原始列不可为空");
                if (recent.size() == OriginalColumnCache.RECENT_COLUMNS) recent.removeFirst();
                recent.put(key, column);
                return column;
            };
        }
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
        return originalTerrain(level, level == null ? null : OriginalConstructionTerrain.cachedSurface(level));
    }

    /** 精采 WORLD_SURFACE_WG 是最高天然非空气方块的上一层，仅能排除整个判水区间均在其上的列。 */
    static BridgeConstructionWater originalTerrain(ServerLevel level, LongToIntFunction firstAirY) {
        var scope = OriginalColumnReadScope.active(level);
        OriginalColumns source = scope == null ? originalColumns(level) : scope::bridgeColumn;
        var columns = source.nearby();
        return (column, deckY) -> {
            long key = CoordKeys.blockXz(column.getX(), column.getZ());
            boolean aboveSurface = firstAirY != null && deckY >= firstAirY.applyAsInt(key);
            if (scope != null) scope.recordBridgeCheck(aboveSurface);
            if (aboveSurface) return false;
            // 高原河湖、悬湖和地下水都可能淹到桥面，缺列或高度重叠时仍按实际噪声柱逐层检查。
            int maxY = deckY + ScenicBridgeShell.SIDE_REACH;
            var blocks = columns.get(column.getX(), column.getZ());
            for (int y = deckY; y <= maxY; y++) {
                if (blocks.getBlock(y).getFluidState().is(FluidTags.WATER)) return true;
            }
            return false;
        };
    }
}
