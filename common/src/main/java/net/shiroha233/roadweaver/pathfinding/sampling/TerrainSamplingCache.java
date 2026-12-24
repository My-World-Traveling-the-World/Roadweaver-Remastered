/* 文件职责：缓存道路寻路期间的高度、水体与生物群系采样结果。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import net.minecraft.world.level.biome.Biome;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.Holder;
import net.minecraft.tags.BiomeTags;
import net.shiroha233.roadweaver.pathfinding.terrain.SurfaceWaterClassifier;

import net.minecraft.core.BlockPos;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.Collection;
import java.util.function.IntConsumer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 地形采样缓存
 */
public final class TerrainSamplingCache {
    /** 限制单会话地形采样缓存容量。 */
    private static final int MAX_CACHE_ENTRIES = 1 << 18;

    private ConcurrentHashMap<Long, Boolean> waterCache = new ConcurrentHashMap<>();
    private ConcurrentHashMap<NearWaterKey, Boolean> nearWaterCache = new ConcurrentHashMap<>();
    private ConcurrentHashMap<Long, Boolean> columnWaterCache = new ConcurrentHashMap<>();
    private ConcurrentHashMap<Long, Integer> heightCache = new ConcurrentHashMap<>();
    private ConcurrentHashMap<Long, Integer> oceanFloorCache = new ConcurrentHashMap<>();
    private ConcurrentHashMap<Long, Holder<Biome>> biomeCache = new ConcurrentHashMap<>();

    private volatile FastHeightSampler fastSampler;
    private volatile AccurateHeightSampler accurateSampler;
    private volatile ValidationColumns validationColumns = new ValidationColumns();
    private final AtomicLong generation = new AtomicLong();

    /** 缓存代际随 clear 增长，供依赖缓存内容的局部结果失效。 */
    public long generation() {
        return generation.get();
    }

