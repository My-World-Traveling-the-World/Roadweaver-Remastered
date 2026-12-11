/* 文件职责：在单个世界的就绪扫描中短期复用路径，并按端点和连接状态区分缓存。 */
package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** 有路径和缺路径都在两秒后重读。世界会话清理时由门面整体丢弃此缓存。 */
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

    /** 过期后执行实际路径查询，查询异常直接交回调用方，成功后保存不可变快照。 */
    List<BlockPos> get(StructureConnection connection, Supplier<List<BlockPos>> load) {
        StructureConnection key = new StructureConnection(
                connection.from().immutable(), connection.to().immutable(), connection.status());
        long now = clock.getAsLong();
        CachedPath cached = paths.get(key);
        if (cached != null && now < cached.refreshAfterMillis) return cached.path;

        List<BlockPos> path = load.get();
        if (path != null && path.isEmpty()) path = null;
        if (path != null) path = List.copyOf(path);
        paths.put(key, new CachedPath(path, now + REFRESH_MILLIS));
        return path;
    }

    private record CachedPath(List<BlockPos> path, long refreshAfterMillis) {}
}
