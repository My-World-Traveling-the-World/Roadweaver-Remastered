/* 文件职责：按世界路径路由道路 ChunkPos 存储，并保留旧文件存储门面的对外语义。 */
package net.shiroha233.roadweaver.persistence.files;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.RoadReplacement;
import net.shiroha233.roadweaver.persistence.chunk.RoadChunkStore;
import net.shiroha233.roadweaver.persistence.chunk.RoadChunkChanges;
import net.shiroha233.roadweaver.persistence.chunk.RoadSnapshot;
import net.shiroha233.roadweaver.persistence.chunk.RoadFingerprint;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.LongPredicate;

/**
 * 道路文件存储门面。
 *
 * <p>磁盘目录由存档路径决定，内存中的施工台账属于本次打开的世界。关闭后即使重进同一目录，
 * 上一轮的迟到查询也不能重新打开分片，或使用新世界的施工台账。</p>
 */
public final class RoadFileStorage {
    private static final String CATEGORY = "roads";
    private static final ConcurrentMap<ServerLevel, RoadChunkStore> STORES = new ConcurrentHashMap<>();
    // 仅首次打开和卸载时持类锁。弱键只需活到最后一个迟到任务释放世界。
    private static final java.util.Set<ServerLevel> CLOSED = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    private RoadFileStorage() {}

    /** 诊断只看已发布的快照，禁止通过 store(level) 打开新存档或读盘。 */
    public static long estimatedSnapshotBytes() {
        long bytes = 0;
        for (var store : STORES.values()) {
            var snapshot = store.peekSnapshot();
            if (snapshot != null) bytes += snapshot.estimatedHeapBytes();
        }
        return bytes;
    }

    public static void addRoad(ServerLevel level, RoadData road) {
        if (road != null) addRoads(level, List.of(road));
    }

    public static RoadChunkChanges addRoads(ServerLevel level, Collection<RoadData> roads) {
        return addRoads(level, roads, java.util.Map.of());
    }

    public static RoadChunkChanges addRoads(ServerLevel level, Collection<RoadData> roads,
                                            java.util.Map<Long, RoadData> expectedDonors) {
        var current = store(level);
        return current == null ? RoadChunkChanges.EMPTY : current.addRoads(roads, expectedDonors);
    }

    public static RoadChunkChanges addConnectionRoads(ServerLevel level, Collection<RoadData> roads,
                                                      java.util.Map<Long, RoadData> expectedDonors) {
        var current = store(level);
        return current == null ? RoadChunkChanges.EMPTY : current.addConnectionRoads(roads, expectedDonors);
    }

    public static void preload(ServerLevel level) {
        var current = store(level);
        if (current != null) current.preload();
    }

    /** 不创建存储实例；世界关闭后晚到的远景请求不得重新打开旧存档。 */
    public static RoadSnapshot peekSnapshot(ServerLevel level) {
        if (!isOverworld(level)) return null;
        var existing = STORES.get(level);
        return existing == null ? null : existing.peekSnapshot();
    }

    /** 区块任务只使用已经打开的存档，避免晚到的任务重新创建旧世界存储。 */
    public static boolean commitConstruction(ServerLevel level, long fingerprint, Object version, Runnable mark) {
        var existing = STORES.get(level);
        return existing != null && existing.commitConstruction(fingerprint, version, mark);
    }

    public static boolean tryCommitConstruction(ServerLevel level, long fingerprint, Object version, Runnable mark) {
        var existing = STORES.get(level);
        return existing != null && existing.tryCommitConstruction(fingerprint, version, mark);
    }

    public static List<RoadData> queryRect(ServerLevel level,
                                           int minBlockX, int minBlockZ,
                                           int maxBlockX, int maxBlockZ) {
        var current = store(level);
        return current == null ? List.of() : current.queryRect(minBlockX, minBlockZ, maxBlockX, maxBlockZ);
    }

