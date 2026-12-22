/* 文件职责：按固定地形瓦片并行构建规划区域的粗采样视图。 */
package net.shiroha233.roadweaver.pathfinding.terrain.region;

import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PerformanceConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.util.TaskFailures;
import java.util.concurrent.CancellationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 构建规划区域级粗采样视图。
 */
public final class CoarseTerrainRegionSampler {
    private CoarseTerrainRegionSampler() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final AtomicReference<ThreadPoolExecutor> TILE_EXECUTOR = new AtomicReference<>();
    private static final java.util.Set<Future<?>> ACTIVE_LOADS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final AtomicLong TILE_THREAD_SEQ = new AtomicLong(1L);
    private static final AtomicLong REGION_LOG_SEQ = new AtomicLong();
    private static final AtomicInteger LAST_PARALLELISM_LOGGED = new AtomicInteger(-1);

    public static CoarseTerrainRegion sample(ServerLevel level,
                                             int minBlockX,
                                             int minBlockZ,
                                             int maxBlockX,
                                             int maxBlockZ,
                                             int step) {
        return sample(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ, step,
                CoarseTerrainSamplingProgress.NONE);
    }

    public static CoarseTerrainRegion sample(ServerLevel level,
                                             int minBlockX,
                                             int minBlockZ,
                                             int maxBlockX,
                                             int maxBlockZ,
                                             int step,
                                             CoarseTerrainSamplingProgress progress) {
        var bounds = alignedBounds(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ, step);
        return sampleRoadDisks(level, bounds, progress, List.of(), 0);
    }

    public record Corridor(int fromX, int fromZ, int toX, int toZ) {}

    /** 只加载搜索遇到的几个空瓦片，与首轮地形共享已完成的瓦片。 */
    public static CoarseTerrainRegion sampleMissing(ServerLevel level, CoarseTerrainRegion.MissingTiles missing) {
        if (missing.size() == 0) return null;
        var extra = loadTiles(level, missing.keys(), CoarseTerrainSamplingProgress.NONE);
        return extra.isEmpty() ? null : missing.join(extra);
    }

    public static CoarseRegionBounds alignedBounds(ServerLevel level, int minBlockX, int minBlockZ,
            int maxBlockX, int maxBlockZ, int step) {
        if (level == null) {
            throw new IllegalArgumentException("level must not be null");
        }
        return CoarseRegionBounds.aligned(level.dimension().location(), minBlockX, minBlockZ, maxBlockX, maxBlockZ,
                Math.max(RoadConstants.PATH_GRID_STEP_MIN, step));
    }

    /** 兼容按矩形坐标指定首轮采样范围的调用方。 */
    public static CoarseTerrainRegion sampleRoadDisks(ServerLevel level, int minBlockX, int minBlockZ,
            int maxBlockX, int maxBlockZ, int step, CoarseTerrainSamplingProgress progress,
            List<Corridor> corridors, int radius) {
        var bounds = alignedBounds(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ, step);
        return sampleRoadDisks(level, bounds, progress, corridors, radius);
    }

    /** 单条重试只需两端坐标，接坡外扩与直径圆由批量入口一并计算。 */
    public static CoarseTerrainRegion sampleRoadDisk(ServerLevel level, Corridor corridor, int step, int radius) {
        var bounds = alignedBounds(level, corridor.fromX(), corridor.fromZ(), corridor.toX(), corridor.toZ(), step);
        return sampleRoadDisks(level, bounds, CoarseTerrainSamplingProgress.NONE, List.of(corridor), radius);
    }

