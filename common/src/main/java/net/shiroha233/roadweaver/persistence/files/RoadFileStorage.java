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
 * <p>道路数据本身由 {@link RoadChunkStore} 管理；这里唯一的静态状态是按规范化世界路径隔离的
 * 实例路由表，不共享任何道路快照。世界关闭时由 {@link #close(ServerLevel)} 移除对应实例。</p>
 */
public final class RoadFileStorage {
    private static final String CATEGORY = "roads";
    private static final ConcurrentMap<Path, RoadChunkStore> STORES = new ConcurrentHashMap<>();

    private RoadFileStorage() {}

    public static void addRoad(ServerLevel level, RoadData road) {
        if (!isOverworld(level)) return;
        store(level).addRoad(road);
    }

    public static RoadChunkChanges addRoads(ServerLevel level, Collection<RoadData> roads) {
        return isOverworld(level) ? store(level).addRoads(roads) : RoadChunkChanges.EMPTY;
    }

    public static void preload(ServerLevel level) {
        if (isOverworld(level)) store(level).preload();
    }

    /** 不创建存储实例；世界关闭后晚到的远景请求不得重新打开旧存档。 */
    public static RoadSnapshot peekSnapshot(ServerLevel level) {
        if(!isOverworld(level))return null;
        var existing=STORES.get(storagePath(level));
        return existing==null?null:existing.peekSnapshot();
    }

    /** 区块任务只使用已经打开的存档，避免晚到的任务重新创建旧世界存储。 */
    public static boolean commitConstruction(ServerLevel level, long fingerprint, Object version, Runnable mark) {
        var existing = STORES.get(storagePath(level));
        return existing != null && existing.commitConstruction(fingerprint, version, mark);
    }

    public static List<RoadData> queryRect(ServerLevel level,
                                           int minBlockX, int minBlockZ,
                                           int maxBlockX, int maxBlockZ) {
        return isOverworld(level)
                ? store(level).queryRect(minBlockX, minBlockZ, maxBlockX, maxBlockZ)
                : List.of();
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
        return isOverworld(level) && chunkPos != null
                ? store(level).queryChunk(chunkPos)
                : List.of();
    }

    public static List<RoadData> queryChunk(ServerLevel level, int chunkX, int chunkZ) {
        return isOverworld(level) ? store(level).queryChunk(chunkX, chunkZ) : List.of();
    }

    /** 完工检查沿用同一存档的区块索引；没有道路时仍视为无须施工。 */
    public static boolean allRoadFingerprintsMatch(ServerLevel level, ChunkPos chunkPos, LongPredicate matches) {
        return !isOverworld(level) || store(level).allRoadFingerprintsMatch(chunkPos, matches);
    }

    /** 传出同一代已读全的索引，避免宽查和区块回查基于不同版本。 */
    public static RoadSnapshot constructionSnapshot(ServerLevel level) {
        return store(level).constructionSnapshot();
    }

    public static boolean readyForRecovery(ServerLevel level) {
        return store(level).readyForRecovery(System.nanoTime());
    }

    /** 查询存档实例的实际重读结果，冷启动健康读取无需清空计划。 */
    public static boolean reloadedAfterReadFailure(ServerLevel level) {
        return store(level).reloadedAfterReadFailure();
    }

    public static Collection<RoadSnapshot.Entry> storedEntries(ServerLevel level) {
        return isOverworld(level) ? store(level).storedEntries() : List.of();
    }

    public static List<RoadData> loadAll(ServerLevel level) {
        return isOverworld(level) ? store(level).loadAll() : List.of();
    }

    public static RoadData loadByFingerprint(ServerLevel level, long fingerprint) {
        return isOverworld(level) ? store(level).loadByFingerprint(fingerprint) : null;
    }

    public static RoadChunkStore.Deletion deleteRoadDetailed(ServerLevel level, long fingerprint, RoadData expected) {
        return isOverworld(level) ? store(level).deleteRoadDetailed(fingerprint, expected) : RoadChunkStore.Deletion.EMPTY;
    }

    public static java.util.Set<Long> deleteRoad(ServerLevel level, long fingerprint) {
        return isOverworld(level) ? store(level).deleteRoad(fingerprint) : java.util.Set.of();
    }

    public static java.util.Set<Long> deleteRoad(ServerLevel level, RoadData expected) {
        return isOverworld(level) ? store(level).deleteRoad(computeFingerprint(expected), expected) : java.util.Set.of();
    }

    public static void replaceRoad(ServerLevel level, long oldFingerprint, RoadData newRoad) {
        if (isOverworld(level)) store(level).replaceRoad(oldFingerprint, newRoad);
    }

    /** 缺口提交直接在存储锁中完成，调用方不能预先拼装整条道路。 */
    public static RoadChunkStore.GapCommit mergeConstructionGaps(ServerLevel level, java.util.Map<Long, java.util.function.UnaryOperator<RoadData>> reports) {
        return store(level).mergeConstructionGaps(reports);
    }

    public static RoadChunkChanges replaceRoads(ServerLevel level, Collection<RoadReplacement> replacements) {
        return isOverworld(level) ? store(level).replaceRoads(replacements) : RoadChunkChanges.EMPTY;
    }

    public static RoadChunkChanges commitJunction(ServerLevel level, RoadData expectedDonor,
                                                   RoadData donor, RoadData secondary) {
        return isOverworld(level) ? store(level).commitJunction(expectedDonor, donor, secondary) : RoadChunkChanges.EMPTY;
    }

    /** 主线程回执只针对本次打开的存档。 */
    public static void acceptJunction(ServerLevel level, RoadData branch) {
        var existing = STORES.get(storagePath(level));
        if (existing != null) existing.acceptJunction(branch);
    }

    public static RoadChunkChanges commitJunction(ServerLevel level, RoadData expectedDonor,
            RoadData expectedSecondary, RoadData donor, RoadData secondary) {
        return isOverworld(level) ? store(level).commitJunction(expectedDonor, expectedSecondary, donor, secondary)
                : RoadChunkChanges.EMPTY;
    }

    public static boolean hasAnyRoad(ServerLevel level) {
        return isOverworld(level) && store(level).hasAnyRoad();
    }

    public static boolean hasRoadInRect(ServerLevel level,
                                        int minBlockX, int minBlockZ,
                                        int maxBlockX, int maxBlockZ) {
        return isOverworld(level)
                && store(level).hasRoadInRect(minBlockX, minBlockZ, maxBlockX, maxBlockZ);
    }

    public static void flush(ServerLevel level) {
        if (isOverworld(level)) store(level).flush();
    }

    public static void clearAll(ServerLevel level) {
        if (isOverworld(level)) store(level).clear();
    }

    public static void close(ServerLevel level) {
        if (!isOverworld(level)) return;
        Path key = storagePath(level);
        RoadChunkStore removed = STORES.remove(key);
        if (removed != null) removed.close();
    }

    public static void shutdown() {
        for (RoadChunkStore store : STORES.values()) store.close();
        STORES.clear();
    }

    public static long computeFingerprint(RoadData road) {
        return RoadFingerprint.compute(road);
    }

    private static RoadChunkStore store(ServerLevel level) {
        Path path = storagePath(level);
        return STORES.computeIfAbsent(path, directory -> new RoadChunkStore(directory,
                (changes, reopened) -> RoadConstructionLedger.revokeForReplacement(level, changes, reopened)));
    }

    private static Path storagePath(ServerLevel level) {
        return FileStoragePathResolver.categoryRoot(level, CATEGORY).toAbsolutePath().normalize();
    }

    private static boolean isOverworld(ServerLevel level) {
        return level != null && Level.OVERWORLD.equals(level.dimension());
    }
}
