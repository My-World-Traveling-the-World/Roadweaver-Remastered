/* 文件职责：粗地形瓦片的缓存与淘汰。 */
package net.shiroha233.roadweaver.pathfinding.terrain.region;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.persistence.files.CoarseTerrainTileFileStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 粗采样地形瓦片内存缓存和持久化加载入口。
 */
public final class CoarseTerrainTileCache {
    private CoarseTerrainTileCache() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int MEMORY_CAPACITY = RoadConstants.COARSE_TERRAIN_TILE_CACHE_MAX_ENTRIES;
    private static final int MEMORY_SHARD_COUNT = 16;
    private static final int DEFAULT_IN_FLIGHT_TIMEOUT_MS = 3_000;
    private record PendingLoad(Thread owner, CompletableFuture<CoarseTerrainTile> result) {}

    /** 在途表与内存瓦片一起换代，请求从入口到发布始终持有同一世界会话。 */
    private static final class CacheState {
        final ConcurrentHashMap<CoarseTerrainTileKey, PendingLoad> inFlight =
                new ConcurrentHashMap<>();
        final ConcurrentHashMap<CoarseTerrainTileKey, Integer> activeLoaders = new ConcurrentHashMap<>();
        final LinkedHashMap<CoarseTerrainTileKey, CoarseTerrainTile>[] shards = createMemoryShards();
    }
    private static volatile CacheState state = new CacheState();
    private static final AtomicLong TIMING_MEMORY_HITS = new AtomicLong();
    private static final AtomicLong TIMING_DISK_HITS = new AtomicLong();
    private static final AtomicLong TIMING_SAMPLED = new AtomicLong();
    private static final AtomicLong TIMING_IN_FLIGHT_WAITS = new AtomicLong();
    private static final AtomicLong TIMING_IN_FLIGHT_TIMEOUTS = new AtomicLong();
    private static final AtomicLong TIMING_IN_FLIGHT_TAKEOVERS = new AtomicLong();
    private static final AtomicLong TIMING_DUPLICATE_LOADS = new AtomicLong();
    private static final AtomicLong TIMING_DISK_LOAD_NANOS = new AtomicLong();
    private static final AtomicLong TIMING_SAMPLE_NANOS = new AtomicLong();
    private static final AtomicLong TIMING_SAVE_NANOS = new AtomicLong();
    private static final ThreadLocal<java.util.Set<CoarseTerrainTileKey>> OWNED_KEYS =
            ThreadLocal.withInitial(java.util.HashSet::new);

    private enum AwaitOutcome { COMPLETED, TAKE_OVER, FAILED }

    private record AwaitResult(AwaitOutcome outcome, CoarseTerrainTile tile) {}

    public record TimingSnapshot(long memoryHits,
                                 long diskHits,
                                 long sampled,
                                 long inFlightWaits,
                                 long inFlightTimeouts,
                                 long inFlightTakeovers,
                                 long duplicateLoads,
                                 long diskLoadNanos,
                                 long sampleNanos,
                                 long saveNanos) {
        public TimingSnapshot minus(TimingSnapshot before) {
            if (before == null) return this;
            return new TimingSnapshot(
                    Math.max(0L, memoryHits - before.memoryHits),
                    Math.max(0L, diskHits - before.diskHits),
                    Math.max(0L, sampled - before.sampled),
                    Math.max(0L, inFlightWaits - before.inFlightWaits),
                    Math.max(0L, inFlightTimeouts - before.inFlightTimeouts),
                    Math.max(0L, inFlightTakeovers - before.inFlightTakeovers),
                    Math.max(0L, duplicateLoads - before.duplicateLoads),
                    Math.max(0L, diskLoadNanos - before.diskLoadNanos),
                    Math.max(0L, sampleNanos - before.sampleNanos),
                    Math.max(0L, saveNanos - before.saveNanos));
        }
    }

    public static TimingSnapshot timingSnapshot() {
        return new TimingSnapshot(
                TIMING_MEMORY_HITS.get(), TIMING_DISK_HITS.get(), TIMING_SAMPLED.get(),
                TIMING_IN_FLIGHT_WAITS.get(), TIMING_IN_FLIGHT_TIMEOUTS.get(),
                TIMING_IN_FLIGHT_TAKEOVERS.get(), TIMING_DUPLICATE_LOADS.get(),
                TIMING_DISK_LOAD_NANOS.get(), TIMING_SAMPLE_NANOS.get(), TIMING_SAVE_NANOS.get());
    }

