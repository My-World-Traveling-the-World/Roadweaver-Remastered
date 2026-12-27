/* 文件职责：统一编排精确高度采样的内存缓存、持久化命中与后端补采。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.persistence.files.FileBackedAccurateSampleStore;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

/**
 * 精确高度采样统一门面。
 */
public final class AccurateHeightSampler {
    // 单条长路实测约占两万列、两百区块。每个分片独立淘汰，需为偏斜分布和相邻道路留出余量。
    static final int CHUNK_CACHE_CAPACITY = 8192;
    static final int COLUMN_CACHE_CAPACITY = 262_144;
    /** 区块与列缓存分片数量，分摊并发访问锁。 */
    static final int CACHE_SHARDS = 16;
    static final int SHARD_MASK = CACHE_SHARDS - 1;
    static final int CHUNK_SHARD_CAPACITY = Math.max(1, CHUNK_CACHE_CAPACITY / CACHE_SHARDS);
    static final int COLUMN_SHARD_CAPACITY = Math.max(1, COLUMN_CACHE_CAPACITY / CACHE_SHARDS);
    static final Map<ServerLevel, AccurateHeightSampler> SHARED_SAMPLERS = new IdentityHashMap<>();

    final ServerLevel level;
    final int seaLevel;
    final AccurateHeightBackend backend;
    final AccurateSampleStore store;
    final List<Shard<AccurateHeightChunk>> chunkShards;
    final List<Shard<AccurateHeightSample>> columnShards;
    private final AccurateChunkBatch chunkBatch;
    private final AccurateColumnBatch columnBatch;
    private final AccurateSamplePublications publications = new AccurateSamplePublications();
    final AtomicBoolean closed = new AtomicBoolean();

    AccurateHeightSampler(ServerLevel level, AccurateHeightBackend backend) {
        this(level, backend, AccurateSampleStore.noop());
    }

    AccurateHeightSampler(ServerLevel level, AccurateHeightBackend backend, AccurateSampleStore store) {
        this.level = level;
        this.seaLevel = level == null ? 63 : level.getSeaLevel();
        this.backend = Objects.requireNonNull(backend, "backend");
        this.store = store == null ? AccurateSampleStore.noop() : store;
        List<Shard<AccurateHeightChunk>> chunks = new ArrayList<>(CACHE_SHARDS);
        List<Shard<AccurateHeightSample>> columns = new ArrayList<>(CACHE_SHARDS);
        for (int index = 0; index < CACHE_SHARDS; index++) {
            chunks.add(new Shard<>(CHUNK_SHARD_CAPACITY, this::ensureOpen));
            columns.add(new Shard<>(COLUMN_SHARD_CAPACITY, this::ensureOpen));
        }
        this.chunkShards = chunks;
        this.columnShards = columns;
        // 每世界一份有界发布记录，避免整块已经发布后逐列或网格仍使用旧未命中快照。
        this.chunkBatch = new AccurateChunkBatch(this.backend, this.store, new AccurateChunkBatch.Cache() {
            @Override
            public AccurateHeightChunk get(long key) {
                return getCached(key);
            }

            @Override
            public void put(long key, AccurateHeightChunk chunk) {
                putCached(key, chunk);
            }

            @Override
            public void ensureOpen() {
                AccurateHeightSampler.this.ensureOpen();
            }
        }, SamplerStatics::inFlightTimeoutMs, publications);
        this.columnBatch = new AccurateColumnBatch(this.backend, this.store, new AccurateColumnBatch.Cache() {
            @Override
            public AccurateHeightSample get(long key, int x, int z) {
                return cachedSample(key, x, z);
            }

            @Override
            public void put(long key, AccurateHeightSample sample) {
                putColumnCached(key, sample);
            }

            @Override
            public void ensureOpen() {
                AccurateHeightSampler.this.ensureOpen();
            }
        }, SamplerStatics::inFlightTimeoutMs, publications);
    }

    /** 单桶独立加锁限制缓存竞争，避免在整张缓存上串行所有读者。 */
    static final class Shard<V> {
        private final Object lock = new Object();
        private final Long2ObjectLinkedOpenHashMap<V> entries;
        private final int capacity;
        private final Runnable ensureOpen;

        Shard(int capacity, Runnable ensureOpen) {
            this.ensureOpen = ensureOpen;
            this.capacity = capacity;
            // 直接混合 64 位坐标，避免装箱散列将沿对角线的列集中到同一桶。
            this.entries = new Long2ObjectLinkedOpenHashMap<>(Math.min(64, capacity));
        }

