/* 文件职责：在一次开局预热内按四格坐标复用 CPU 粗高度。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.locks.ReentrantLock;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

/** 只保留原始固体面。各瓦片仍按自己的步长和边缘计算群系、水面及邻水标记。 */
public final class InitialCpuHeightCache {
    // 每页覆盖 128×128 格，按需保留至多 8192 页，原始高度与有效位共 33 MiB。
    private static final int PAGE_BITS = 5;
    private static final int SIDE = 1 << PAGE_BITS;
    private static final int BLOCK_SHIFT = PAGE_BITS + 2;
    private static final int SHARDS = 256;
    private static final int PAGES_PER_SHARD = 32;
    private final ServerLevel level;
    private final Shard[] shards = new Shard[SHARDS];
    private FastHeightSampler source;

    public InitialCpuHeightCache(ServerLevel level) {
        this.level = level;
    }

    /** 仅首次实际选用 CPU 时绑定噪声，换维度或替换密度图后走原来的逐瓦片采样。 */
    synchronized boolean accepts(ServerLevel level, FastHeightSampler sampler) {
        if (this.level != level) return false;
        if (source == null) {
            source = sampler;
            Arrays.setAll(shards, ignored -> new Shard());
        }
        return source.sameNoise(sampler);
    }

    void sampleRow(CoarseHeightBatchRequest request, int row, FastHeightSampler sampler, int[] output) {
        int gridZ = request.blockZAt(row) >> 2;
        int pageZ = gridZ >> PAGE_BITS;
        int offset = row * request.sampleWidth();
        int x = 0;
        while (x < request.sampleWidth()) {
            int pageX = request.blockXAt(x) >> BLOCK_SHIFT;
            long key = ChunkPos.asLong(pageX, pageZ);
            Shard shard = shards[(int) HashCommon.murmurHash3(key) & (SHARDS - 1)];
            // 每次只持有一把锁，最多计算一页中的一行。等待者可中断，失败的坐标由下一请求重试。
            try {
                shard.lock.lockInterruptibly();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CancellationException("等待开局粗高度时被中断");
            }
            try {
                Page page = shard.page(key);
                do {
                    int gridX = request.blockXAt(x) >> 2;
                    output[offset + x] = page.height(gridX, gridZ, sampler);
                    x++;
                } while (x < request.sampleWidth() && (request.blockXAt(x) >> BLOCK_SHIFT) == pageX);
            } finally {
                shard.lock.unlock();
            }
        }
    }

    private static final class Shard {
        final ReentrantLock lock = new ReentrantLock();
        final Long2ObjectLinkedOpenHashMap<Page> pages = new Long2ObjectLinkedOpenHashMap<>();

        Page page(long key) {
            Page page = pages.getAndMoveToLast(key);
            if (page == null) {
                if (pages.size() == PAGES_PER_SHARD) pages.removeFirst();
                page = new Page();
                pages.put(key, page);
            }
            return page;
        }
    }

    private static final class Page {
        final int[] heights = new int[SIDE * SIDE];
        final int[] ready = new int[SIDE];

        int height(int gridX, int gridZ, FastHeightSampler sampler) {
            int localX = gridX & (SIDE - 1);
            int localZ = gridZ & (SIDE - 1);
            int index = localZ * SIDE + localX;
            int bit = 1 << localX;
            if ((ready[localZ] & bit) == 0) {
                heights[index] = sampler.computeAlignedHeight(gridX << 2, gridZ << 2);
                ready[localZ] |= bit;
            }
            return heights[index];
        }
    }
}
