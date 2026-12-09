/* 文件职责：以稀疏瓦片文件实现精确高度样本持久化。 */
package net.shiroha233.roadweaver.persistence.files;

import net.shiroha233.roadweaver.util.FileStorageIO;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightGrid;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateSampleStore;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprint;
import net.shiroha233.roadweaver.persistence.files.SparseAccurateTile.Coordinate;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprintService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按世界指纹管理精确样本文件、瓦片锁及解码缓存。
 * <p>一次访问持有生命周期租约，同瓦片的读改写串行；关闭等待已进入的访问结束。</p>
 */
public final class FileBackedAccurateSampleStore implements AccurateSampleStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final String CATEGORY = "accurate_samples";
    private static final int DECODED_TILE_CACHE_CAPACITY = 128;

    private final Path dimensionRoot;
    private final Path namespaceRoot;
    private final WorldgenFingerprint fingerprint;
    private final SparseAccurateTileCodec codec;
    private final AccurateStoreLifecycle lifecycle = new AccurateStoreLifecycle();
    private final Map<Coordinate, Object> tileLocks = new ConcurrentHashMap<>();
    private final Object decodedTileCacheLock = new Object();
    private final Map<Coordinate, SparseAccurateTile> decodedTileCache = new LinkedHashMap<>(32, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Coordinate, SparseAccurateTile> eldest) {
            return size() > DECODED_TILE_CACHE_CAPACITY;
        }
    };

    public static AccurateSampleStore create(ServerLevel level, WorldgenFingerprint fingerprint) {
        if (level == null || fingerprint == null) {
            return AccurateSampleStore.noop();
        }
        try {
            return new FileBackedAccurateSampleStore(
                    FileStoragePathResolver.categoryRoot(level, CATEGORY),
                    fingerprint);
        } catch (RuntimeException failure) {
            LOGGER.warn("初始化精确样本文件存储失败，回退为仅内存缓存", failure);
            return AccurateSampleStore.noop();
        }
    }

    public static AccurateSampleStore create(ServerLevel level) {
        if (level == null) return AccurateSampleStore.noop();
        try {
            return create(level, WorldgenFingerprintService.forLevel(level));
        } catch (RuntimeException failure) {
            LOGGER.warn("计算精确样本世界指纹失败，回退为仅内存缓存", failure);
            return AccurateSampleStore.noop();
        }
    }

    public FileBackedAccurateSampleStore(Path dimensionRoot, WorldgenFingerprint fingerprint) {
        this.dimensionRoot = Objects.requireNonNull(dimensionRoot, "dimensionRoot").toAbsolutePath().normalize();
        this.fingerprint = Objects.requireNonNull(fingerprint, "fingerprint");
        this.codec = new SparseAccurateTileCodec(fingerprint);
        this.namespaceRoot = this.dimensionRoot.resolve(fingerprint.namespace());
        initializeNamespace();
    }

    @Override
    public Map<Long, AccurateHeightChunk> loadChunks(Collection<Long> chunkKeys) {
        try (var access = lifecycle.enter()) {
            if (chunkKeys == null || chunkKeys.isEmpty()) {
                return Map.of();
            }
            LinkedHashMap<Coordinate, LongArrayList> grouped = new LinkedHashMap<>();
            for (long chunkKey : new LinkedHashSet<>(chunkKeys)) {
                grouped.computeIfAbsent(Coordinate.fromChunkKey(chunkKey), ignored -> new LongArrayList()).add(chunkKey);
            }
            LinkedHashMap<Long, AccurateHeightChunk> result = new LinkedHashMap<>();
            for (Map.Entry<Coordinate, LongArrayList> entry : grouped.entrySet()) {
                Coordinate tileCoord = entry.getKey();
                synchronized (lockFor(tileCoord)) {
                    SparseAccurateTile tile = loadTile(tileCoord, false);
                    if (tile == null) {
                        continue;
                    }
                    LongArrayList tileChunkKeys = entry.getValue();
                    for (int index = 0; index < tileChunkKeys.size(); index++) {
                        long chunkKey = tileChunkKeys.getLong(index);
                        AccurateHeightChunk chunk = tile.loadChunk(chunkKey);
                        if (chunk != null) {
                            result.put(chunkKey, chunk);
                        }
                    }
                }
            }
            return result;
        }
    }

    @Override
    public Map<Long, AccurateHeightSample> loadSamples(Collection<Long> sampleKeys) {
        try (var access = lifecycle.enter()) {
            if (sampleKeys == null || sampleKeys.isEmpty()) {
                return Map.of();
            }
            LinkedHashMap<Coordinate, LongArrayList> grouped = new LinkedHashMap<>();
            for (long sampleKey : new LinkedHashSet<>(sampleKeys)) {
                grouped.computeIfAbsent(Coordinate.fromSampleKey(sampleKey), ignored -> new LongArrayList()).add(sampleKey);
            }
            LinkedHashMap<Long, AccurateHeightSample> result = new LinkedHashMap<>();
            for (Map.Entry<Coordinate, LongArrayList> entry : grouped.entrySet()) {
                Coordinate tileCoord = entry.getKey();
                synchronized (lockFor(tileCoord)) {
                    SparseAccurateTile tile = loadTile(tileCoord, false);
                    if (tile == null) {
                        continue;
                    }
                    LongArrayList tileKeys = entry.getValue();
                    for (int index = 0; index < tileKeys.size(); index++) {
                        long sampleKey = tileKeys.getLong(index);
                        AccurateHeightSample sample = tile.loadSample(sampleKey);
                        if (sample != null) {
                            result.put(sampleKey, sample);
                        }
                    }
                }
            }
            return result;
        }
    }

    @Override
    public void saveChunks(Map<Long, AccurateHeightChunk> chunks) {
        try (var access = lifecycle.enter()) {
            if (chunks == null || chunks.isEmpty()) {
                return;
            }
            LinkedHashMap<Coordinate, LinkedHashMap<Long, AccurateHeightChunk>> grouped = new LinkedHashMap<>();
            for (Map.Entry<Long, AccurateHeightChunk> entry : chunks.entrySet()) {
                AccurateHeightChunk chunk = entry.getValue();
                if (chunk == null) {
                    continue;
                }
                grouped.computeIfAbsent(Coordinate.fromChunkKey(entry.getKey()), ignored -> new LinkedHashMap<>())
                        .put(entry.getKey(), chunk);
            }

            for (Map.Entry<Coordinate, LinkedHashMap<Long, AccurateHeightChunk>> entry : grouped.entrySet()) {
                Coordinate tileCoord = entry.getKey();
                synchronized (lockFor(tileCoord)) {
                    SparseAccurateTile tile = loadTile(tileCoord, true);
                    if (tile == null) {
                        continue;
                    }
                    for (AccurateHeightChunk chunk : entry.getValue().values()) {
                        tile.putChunk(chunk);
                    }
                    writeTile(tileCoord, tile);
                }
            }
        }
    }

    @Override
    public void saveSamples(Map<Long, AccurateHeightSample> samples) {
        try (var access = lifecycle.enter()) {
            if (samples == null || samples.isEmpty()) {
                return;
            }
            LinkedHashMap<Coordinate, LinkedHashMap<Long, AccurateHeightSample>> grouped = new LinkedHashMap<>();
            for (Map.Entry<Long, AccurateHeightSample> entry : samples.entrySet()) {
                AccurateHeightSample sample = entry.getValue();
                if (sample == null) {
                    continue;
                }
                grouped.computeIfAbsent(Coordinate.fromSampleKey(entry.getKey()), ignored -> new LinkedHashMap<>())
                        .put(entry.getKey(), sample);
            }

            for (Map.Entry<Coordinate, LinkedHashMap<Long, AccurateHeightSample>> entry : grouped.entrySet()) {
                Coordinate tileCoord = entry.getKey();
                synchronized (lockFor(tileCoord)) {
                    SparseAccurateTile tile = loadTile(tileCoord, true);
                    if (tile == null) {
                        continue;
                    }
                    for (Map.Entry<Long, AccurateHeightSample> sampleEntry : entry.getValue().entrySet()) {
                        tile.putSample(sampleEntry.getKey(), sampleEntry.getValue());
                    }
                    writeTile(tileCoord, tile);
                }
            }
        }
    }

    @Override
    public void saveGrid(AccurateHeightGrid grid) {
        try (var access = lifecycle.enter()) {
            if (grid == null) {
                return;
            }
            LinkedHashMap<Coordinate, SparseAccurateTile> updates = new LinkedHashMap<>();
            for (int index = 0; index < grid.request().sampleCount(); index++) {
                long sampleKey = AccurateHeightSample.key(grid.request().blockX(index), grid.request().blockZ(index));
                Coordinate tileCoord = Coordinate.fromSampleKey(sampleKey);
                SparseAccurateTile tile = updates.computeIfAbsent(
                        tileCoord,
                        ignored -> new SparseAccurateTile(tileCoord.tileX(), tileCoord.tileZ()));
                tile.putSample(
                        sampleKey,
                        new AccurateHeightSample(
                                grid.worldSurface()[index],
                                grid.oceanFloor()[index],
                                grid.motionBlocking()[index]));
            }

            for (Map.Entry<Coordinate, SparseAccurateTile> entry : updates.entrySet()) {
                Coordinate tileCoord = entry.getKey();
                synchronized (lockFor(tileCoord)) {
                    SparseAccurateTile tile = loadTile(tileCoord, true);
                    if (tile == null) {
                        continue;
                    }
                    tile.mergeFrom(entry.getValue());
                    writeTile(tileCoord, tile);
                }
            }
        }
    }

    @Override
    public void close() {
        lifecycle.close(() -> {
            synchronized (decodedTileCacheLock) {
                decodedTileCache.clear();
            }
            // 关闭已排空访问者，瓦片锁不再被旧请求引用，可以一起释放。
            tileLocks.clear();
        });
    }

    Path namespaceRoot() {
        return namespaceRoot;
    }

    Path tilePath(int tileX, int tileZ) {
        return tilePath(new Coordinate(tileX, tileZ));
    }

    private void initializeNamespace() {
        try {
            Files.createDirectories(dimensionRoot);
            clearStaleFingerprints();
            Files.createDirectories(namespaceRoot);
        } catch (IOException failure) {
            throw new IllegalStateException("failed to initialize accurate sample namespace", failure);
        }
    }

    /** 保留最近旧指纹命名空间，配置从A切B再回A仍可复用采样。 */
    private static final int RETAINED_NAMESPACES = 3;

    /** 只管理符合采样指纹格式的目录，不能清理同目录下其他组件的数据。 */
    private static final java.util.regex.Pattern NAMESPACE_NAME = java.util.regex.Pattern.compile("[0-9a-f]{64}");

    /** 仅清理超过保留数的旧指纹目录并记录结果，避免构造时无差别递归删除全部非当前目录。 */
    private void clearStaleFingerprints() {
        final java.util.List<Path> stale = new java.util.ArrayList<>();
        try (var stream = Files.list(dimensionRoot)) {
            stream.filter(Files::isDirectory)
                    .filter(path -> NAMESPACE_NAME.matcher(path.getFileName().toString()).matches())
                    .filter(path -> !path.getFileName().toString().equals(fingerprint.namespace()))
                    .forEach(stale::add);
        } catch (IOException failure) {
            LOGGER.warn("扫描精确样本指纹命名空间失败: {}", dimensionRoot, failure);
            return;
        }
        if (stale.size() <= RETAINED_NAMESPACES) {
            return;
        }
        stale.sort(java.util.Comparator.comparingLong(FileBackedAccurateSampleStore::lastModified).reversed());
        final java.util.List<String> dropped = new java.util.ArrayList<>();
        for (int i = RETAINED_NAMESPACES; i < stale.size(); i++) {
            Path path = stale.get(i);
            dropped.add(path.getFileName().toString());
            FileStorageIO.deleteTree(path, LOGGER, "清理过期精确样本指纹命名空间失败");
        }
        if (!dropped.isEmpty()) {
            LOGGER.info("清理了 {} 个过期精确样本指纹命名空间（保留最近 {} 个）: {}",
                    dropped.size(), RETAINED_NAMESPACES, dropped);
        }
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException unreadable) {
            return 0L;
        }
    }

    private Object lockFor(Coordinate tileCoord) {
        return tileLocks.computeIfAbsent(tileCoord, ignored -> new Object());
    }

    /** 缺失或已确认损坏的瓦片允许重建，暂时读失败必须保留磁盘原件并跳过写入。 */
    private SparseAccurateTile loadTile(Coordinate tileCoord, boolean createMissing) {
        SparseAccurateTile cached = getCachedTile(tileCoord);
        if (cached != null) {
            return cached;
        }

        Path path = tilePath(tileCoord);
        if (!Files.exists(path)) {
            return createMissing ? new SparseAccurateTile(tileCoord.tileX(), tileCoord.tileZ()) : null;
        }
        try {
            byte[] data = Files.readAllBytes(path);
            SparseAccurateTile tile = codec.decode(tileCoord, data);
            if (tile == null) {
                evictTile(tileCoord);
                FileStorageIO.quarantineCorrupt(path, LOGGER, "精确样本瓦片损坏，已隔离");
                return createMissing ? new SparseAccurateTile(tileCoord.tileX(), tileCoord.tileZ()) : null;
            }
            cacheTile(tileCoord, tile);
            return tile;
        } catch (IOException failure) {
            LOGGER.warn("读取精确样本瓦片失败: {}", path, failure);
            return null;
        }
    }

    private SparseAccurateTile getCachedTile(Coordinate tileCoord) {
        synchronized (decodedTileCacheLock) {
            return decodedTileCache.get(tileCoord);
        }
    }

    private void cacheTile(Coordinate tileCoord, SparseAccurateTile tile) {
        synchronized (decodedTileCacheLock) {
            decodedTileCache.put(tileCoord, tile);
        }
    }

    private void evictTile(Coordinate tileCoord) {
        synchronized (decodedTileCacheLock) {
            decodedTileCache.remove(tileCoord);
        }
    }

    private void writeTile(Coordinate tileCoord, SparseAccurateTile tile) {
        Path path = tilePath(tileCoord);
        try {
            byte[] data = codec.encode(tile);
            FileStorageIO.writeBytesAtomic(path, data);
            cacheTile(tileCoord, tile);
        } catch (IOException | RuntimeException failure) {
            net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
            // 写前会原地合并缓存瓦片；失败必须驱逐，否则本实例把未落盘更新冒充文件命中。
            // 保留磁盘旧版，后续访问重新读取；缓存可重采，不把磁盘失败升级成整路失败。
            evictTile(tileCoord);
            LOGGER.warn("写入精确样本瓦片失败: {}", path, failure);
        }
    }

    private Path tilePath(Coordinate tileCoord) {
        return namespaceRoot
                .resolve(Integer.toString(tileCoord.tileX()))
                .resolve(tileCoord.tileZ() + ".bin");
    }

}