        V get(long key) {
            synchronized (lock) {
                ensureOpen.run();
                return entries.getAndMoveToLast(key);
            }
        }

        void put(long key, V value) {
            synchronized (lock) {
                // 关闭先置标志再逐桶清空；同锁检查使迟到发布只能在清空之前或被明确拒绝。
                ensureOpen.run();
                entries.putAndMoveToLast(key, value);
                if (entries.size() > capacity) entries.removeFirst();
            }
        }

        void clear() {
            synchronized (lock) {
                entries.clear();
            }
        }

        int size() {
            synchronized (lock) {
                return entries.size();
            }
        }
    }

    static int shardIndex(long key) {
        // 同一斜线或固定步长网格的坐标低位高度相关，混合完整坐标再选分片。
        return (int) HashCommon.murmurHash3(key) & SHARD_MASK;
    }

    Shard<AccurateHeightChunk> chunkShard(long key) {
        return chunkShards.get(shardIndex(key));
    }

    Shard<AccurateHeightSample> columnShard(long key) {
        return columnShards.get(shardIndex(key));
    }

    public static AccurateHeightSampler create(ServerLevel level) {
        Objects.requireNonNull(level, "level");
        synchronized (SHARED_SAMPLERS) {
            AccurateHeightSampler existing = SHARED_SAMPLERS.get(level);
            if (existing != null && !existing.closed.get()) {
                return existing;
            }
            CpuAccurateHeightBackend cpu = CpuAccurateHeightBackend.create(level);
            AccurateHeightSampler created = new AccurateHeightSampler(
                    level,
                    AccurateHeightBackends.create(level, cpu),
                    FileBackedAccurateSampleStore.create(level));
            SHARED_SAMPLERS.put(level, created);
            return created;
        }
    }

    public int motionBlockingNoLeaves(int x, int z) {
        return chunkAt(x, z).motionBlockingNoLeaves(x, z);
    }

    public int worldSurfaceWg(int x, int z) {
        return chunkAt(x, z).worldSurfaceWg(x, z);
    }

    public int oceanFloorWg(int x, int z) {
        return chunkAt(x, z).oceanFloorWg(x, z);
    }

    public int surfaceHeight(int x, int z) {
        AccurateHeightChunk chunk = chunkAt(x, z);
        int motion = chunk.motionBlockingNoLeaves(x, z);
        return motion > seaLevel + 2 ? motion : chunk.worldSurfaceWg(x, z);
    }

