/* 文件职责：枚举水下桥两侧的玻璃墙和顶板，统一索引、施工和保护终验。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;

import java.util.List;
import java.util.function.Predicate;

/** 共用玻璃侧墙的水平轮廓，索引和施工才能看见同一批区块。 */
public final class ScenicBridgeShell {
    static final int SIDE_REACH = 3;
    private ScenicBridgeShell() {}

    @FunctionalInterface
    public interface ColumnVisitor {
        boolean visit(BlockPos column, int minY, int maxY);
    }

    public static int roofRise(int clearHeight) {
        // 净空上方预留一层悬灯，侧墙封到顶板下方。
        return Math.max(SIDE_REACH + 1, clearHeight + 2);
    }

    /** 最终占地和实际落块使用相同的侧墙和顶板高度。 */
    public static boolean visit(List<BlockPos> deck, BlockPos prev, BlockPos next, int deckY, int clearHeight,
                                ColumnVisitor visitor) {
        int roof = deckY + roofRise(clearHeight);
        if (!sideColumns(deck, prev, next, column -> visitor.visit(column, deckY + 1, roof - 1))) return false;
        for (BlockPos column : deck) if (!visitor.visit(column, roof, roof)) return false;
        return true;
    }

    static boolean sideColumns(List<BlockPos> deck, BlockPos prev, BlockPos next, Predicate<BlockPos> visitor) {
        double dx = next.getX() - prev.getX();
        double dz = next.getZ() - prev.getZ();
        double length = Math.hypot(dx, dz);
        double nx = length > 1.0E-6D ? -dz / length : 1.0D;
        double nz = length > 1.0E-6D ? dx / length : 0.0D;
        // 甲板和邻列大多重叠，先占用甲板列并合并侧墙列，避免重复落同一处玻璃。
        var seen = new LongOpenHashSet();
        for (BlockPos column : deck) seen.add(columnKey(column));
        for (BlockPos column : deck) {
            for (int outward = 1; outward <= SIDE_REACH; outward++) {
                for (int side = -1; side <= 1; side += 2) {
                    int x = (int) Math.round(nx * side * outward);
                    int z = (int) Math.round(nz * side * outward);
                    BlockPos at = column.offset(x, 0, z);
                    if (seen.add(columnKey(at)) && !visitor.test(at)) return false;
                }
            }
        }
        return true;
    }

    private static long columnKey(BlockPos pos) {
        return ((long) pos.getX() << 32) ^ (pos.getZ() & 0xffffffffL);
    }
}
