/* 文件职责：提供道路 ChunkPos 分片存储的稳定门面，隔离调用方与具体文件实现。 */
package net.shiroha233.roadweaver.persistence.sharded;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongPredicate;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.RoadReplacement;
import net.shiroha233.roadweaver.persistence.chunk.RoadChunkChanges;
import net.shiroha233.roadweaver.persistence.chunk.RoadChunkStore;
import net.shiroha233.roadweaver.persistence.chunk.RoadSnapshot;
import net.shiroha233.roadweaver.persistence.files.RoadFileStorage;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.worldgen.road.RoadWorldgenPlanCache;

/** 道路数据存储门面。 */
public final class RoadShardStorage {
    /** 平台初始化时接入施工调度，存储层只发布已经提交的变化。 */
    @FunctionalInterface
    public interface ChangeListener {
        void changed(ServerLevel level, Set<Long> changed, Set<Long> reopened, List<RoadData> invalidated);
    }

    private static volatile ChangeListener changeListener = (level, changed, reopened, invalidated) -> {};

    public static void setChangeListener(ChangeListener listener) {
        changeListener = java.util.Objects.requireNonNull(listener);
    }

    private RoadShardStorage() {}

    public static void addRoad(ServerLevel level, RoadData road) {
        if (road != null) addRoads(level, List.of(road));
    }

    public static Set<Long> addRoads(ServerLevel level, Collection<RoadData> roads) {
        return addRoadsDetailed(level, roads).delivered();
    }

    public static boolean commitJunction(ServerLevel level, RoadData expectedDonor,
                                          RoadData donor, RoadData secondary) {
        if (!RoadLifecycle.allowsWrites() || !isOverworld(level)) return false;
        var committed = RoadFileStorage.commitJunction(level, expectedDonor, donor, secondary);
        refreshConstruction(level, committed.changed(), committed.reopened());
        return committed.acceptedRoads().contains(computeFingerprint(secondary));
    }

    /** 自动合路同时替换该连接旧稿，并刷新撤账后的施工区块。 */
    public static boolean commitConnectionJunction(ServerLevel level, RoadData expectedDonor,
            RoadData donor, RoadData secondary) {
        if (!RoadLifecycle.allowsWrites() || !isOverworld(level)) return false;
        var committed = RoadFileStorage.commitConnectionJunction(level, expectedDonor, donor, secondary);
        refreshConstruction(level, committed.changed(), committed.reopened());
        return committed.acceptedRoads().contains(computeFingerprint(secondary));
    }

    /** 支路已获接纳，释放暂存的主路剖面。 */
    public static void acceptJunction(ServerLevel level, RoadData branch) {
        if (branch != null && isOverworld(level)) RoadFileStorage.acceptJunction(level, branch);
    }

    /** 已存主次路的快照须同时匹配，防止协调结果覆盖玩家删除或并发补建缺口。 */
    public static boolean commitJunction(ServerLevel level, RoadData expectedDonor, RoadData expectedSecondary,
            RoadData donor, RoadData secondary) {
        if (!RoadLifecycle.allowsWrites() || !isOverworld(level)) return false;
        var committed = RoadFileStorage.commitJunction(level, expectedDonor, expectedSecondary, donor, secondary);
        refreshConstruction(level, committed.changed(), committed.reopened());
        return committed.acceptedRoads().contains(computeFingerprint(secondary));
    }

    /** 返回本次真正接受的道路指纹及区块变化，调用方据此发布连接状态。 */
    public static RoadChunkChanges addRoadsDetailed(
            ServerLevel level, Collection<RoadData> roads) {
        return addRoadsDetailed(level, roads, java.util.Map.of());
    }

    public static RoadChunkChanges addRoadsDetailed(ServerLevel level, Collection<RoadData> roads,
                                                    java.util.Map<Long, RoadData> expectedDonors) {
        if (!RoadLifecycle.allowsWrites() || !isOverworld(level))
            return RoadChunkChanges.EMPTY;
        var committed = RoadFileStorage.addRoads(level, roads, expectedDonors);
        refreshConstruction(level, committed.changed(), committed.reopened());
        return committed;
    }

