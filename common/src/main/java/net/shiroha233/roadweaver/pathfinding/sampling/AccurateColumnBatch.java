/* 文件职责：编排逐列与规则网格精确采样，共享瓦片认领及原缓存端口。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 整块调度不进入此类；逐列和网格必须共享同一实例的瓦片状态。 */
final class AccurateColumnBatch {
    /** 高度缓存由门面统一持有，保留整块派生列、分片与容量口径。 */
    interface Cache {
        AccurateHeightSample get(long key, int x, int z);
        void put(long key, AccurateHeightSample sample);
        void ensureOpen();
    }

    private final AccurateHeightBackend backend;
    private final AccurateSampleStore store;
    private final Cache cache;
    private final AccurateTileClaims claims;
    private final AccurateSamplePublications publications;

    /** 只注入等待预算，生产仍读取同一配置，不更换任何高度计算实现。 */
    AccurateColumnBatch(AccurateHeightBackend backend, AccurateSampleStore store, Cache cache,
                        java.util.function.LongSupplier timeoutMs) {
        this(backend, store, cache, timeoutMs, new AccurateSamplePublications());
    }

    /** 生产可让整块与列/网格共用版本，独立夹具仍默认拥有自己的上下文。 */
    AccurateColumnBatch(AccurateHeightBackend backend, AccurateSampleStore store, Cache cache,
                        java.util.function.LongSupplier timeoutMs, AccurateSamplePublications publications) {
        this.publications = publications;
        this.backend = backend;
        this.store = store;
        this.cache = cache;
        this.claims = new AccurateTileClaims(cache::ensureOpen, timeoutMs);
    }

    /** 先结案认领，存储和后端资源仍由门面统一关闭。 */
    void close(IllegalStateException failure) {
        claims.close(failure);
    }

    Optional<AccurateHeightGrid> loadStoredGrid(AccurateHeightGridRequest request) {
        cache.ensureOpen();
        int sampleCount = request.sampleCount();
        int[] worldSurface = new int[sampleCount];
        int[] oceanFloor = new int[sampleCount];
        int[] motionBlocking = new int[sampleCount];
        LinkedHashMap<Long, Integer> missingIndexes = new LinkedHashMap<>();
        for (int index = 0; index < sampleCount; index++) {
            int blockX = request.blockX(index);
            int blockZ = request.blockZ(index);
            long key = AccurateHeightSample.key(blockX, blockZ);
            AccurateHeightSample sample = cache.get(key, blockX, blockZ);
            if (sample == null) {
                missingIndexes.put(key, index);
            } else {
                fillGridColumn(worldSurface, oceanFloor, motionBlocking, index, sample);
            }
        }
        if (!missingIndexes.isEmpty()) {
            Map<Long, AccurateHeightSample> stored = store.loadSamples(missingIndexes.keySet());
            cache.ensureOpen();
            LinkedHashSet<Long> loadedTiles = new LinkedHashSet<>();
            for (Map.Entry<Long, Integer> entry : missingIndexes.entrySet()) {
                AccurateHeightSample sample = stored.get(entry.getKey());
                if (sample == null) {
                    publications.publishedTiles(loadedTiles);
                    return Optional.empty();
                }
                cache.put(entry.getKey(), sample);
                int index = entry.getValue();
                loadedTiles.add(SamplerStatics.tileKey(request.blockX(index), request.blockZ(index)));
                fillGridColumn(worldSurface, oceanFloor, motionBlocking, index, sample);
            }
            // 只查盘也可能让并发请求的旧未命中失效；版本只能在样本进入缓存之后发布。
            publications.publishedTiles(loadedTiles);
        }
        return Optional.of(new AccurateHeightGrid(request, worldSurface, oceanFloor, motionBlocking));
    }

    AccurateHeightGrid sampleGridInternal(AccurateHeightGridRequest request,
                                          AccurateSamplingProgress progress, boolean acceleratedOnly) {
        // 等待他人后重新检查缓存，冲突次数不能变成递归深度。
        for (;;) {
            AccurateHeightGrid resolved = sampleGridOnce(request, progress, acceleratedOnly);
            if (resolved != null) return resolved;
        }
    }