    public static CoarseTerrainRegion sampleRoadDisks(ServerLevel level, CoarseRegionBounds requestBounds,
            CoarseTerrainSamplingProgress progress, List<Corridor> corridors, int radius) {
        if (!level.dimension().location().equals(requestBounds.dimensionId())) {
            throw new IllegalArgumentException("coarse region dimension does not match level");
        }
        CoarseTerrainSamplingProgress progressSink = progress == null
                ? CoarseTerrainSamplingProgress.NONE
                : progress;
        CoarseRegionBounds bounds = roadDiskBounds(requestBounds, corridors, radius);
        boolean initialGeneration = InitialGenManager.isActive()
                || RuntimeLoadPolicy.isChunkyPreflightActive();
        int tileChunks = resolveTileSizeChunks(bounds.step(), initialGeneration);
        List<CoarseTerrainTileKey> keys = corridors.isEmpty() ? collectTileKeys(bounds, tileChunks)
                : roadDiskTileKeys(bounds, tileChunks, corridors, radius);
        if (keys.size() > RoadConstants.COARSE_REGION_MAX_TILES) {
            throw new IllegalArgumentException("coarse region tile count too large: " + keys.size());
        }
        // 稀疏视图的实际采样进度按瓦片记账，矩形只作为坐标边界。
        progressSink.onPlan(keys.size(), corridors.isEmpty() || keys.isEmpty() ? bounds.sampleCount()
                : (long) keys.size() * expandedSamplesPerTile(tileChunks, bounds.step()));
        logRegionLoad(bounds, keys.size(), tileChunks, initialGeneration);

        var tiles = loadRegionTiles(level, keys, progressSink, initialGeneration);
        if (tiles.isEmpty()) {
            throw new IllegalArgumentException("coarse region has no terrain tiles");
        }
        return new CoarseTerrainRegion(bounds, level.getSeaLevel(), tiles,
                net.shiroha233.roadweaver.pathfinding.sampling.FastHeightSampler.verticalSampleStep(level));
    }

    private static Map<CoarseTerrainTileKey, CoarseTerrainTile> loadRegionTiles(ServerLevel level,
            List<CoarseTerrainTileKey> keys, CoarseTerrainSamplingProgress progressSink, boolean initialGeneration) {
        CoarseTerrainTileCache.TimingSnapshot timingBefore = CoarseTerrainTileCache.timingSnapshot();
        CoarseTerrainTileSampler.TimingSnapshot samplerTimingBefore = CoarseTerrainTileSampler.timingSnapshot();
        long loadStartedAt = System.nanoTime();
        Map<CoarseTerrainTileKey, CoarseTerrainTile> tiles = loadTiles(level, keys, progressSink);
        long loadNanos = System.nanoTime() - loadStartedAt;
        CoarseTerrainTileCache.TimingSnapshot timing =
                CoarseTerrainTileCache.timingSnapshot().minus(timingBefore);
        CoarseTerrainTileSampler.TimingSnapshot samplerTiming =
                CoarseTerrainTileSampler.timingSnapshot().minus(samplerTimingBefore);
        LOGGER.info("【粗地形瓦片读取、计算和持久化耗时】 " + "RoadWeaver coarse terrain load timing: phase={} tiles={} resolved={} memoryHits={} diskHits={} sampled={} inFlightWaits={} inFlightTimeouts={} inFlightTakeovers={} duplicateLoads={} diskLoadWorkerMs={} sampleWorkerMs={} persistWorkerMs={} heightBatchWorkerMs={} biomeWorkerMs={} nearWaterWorkerMs={} wallMs={}",
                initialGeneration ? "initial" : "runtime", keys.size(), tiles.size(),
                timing.memoryHits(), timing.diskHits(), timing.sampled(),
                timing.inFlightWaits(), timing.inFlightTimeouts(),
                timing.inFlightTakeovers(), timing.duplicateLoads(),
                nanosToMillis(timing.diskLoadNanos()), nanosToMillis(timing.sampleNanos()),
                nanosToMillis(timing.saveNanos()), nanosToMillis(samplerTiming.heightBatchNanos()),
                nanosToMillis(samplerTiming.biomeNanos()), nanosToMillis(samplerTiming.nearWaterNanos()),
                nanosToMillis(loadNanos));
        return tiles;
    }

