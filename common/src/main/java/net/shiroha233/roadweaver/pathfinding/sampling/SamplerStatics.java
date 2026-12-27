/* 文件职责：采样器的纯静态辅助 —— 列分桶与网格键、顺序整理、整批清理。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

/** 共享采样器的生命周期、在途等待和坐标分组。瓦片键沿用区块坐标的低位 X、高位 Z。 */
public final class SamplerStatics {
    public static void evictCachedSamples(ServerLevel level) {
        AccurateHeightSampler sampler;
        synchronized (AccurateHeightSampler.SHARED_SAMPLERS) {
            sampler = AccurateHeightSampler.SHARED_SAMPLERS.get(level);
        }
        if (sampler != null) sampler.evictCachedSamples();
    }

    public static void clearForLevel(ServerLevel level) {
        if (level == null) {
            return;
        }
        AccurateHeightSampler sampler;
        synchronized (AccurateHeightSampler.SHARED_SAMPLERS) {
            sampler = AccurateHeightSampler.SHARED_SAMPLERS.remove(level);
        }
        if (sampler != null) {
            sampler.closeInternal();
        }
    }

    public static void clearAll() {
        List<AccurateHeightSampler> samplers;
        synchronized (AccurateHeightSampler.SHARED_SAMPLERS) {
            samplers = new ArrayList<>(AccurateHeightSampler.SHARED_SAMPLERS.values());
            AccurateHeightSampler.SHARED_SAMPLERS.clear();
        }
        for (AccurateHeightSampler sampler : samplers) {
            sampler.closeInternal();
        }
    }

    /** 整批认领已同时在途，共用一个等待期限。到期仍接收已完成项，只撤回尚未完成的原认领。 */
    static <T> void joinWaiting(Map<Long, CompletableFuture<T>> waiting,
                                ConcurrentHashMap<Long, CompletableFuture<T>> coalescer,
                                long timeoutMs, BiConsumer<Long, T> completed) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        for (var entry : waiting.entrySet()) {
            try {
                long remaining = Math.max(0, deadline - System.nanoTime());
                completed.accept(entry.getKey(), entry.getValue().get(remaining, TimeUnit.NANOSECONDS));
            } catch (TimeoutException timedOut) {
                coalescer.remove(entry.getKey(), entry.getValue());
            } catch (InterruptedException interrupted) {
                // 取消仅属于当前等待线程，共用瓦片的所有者和其他路线仍需拿到结果。
                Thread.currentThread().interrupt();
                throw new CancellationException("等待精确采样时被中断");
            } catch (ExecutionException failure) {
                Throwable cause = failure.getCause();
                if (cause instanceof RuntimeException runtime) throw runtime;
                if (cause instanceof Error error) throw error;
                throw new IllegalStateException("精确采样失败", cause);
            }
        }
    }

    public static long inFlightTimeoutMs() {
        try {
            return Math.max(100, Math.min(30_000,
                    ConfigService.get().planning().samplingInFlightTimeoutMs()));
        } catch (Throwable ignored) {
            return 3_000L;
        }
    }

    /** 调度前已按平面列去重，各瓦片只需保留首次遇到的列序。 */
    static Map<Long, List<BlockPos>> groupColumnsByTile(Map<Long, BlockPos> positions) {
        var grouped = new LinkedHashMap<Long, List<BlockPos>>();
        for (BlockPos position : positions.values()) {
            long tileKey = tileKey(position.getX(), position.getZ());
            grouped.computeIfAbsent(tileKey, ignored -> new ArrayList<>()).add(position);
        }
        return grouped;
    }

    public static long tileKey(int blockX, int blockZ) {
        return ChunkPos.asLong(Math.floorDiv(blockX, 256), Math.floorDiv(blockZ, 256));
    }

    public static AccurateHeightSample sampleFromChunk(AccurateHeightChunk chunk, int blockX, int blockZ) {
        return new AccurateHeightSample(
                chunk.worldSurfaceWg(blockX, blockZ),
                chunk.oceanFloorWg(blockX, blockZ),
                chunk.motionBlockingNoLeaves(blockX, blockZ));
    }

    public static Map<Long, AccurateHeightChunk> orderedChunks(Collection<Long> order,
                                                                Map<Long, AccurateHeightChunk> chunks) {
        LinkedHashMap<Long, AccurateHeightChunk> ordered = new LinkedHashMap<>(order.size());
        for (long key : order) {
            AccurateHeightChunk chunk = chunks.get(key);
            if (chunk != null) {
                ordered.put(key, chunk);
            }
        }
        return Collections.unmodifiableMap(ordered);
    }

}