    /** 整块调度独立维护认领，避免与逐列瓦片的锁序和生命周期混在一起。 */
    public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> chunkKeys) {
        var capture = RoadTerrainCapture.current(level);
        var result = chunkBatch.sample(chunkKeys);
        if (capture != null) result.values().forEach(capture::chunk);
        return result;
    }

    public List<BlockPos> samplePathHeights(List<BlockPos> path, int divisor) {
        if (path == null || path.isEmpty()) {
            return path;
        }
        List<BlockPos> positions = interpolatePositions(path, Math.max(1, divisor));
        Map<Long, AccurateHeightSample> samples = samplePositions(positions);
        List<BlockPos> result = new ArrayList<>(positions.size());
        for (BlockPos position : positions) {
            AccurateHeightSample sample = samples.get(AccurateHeightSample.key(position.getX(), position.getZ()));
            int height = sample != null ? surfaceHeight(sample) : surfaceHeight(position.getX(), position.getZ());
            result.add(new BlockPos(position.getX(), height, position.getZ()));
        }
        return result;
    }

    public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
        return samplePositions(positions, AccurateSamplingProgress.NONE);
    }

    public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions,
                                                           AccurateSamplingProgress progress) {
        var capture = RoadTerrainCapture.current(level);
        if (capture != null) capture.request(positions);
        var result = columnBatch.samplePositions(positions, progress, false);
        if (capture != null) capture.received(result);
        return result;
    }

    /** 缺列数按本次去重后的内存和磁盘查询统计，补采完成前通过回调报告工作量。 */
    public record ValidationColumns(Map<Long, AccurateHeightSample> samples, int missing) {}

    public ValidationColumns sampleValidationColumns(Collection<BlockPos> positions, IntConsumer onLookup) {
        return sampleValidationColumns(positions, Map.of(), onLookup);
    }

    /** 逐路保留的自然列优先复用，缺列仍走当前采样器及其完整录制入口。 */
    ValidationColumns sampleValidationColumns(Collection<BlockPos> positions,
            Map<Long, AccurateHeightSample> retained, IntConsumer onLookup) {
        ensureOpen();
        var capture = RoadTerrainCapture.current(level);
        if (capture != null) capture.request(positions);
        var samples = new Long2ObjectLinkedOpenHashMap<AccurateHeightSample>();
        var pending = new ArrayList<BlockPos>();
        for (var position : positions == null ? List.<BlockPos>of() : positions) {
            if (position == null) continue;
            long key = AccurateHeightSample.key(position.getX(), position.getZ());
            var cached = retained.get(key);
            samples.put(key, cached);
            if (cached == null) pending.add(position);
        }
        var batch = columnBatch.lookup(pending, false);
        int missing = batch.missing().size();
        onLookup.accept(missing);
        columnBatch.completeSparse(batch);
        samples.putAll(batch.samples());
        if (capture != null) capture.received(samples);
        return new ValidationColumns(Collections.unmodifiableMap(samples), missing);
    }

    /** 先复用已有样本，只补请求缺列；整块全部缺失时才走整块批量入口。 */
    public Map<Long, AccurateHeightSample> sampleByChunk(Collection<BlockPos> positions) {
        return sampleByChunk(positions, AccurateColumnBatch.Request.REQUIRED);
    }

    /** 探索沿岸备选时缺列保持未知。路幅一旦选定，调用方须核齐每一列。 */
    public Map<Long, AccurateHeightSample> surveyColumns(Collection<BlockPos> positions) {
        return sampleByChunk(positions, AccurateColumnBatch.Request.SURVEY);
    }

    private Map<Long, AccurateHeightSample> sampleByChunk(Collection<BlockPos> positions, AccurateColumnBatch.Request request) {
        if (positions == null || positions.isEmpty()) return Map.of();
        var capture = RoadTerrainCapture.current(level);
        if (capture != null) capture.request(positions);
        var result = resolveByChunk(positions, request);
        if (capture != null) capture.received(result);
        return result;
    }

    private Map<Long, AccurateHeightSample> resolveByChunk(Collection<BlockPos> positions, AccurateColumnBatch.Request request) {
        var batch = columnBatch.lookup(positions, false);
        var samples = batch.samples();
        if (samples.isEmpty()) return Map.of();
        AccurateSamplingStats.recordColumnCacheHits(samples.size() - batch.missing().size());
        if (batch.missing().isEmpty()) {
            AccurateSamplingStats.recordChunkBatch(samples.size(), 0, 0);
            return samples;
        }
        var byChunk = new Long2ObjectLinkedOpenHashMap<List<BlockPos>>();
        for (BlockPos position : batch.missing().values()) {
            long chunkKey = ChunkPos.asLong(position.getX() >> 4, position.getZ() >> 4);
            byChunk.computeIfAbsent(chunkKey, ignored -> new ArrayList<>()).add(position);
        }
        // 按区块首次出现顺序重排稀疏请求，整块和已命中列不再参与逐列认领。
        var sparse = batch.missing();
        sparse.clear();
        LinkedHashSet<Long> wholeChunks = new LinkedHashSet<>();
        for (var entry : byChunk.long2ObjectEntrySet()) {
            long chunkKey = entry.getLongKey();
            var cached = getCached(chunkKey);
            if (cached != null) {
                AccurateSamplingStats.recordCacheHit();
                copyChunkColumns(samples, cached, entry.getValue());
            } else if (entry.getValue().size() == AccurateHeightChunk.COLUMN_COUNT) {
                wholeChunks.add(chunkKey);
            } else {
                for (BlockPos position : entry.getValue()) {
                    sparse.put(AccurateHeightSample.key(position.getX(), position.getZ()), position);
                }
            }
        }
        if (!wholeChunks.isEmpty()) {
            var chunks = sampleChunks(wholeChunks);
            for (long key : wholeChunks) {
                copyChunkColumns(samples, chunks.get(key), byChunk.get(key));
            }
        }
        int sparseCount = sparse.size();
        columnBatch.completeSparse(batch, request);
        AccurateSamplingStats.recordChunkBatch(samples.size(), wholeChunks.size(),
                wholeChunks.size() * AccurateHeightChunk.COLUMN_COUNT + sparseCount);
        return samples;
    }

    private static void copyChunkColumns(Long2ObjectLinkedOpenHashMap<AccurateHeightSample> samples,
                                         AccurateHeightChunk chunk, List<BlockPos> positions) {
        for (var position : positions) {
            int x = position.getX(), z = position.getZ();
            samples.put(AccurateHeightSample.key(x, z), SamplerStatics.sampleFromChunk(chunk, x, z));
        }
    }

    /** 只读查询仅复用内存或磁盘已有样本，不触发世界生成。 */
    public Map<Long, AccurateHeightSample> cachedSamples(Collection<BlockPos> positions) {
        ensureOpen();
        var result = columnBatch.samplePositions(positions, AccurateSamplingProgress.NONE, true);
        var capture = RoadTerrainCapture.current(level);
        if (capture != null && positions != null) {
            for (var pos : positions) {
                if (pos == null) continue;
                long key = AccurateHeightSample.key(pos.getX(), pos.getZ());
                capture.cached(key, result.get(key));
            }
        }
        return result;
    }

    public AccurateHeightSample cachedSample(int x, int z) {
        ensureOpen();
        long key = AccurateHeightSample.key(x, z);
        var sample = readCachedSample(key, x, z);
        var capture = RoadTerrainCapture.current(level);
        if (capture != null) capture.cached(key, sample);
        return sample;
    }

    private AccurateHeightSample readCachedSample(long key, int x, int z) {
        AccurateHeightSample sample = cachedSample(key, x, z);
        if (sample != null) return sample;
        Map<Long, AccurateHeightSample> stored = store.loadSamples(java.util.Set.of(key));
        // 未命中同样属于本次读取结果，必须与批量入口保持关闭契约一致。
        ensureOpen();
        sample = stored.get(key);
        if (sample != null) {
            putColumnCached(key, sample);
            // 单列入口与批量入口共用发布记录，不让调用入口决定并发复用是否生效。
            publications.publishedTiles(java.util.Set.of(SamplerStatics.tileKey(x, z)));
        }
        return sample;
    }

    /** 原始地表供洞口定稿使用。查不到时由调用方按原地形规则回退。 */
    public Integer cachedWorldSurfaceWg(int x, int z) {
        var sample = cachedSample(x, z);
        return sample == null ? null : sample.worldSurfaceWg();
    }

    /** 洞口施工缺原始列时在当前线程补齐，相邻断面共享整块噪声插值，避免在生成线程等待后台采样许可。 */
    public int constructionSurface(int x, int z) {
        var cached = cachedSample(x, z);
        if (cached != null) return cached.worldSurfaceWg();
        var source = level.getChunkSource();
        var generator = source.getGenerator();
        var random = source.getGeneratorState().randomState();
        if (!(generator instanceof NoiseBasedChunkGenerator noise)) {
            return generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, level, random);
        }
        long key = ChunkPos.asLong(x >> 4, z >> 4);
        var ready = getCached(key);
        if (ready != null) return ready.worldSurfaceWg(x, z);
        // 分片自身的读写锁只保护缓存操作。冷启动的并发施工在外层合并同块请求，热读无需等待插值。
        synchronized (chunkShard(key)) {
            var chunk = getCached(key);
            if (chunk == null) {
                chunk = NoiseChunkHeightSampler.create(level, noise, random).sampleChunk(x >> 4, z >> 4);
                putCached(key, chunk);
                publications.publishedTiles(java.util.Set.of(SamplerStatics.tileKey(x, z)));
            }
            return chunk.worldSurfaceWg(x, z);
        }
    }

    public AccurateHeightGrid sampleGrid(AccurateHeightGridRequest request) {
        return sampleGrid(request, AccurateSamplingProgress.NONE);
    }

    public AccurateHeightGrid sampleGrid(AccurateHeightGridRequest request,
                                         AccurateSamplingProgress progress) {
        return sampleGrid(request, progress, false);
    }

    public boolean supportsAcceleratedSampling() {
        return backend.supportsAcceleratedSampling();
    }

    public AccurateHeightGrid sampleAcceleratedGrid(AccurateHeightGridRequest request,
                                                     AccurateSamplingProgress progress) {
        return sampleGrid(request, progress, true);
    }

    private AccurateHeightGrid sampleGrid(AccurateHeightGridRequest request,
                                          AccurateSamplingProgress progress, boolean acceleratedOnly) {
        var result = columnBatch.sampleGridInternal(request, progress, acceleratedOnly);
        var capture = RoadTerrainCapture.current(level);
        if (capture != null) capture.grid(result);
        return result;
    }

    public Optional<AccurateHeightGrid> loadStoredGrid(AccurateHeightGridRequest request) {
        var result = columnBatch.loadStoredGrid(request);
        var capture = RoadTerrainCapture.current(level);
        if (capture != null) result.ifPresent(capture::grid);
        return result;
    }

    public String backendName() {
        return backend.backendName();
    }

    public String deviceName() {
        return backend.deviceName();
    }

    /** C 阶段诊断：当前内存里保留的整块数（全部 shard 合计）。 */
    public int cachedChunkCount() {
        int total = 0;
        for (Shard<AccurateHeightChunk> shard : chunkShards) {
            total += shard.size();
        }
        return total;
    }

    /** C 阶段诊断：当前内存里保留的逐列样本数（全部 shard 合计）。 */
    public int cachedColumnCount() {
        int total = 0;
        for (Shard<AccurateHeightSample> shard : columnShards) {
            total += shard.size();
        }
        return total;
    }

    public void clear() {
        synchronized (SHARED_SAMPLERS) {
            if (level != null && SHARED_SAMPLERS.get(level) == this) {
                SHARED_SAMPLERS.remove(level);
            }
        }
        closeInternal();
    }

    /** 只逐出可重建的结果。已认领的列、持久化队列和后端仍属于当前世界。 */
    void evictCachedSamples() {
        for (Shard<AccurateHeightChunk> shard : chunkShards) {
            shard.clear();
        }
        for (Shard<AccurateHeightSample> shard : columnShards) {
            shard.clear();
        }
    }

    void closeInternal() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        evictCachedSamples();
        IllegalStateException failure = new IllegalStateException("Accurate height sampler is closed");
        chunkBatch.close(failure);
        columnBatch.close(failure);
        // 资源按声明的逆序关闭：先存储后后端；即使两者都失败也保留首个异常及 suppressed。
        try (backend; store) {
            // 求值认领已经结案，这里只负责确保每个资源都获得一次关闭机会。
        }
    }

    AccurateHeightChunk chunkAt(int x, int z) {
        long key = ChunkPos.asLong(x >> 4, z >> 4);
        AccurateHeightChunk cached = getCached(key);
        if (cached != null) {
            AccurateSamplingStats.recordCacheHit();
            var capture = RoadTerrainCapture.current(level);
            if (capture != null) capture.chunk(cached);
            return cached;
        }
        AccurateHeightChunk sampled = sampleChunks(List.of(key)).get(key);
        if (sampled == null) {
            throw new IllegalStateException("Accurate height backend returned no chunk for " + (x >> 4) + "," + (z >> 4));
        }
        return sampled;
    }

    AccurateHeightChunk getCached(long key) {
        return chunkShard(key).get(key);
    }

    void putCached(long key, AccurateHeightChunk chunk) {
        chunkShard(key).put(key, chunk);
    }

    AccurateHeightSample cachedSample(long key, int blockX, int blockZ) {
        AccurateHeightSample sample = columnShard(key).get(key);
        if (sample != null) {
            return sample;
        }
        // 先释放列分片锁再查区块分片，避免锁嵌套；由不可变区块派生的重复列样本可以安全覆盖。

        AccurateHeightChunk chunk = getCached(ChunkPos.asLong(blockX >> 4, blockZ >> 4));
        if (chunk == null) {
            return null;
        }
        AccurateHeightSample fromChunk = SamplerStatics.sampleFromChunk(chunk, blockX, blockZ);
        putColumnCached(key, fromChunk);
        return fromChunk;
    }

    void putColumnCached(long key, AccurateHeightSample sample) {
        columnShard(key).put(key, sample);
    }

    public int surfaceHeight(AccurateHeightSample sample) {
        return sample.motionBlockingNoLeaves() > seaLevel + 2
                ? sample.motionBlockingNoLeaves()
                : sample.worldSurfaceWg();
    }

    static List<BlockPos> interpolatePositions(List<BlockPos> path, int divisor) {
        if (divisor <= 1 || path.size() == 1) {
            return new ArrayList<>(path);
        }
        List<BlockPos> result = new ArrayList<>((path.size() - 1) * divisor + 1);
        for (int i = 0; i < path.size() - 1; i++) {
            BlockPos start = path.get(i);
            BlockPos end = path.get(i + 1);
            for (int part = 0; part < divisor; part++) {
                double t = (double) part / divisor;
                int x = (int) Math.round(start.getX() + (end.getX() - start.getX()) * t);
                int z = (int) Math.round(start.getZ() + (end.getZ() - start.getZ()) * t);
                result.add(new BlockPos(x, 0, z));
            }
        }
        BlockPos last = path.get(path.size() - 1);
        result.add(new BlockPos(last.getX(), 0, last.getZ()));
        return result;
    }

    void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("Accurate height sampler is closed");
        }
    }

}