    public static CompletableFuture<List<RoadData>> queryRectAsync(ServerLevel level,
                                                                     int minBlockX, int minBlockZ,
                                                                     int maxBlockX, int maxBlockZ) {
        if (!isOverworld(level) || RoadLifecycle.isStopping()) {
            return CompletableFuture.completedFuture(List.of());
        }
        long epoch = ThreadPoolManager.currentEpoch();
        return ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.MAP_READ, () ->
                ThreadPoolManager.isEpoch(epoch)
                        ? queryRect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ)
                        : List.of());
    }

    public static List<RoadData> queryChunk(ServerLevel level, ChunkPos chunkPos) {
        return chunkPos == null ? List.of() : queryChunk(level, chunkPos.x, chunkPos.z);
    }

    public static List<RoadData> queryChunk(ServerLevel level, int chunkX, int chunkZ) {
        var current = store(level);
        return current == null ? List.of() : current.queryChunk(chunkX, chunkZ);
    }

    /** 完工检查沿用同一存档的区块索引；没有道路时仍视为无须施工。 */
    public static boolean allRoadFingerprintsMatch(ServerLevel level, ChunkPos chunkPos, LongPredicate matches) {
        if (!isOverworld(level)) return true;
        var current = store(level);
        return current != null && current.allRoadFingerprintsMatch(chunkPos, matches);
    }

    /** 传出同一代已读全的索引，避免宽查和区块回查基于不同版本。 */
    public static RoadSnapshot constructionSnapshot(ServerLevel level) {
        var current = store(level);
        return current == null ? null : current.constructionSnapshot();
    }

    public static boolean readyForRecovery(ServerLevel level) {
        var current = store(level);
        return current != null && current.readyForRecovery(System.nanoTime());
    }

    /** 查询存档实例的实际重读结果，冷启动健康读取无需清空计划。 */
    public static boolean reloadedAfterReadFailure(ServerLevel level) {
        var current = store(level);
        return current != null && current.reloadedAfterReadFailure();
    }

    public static Collection<RoadSnapshot.Entry> storedEntries(ServerLevel level) {
        var current = store(level);
        return current == null ? List.of() : current.storedEntries();
    }

    public static List<RoadData> loadAll(ServerLevel level) {
        var current = store(level);
        return current == null ? List.of() : current.loadAll();
    }

    public static RoadData loadByFingerprint(ServerLevel level, long fingerprint) {
        var current = store(level);
        return current == null ? null : current.loadByFingerprint(fingerprint);
    }

    public static RoadChunkStore.Deletion deleteRoadDetailed(ServerLevel level, long fingerprint, RoadData expected) {
        var current = store(level);
        return current == null ? RoadChunkStore.Deletion.EMPTY : current.deleteRoadDetailed(fingerprint, expected);
    }

    public static java.util.Set<Long> deleteRoad(ServerLevel level, long fingerprint) {
        return deleteRoadDetailed(level, fingerprint, null).changed();
    }

    public static java.util.Set<Long> deleteRoad(ServerLevel level, RoadData expected) {
        return deleteRoadDetailed(level, computeFingerprint(expected), expected).changed();
    }

    public static void replaceRoad(ServerLevel level, long oldFingerprint, RoadData newRoad) {
        var current = store(level);
        if (current != null) current.replaceRoad(oldFingerprint, newRoad);
    }

    /** 缺口提交直接在存储锁中完成，调用方不能预先拼装整条道路。 */
    public static RoadChunkStore.GapCommit mergeConstructionGaps(ServerLevel level, java.util.Map<Long, java.util.function.UnaryOperator<RoadData>> reports) {
        var current = store(level);
        return current == null ? new RoadChunkStore.GapCommit(RoadChunkStore.GapOutcome.FAILED, java.util.Set.of())
                : current.mergeConstructionGaps(reports);
    }

    public static RoadChunkChanges replaceRoads(ServerLevel level, Collection<RoadReplacement> replacements) {
        var current = store(level);
        return current == null ? RoadChunkChanges.EMPTY : current.replaceRoads(replacements);
    }

    public static RoadChunkChanges commitJunction(ServerLevel level, RoadData expectedDonor,
                                                   RoadData donor, RoadData secondary) {
        return commitJunction(level, expectedDonor, null, donor, secondary);
    }

    public static RoadChunkChanges commitConnectionJunction(ServerLevel level, RoadData expectedDonor,
            RoadData donor, RoadData secondary) {
        var current = store(level);
        return current == null ? RoadChunkChanges.EMPTY : current.commitConnectionJunction(expectedDonor, donor, secondary);
    }

    /** 主线程回执只针对本次打开的存档。 */
    public static void acceptJunction(ServerLevel level, RoadData branch) {
        var existing = STORES.get(level);
        if (existing != null) existing.acceptJunction(branch);
    }

    public static RoadChunkChanges commitJunction(ServerLevel level, RoadData expectedDonor,
            RoadData expectedSecondary, RoadData donor, RoadData secondary) {
        var current = store(level);
        return current != null ? current.commitJunction(expectedDonor, expectedSecondary, donor, secondary)
                : RoadChunkChanges.EMPTY;
    }

    public static boolean hasAnyRoad(ServerLevel level) {
        var current = store(level);
        return current != null && current.hasAnyRoad();
    }

    public static boolean hasRoadInRect(ServerLevel level,
                                        int minBlockX, int minBlockZ,
                                        int maxBlockX, int maxBlockZ) {
        var current = store(level);
        return current != null && current.hasRoadInRect(minBlockX, minBlockZ, maxBlockX, maxBlockZ);
    }

    public static void flush(ServerLevel level) {
        var current = store(level);
        if (current != null) current.flush();
    }

    public static void clearAll(ServerLevel level) {
        var current = store(level);
        if (current != null) current.clear();
    }

    public static void close(ServerLevel level) {
        if (!isOverworld(level)) return;
        RoadChunkStore removed;
        synchronized (RoadFileStorage.class) {
            CLOSED.add(level);
            removed = STORES.remove(level);
        }
        if (removed != null) removed.close();
    }

    public static void shutdown() {
        List<RoadChunkStore> removed;
        synchronized (RoadFileStorage.class) {
            CLOSED.addAll(STORES.keySet());
            removed = List.copyOf(STORES.values());
            STORES.clear();
        }
        removed.forEach(RoadChunkStore::close);
    }

    public static long computeFingerprint(RoadData road) {
        return RoadFingerprint.compute(road);
    }

    private static RoadChunkStore store(ServerLevel level) {
        if (!isOverworld(level)) return null;
        var current = STORES.get(level);
        if (current != null) return current;
        synchronized (RoadFileStorage.class) {
            if (RoadLifecycle.isStopping() || CLOSED.contains(level)) return null;
            return STORES.computeIfAbsent(level, world -> new RoadChunkStore(storagePath(world),
                    (changes, reopened) -> RoadConstructionLedger.revokeForReplacement(world, changes, reopened)));
        }
    }

    private static Path storagePath(ServerLevel level) {
        return FileStoragePathResolver.categoryRoot(level, CATEGORY).toAbsolutePath().normalize();
    }

    private static boolean isOverworld(ServerLevel level) {
        return level != null && Level.OVERWORLD.equals(level.dimension());
    }
}
