/* 文件职责：按版本号失效的只读快照缓存（通用、可确定性测试）。 */
package net.shiroha233.roadweaver.persistence.files;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/** 同一把锁保护每个世界的发布版本和只读快照，调用方负责冻结快照内容。 */
final class VersionedSnapshotCache<K, S> {
    private final Map<K, S> cache = new HashMap<>();
    private final Map<K, Long> versions = new HashMap<>();

    synchronized S getOrLoad(K key, Supplier<S> loader) {
        return cache.computeIfAbsent(key, ignored -> loader.get());
    }

    void bump(K key) {
        bump(key, true);
    }

    /** 连接状态也推进存档版本，但位置和来源相同的结构快照可以继续读。 */
    synchronized void bump(K key, boolean invalidate) {
        versions.put(key, versions.getOrDefault(key, 0L) + 1L);
        if (invalidate) cache.remove(key);
    }

    synchronized long version(K key) {
        return versions.getOrDefault(key, 0L);
    }

    synchronized void reset() {
        cache.clear();
        versions.clear();
    }

    synchronized int size() {
        return cache.size();
    }
}