    public static CoarseTerrainTile getOrLoad(ServerLevel level, CoarseTerrainTileKey key) {
        if (level == null || key == null) return null;

        CacheState request = state;
        CoarseTerrainTile cached = getMemory(request, key);
        if (cached != null) {
            TIMING_MEMORY_HITS.incrementAndGet();
            SamplingTelemetry.recordTileMemoryHit();
            return cached;
        }
        return coordinateInFlight(request, key, () -> loadOrSample(request, level, key));
    }

    /** 只读核对首轮视图。必须按本轮走廊列出所需瓦片，首轮加载不全也要重试。 */
    public static boolean matchesRoadDisks(CoarseTerrainRegion.SolveTerrain terrain, CoarseRegionBounds window,
            List<CoarseTerrainRegionSampler.Corridor> corridors, int radius) {
        var bounds = CoarseTerrainRegionSampler.roadDiskBounds(window, corridors, radius);
        if (!terrain.bounds().equals(bounds)) return false;
        int size = CoarseTerrainRegionSampler.resolveTileSizeChunks(bounds.step(), true);
        var keys = CoarseTerrainRegionSampler.roadDiskTileKeys(bounds, size, corridors, radius);
        if (keys.size() != terrain.tileRevisions().size()) return false;
        var request = state;
        for (var key : keys) {
            ensureCurrentGeneration(request);
            var tile = getMemory(request, key);
            if (tile == null || tile.solveId() != terrain.tileRevisions().getOrDefault(key, -1L)) return false;
        }
        return state == request;
    }

    /**
     * 首路从联合批次拆出后，允许重新拼出首轮的同一份稀疏地形，避免少了邻路瓦片就重搜全部村口。
     * 要求当前走廊完整且版本相同，外围片也必须仍在本代内存。任何一片失效就退回本轮视图。
     */
    public static CoarseTerrainRegion restoreCoveringView(CoarseTerrainRegion current,
            CoarseTerrainRegion.SolveTerrain captured, List<CoarseTerrainRegionSampler.Corridor> corridors, int radius) {
        var outer = captured.bounds();
        var inner = current.bounds();
        if (captured.seaLevel() != current.seaLevel() || outer.step() != inner.step()
                || !outer.dimensionId().equals(inner.dimensionId())
                || !outer.contains(inner.minX(), inner.minZ()) || !outer.contains(inner.maxX(), inner.maxZ())) {
            return current;
        }
        var revisions = captured.tileRevisions();
        var requested = current.solveTerrain().tileRevisions();
        if (revisions.size() < requested.size() || revisions.size() == requested.size() && outer.equals(inner)) {
            return current;
        }
        int size = CoarseTerrainRegionSampler.resolveTileSizeChunks(inner.step(), true);
        var required = CoarseTerrainRegionSampler.roadDiskTileKeys(inner, size, corridors, radius);
        if (!requested.keySet().containsAll(required) || !revisions.entrySet().containsAll(requested.entrySet())) {
            return current;
        }
        var request = state;
        var tiles = new LinkedHashMap<CoarseTerrainTileKey, CoarseTerrainTile>();
        for (var entry : revisions.entrySet()) {
            ensureCurrentGeneration(request);
            var tile = getMemory(request, entry.getKey());
            if (tile == null || tile.solveId() != entry.getValue()) return current;
            tiles.put(entry.getKey(), tile);
        }
        ensureCurrentGeneration(request);
        return new CoarseTerrainRegion(outer, captured.seaLevel(), tiles, current.verticalSampleStep());
    }

    /** 同键请求共享结果，轮询检查取消和世界换代，只有失去执行线程的认领才允许接管。 */
    static CoarseTerrainTile coordinateInFlight(CoarseTerrainTileKey key,
                                                Supplier<CoarseTerrainTile> loader) {
        return coordinateInFlight(state, key, loader);
    }