    static List<CoarseTerrainTileKey> corridorTileKeys(CoarseRegionBounds bounds, int tileChunks,
            List<Corridor> corridors, int radius) {
        int size = tileChunks * RoadConstants.CHUNK_SIZE_BLOCKS;
        var keys = new java.util.LinkedHashSet<CoarseTerrainTileKey>();
        // 用瓦片外接圆做保守筛选。与胶囊相交的整个瓦片都保留，转角和负坐标不会漏。
        double reach = radius + Math.hypot(size * 0.5, size * 0.5);
        for (Corridor line : corridors) {
            int loX = Math.max(bounds.minX(), Math.min(line.fromX(), line.toX()) - radius);
            int hiX = Math.min(bounds.maxX(), Math.max(line.fromX(), line.toX()) + radius);
            int loZ = Math.max(bounds.minZ(), Math.min(line.fromZ(), line.toZ()) - radius);
            int hiZ = Math.min(bounds.maxZ(), Math.max(line.fromZ(), line.toZ()) + radius);
            if (loX > hiX || loZ > hiZ) continue;
            double dx = (double) line.toX() - line.fromX(), dz = (double) line.toZ() - line.fromZ();
            double length2 = dx * dx + dz * dz;
            for (int z = Math.floorDiv(loZ, size); z <= Math.floorDiv(hiZ, size); z++) {
                for (int x = Math.floorDiv(loX, size); x <= Math.floorDiv(hiX, size); x++) {
                    double px = (x + 0.5) * size - line.fromX(), pz = (z + 0.5) * size - line.fromZ();
                    double t = length2 == 0 ? 0 : Math.clamp((px * dx + pz * dz) / length2, 0, 1);
                    double ox = px - t * dx, oz = pz - t * dz;
                    if (ox * ox + oz * oz <= reach * reach) {
                        keys.add(CoarseTerrainTileKey.forBlock(bounds.dimensionId(), x * size, z * size,
                                bounds.step(), tileChunks));
                    }
                }
            }
        }
        return List.copyOf(keys);
    }

    static CoarseRegionBounds roadDiskBounds(CoarseRegionBounds request, List<Corridor> corridors, int radius) {
        if (corridors.isEmpty()) return request;
        int minX = request.minX(), minZ = request.minZ(), maxX = request.maxX(), maxZ = request.maxZ();
        // 规划矩形只包含连线端点时，圆会伸出边界。保留原接入范围，再把圆纳入视图。
        for (var line : corridors) {
            var disk = new DiameterDisk(line);
            minX = Math.min(minX, Math.min(disk.minX(), Math.min(line.fromX(), line.toX()) - radius));
            minZ = Math.min(minZ, Math.min(disk.minZ(), Math.min(line.fromZ(), line.toZ()) - radius));
            maxX = Math.max(maxX, Math.max(disk.maxX(), Math.max(line.fromX(), line.toX()) + radius));
            maxZ = Math.max(maxZ, Math.max(disk.maxZ(), Math.max(line.fromZ(), line.toZ()) + radius));
        }
        return CoarseRegionBounds.aligned(request.dimensionId(), minX, minZ, maxX, maxZ, request.step());
    }

    static List<CoarseTerrainTileKey> roadDiskTileKeys(CoarseRegionBounds bounds, int tileChunks,
                                                      List<Corridor> corridors, int radius) {
        // 保留村口接坡原走廊，整批合并瓦片，交叉的圆只向缓存请求一次。
        var keys = new java.util.LinkedHashSet<>(corridorTileKeys(bounds, tileChunks, corridors, radius));
        for (var line : corridors) {
            var disk = new DiameterDisk(line);
            // 圆已全在原走廊里，短线无需继续枚举。
            if (disk.radius() > radius) addDiskTiles(bounds, tileChunks, disk, keys);
        }
        return List.copyOf(keys);
    }

