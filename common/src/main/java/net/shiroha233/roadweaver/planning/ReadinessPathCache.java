/* 文件职责：在单个世界的就绪扫描中短期复用路径，并按端点和连接状态区分缓存。 */
package net.shiroha233.roadweaver.planning;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.packRegion;

/** 该连接发布或撤回时立即重读，其他变化最多复用两秒。世界会话清理时整体丢弃。 */
final class ReadinessPathCache {
    private static final long REFRESH_MILLIS = 2_000L;

    private final Map<StructureConnection, CachedPath> paths = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    ReadinessPathCache() {
        this(System::currentTimeMillis);
    }

    ReadinessPathCache(LongSupplier clock) {
        this.clock = clock;
    }

    List<BlockPos> get(StructureConnection connection, Supplier<List<BlockPos>> load) {
        return get(connection, ignored -> this, load);
    }

    List<BlockPos> get(StructureConnection connection, Function<PlannedPathKey, Object> revision,
                       Supplier<List<BlockPos>> load) {
        IndexedPath path = indexed(connection, revision, load);
        return path == null ? null : path.stations;
    }

    /** 过期后重查路径，只有同一版本、同一不可变路线才能沿用已有分区。 */
    IndexedPath indexed(StructureConnection connection, Function<PlannedPathKey, Object> revision,
                        Supplier<List<BlockPos>> load) {
        long now = clock.getAsLong();
        CachedPath cached = paths.get(connection);
        PlannedPathKey route = cached == null ? PlannedPathKey.of(connection) : cached.route;
        Object version = revision.apply(route);
        if (cached != null && cached.version == version && now < cached.refreshAfterMillis) return cached.path;

        StructureConnection key = new StructureConnection(
                connection.from().immutable(), connection.to().immutable(), connection.status());
        // 首次从文件读回也会发布内存条目，复查时命中内存。同一路连续改写时取最新值直接交还。
        for (int attempt = 0; attempt < 2; attempt++) {
            List<BlockPos> path = load.get();
            if (path != null && path.isEmpty()) path = null;
            Object current = revision.apply(route);
            // 前后都为空却读到了路径，说明中途曾发布又撤回。
            if (version == current && (current != null || path == null)) {
                IndexedPath index = null;
                if (path != null) {
                    index = cached != null && cached.matches(version, path) ? cached.path : new IndexedPath(path);
                }
                var loaded = new CachedPath(index, route, version, now + REFRESH_MILLIS);
                boolean saved = cached == null ? paths.putIfAbsent(key, loaded) == null : paths.replace(key, cached, loaded);
                if (!saved) {
                    // 邻区同时读到同一稿时，共用先发布的索引。异稿由下一次版本检查决定。
                    CachedPath winner = paths.get(key);
                    if (winner != null && winner.matches(version, path)) return winner.path;
                }
                return index;
            }
            version = current;
        }
        List<BlockPos> latest = load.get();
        return latest == null || latest.isEmpty() ? null : new IndexedPath(latest);
    }

    private record CachedPath(IndexedPath path, PlannedPathKey route, Object version, long refreshAfterMillis) {
        boolean matches(Object revision, List<BlockPos> stations) {
            return version == revision && path != null && path.stations == stations;
        }
    }

    /** 就绪检查只查有无草稿。首次需要实际位置时再分区，保留折返同一区域的全部站点。 */
    static final class IndexedPath {
        private static final int REGION_BLOCKS = RoadPlanningReadinessIndex.REGION_CHUNKS * 16;
        private final List<BlockPos> stations;
        private Long2ObjectOpenHashMap<List<BlockPos>> regions;

        IndexedPath(List<BlockPos> stations) {
            this.stations = PlannedRoute.freeze(stations);
        }

        synchronized List<BlockPos> inRegion(int regionX, int regionZ) {
            if (regions == null) {
                var buckets = new Long2ObjectOpenHashMap<List<BlockPos>>(2);
                for (BlockPos pos : stations) {
                    long key = packRegion(Math.floorDiv(pos.getX(), REGION_BLOCKS),
                            Math.floorDiv(pos.getZ(), REGION_BLOCKS));
                    buckets.computeIfAbsent(key, ignored -> new ArrayList<>()).add(pos);
                }
                buckets.replaceAll((key, bucket) -> bucket.size() == stations.size() ? stations : List.copyOf(bucket));
                regions = buckets;
            }
            return regions.getOrDefault(packRegion(regionX, regionZ), List.of());
        }
    }
}
