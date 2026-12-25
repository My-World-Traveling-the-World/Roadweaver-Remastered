/* 文件职责：复用完整群系集合交集的有效见证，减少结构起点预筛的重复遍历。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 仅保存已确认相交的群系，命中时重新核对两侧当前集合。
 * 无交集每次都完整遍历，数据包重载、生成器切换和容量耗尽均不会缓存成永久拒绝。
 */
final class BiomeIntersectionCache<T> {
    private final int capacity;
    private final IdentityHashMap<Iterable<T>, T> witnesses = new IdentityHashMap<>();
    private long hits;
    private long scans;
    private long visited;

    BiomeIntersectionCache(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("群系见证缓存容量必须为正");
        this.capacity = capacity;
    }

    /** 许可集合身份只用于查找见证，最终真假始终由当前集合决定。 */
    synchronized boolean intersects(Set<T> possible, Iterable<T> allowed, Predicate<T> stillAllowed) {
        T previous = witnesses.get(allowed);
        if (previous != null && possible.contains(previous) && stillAllowed.test(previous)) {
            hits++;
            return true;
        }
        witnesses.remove(allowed);
        scans++;
        for (T biome : allowed) {
            visited++;
            if (!possible.contains(biome)) continue;
            if (witnesses.size() < capacity) witnesses.put(allowed, biome);
            return true;
        }
        return false;
    }

    synchronized Stats stats() { return new Stats(witnesses.size(), hits, scans, visited); }

    synchronized void clear() {
        witnesses.clear();
        hits = scans = visited = 0;
    }

    record Stats(int retained, long hits, long scans, long visited) {}
}