    private AccurateHeightGrid sampleGridOnce(AccurateHeightGridRequest request,
                                              AccurateSamplingProgress progress, boolean acceleratedOnly) {
        cache.ensureOpen();
        // 必须早于首次缓存扫描；磁盘未命中快照可能在返回前已被其他批次的发布淘汰。
        long observedVersion = publications.version();
        AccurateSamplingProgress sink = progress == null ? AccurateSamplingProgress.NONE : progress;
        int sampleCount = request.sampleCount();
        int[] worldSurface = null;
        int[] oceanFloor = null;
        int[] motionBlocking = null;
        IntArrayList missingIndexes = new IntArrayList(sampleCount);

        for (int index = 0; index < sampleCount; index++) {
            int blockX = request.blockX(index);
            int blockZ = request.blockZ(index);
            long key = AccurateHeightSample.key(blockX, blockZ);
            AccurateHeightSample cached = cache.get(key, blockX, blockZ);
            if (cached != null) {
                if (worldSurface == null) {
                    worldSurface = new int[sampleCount];
                    oceanFloor = new int[sampleCount];
                    motionBlocking = new int[sampleCount];
                }
                AccurateSamplingStats.recordColumnCacheHit();
                fillGridColumn(worldSurface, oceanFloor, motionBlocking, index, cached);
                continue;
            }
            AccurateSamplingStats.recordColumnCacheMiss();
            missingIndexes.add(index);
        }

        if (missingIndexes.isEmpty()) {
            return new AccurateHeightGrid(request, worldSurface, oceanFloor, motionBlocking);
        }

        LongArrayList missingKeys = new LongArrayList(missingIndexes.size());
        for (int offset = 0; offset < missingIndexes.size(); offset++) {
            int index = missingIndexes.getInt(offset);
            missingKeys.add(AccurateHeightSample.key(request.blockX(index), request.blockZ(index)));
        }
        Map<Long, AccurateHeightSample> stored = store.loadSamples(missingKeys);
        // 关闭可能发生在读盘期间，不能再发布这份迟到快照。
        cache.ensureOpen();
        if (stored.isEmpty() && missingIndexes.size() == sampleCount) {
            return sampleWholeGridWithTileLease(request, sink, acceleratedOnly, observedVersion);
        }

        if (worldSurface == null) {
            worldSurface = new int[sampleCount];
            oceanFloor = new int[sampleCount];
            motionBlocking = new int[sampleCount];
        }

        var loadedTiles = new LongLinkedOpenHashSet();
        IntArrayList unresolvedIndexes = new IntArrayList(missingIndexes.size());
        var unresolved = new Long2ObjectLinkedOpenHashMap<BlockPos>();
        for (int offset = 0; offset < missingIndexes.size(); offset++) {
            int index = missingIndexes.getInt(offset);
            long key = missingKeys.getLong(offset);
            AccurateHeightSample sample = stored.get(key);
            if (sample != null) {
                cache.put(key, sample);
                loadedTiles.add(SamplerStatics.tileKey(request.blockX(index), request.blockZ(index)));
                fillGridColumn(worldSurface, oceanFloor, motionBlocking, index, sample);
                continue;
            }
            unresolvedIndexes.add(index);
            unresolved.put(key, new BlockPos(request.blockX(index), 0, request.blockZ(index)));
        }

        // 部分命中的已读列也要通知其他批次，不能等本批补采完成才记录。
        observedVersion = publications.publishedTiles(loadedTiles, observedVersion);
        if (!unresolved.isEmpty()) {
            // 网格已经查过内存和磁盘；沿用首次观察点，只有并发发布或等待后才需重查。
            var sampled = new Long2ObjectOpenHashMap<AccurateHeightSample>(unresolved.size());
            resolveMisses(unresolved, sampled, observedVersion, sink, acceleratedOnly ? Request.ACCELERATED : Request.REQUIRED);
            for (int offset = 0; offset < unresolvedIndexes.size(); offset++) {
                int index = unresolvedIndexes.getInt(offset);
                long key = AccurateHeightSample.key(request.blockX(index), request.blockZ(index));
                AccurateHeightSample sample = sampled.get(key);
                if (sample == null) {
                    throw new IllegalStateException("Missing accurate height column "
                            + request.blockX(index) + "," + request.blockZ(index));
                }
                fillGridColumn(worldSurface, oceanFloor, motionBlocking, index, sample);
            }
        }

        return new AccurateHeightGrid(request, worldSurface, oceanFloor, motionBlocking);
    }