    private static CoarseTerrainTile coordinateInFlight(CacheState request, CoarseTerrainTileKey key,
                                                       Supplier<CoarseTerrainTile> loader) {
        ensureCurrentGeneration(request);
        CompletableFuture<CoarseTerrainTile> future = new CompletableFuture<>();
        PendingLoad pending = new PendingLoad(Thread.currentThread(), future);
        boolean takeover = false;
        while (true) {
            PendingLoad existing = request.inFlight.putIfAbsent(key, pending);
            if (existing == null) {
                if (takeover) TIMING_IN_FLIGHT_TAKEOVERS.incrementAndGet();
                break;
            }
            if (OWNED_KEYS.get().contains(key)) {
                // 同线程递归会等待自己的future，应立即失败。
                throw new IllegalStateException("recursive coarse tile request on the same thread: " + key);
            }
            AwaitResult awaited = awaitExisting(request, key, existing);
            switch (awaited.outcome()) {
                case COMPLETED:
                    return awaited.tile();
                case FAILED:
                    return null;
                case TAKE_OVER:
                    takeover = true;
            }
        }

        OWNED_KEYS.get().add(key);
        boolean loaderStarted = false;
        try {
            ensureCurrentGeneration(request);
            if (beginLoader(request, key) > 1) {
                TIMING_DUPLICATE_LOADS.incrementAndGet();
            }
            loaderStarted = true;
            CoarseTerrainTile loaded = loader.get();
            ensureCurrentGeneration(request);
            future.complete(loaded);
            return loaded;
        } catch (CancellationException cancelled) {
            future.completeExceptionally(cancelled);
            throw cancelled;
        } catch (Throwable t) {
            future.completeExceptionally(t);
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(t);
            LOGGER.warn("加载粗采样地形瓦片失败 tile=[{},{}]", key.tileX(), key.tileZ(), t);
            return null;
        } finally {
            if (loaderStarted) finishLoader(request, key);
            OWNED_KEYS.get().remove(key);
            request.inFlight.remove(key, pending);
        }
    }

    private static AwaitResult awaitExisting(CacheState request, CoarseTerrainTileKey key,
                                             PendingLoad existing) {
        TIMING_IN_FLIGHT_WAITS.incrementAndGet();
        long timeoutMs = inFlightTimeoutMs();
        while (true) {
            ensureCurrentGeneration(request);
            long waitNanos = Math.min(TimeUnit.MILLISECONDS.toNanos(timeoutMs),
                    ConnectionRecoveryBudget.tileWaitNanos());
            try {
                CoarseTerrainTile tile = existing.result().get(waitNanos, TimeUnit.NANOSECONDS);
                ensureCurrentGeneration(request);
                return new AwaitResult(AwaitOutcome.COMPLETED, tile);
            } catch (TimeoutException timedOut) {
                TIMING_IN_FLIGHT_TIMEOUTS.incrementAndGet();
                // 只结束当前连接的等待，其他连接仍共享原加载者及其结果。
                if (ConnectionRecoveryBudget.tileWaitNanos() <= 0L) {
                    RouteFailureScope.note(RouteFailureScope.Reason.DEADLINE);
                    return new AwaitResult(AwaitOutcome.FAILED, null);
                }
                // 精采本身可耗时数十秒。等待间隔只用于检查状态，不能据此判定仍存活的加载者失活。
                if (!existing.owner().isAlive() && request.inFlight.remove(key, existing)) {
                    existing.result().completeExceptionally(new CancellationException("粗瓦片加载线程已退出"));
                    return new AwaitResult(AwaitOutcome.TAKE_OVER, null);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CancellationException("等待粗采样瓦片时被中断");
            } catch (Throwable failed) {
                net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failed);
                // 加载异常沿用未命中契约，原加载者退出后允许下一次请求重新认领。
                return new AwaitResult(AwaitOutcome.FAILED, null);
            }
        }
    }

    static long inFlightTimeoutMs() {
        try {
            return Math.max(100, Math.min(30_000,
                    ConfigService.get().planning().samplingInFlightTimeoutMs()));
        } catch (Throwable ignored) {
            return DEFAULT_IN_FLIGHT_TIMEOUT_MS;
        }
    }