    /** 自动道路按连接替换旧稿，并把受影响区块交还施工队列。 */
    public static RoadChunkChanges addConnectionRoads(ServerLevel level, Collection<RoadData> roads,
                                                      java.util.Map<Long, RoadData> expectedDonors) {
        if (!RoadLifecycle.allowsWrites() || !isOverworld(level)) return RoadChunkChanges.EMPTY;
        var committed = RoadFileStorage.addConnectionRoads(level, roads, expectedDonors);
        refreshConstruction(level, committed.changed(), committed.reopened());
        return committed;
    }

    /** 索引提交成功后一起作废两处旧结论；否则回填会继续相信“这个区块没有路”。 */
    private static void refreshConstruction(ServerLevel level, Set<Long> changed, Set<Long> reopened) {
        if (changed.isEmpty() && reopened.isEmpty()) return;
        RoadWorldgenPlanCache.invalidate(level, changed);
        changeListener.changed(level, changed, reopened, List.of());
    }

    public static Collection<RoadSnapshot.Entry> storedEntries(ServerLevel level) {
        return RoadFileStorage.storedEntries(level);
    }

    public static void preload(ServerLevel level) {
        if (isOverworld(level)) RoadFileStorage.preload(level);
    }

    public static List<RoadData> queryRect(ServerLevel level,
                                           int minBlockX, int minBlockZ,
                                           int maxBlockX, int maxBlockZ) {
        return isOverworld(level)
                ? RoadFileStorage.queryRect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ)
                : List.of();
    }

    public static List<RoadData> queryChunk(ServerLevel level, ChunkPos chunkPos) {
        return isOverworld(level) ? RoadFileStorage.queryChunk(level, chunkPos) : List.of();
    }

    public static List<RoadData> queryChunk(ServerLevel level, int chunkX, int chunkZ) {
        return isOverworld(level) ? RoadFileStorage.queryChunk(level, chunkX, chunkZ) : List.of();
    }

    /** 施工队列只读当前区块的指纹，仍通过存储门面确定世界边界。 */
    public static boolean allRoadFingerprintsMatch(ServerLevel level, ChunkPos chunkPos, LongPredicate matches) {
        return RoadFileStorage.allRoadFingerprintsMatch(level, chunkPos, matches);
    }

    public static CompletableFuture<List<RoadData>> queryRectAsync(ServerLevel level,
                                                                    int minBlockX, int minBlockZ,
                                                                    int maxBlockX, int maxBlockZ) {
        if (!isOverworld(level)) return CompletableFuture.completedFuture(List.of());
        return RoadFileStorage.queryRectAsync(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
    }

    /** 传出同一代已读全的索引，避免宽查和区块回查基于不同版本。 */
    public static RoadSnapshot constructionSnapshot(ServerLevel level) {
        return RoadFileStorage.constructionSnapshot(level);
    }

    /** 同一块可能有其他道路同时更新，只核验这条道路的施工版本。 */
    public static boolean isCurrentConstruction(ServerLevel level, long fingerprint, Object version) {
        var current = RoadFileStorage.peekSnapshot(level);
        return current != null && current.matchesConstruction(fingerprint, version);
    }

    public static boolean commitConstruction(ServerLevel level, long fingerprint, Object version, Runnable mark) {
        return RoadFileStorage.commitConstruction(level, fingerprint, version, mark);
    }

    public static boolean tryCommitConstruction(ServerLevel level, long fingerprint, Object version, Runnable mark) {
        if (RoadConstructionLedger.backgroundCommitPending(level)) return false;
        return RoadFileStorage.tryCommitConstruction(level, fingerprint, version, mark);
    }

    public static boolean readyForRecovery(ServerLevel level) {
        return RoadFileStorage.readyForRecovery(level);
    }

    /** 健康启动保留热计划，只对曾经读到部分视图的存档做重建。 */
    public static boolean reloadedAfterReadFailure(ServerLevel level) {
        return RoadFileStorage.reloadedAfterReadFailure(level);
    }

    /** 之前可能从部分视图编译过空计划；重读后让实际道路参与下一次编译。 */
    public static void refreshRecoveredPlans(ServerLevel level) {
        RoadWorldgenPlanCache.invalidate(level);
    }

    public static List<RoadData> loadAll(ServerLevel level) {
        return isOverworld(level) ? RoadFileStorage.loadAll(level) : List.of();
    }

    public static RoadData loadByFingerprint(ServerLevel level, long fingerprint) {
        return isOverworld(level) ? RoadFileStorage.loadByFingerprint(level, fingerprint) : null;
    }

    public static void deleteRoad(ServerLevel level, long fingerprint) {
        if (!RoadLifecycle.allowsWrites()) return;
        if (!isOverworld(level)) return;
        notifyDeletion(level, RoadFileStorage.deleteRoadDetailed(level, fingerprint, null));
    }

    /** 撤销未被连接表接纳的生成结果，同时保留其他任务已修改的道路。 */
    public static void deleteRoad(ServerLevel level, RoadData expected) {
        if (!RoadLifecycle.allowsWrites() || !isOverworld(level) || expected == null) return;
        notifyDeletion(level, RoadFileStorage.deleteRoadDetailed(level, computeFingerprint(expected), expected));
    }

    private static void notifyDeletion(ServerLevel level, RoadChunkStore.Deletion deletion) {
        if (deletion.changed().isEmpty()) return;
        RoadWorldgenPlanCache.invalidate(level, deletion.changed());
        changeListener.changed(level, deletion.changed(), deletion.reopened(), deletion.invalidated());
    }

    public static void replaceRoad(ServerLevel level, long oldFingerprint, RoadData newRoad) {
        replaceRoads(level, List.of(new RoadReplacement(oldFingerprint, newRoad)));
    }

    public static void replaceRoads(ServerLevel level, Collection<RoadReplacement> replacements) {
        if (!RoadLifecycle.allowsWrites()) return;
        if (!isOverworld(level) || replacements == null || replacements.isEmpty()) return;
        var committed = RoadFileStorage.replaceRoads(level, replacements);
        refreshConstruction(level, committed.changed(), committed.reopened());
    }

    /** 缺口改的是现有道路。刷新施工与地图各自的派生视图。 */
    public static RoadChunkStore.GapOutcome mergeConstructionGaps(ServerLevel level, java.util.Map<Long, java.util.function.UnaryOperator<RoadData>> reports) {
        if (!RoadLifecycle.allowsWrites() || !isOverworld(level)) return RoadChunkStore.GapOutcome.FAILED;
        var result = RoadFileStorage.mergeConstructionGaps(level, reports);
        // 部分报告过期仍可能提交了其它道路，施工缓存与地图都须消费实际变更。
        if (!result.changedChunks().isEmpty()) {
            refreshConstruction(level, result.changedChunks(), Set.of());
            ROAD_MAP_REVISION.computeIfAbsent(level, ignored -> new java.util.concurrent.atomic.AtomicLong())
                    .incrementAndGet();
        }
        return result.outcome();
    }

    // 只在有缺口提交的世界分配计数。主线程每 tick 比对，无需每次提交都排一个网络任务。
    private static final java.util.concurrent.ConcurrentMap<ServerLevel, java.util.concurrent.atomic.AtomicLong>
            ROAD_MAP_REVISION = new java.util.concurrent.ConcurrentHashMap<>();

    public static long constructionGapRevision(ServerLevel level) {
        var revision = ROAD_MAP_REVISION.get(level);
        return revision == null ? 0 : revision.get();
    }

    public static long computeFingerprint(RoadData road) {
        return RoadFileStorage.computeFingerprint(road);
    }

    public static boolean hasAnyRoad(ServerLevel level) {
        return isOverworld(level) && RoadFileStorage.hasAnyRoad(level);
    }

    public static boolean hasRoadInRect(ServerLevel level,
                                        int minBlockX, int minBlockZ,
                                        int maxBlockX, int maxBlockZ) {
        return isOverworld(level)
                && RoadFileStorage.hasRoadInRect(level, minBlockX, minBlockZ, maxBlockX, maxBlockZ);
    }

    public static void flushAll(ServerLevel level) {
        if (isOverworld(level)) RoadFileStorage.flush(level);
    }

    public static void clearAll(ServerLevel level) {
        if (!RoadLifecycle.allowsWrites()) return;
        if (!isOverworld(level)) return;
        RoadFileStorage.clearAll(level);
        RoadWorldgenPlanCache.invalidate(level);
    }

    public static void shutdown() {
        ROAD_MAP_REVISION.clear();
        RoadFileStorage.shutdown();
        RoadWorldgenPlanCache.clearAll();
    }

    public static void closeConnection(ServerLevel level) {
        if (!isOverworld(level)) return;
        RoadWorldgenPlanCache.clear(level);
        RoadFileStorage.close(level);
        ROAD_MAP_REVISION.remove(level);
    }

    private static boolean isOverworld(ServerLevel level) {
        return level != null && Level.OVERWORLD.equals(level.dimension());
    }

}
