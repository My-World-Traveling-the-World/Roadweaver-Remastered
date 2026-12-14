/* 文件职责：在单个世界的就绪扫描中短期复用路径，并按端点和连接状态区分缓存。 */
package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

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

    /** 过期后执行实际路径查询，查询异常直接交回调用方，成功后保存不可变快照。 */
    List<BlockPos> get(StructureConnection connection, Function<PlannedPathKey, Object> revision,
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
                if (path != null) path = List.copyOf(path);
                var loaded = new CachedPath(path, route, version, now + REFRESH_MILLIS);
                if (cached == null) paths.putIfAbsent(key, loaded);
                else paths.replace(key, cached, loaded);
                return path;
            }
            version = current;
        }
        List<BlockPos> latest = load.get();
        return latest == null || latest.isEmpty() ? null : List.copyOf(latest);
    }

    private record CachedPath(List<BlockPos> path, PlannedPathKey route, Object version, long refreshAfterMillis) {}
}