    private static void addDiskTiles(CoarseRegionBounds bounds, int tileChunks, DiameterDisk disk,
                                     java.util.Set<CoarseTerrainTileKey> keys) {
        int size = tileChunks * RoadConstants.CHUNK_SIZE_BLOCKS;
        int loX = Math.max(bounds.minX(), disk.minX());
        int hiX = Math.min(bounds.maxX(), disk.maxX());
        int loZ = Math.max(bounds.minZ(), disk.minZ());
        int hiZ = Math.min(bounds.maxZ(), disk.maxZ());
        if (loX > hiX || loZ > hiZ) return;
        double radiusSquared = disk.radius() * disk.radius();
        // 只请求与圆相交的瓦片。边缘整片复用现有缓存，避免为每个圆重复采样。
        for (int z = Math.floorDiv(loZ, size); z <= Math.floorDiv(hiZ, size); z++) {
            int tileZ = z * size;
            double dz = disk.z() - Math.clamp(disk.z(), tileZ, tileZ + size);
            for (int x = Math.floorDiv(loX, size); x <= Math.floorDiv(hiX, size); x++) {
                int tileX = x * size;
                double dx = disk.x() - Math.clamp(disk.x(), tileX, tileX + size);
                if (dx * dx + dz * dz <= radiusSquared) {
                    keys.add(CoarseTerrainTileKey.forBlock(bounds.dimensionId(), tileX, tileZ, bounds.step(), tileChunks));
                }
            }
        }
    }

    private record DiameterDisk(double x, double z, double radius) {
        DiameterDisk(Corridor line) {
            this((line.fromX() + (double) line.toX()) * 0.5, (line.fromZ() + (double) line.toZ()) * 0.5,
                    Math.hypot((double) line.toX() - line.fromX(), (double) line.toZ() - line.fromZ()) * 0.5);
        }

        int minX() { return (int) Math.floor(x - radius); }
        int maxX() { return (int) Math.ceil(x + radius); }
        int minZ() { return (int) Math.floor(z - radius); }
        int maxZ() { return (int) Math.ceil(z + radius); }
    }

    private static Map<CoarseTerrainTileKey, CoarseTerrainTile> loadTiles(ServerLevel level,
                                                                          List<CoarseTerrainTileKey> keys,
                                                                          CoarseTerrainSamplingProgress progress) {
        int parallelism = resolveTileLoadParallelism(keys.size());
        // 调用线程已持粗算许可时，子线程再申请同一单位会死锁；改走当前线程串行加载。
        if (parallelism <= 1 || net.shiroha233.roadweaver.runtime.BackgroundCpuWork.isHoldingCoarseUnit()) {
            return loadTilesSequentially(level, keys, progress);
        }
        return loadTilesInParallel(level, keys, parallelism, progress);
    }

    private static void logRegionLoad(CoarseRegionBounds bounds,
                                      int tileCount,
                                      int tileSizeChunks,
                                      boolean initialGeneration) {
        long seq = REGION_LOG_SEQ.incrementAndGet();
        if (seq <= 8 || tileCount >= 1024) {
            int expandedSamples = expandedSamplesPerTile(tileSizeChunks, bounds.step());
            LOGGER.info("【粗地形采样批次规模】 " + "RoadWeaver coarse terrain batches: phase={} radiusApproxChunks={} tiles={} tileSizeChunks={} samples={} step={} expandedSamplesPerTile={} maxTiles={}",
                    initialGeneration ? "initial" : "runtime",
                    approximateRadiusChunks(bounds),
                    tileCount,
                    tileSizeChunks,
                    bounds.sampleCount(),
                    bounds.step(),
                    expandedSamples,
                    RoadConstants.COARSE_REGION_MAX_TILES);
        }
    }

    private static int approximateRadiusChunks(CoarseRegionBounds bounds) {
        int diameterBlocks = Math.max(bounds.maxX() - bounds.minX(), bounds.maxZ() - bounds.minZ());
        return Math.max(1, Math.floorDiv(diameterBlocks, RoadConstants.CHUNK_SIZE_BLOCKS * 2));
    }

