/* 文件职责：按存档隔离缓存地图快照，并统一清理地图运行态缓存。 */
package net.shiroha233.roadweaver.client.map.data;

import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.resources.ResourceLocation;

/**
 * 地图快照缓存 - 按存档隔离的线程安全缓存管理
 */
public final class MapSnapshotCache {
    private static final ConcurrentHashMap<String, ConcurrentHashMap<ResourceLocation, MapSnapshotStore>> STORES_BY_WORLD = new ConcurrentHashMap<>();
    private static volatile String currentWorldId = null;
    private static final AtomicInteger CLEAR_SEQ = new AtomicInteger();

    private MapSnapshotCache() {}

    public static void setCurrentWorldId(String worldId) {
        currentWorldId = worldId;
    }

    public static String getCurrentWorldId() {
        return currentWorldId;
    }

    public static MapSnapshot peek(ResourceLocation dimensionId) {
        if (dimensionId == null) return null;
        String wid = currentWorldId;
        if (wid == null) return null;
        var stores = STORES_BY_WORLD.get(wid);
        var store = stores == null ? null : stores.get(dimensionId);
        return store == null ? null : store.snapshot();
    }

    public static void put(ResourceLocation dimensionId, MapSnapshot s) {
        if (s == null) remove(dimensionId);
        else putStoreSnapshot(dimensionId, MapSnapshotStore.fromSnapshot(s));
    }

    public static MapSnapshotStore store(ResourceLocation dimensionId) {
        if (dimensionId == null) return new MapSnapshotStore();
        String wid = currentWorldId;
        if (wid == null) return new MapSnapshotStore();
        ConcurrentHashMap<ResourceLocation, MapSnapshotStore> stores = STORES_BY_WORLD.computeIfAbsent(wid, k -> new ConcurrentHashMap<>());
        return stores.computeIfAbsent(dimensionId, id -> new MapSnapshotStore());
    }

    public static void putStoreSnapshot(ResourceLocation dimensionId, MapSnapshotStore store) {
        String wid = currentWorldId;
        if (wid == null || dimensionId == null || store == null) return;
        STORES_BY_WORLD.computeIfAbsent(wid, k -> new ConcurrentHashMap<>()).put(dimensionId, store);
    }

    public static void applyPatch(ResourceLocation dimensionId, MapSnapshotPatch patch) {
        if (dimensionId == null || patch == null) return;
        store(dimensionId).apply(patch);
    }

    /** 地图关闭时也更新本存档缓存，避免重新打开时显示旧的通路。 */
    public static void clearRoadLayer(ResourceLocation dimensionId) {
        store(dimensionId).clearRoadLayer();
    }

    public static void remove(ResourceLocation dimensionId) {
        if (dimensionId == null) return;
        String wid = currentWorldId;
        if (wid == null) return;
        ConcurrentHashMap<ResourceLocation, MapSnapshotStore> stores = STORES_BY_WORLD.get(wid);
        if (stores != null) stores.remove(dimensionId);
    }

    public static void scheduleClear(long delayMs) {
        int token = CLEAR_SEQ.incrementAndGet();
        long d = Math.max(0L, delayMs);
        Executor delayed = CompletableFuture.delayedExecutor(d, TimeUnit.MILLISECONDS);
        CompletableFuture.runAsync(() -> {
            if (CLEAR_SEQ.get() == token) {
                clearCurrentWorld();
            }
        }, delayed);
    }

    public static void cancelClear() {
        CLEAR_SEQ.incrementAndGet();
    }

    public static void clearNow() {
        CLEAR_SEQ.incrementAndGet();
        clearCurrentWorld();
    }

    public static void clearAll() {
        CLEAR_SEQ.incrementAndGet();
        STORES_BY_WORLD.clear();
    }

    public static void clearWorld(String worldId) {
        if (worldId == null) return;
        STORES_BY_WORLD.remove(worldId);
    }

    private static void clearCurrentWorld() {
        clearWorld(currentWorldId);
    }
}