    /** 只读与补采共用内存、磁盘和发布顺序。只读查询剔除缺列，不参与采样计数和后端认领。 */
    Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions,
                                                    AccurateSamplingProgress progress, boolean cacheOnly) {
        if (positions == null || positions.isEmpty()) {
            return Map.of();
        }
        var batch = lookup(positions, !cacheOnly);
        if (cacheOnly) {
            for (long key : batch.missing().keySet()) batch.samples().remove(key);
        } else {
            resolveMisses(batch.missing(), batch.samples(), batch.observedVersion(), progress, Request.REQUIRED);
        }
        return Collections.unmodifiableMap(batch.samples());
    }

    /** 保留首轮缺列和查缓存前的发布版本，供本次请求在选定整块或逐列后继续认领。 */
    record Lookup(Long2ObjectLinkedOpenHashMap<AccurateHeightSample> samples,
                  Long2ObjectLinkedOpenHashMap<BlockPos> missing, long observedVersion) {}

    Lookup lookup(Collection<BlockPos> positions, boolean countMemoryAccess) {
        cache.ensureOpen();
        long observedVersion = publications.version();

        // 缺列先占位，补齐时沿用首次出现的顺序，省去独立的去重表和最终重排。
        var result = new Long2ObjectLinkedOpenHashMap<AccurateHeightSample>(positions.size());
        var unresolved = new Long2ObjectLinkedOpenHashMap<BlockPos>();
        for (BlockPos position : positions) {
            if (position == null) continue;
            long key = AccurateHeightSample.key(position.getX(), position.getZ());
            if (result.containsKey(key)) continue;
            AccurateHeightSample cached = cache.get(key, position.getX(), position.getZ());
            result.put(key, cached);
            if (cached != null) {
                if (countMemoryAccess) AccurateSamplingStats.recordColumnCacheHit();
                continue;
            }
            if (countMemoryAccess) AccurateSamplingStats.recordColumnCacheMiss();
            unresolved.put(key, position);
        }

        observedVersion = resolveStoredColumns(unresolved, result, observedVersion);
        return new Lookup(result, unresolved, observedVersion);
    }

    /** 调用方已处理整块并从缺列中移除。若期间同瓦片发生发布，认领后仍按首次观察点重查。 */
    void completeSparse(Lookup batch) {
        completeSparse(batch, Request.REQUIRED);
    }

    /** 可选调查只发布后端本次确实返回的列。精修、终验和加速网格仍要求完整结果。 */
    enum Request { REQUIRED, ACCELERATED, SURVEY }

    void completeSparse(Lookup batch, Request request) {
        if (batch.missing().isEmpty()) return;
        cache.ensureOpen();
        AccurateSamplingStats.recordTransientColumns(batch.missing().size());
        resolveMisses(batch.missing(), batch.samples(), batch.observedVersion(), AccurateSamplingProgress.NONE, request);
    }

    private void resolveMisses(Map<Long, BlockPos> unresolved, Map<Long, AccurateHeightSample> result,
                               long observedVersion, AccurateSamplingProgress progress, Request request) {
        while (!unresolved.isEmpty()) {
            var byTile = SamplerStatics.groupColumnsByTile(unresolved);
            try (AccurateTileClaims.Lease lease = claims.claim(byTile.keySet(), request == Request.ACCELERATED)) {
                if (lease.isOwner()) {
                    try {
                        // 只重查本次认领涉及的发布槽，冷批次不会无条件二次扫描全部列。
                        if (publications.changedSince(lease.keys(), observedVersion)) {
                            resolveCachedColumns(unresolved, result);
                            resolveStoredColumns(unresolved, result, observedVersion);
                            byTile = SamplerStatics.groupColumnsByTile(unresolved);
                        }
                        // 瓦片整批认领，重查后只会减少缺列。全命中时直接唤醒等待者。
                        if (!unresolved.isEmpty()) {
                            sampleOwnedColumns(byTile, unresolved.size(), result, progress, request);
                        }
                        lease.succeed();
                        return;
                    } catch (Throwable failure) {
                        // 认领期间的重查、补采和保存异常都须通知等待者。
                        lease.fail(failure);
                        throw failure;
                    }
                } else {
                    lease.await();
                }
            }
            // 下一轮的观察点仍须早于缓存和磁盘重查，否则会漏掉重查期间的新发布。
            observedVersion = publications.version();
            resolveCachedColumns(unresolved, result);
            observedVersion = resolveStoredColumns(unresolved, result, observedVersion);
        }
    }

    private void sampleOwnedColumns(
            Map<Long, List<BlockPos>> positionsByTile,
            int columnCount,
            Map<Long, AccurateHeightSample> result,
            AccurateSamplingProgress progress,
            Request request) {
        var requested = new ArrayList<BlockPos>(columnCount);
        for (var columns : positionsByTile.values()) requested.addAll(columns);
        AccurateSamplingProgress sink = progress == null ? AccurateSamplingProgress.NONE : progress;
        Map<Long, AccurateHeightSample> sampled = request == Request.ACCELERATED
                ? backend.sampleAcceleratedPositions(requested, sink)
                : backend.samplePositions(requested, sink);
        var verified = new Long2ObjectLinkedOpenHashMap<AccurateHeightSample>(columnCount);
        for (BlockPos position : requested) {
            long key = AccurateHeightSample.key(position.getX(), position.getZ());
            AccurateHeightSample sample = sampled.get(key);
            if (sample == null) {
                if (request == Request.SURVEY) {
                    result.remove(key);
                    continue;
                }
                throw new IllegalStateException("Missing accurate height column " + position.getX() + "," + position.getZ());
            }
            verified.put(key, sample);
        }
        cache.ensureOpen();
        if (verified.isEmpty()) return;
        store.saveSamples(verified);
        // 保存可能与关闭交错；持久化已进入也不能在关闭后重新发布内存样本。
        cache.ensureOpen();
        for (var entry : verified.long2ObjectEntrySet()) {
            long key = entry.getLongKey();
            AccurateHeightSample sample = entry.getValue();
            cache.put(key, sample);
            result.put(key, sample);
        }
        publications.publishedTiles(positionsByTile.keySet());
    }

    /** 整网格与逐列请求共用瓦片认领，避免两类请求无约束地重复计算。 */
    AccurateHeightGrid sampleWholeGridWithTileLease(AccurateHeightGridRequest request,
                                                            AccurateSamplingProgress progress,
                                                            boolean acceleratedOnly, long observedVersion) {
        var tileKeys = new LongLinkedOpenHashSet();
        for (int index = 0; index < request.sampleCount(); index++) {
            tileKeys.add(SamplerStatics.tileKey(request.blockX(index), request.blockZ(index)));
        }
        try (AccurateTileClaims.Lease lease = claims.claim(tileKeys, acceleratedOnly)) {
            if (!lease.isOwner()) {
                lease.await();
                // 已等待后迭代重查缓存，不把争用次数累计成递归深度。
                return null;
            }
            // 新版本只要求重查，不当作高度结果；释放临时认领后沿原网格路径补缺。
            if (publications.changedSince(tileKeys, observedVersion)) {
                lease.succeed();
                return null;
            }
            try {
                AccurateHeightGrid sampled = acceleratedOnly
                        ? backend.sampleAcceleratedGrid(request, progress)
                        : backend.sampleGrid(request, progress);
                if (sampled == null || !request.equals(sampled.request())) {
                    throw new IllegalStateException("Accurate height backend returned a different grid request");
                }
                cache.ensureOpen();
                // 与逐列一致，保存调用返回后才发布；端口抛错不能被缓存吞掉。
                // 文件缓存后端会告警并吞掉部分 IO 错误，正常返回不等于确认数据已落盘。
                store.saveGrid(sampled);
                cache.ensureOpen();
                cacheGridColumns(sampled);
                publications.publishedTiles(tileKeys);
                lease.succeed();
                return sampled;
            } catch (Throwable failure) {
                lease.fail(failure);
                throw failure;
            }
        }
    }

    void resolveCachedColumns(Map<Long, BlockPos> unresolved,
                                      Map<Long, AccurateHeightSample> result) {
        Iterator<Map.Entry<Long, BlockPos>> iterator = unresolved.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, BlockPos> entry = iterator.next();
            BlockPos position = entry.getValue();
            AccurateHeightSample sample = cache.get(entry.getKey(), position.getX(), position.getZ());
            if (sample == null) continue;
            result.put(entry.getKey(), sample);
            iterator.remove();
        }
    }

    private long resolveStoredColumns(Map<Long, BlockPos> unresolved, Map<Long, AccurateHeightSample> result,
                                      long observedVersion) {
        if (unresolved.isEmpty()) {
            return observedVersion;
        }
        Map<Long, AccurateHeightSample> stored = store.loadSamples(unresolved.keySet());
        cache.ensureOpen();
        if (stored.isEmpty()) {
            return observedVersion;
        }
        LinkedHashSet<Long> loadedTiles = new LinkedHashSet<>();
        Iterator<Map.Entry<Long, BlockPos>> iterator = unresolved.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, BlockPos> entry = iterator.next();
            AccurateHeightSample sample = stored.get(entry.getKey());
            if (sample == null) {
                continue;
            }
            cache.put(entry.getKey(), sample);
            result.put(entry.getKey(), sample);
            loadedTiles.add(SamplerStatics.tileKey(entry.getValue().getX(), entry.getValue().getZ()));
            iterator.remove();
        }
        // 与后端计算发布共用版本口径，避免只读盘命中后外层仍重复计算整网格。
        return publications.publishedTiles(loadedTiles, observedVersion);
    }

    void fillGridColumn(int[] worldSurface,
                                int[] oceanFloor,
                                int[] motionBlocking,
                                int index,
                                AccurateHeightSample sample) {
        worldSurface[index] = sample.worldSurfaceWg();
        oceanFloor[index] = sample.oceanFloorWg();
        motionBlocking[index] = sample.motionBlockingNoLeaves();
    }

    void cacheGridColumns(AccurateHeightGrid grid) {
        for (int index = 0; index < grid.request().sampleCount(); index++) {
            cache.put(
                    AccurateHeightSample.key(grid.request().blockX(index), grid.request().blockZ(index)),
                    new AccurateHeightSample(
                            grid.worldSurface()[index],
                            grid.oceanFloor()[index],
                            grid.motionBlocking()[index]));
        }
    }

}