    private static long hashXZ(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    /** 打包所属四格采样单元，避免同单元重复建键。 */
    private static long hashCell(int x, int z) {
        return hashXZ(x >> 2, z >> 2);
    }

    /** 为病态长路设置缓存容量阀，防止单路线无限持有样本。 */
    private static <K, V> void putBounded(ConcurrentHashMap<K, V> map, K key, V value) {
        if (map.size() >= MAX_CACHE_ENTRIES) {
            map.clear();
        }
        map.put(key, value);
    }

    public int height(ServerLevel level, int x, int z) {
        long key = hashCell(x, z);
        Integer cached = heightCache.get(key);
        if (cached != null) {
            TerrainSamplingStats.recordCacheHit();
            return cached;
        }
        TerrainSamplingStats.recordCacheMiss();
        ensureFastSampler(level);
        int h = fastSampler.sampleHeight(x, z);
        putBounded(heightCache, key, h);
        return h;
    }

    public boolean isWaterLike(ServerLevel level, int x, int z) {
        long key = hashCell(x, z);
        Boolean cached = waterCache.get(key);
        if (cached != null) {
            TerrainSamplingStats.recordCacheHit();
            return cached;
        }
        TerrainSamplingStats.recordCacheMiss();
        var chunkSource = level.getChunkSource();
        var randomState = chunkSource.getGeneratorState().randomState();
        var biomeSource = chunkSource.getGenerator().getBiomeSource();
        Holder<Biome> biome = biomeSource.getNoiseBiome(x >> 2, 16, z >> 2, randomState.sampler());
        boolean res = biome.is(BiomeTags.IS_RIVER) || biome.is(BiomeTags.IS_OCEAN) || biome.is(BiomeTags.IS_DEEP_OCEAN);
        putBounded(waterCache, key, res);
        return res;
    }

    public int oceanFloor(ServerLevel level, int x, int z) {
        long key = hashCell(x, z);
        Integer cached = oceanFloorCache.get(key);
        if (cached != null) {
            TerrainSamplingStats.recordCacheHit();
            return cached;
        }
        TerrainSamplingStats.recordCacheMiss();
        ensureFastSampler(level);
        int h = fastSampler.sampleHeight(x, z);
        putBounded(oceanFloorCache, key, h);
        return h;
    }

    /** 每个方向的落点取决于精确列坐标和距离。所有探测距离共用单路容量。 */
    private record NearWaterKey(int x, int z, int distance) {}

    public boolean isNearWaterLike(ServerLevel level, int x, int z, int neighborDistance) {
        int d = Math.max(0, neighborDistance);
        var key = new NearWaterKey(x, z, d);
        var entries = nearWaterCache;
        Boolean cached = entries.get(key);
        if (cached != null) {
            TerrainSamplingStats.recordCacheHit();
            return cached;
        }
        TerrainSamplingStats.recordCacheMiss();
        boolean near = isWaterLike(level, x + d, z) || isWaterLike(level, x - d, z)
                || isWaterLike(level, x, z + d) || isWaterLike(level, x, z - d)
                || isWaterLike(level, x + d, z + d) || isWaterLike(level, x + d, z - d)
                || isWaterLike(level, x - d, z + d) || isWaterLike(level, x - d, z - d);
        putBounded(entries, key, near);
        return near;
    }

    public boolean isColumnWater(ServerLevel level, int x, int z) {
        long key = hashCell(x, z);
        Boolean cached = columnWaterCache.get(key);
        if (cached != null) {
            TerrainSamplingStats.recordCacheHit();
            return cached;
        }
        TerrainSamplingStats.recordCacheMiss();
        int of = oceanFloor(level, x, z);
        int sea = level.getSeaLevel();
        int surface = height(level, x, z);
        boolean isWaterBiome = isWaterLike(level, x, z);
        boolean res = SurfaceWaterClassifier.isWaterColumn(surface, of, isWaterBiome, sea);
        putBounded(columnWaterCache, key, res);
        return res;
    }

    public Holder<Biome> getBiome(ServerLevel level, int x, int z) {
        long key = hashCell(x, z);
        var entries = biomeCache;
        Holder<Biome> cached = entries.get(key);
        if (cached != null) {
            TerrainSamplingStats.recordCacheHit();
            return cached;
        }
        TerrainSamplingStats.recordCacheMiss();
        var chunkSource = level.getChunkSource();
        var randomState = chunkSource.getGeneratorState().randomState();
        var biomeSource = chunkSource.getGenerator().getBiomeSource();
        Holder<Biome> biome = biomeSource.getNoiseBiome(x >> 2, 16, z >> 2, randomState.sampler());
        putBounded(entries, key, biome);
        return biome;
    }

    public AccurateHeightSampler getAccurateSampler(ServerLevel level) {
        ensureAccurateSampler(level);
        return accurateSampler;
    }

    /** 结构和水域终验共用逐路自然地形；实时流体、建筑快照和施工判定仍逐次读取。 */
    public AccurateHeightSampler.ValidationColumns sampleValidationColumns(ServerLevel level,
            Collection<BlockPos> positions, IntConsumer onLookup) {
        return validationColumns.sample(getAccurateSampler(level), positions, onLookup);
    }

    /** 限制逐路保留列数，避免邻路淘汰共享精采缓存后反复查盘和烘焙相同列。 */
    private static final class ValidationColumns {
        private static final int CAPACITY = 1 << 16;
        private final Long2ObjectLinkedOpenHashMap<AccurateHeightSample> retained =
                new Long2ObjectLinkedOpenHashMap<>(256);
        private AccurateHeightSampler owner;

        synchronized AccurateHeightSampler.ValidationColumns sample(AccurateHeightSampler sampler,
                Collection<BlockPos> positions, IntConsumer onLookup) {
            if (owner != sampler) {
                retained.clear();
                owner = sampler;
            }
            var batch = sampler.sampleValidationColumns(positions, retained, onLookup);
            retained.putAll(batch.samples());
            while (retained.size() > CAPACITY) retained.removeFirst();
            return batch;
        }
    }

    /**
     * 释放所有缓存。用新实例替换而非 clear()，确保内部 table 数组被 GC 回收。
     */
    public void clear() {
        generation.incrementAndGet();
        waterCache = new ConcurrentHashMap<>();
        nearWaterCache = new ConcurrentHashMap<>();
        columnWaterCache = new ConcurrentHashMap<>();
        heightCache = new ConcurrentHashMap<>();
        oceanFloorCache = new ConcurrentHashMap<>();
        biomeCache = new ConcurrentHashMap<>();
        validationColumns = new ValidationColumns();
        if (fastSampler != null) fastSampler.clearCache();
        // 精采 sampler 由维度生命周期持有，单条道路结束不能关闭共享 GPU 后端。
        accurateSampler = null;
    }

    private void ensureFastSampler(ServerLevel level) {
        if (fastSampler == null) {
            synchronized (this) {
                if (fastSampler == null) {
                    fastSampler = FastHeightSampler.create(level);
                }
            }
        }
    }

    private void ensureAccurateSampler(ServerLevel level) {
        if (accurateSampler == null) {
            synchronized (this) {
                if (accurateSampler == null) {
                    accurateSampler = AccurateHeightSampler.create(level);
                }
            }
        }
    }
}
