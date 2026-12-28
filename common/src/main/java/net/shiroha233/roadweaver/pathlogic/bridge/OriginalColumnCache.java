/* 文件职责：压缩只读天然列的顶部空气，按实际保留的方块状态槽控制单路内存。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** 先查的路段固定复用，预留一小段给最近访问的桥隧断面，避免同序复验逐站挤掉下一列。 */
final class OriginalColumnCache {
    static final int RECENT_COLUMNS = 128;
    // 以原版主世界的完整高度给极短列和全空气列设条目上界，长路可用满状态预算。
    private static final int OVERWORLD_HEIGHT = 384;
    private static final int MAX_STATES = 12 * 1024 * 1024;
    private static final int MAX_COLUMNS = MAX_STATES / OVERWORLD_HEIGHT;
    private final Long2ObjectOpenHashMap<NoiseColumn> prefix = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectLinkedOpenHashMap<Entry> recent = new Long2ObjectLinkedOpenHashMap<>();
    private final LongOpenHashSet overflowKeys = new LongOpenHashSet();
    private final int minY;
    private final int height;
    private final int recentLimit;
    private final int prefixBudget;
    private int prefixSlots;
    private int recentSlots;
    private int peakSlots;
    private long evictions;

    record Entry(NoiseColumn column, int slots) {}

    OriginalColumnCache(int minY, int height) {
        this.minY = minY;
        this.height = Math.max(1, height);
        recentLimit = Math.min(RECENT_COLUMNS, MAX_STATES / this.height);
        prefixBudget = MAX_STATES - recentLimit * this.height;
    }

    /** NoiseColumn 在数组外返回原版普通空气。洞穴空气、悬湖和悬挑顶块都要保留原始状态。 */
    Entry compact(NoiseColumn column) {
        if (height <= OVERWORLD_HEIGHT) return new Entry(column, height);
        int count = height;
        var air = Blocks.AIR.defaultBlockState();
        while (count > 0 && column.getBlock(minY + count - 1) == air) count--;
        if (count > height / 2) return new Entry(column, height);
        var states = new BlockState[count];
        for (int i = 0; i < count; i++) states[i] = column.getBlock(minY + i);
        return new Entry(new NoiseColumn(minY, states), count);
    }

    NoiseColumn get(long key) {
        var first = prefix.get(key);
        if (first != null) return first;
        var entry = recent.getAndMoveToLast(key);
        return entry == null ? null : entry.column();
    }

    /** 只有成功补回的列才占用槽位。第一次用完固定预算后，新列都进入滚动窗口。 */
    void remember(long key, Entry entry) {
        if (overflowKeys.isEmpty() && prefix.size() < MAX_COLUMNS - recentLimit
                && entry.slots() <= prefixBudget - prefixSlots) {
            prefix.put(key, entry.column());
            prefixSlots += entry.slots();
        } else {
            // 只保留坐标统计不同列数，已经淘汰的整列可由生成器重新提供。
            overflowKeys.add(key);
            if (recentLimit == 0) return;
            if (recent.size() == recentLimit) {
                recentSlots -= recent.removeFirst().slots();
                evictions++;
            }
            recent.put(key, entry);
            recentSlots += entry.slots();
        }
        peakSlots = Math.max(peakSlots, prefixSlots + recentSlots);
    }

    int uniqueColumns() { return prefix.size() + overflowKeys.size(); }
    int retainedColumns() { return prefix.size() + recent.size(); }
    int peakSlots() { return peakSlots; }
    long evictions() { return evictions; }

    void clear() {
        prefix.clear();
        recent.clear();
        overflowKeys.clear();
        prefixSlots = recentSlots = peakSlots = 0;
        evictions = 0;
    }
}