    /**
     * 释放所有缓存。用新实例替换而非 clear()，确保内部 table 数组被 GC 回收；
     * 换代后旧代任务通过 ensureCurrentGeneration 直接取消。
     */
    public static void clearAll() {
        CacheState previous = state;
        state = new CacheState();
        previous.inFlight.values().forEach(pending -> pending.result().cancel(false));
    }

    @SuppressWarnings("unchecked")
    private static LinkedHashMap<CoarseTerrainTileKey, CoarseTerrainTile>[] createMemoryShards() {
        int perShardCapacity = Math.max(8, MEMORY_CAPACITY / MEMORY_SHARD_COUNT);
        LinkedHashMap<CoarseTerrainTileKey, CoarseTerrainTile>[] shards =
                new LinkedHashMap[MEMORY_SHARD_COUNT];
        for (int i = 0; i < MEMORY_SHARD_COUNT; i++) {
            shards[i] = new LinkedHashMap<>(perShardCapacity * 2, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<CoarseTerrainTileKey, CoarseTerrainTile> eldest) {
                    return size() > perShardCapacity;
                }
            };
        }
        return shards;
    }

    private static LinkedHashMap<CoarseTerrainTileKey, CoarseTerrainTile> shardFor(CacheState request, CoarseTerrainTileKey key) {
        LinkedHashMap<CoarseTerrainTileKey, CoarseTerrainTile>[] shards = request.shards;
        return shards[Math.floorMod(key.hashCode(), shards.length)];
    }

    private static CoarseTerrainTile loadOrSample(CacheState request, ServerLevel level, CoarseTerrainTileKey key) {
        ensureCurrentGeneration(request);
        CoarseTerrainTile cached = getMemory(request, key);
        if (cached != null) return cached;

        long diskStartedAt = System.nanoTime();
        CoarseTerrainTile stored = CoarseTerrainTileFileStorage.loadTile(level, key);
        TIMING_DISK_LOAD_NANOS.addAndGet(System.nanoTime() - diskStartedAt);
        if (stored != null) {
            ensureCurrentGeneration(request);
            TIMING_DISK_HITS.incrementAndGet();
            SamplingTelemetry.recordTileDiskHit();
            putMemory(request, key, stored);
            return stored;
        }

        long sampleStartedAt = System.nanoTime();
        CoarseTerrainTile sampled = CoarseTerrainTileSampler.sample(level, key);
        TIMING_SAMPLE_NANOS.addAndGet(System.nanoTime() - sampleStartedAt);
        if (sampled != null) {
            ensureCurrentGeneration(request);
            TIMING_SAMPLED.incrementAndGet();
            SamplingTelemetry.recordTileSampled();
            long saveStartedAt = System.nanoTime();
            CoarseTerrainTileFileStorage.saveTile(level, sampled);
            TIMING_SAVE_NANOS.addAndGet(System.nanoTime() - saveStartedAt);
            putMemory(request, key, sampled);
        }
        return sampled;
    }

    private static void ensureCurrentGeneration(CacheState request) {
        net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
        if (state != request) {
            throw new CancellationException("Coarse terrain cache generation changed");
        }
    }

    private static CoarseTerrainTile getMemory(CacheState request, CoarseTerrainTileKey key) {
        LinkedHashMap<CoarseTerrainTileKey, CoarseTerrainTile> shard = shardFor(request, key);
        synchronized (shard) {
            return shard.get(key);
        }
    }

    private static void putMemory(CacheState request, CoarseTerrainTileKey key, CoarseTerrainTile tile) {
        LinkedHashMap<CoarseTerrainTileKey, CoarseTerrainTile> shard = shardFor(request, key);
        synchronized (shard) {
            ensureCurrentGeneration(request);
            shard.put(key, tile);
        }
    }

    private static int beginLoader(CacheState request, CoarseTerrainTileKey key) {
        return request.activeLoaders.compute(key, (ignored, active) -> active == null ? 1 : active + 1);
    }

    private static void finishLoader(CacheState request, CoarseTerrainTileKey key) {
        request.activeLoaders.computeIfPresent(key, (ignored, active) -> active <= 1 ? null : active - 1);
    }
}