    private static long nanosToMillis(long nanos) {
        return Math.max(0L, nanos) / 1_000_000L;
    }

    private static List<CoarseTerrainTileKey> collectTileKeys(CoarseRegionBounds bounds, int tileSizeChunks) {
        ArrayList<CoarseTerrainTileKey> keys = new ArrayList<>();
        CoarseTerrainTileKey min = CoarseTerrainTileKey.forBlock(
                bounds.dimensionId(), bounds.minX(), bounds.minZ(), bounds.step(), tileSizeChunks);
        CoarseTerrainTileKey max = CoarseTerrainTileKey.forBlock(
                bounds.dimensionId(), bounds.maxX(), bounds.maxZ(), bounds.step(), tileSizeChunks);
        for (int tileZ = min.tileZ(); tileZ <= max.tileZ(); tileZ++) {
            for (int tileX = min.tileX(); tileX <= max.tileX(); tileX++) {
                keys.add(new CoarseTerrainTileKey(
                        bounds.dimensionId(),
                        tileX,
                        tileZ,
                        tileSizeChunks,
                        bounds.step(),
                        RoadConstants.COARSE_TERRAIN_TILE_SCHEMA_VERSION));
            }
        }
        return keys;
    }

    /**
     * 开局与运行期共用瓦片尺寸，保持缓存键一致。采样精度十二格时按网格对齐使用四十八区块，其余使用三十二区块。
     */
    static int resolveTileSizeChunks(int step, boolean initialGeneration) {
        if (step == 12) {
            return RoadConstants.COARSE_TERRAIN_TILE_SIZE_CHUNKS * 3;
        }
        // 恒定放大两倍。原 `initialGeneration` 分支是缓存键分裂的根因。
        return RoadConstants.COARSE_TERRAIN_TILE_SIZE_CHUNKS * 2;
    }

    static int expandedSamplesPerTile(int tileSizeChunks, int step) {
        int safeStep = Math.max(RoadConstants.PATH_GRID_STEP_MIN, step);
        int tileBlocks = Math.max(1, tileSizeChunks) * RoadConstants.CHUNK_SIZE_BLOCKS;
        int sampleWidth = Math.floorDiv(tileBlocks + safeStep - 1, safeStep) + 1;
        int haloSamples = Math.max(1, Math.floorDiv(
                RoadConstants.COARSE_TERRAIN_TILE_HALO_BLOCKS + safeStep - 1, safeStep));
        int expandedWidth = sampleWidth + haloSamples * 2;
        return Math.multiplyExact(expandedWidth, expandedWidth);
    }

    private static Map<CoarseTerrainTileKey, CoarseTerrainTile> loadTilesSequentially(ServerLevel level,
                                                                                     List<CoarseTerrainTileKey> keys,
                                                                                     CoarseTerrainSamplingProgress progress) {
        HashMap<CoarseTerrainTileKey, CoarseTerrainTile> out = new HashMap<>();
        int completed = 0;
        boolean initialGeneration = InitialGenManager.isActive()
                || RuntimeLoadPolicy.isChunkyPreflightActive();
        for (CoarseTerrainTileKey key : keys) {
            TaskFailures.throwIfInterrupted();
            RuntimeLoadPolicy.beforeBackgroundUnit(initialGeneration);
            TaskFailures.throwIfInterrupted();
            CoarseTerrainTile tile = CoarseTerrainTileCache.getOrLoad(level, key);
            if (tile != null) {
                out.put(key, tile);
            }
            progress.onTileCompleted(++completed, keys.size());
        }
        return out;
    }

    private static Map<CoarseTerrainTileKey, CoarseTerrainTile> loadTilesInParallel(ServerLevel level,
                                                                                   List<CoarseTerrainTileKey> keys,
                                                                                   int parallelism,
                                                                                   CoarseTerrainSamplingProgress progress) {
        HashMap<CoarseTerrainTileKey, CoarseTerrainTile> out = new HashMap<>();
        java.util.concurrent.BlockingQueue<Future<TileLoadResult>> completion = new LinkedBlockingQueue<>();
        var workers = tileExecutor(parallelism);

        int submitted = 0;
        int completed = 0;
        int window = Math.min(parallelism, keys.size());
        List<Future<TileLoadResult>> pending = new ArrayList<>(keys.size());
        boolean initialGeneration = InitialGenManager.isActive()
                || RuntimeLoadPolicy.isChunkyPreflightActive();
        try {
            while (submitted < window) {
                RuntimeLoadPolicy.beforeBackgroundUnit(initialGeneration);
                TaskFailures.throwIfInterrupted();
                pending.add(submitLoad(completion, workers, level, keys.get(submitted++), initialGeneration));
            }
            while (completed < keys.size()) {
                TaskFailures.throwIfInterrupted();
                Future<TileLoadResult> future = completion.take();
                TileLoadResult result = future.get();
                if (result != null && result.tile() != null) {
                    out.put(result.key(), result.tile());
                }
                completed++;
                progress.onTileCompleted(completed, keys.size());
                if (submitted < keys.size()) {
                    RuntimeLoadPolicy.beforeBackgroundUnit(initialGeneration);
                    TaskFailures.throwIfInterrupted();
                    pending.add(submitLoad(completion, workers, level, keys.get(submitted++), initialGeneration));
                }
            }
            return out;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("等待粗采样区域时被中断");
        } catch (ExecutionException failed) {
            TaskFailures.rethrowIfCancelledOrFatal(failed);
            throw new IllegalStateException("粗采样区域中的瓦片加载失败", TaskFailures.unwrap(failed));
        } finally {
            for (var future : pending) {
                if (!future.isDone()) future.cancel(true);
                ACTIVE_LOADS.remove(future);
            }
        }
    }

    private static synchronized Future<TileLoadResult> submitLoad(java.util.concurrent.BlockingQueue<Future<TileLoadResult>> completion,
                                   ThreadPoolExecutor workers,
                                   ServerLevel level,
                                   CoarseTerrainTileKey key,
                                   boolean initialGeneration) {
        if (net.shiroha233.roadweaver.runtime.RoadLifecycle.isStopping()) {
            throw new java.util.concurrent.RejectedExecutionException("道路瓦片采样池正在停止");
        }
        var originRole = ThreadPoolManager.currentTaskRole();
        var submitted = new java.util.concurrent.FutureTask<TileLoadResult>(() -> {
            boolean acquired = RuntimeLoadPolicy.acquireCoarseUnit(initialGeneration, () -> false, originRole);
            if (!acquired) return new TileLoadResult(key, null);
            try {
                TaskFailures.throwIfInterrupted();
                return new TileLoadResult(key, CoarseTerrainTileCache.getOrLoad(level, key));
            } finally {
                RuntimeLoadPolicy.releaseCoarseUnit(initialGeneration);
            }
        }) {
            @Override protected void done() {
                ACTIVE_LOADS.remove(this);
                completion.add(this);
            }
        };
        ACTIVE_LOADS.add(submitted);
        try {
            workers.execute(submitted);
        } catch (RuntimeException | Error rejected) {
            submitted.cancel(false);
            throw rejected;
        }
        return submitted;
    }

    private static int resolveTileLoadParallelism(int tileCount) {
        if (tileCount <= 1) return tileCount;
        int sharedThreads;
        int initialThreads;
        try {
            PerformanceConfig performance = ConfigService.get().performance();
            sharedThreads = ThreadPoolManager.currentTaskRole() == ThreadPoolManager.TaskRole.MAP
                    ? 1
                    : ThreadPoolManager.currentSharedRuntimeThreads();
            initialThreads = ThreadPoolManager.startupCoarseThreadCapacity();
        } catch (Throwable ignored) {
            sharedThreads = Runtime.getRuntime().availableProcessors();
            initialThreads = sharedThreads;
        }
        boolean initialGeneration = InitialGenManager.isActive()
                || RuntimeLoadPolicy.isChunkyPreflightActive();
        int resolved = resolveTileLoadParallelism(
                tileCount, sharedThreads, initialThreads, initialGeneration);
        if (LAST_PARALLELISM_LOGGED.getAndSet(resolved) != resolved) {
            LOGGER.info("【粗地形瓦片实际并行度】 " + "RoadWeaver coarse tile parallelism: phase={} workers={} tiles={}",
                    initialGeneration ? "initial" : "runtime", resolved, tileCount);
        }
        return resolved;
    }

    static int resolveTileLoadParallelism(int tileCount,
                                          int sharedThreads,
                                          int initialThreads,
                                          boolean initialGeneration) {
        if (tileCount <= 1) return Math.max(0, tileCount);
        int configured = initialGeneration ? initialThreads : sharedThreads;
        int workers = Math.max(1, configured);
        int capped = Math.min(workers, RoadConstants.COARSE_REGION_PARALLEL_MAX_THREADS);
        return Math.max(1, Math.min(tileCount, capped));
    }

    /** 停服时取消未执行瓦片并释放独立采样池，下次世界重新创建。 */
    public static synchronized void shutdown() {
        ACTIVE_LOADS.forEach(future -> future.cancel(true));
        ACTIVE_LOADS.clear();
        var previous = TILE_EXECUTOR.getAndSet(null);
        if (previous != null) {
            for (var task : previous.shutdownNow()) {
                if (task instanceof Future<?> future) future.cancel(false);
            }
        }
    }

    private static ThreadPoolExecutor tileExecutor(int parallelism) {
        if (net.shiroha233.roadweaver.runtime.RoadLifecycle.isStopping()) {
            throw new java.util.concurrent.RejectedExecutionException("道路瓦片采样池正在停止");
        }
        int threads = Math.max(1, Math.min(RoadConstants.COARSE_REGION_PARALLEL_MAX_THREADS, parallelism));
        ThreadPoolExecutor current = TILE_EXECUTOR.get();
        if (current != null && !current.isShutdown()) {
            resizeExecutor(current, threads);
            return current;
        }
        synchronized (CoarseTerrainRegionSampler.class) {
            if (net.shiroha233.roadweaver.runtime.RoadLifecycle.isStopping()) {
                throw new java.util.concurrent.RejectedExecutionException("道路瓦片采样池正在停止");
            }
            current = TILE_EXECUTOR.get();
            if (current != null && !current.isShutdown()) {
                resizeExecutor(current, threads);
                return current;
            }
            ThreadPoolExecutor next = new ThreadPoolExecutor(
                    threads,
                    threads,
                    30L,
                    TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(),
                    tileThreadFactory());
            next.allowCoreThreadTimeOut(true);
            TILE_EXECUTOR.set(next);
            return next;
        }
    }

    private static void resizeExecutor(ThreadPoolExecutor executor, int threads) {
        int target = Math.max(1, Math.min(RoadConstants.COARSE_REGION_PARALLEL_MAX_THREADS, threads));
        synchronized (executor) {
            int currentMax = executor.getMaximumPoolSize();
            if (target > currentMax) {
                executor.setMaximumPoolSize(target);
                executor.setCorePoolSize(target);
            } else if (target < currentMax) {
                executor.setCorePoolSize(target);
                executor.setMaximumPoolSize(target);
            } else if (executor.getCorePoolSize() != target) {
                executor.setCorePoolSize(target);
            }
        }
    }

    private static ThreadFactory tileThreadFactory() {
        return runnable -> {
            Thread thread = new Thread(runnable, "RW-CoarseTile-" + TILE_THREAD_SEQ.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
    }

    private record TileLoadResult(CoarseTerrainTileKey key, CoarseTerrainTile tile) {}
}
