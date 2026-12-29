/* 文件职责：按世界目录持久化道路聚合根和 ChunkPos 分片，并原子发布内存快照。 */
package net.shiroha233.roadweaver.persistence.chunk;

import net.shiroha233.roadweaver.persistence.chunk.RoadSnapshotFiles.LoadedSnapshot;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.junction.NetworkJunctionDependencies;
import net.shiroha233.roadweaver.pathlogic.junction.RoadPavementConnectivity;
import net.shiroha233.roadweaver.persistence.RoadReplacement;
import net.shiroha233.roadweaver.util.FileStorageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongPredicate;

/**
 * 单个世界目录的道路存储。
 *
 * <p>第一次访问时将聚合 NBT 全量解码一次并构造不可变快照。之后查询只读取 AtomicReference，
 * 不持锁、不读取文件，也不解析 JSON/NBT。所有修改在写锁内先完整落盘，再一次性发布新快照。</p>
 */
public final class RoadChunkStore implements AutoCloseable {
    public static final int SCHEMA_VERSION = 2;

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final boolean CONSTRUCTION_SHADOW =
            "on".equalsIgnoreCase(System.getProperty("roadweaver.constructionContentShadow"));
    private final Path root;
    private final RoadSnapshotFiles files;
    private final ConstructionLedger constructionLedger;
    private final ReentrantLock mutationLock = new ReentrantLock();
    private final AtomicReference<RoadSnapshot> snapshot = new AtomicReference<>(RoadSnapshot.empty());
    // 运行期先持久化再由主线程接纳连接。只在两者之间保留此次降高前的主路。
    private final Map<Long, PendingJunction> pendingJunctions = new LinkedHashMap<>();
    private record PendingJunction(RoadData original, RoadSnapshot.Entry lowered, RoadSnapshot.Entry branch) {}
    private volatile boolean loaded;
    private volatile boolean closed;
    private long generation;
    // 分片在索引之前落盘。提交失败后，下一笔事务须按最终快照补回或删除这些分片。
    private Collection<Long> uncommittedChunks = List.of();
    private RoadShardVerifier.Result pendingShardRepair;

    /** 任一条路暂时读不到，只能查询已读部分。完整快照发布后才恢复写入。 */
    private volatile boolean readOnlyDegraded;
    private volatile boolean reloadedAfterReadFailure;

    public RoadChunkStore(Path root) {
        // 独立分片工具只维护索引，真实存档由道路门面绑定自己的施工台账。
        this(root, (changes, reopened) -> true);
    }

    public RoadChunkStore(Path root, ConstructionLedger constructionLedger) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        this.files = new RoadSnapshotFiles(this.root);
        this.constructionLedger = Objects.requireNonNull(constructionLedger, "constructionLedger");
    }

    @FunctionalInterface
    public interface ConstructionLedger {
        boolean revoke(Map<Long, Set<Long>> roadIdsByChunk, Set<Long> reopenedChunks);
    }

    public Path root() {
        return root;
    }

    public void preload() {
        ensureLoaded();
    }

    /** 已发布的不可变内存视图；远景只能观察，不能借查询触发恢复读盘。 */
    public RoadSnapshot peekSnapshot() {
        return loaded && !closed && !readOnlyDegraded ? snapshot.get() : null;
    }

    public List<RoadData> queryRect(int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        ensureLoaded();
        return snapshot.get().queryRect(minBlockX, minBlockZ, maxBlockX, maxBlockZ);
    }

    public List<RoadData> queryChunk(ChunkPos chunkPos) {
        Objects.requireNonNull(chunkPos, "chunkPos");
        return queryChunk(chunkPos.x, chunkPos.z);
    }

    public List<RoadData> queryChunk(int chunkX, int chunkZ) {
        ensureLoaded();
        return snapshot.get().queryChunk(chunkX, chunkZ);
    }

    /** 施工只能在完整快照上判断占地。读盘重试仍由恢复队列限频调度。 */
    public RoadSnapshot constructionSnapshot() {
        ensureLoaded();
        return peekSnapshot();
    }

    /** 只有完整索引才能区分没有道路和还有道路尚未读出来。 */
    public boolean allRoadFingerprintsMatch(ChunkPos chunkPos, LongPredicate matches) {
        var complete = constructionSnapshot();
        return complete != null && complete.allRoadFingerprintsMatch(chunkPos.x, chunkPos.z, matches);
    }

    /** 检查和记账共用发布锁，避免撤销记录后，旧线程又把同一指纹记回台账。 */
    public boolean commitConstruction(long fingerprint, Object version, Runnable mark) {
        mutationLock.lock();
        try {
            if (!allowsWrites() || readOnlyDegraded || !snapshot.get().matchesConstruction(fingerprint, version))
                return false;
            mark.run();
            return true;
        } finally {
            mutationLock.unlock();
        }
    }

    /** 已加载施工不能等待另一笔后台写盘，忙时把结案留给原队列重试。 */
    public boolean tryCommitConstruction(long fingerprint, Object version, Runnable mark) {
        if (!mutationLock.tryLock()) return false;
        try {
            if (!allowsWrites() || readOnlyDegraded || !snapshot.get().matchesConstruction(fingerprint, version))
                return false;
            mark.run();
            return true;
        } finally {
            mutationLock.unlock();
        }
    }

    // 发布道路和结案共用停服写闸，避免旧世界的任务在关闭期间更新磁盘。
    private boolean allowsWrites() {
        return !closed && net.shiroha233.roadweaver.runtime.RoadLifecycle.allowsWrites();
    }

    /** 恢复队列需要完整视图。普通查询仍能读已加载的部分；只有恢复入口允许限频重读。 */
    public boolean readyForRecovery(long now) {
        ensureLoaded();
        if (closed) return false;
        if (!readOnlyDegraded) return true;
        mutationLock.lock();
        try {
            if (closed) return false;
            if (readOnlyDegraded && now - lastRecoveryAttempt >= 5_000_000_000L) {
                lastRecoveryAttempt = now;
                loadSnapshotLocked();
            }
            return !readOnlyDegraded;
        } finally {
            mutationLock.unlock();
        }
    }

    /** 同一存档曾从部分视图恢复时，调用方需重新编译可能基于旧视图的区块。 */
    public boolean reloadedAfterReadFailure() {
        return reloadedAfterReadFailure;
    }

    private long lastRecoveryAttempt;

    public List<RoadData> loadAll() {
        ensureLoaded();
        return snapshot.get().all();
    }

    public RoadData loadByFingerprint(long fingerprint) {
        ensureLoaded();
        return snapshot.get().byFingerprint(fingerprint);
    }

    public boolean hasAnyRoad() {
        ensureLoaded();
        return !snapshot.get().isEmpty();
    }

    public boolean hasRoadInRect(int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        ensureLoaded();
        return snapshot.get().hasRoadInRect(minBlockX, minBlockZ, maxBlockX, maxBlockZ);
    }

    public void addRoad(RoadData road) {
        if (road != null) addRoads(List.of(road));
    }

    /** 不变的道路仍可交给施工，但不刷新缓存；用最后保存的同指纹条目确定交付范围。 */
    public RoadChunkChanges addRoads(Collection<RoadData> roads) {
        return addRoads(roads, Map.of());
    }

    /** 支路终验后到提交前，主路可能已删除或同指纹改高。只核对本批依赖的既有路。 */
    public RoadChunkChanges addRoads(Collection<RoadData> roads, Map<Long, RoadData> expectedDonors) {
        return addRoads(roads, expectedDonors, false);
    }

    /** 自动连接重新规划时替换其旧稿；普通添加仍允许独立手绘线和上下层道路共存。 */
    public RoadChunkChanges addConnectionRoads(Collection<RoadData> roads, Map<Long, RoadData> expectedDonors) {
        return addRoads(roads, expectedDonors, true);
    }

    private RoadChunkChanges addRoads(Collection<RoadData> roads, Map<Long, RoadData> expectedDonors,
                                     boolean replaceConnections) {
        if (roads == null || roads.isEmpty()) return RoadChunkChanges.EMPTY;
        mutationLock.lock();
        try {
            if (!allowsWrites()) return RoadChunkChanges.EMPTY;
            ensureLoadedLocked();
            RoadSnapshot previous = snapshot.get();
            for (var donor : expectedDonors.entrySet()) {
                if (!donor.getValue().equals(previous.byFingerprint(donor.getKey()))) return RoadChunkChanges.EMPTY;
            }
            var entries = new LinkedHashMap<>(previous.entries());
            var byConnection = new LinkedHashMap<PlannedPathKey, List<RoadSnapshot.Entry>>();
            if (replaceConnections) {
                for (var entry : previous.entries().values()) {
                    if (entry.road().hasOwnerPair()) byConnection.computeIfAbsent(connectionKey(entry.road()),
                            ignored -> new ArrayList<>()).add(entry);
                }
            }
            var accepted = new LinkedHashSet<Long>();
            var rewritten = new LinkedHashSet<Long>();
            var replacementTargets = new LinkedHashSet<Long>();
            var publishedConnections = new java.util.HashSet<PlannedPathKey>();
            var affected = new LinkedHashSet<Long>();
            long nextGeneration = nextGeneration();
            boolean changed = false;
            for (RoadData road : roads) {
                if (!isValidRoad(road)) continue;
                RoadData frozen = RoadSnapshot.freezeForStorage(road);
                long fingerprint = RoadFingerprint.compute(frozen);
                if (replaceConnections && frozen.hasOwnerPair()) {
                    var key = connectionKey(frozen);
                    if (!publishedConnections.add(key)) continue;
                    var outdated = byConnection.getOrDefault(key, List.of()).stream()
                            .filter(entry -> entry.fingerprint() != fingerprint).toList();
                    if (!outdated.isEmpty()) {
                        var others = entries.values().stream().map(RoadSnapshot.Entry::road)
                                .filter(value -> !value.hasSameOwnerPair(frozen)).toList();
                        if (outdated.stream().anyMatch(entry -> expectedDonors.containsKey(entry.fingerprint())
                                || !NetworkJunctionDependencies.dependentsLosingSupport(
                                        entry.road(), frozen, others).isEmpty())) continue;
                        for (var entry : outdated) {
                            entries.remove(entry.fingerprint());
                            affected.addAll(entry.footprint().chunkKeys());
                            rewritten.add(entry.fingerprint());
                        }
                        replacementTargets.add(fingerprint);
                        changed = true;
                    }
                }
                accepted.add(fingerprint);
                rewritten.add(fingerprint);
                var existing = entries.get(fingerprint);
                if (existing != null && existing.road().equals(frozen)) continue;
                var created = newEntry(fingerprint, frozen, nextGeneration);
                if (existing != null) affected.addAll(existing.footprint().chunkKeys());
                affected.addAll(created.footprint().chunkKeys());
                entries.put(fingerprint, created);
                changed = true;
            }
            var reopened = new LinkedHashSet<Long>();
            if (changed && !publish(previous, RoadSnapshot.fromEntryMap(entries), nextGeneration,
                    affected, rewritten, replacementTargets, reopened))
                return RoadChunkChanges.EMPTY;
            var delivered = new LinkedHashSet<Long>();
            for (long fingerprint : accepted) delivered.addAll(entries.get(fingerprint).footprint().chunkKeys());
            return RoadChunkChanges.committed(delivered, affected, reopened, accepted);
        } finally {
            mutationLock.unlock();
        }
    }

    private static PlannedPathKey connectionKey(RoadData road) {
        return new PlannedPathKey(new PlannedPathKey.Endpoint((int) (road.ownerA2dKey() >> 32), 0,
                (int) road.ownerA2dKey()), new PlannedPathKey.Endpoint((int) (road.ownerB2dKey() >> 32), 0,
                (int) road.ownerB2dKey()));
    }

    /** 恢复时持有同一不可变快照的条目，复用首次读盘时就已建立的占地与指纹。 */
    public Collection<RoadSnapshot.Entry> storedEntries() {
        ensureLoaded();
        return snapshot.get().entries().values();
    }

    public void replaceRoad(long oldFingerprint, RoadData newRoad) {
        replaceRoads(List.of(new RoadReplacement(oldFingerprint, newRoad)));
    }

    /** 核对主路快照后一次发布主次路，重试不能覆盖其它任务刚提交的主路。 */
    public RoadChunkChanges commitJunction(RoadData expectedDonor, RoadData donor, RoadData secondary) {
        return commitJunction(expectedDonor, null, donor, secondary);
    }

    /** 存量路协调同时核对主次路旧版本，任何一方已被改写都不提交。 */
    public RoadChunkChanges commitJunction(RoadData expectedDonor, RoadData expectedSecondary,
            RoadData donor, RoadData secondary) {
        return commitJunction(expectedDonor, expectedSecondary, donor, secondary, false);
    }

    /** 自动合路把同连接旧次路和主路剖面纳入同一次替换。 */
    public RoadChunkChanges commitConnectionJunction(RoadData expectedDonor, RoadData donor, RoadData secondary) {
        return commitJunction(expectedDonor, null, donor, secondary, true);
    }

    private RoadChunkChanges commitJunction(RoadData expectedDonor, RoadData expectedSecondary,
            RoadData donor, RoadData secondary, boolean replaceConnections) {
        mutationLock.lock();
        try {
            ensureLoadedLocked();
            long donorKey = RoadFingerprint.compute(expectedDonor);
            var current = snapshot.get().entries().get(donorKey);
            if (current == null || !current.road().equals(expectedDonor)
                    || !isValidRoad(donor) || !isValidRoad(secondary)) return RoadChunkChanges.EMPTY;
            long secondaryKey = RoadFingerprint.compute(secondary);
            long previousSecondaryKey = expectedSecondary == null ? secondaryKey : RoadFingerprint.compute(expectedSecondary);
            // 同一条记录不能同时充当主次路，避免第二次替换先覆盖主路再报失败。
            long publishedDonorKey = RoadFingerprint.compute(donor);
            if (publishedDonorKey == secondaryKey || publishedDonorKey == previousSecondaryKey) return RoadChunkChanges.EMPTY;
            var previousSecondaries = new LinkedHashMap<Long, RoadData>();
            if (expectedSecondary != null) {
                var currentSecondary = snapshot.get().entries().get(previousSecondaryKey);
                if (currentSecondary == null || !currentSecondary.road().equals(expectedSecondary)) return RoadChunkChanges.EMPTY;
                // 存量次路可能是出生点唯一出口。接点合格后还要沿新铺面走回原来的两端。
                if (!RoadPavementConnectivity.retainsAccess(expectedSecondary, secondary, donor))
                    return RoadChunkChanges.EMPTY;
                previousSecondaries.put(previousSecondaryKey, currentSecondary.road());
            }
            if (replaceConnections) {
                for (var entry : snapshot.get().entries().values()) {
                    if (!entry.road().hasSameOwnerPair(secondary)) continue;
                    if (entry.fingerprint() == donorKey || entry.fingerprint() == publishedDonorKey)
                        return RoadChunkChanges.EMPTY;
                    previousSecondaries.put(entry.fingerprint(), entry.road());
                }
            }
            var replacements = new ArrayList<RoadReplacement>(2);
            if (!current.road().equals(donor) || !previousSecondaries.isEmpty()) {
                // 全部旧次路同时退场，不能让即将撤销的另一份旧稿冒充仍可借用的路面。
                var otherRoads = snapshot.get().entries().values().stream()
                        .filter(entry -> entry != current && !previousSecondaries.containsKey(entry.fingerprint()))
                        .map(RoadSnapshot.Entry::road)
                        .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
                otherRoads.add(donor);
                otherRoads.add(secondary);
                for (var previousSecondary : previousSecondaries.values()) {
                    if (!NetworkJunctionDependencies.dependentsLosingSupport(
                            previousSecondary, secondary, otherRoads).isEmpty()) return RoadChunkChanges.EMPTY;
                }
                if (!current.road().equals(donor) && !NetworkJunctionDependencies.dependentsLosingSupport(
                        current.road(), donor, otherRoads).isEmpty())
                    return RoadChunkChanges.EMPTY;
                if (!current.road().equals(donor)) replacements.add(new RoadReplacement(donorKey, donor));
            }
            for (long key : previousSecondaries.keySet()) {
                if (key != previousSecondaryKey) replacements.add(new RoadReplacement(key, secondary));
            }
            replacements.add(new RoadReplacement(previousSecondaryKey, secondary));
            var changes = replaceValidatedRoads(replacements, false);
            var published = snapshot.get().entries().get(secondaryKey);
            var publishedDonor = snapshot.get().entries().get(publishedDonorKey);
            if (published == null || !published.road().equals(secondary)
                    || publishedDonor == null || !publishedDonor.road().equals(donor)) return RoadChunkChanges.EMPTY;
            if (expectedSecondary == null && current != publishedDonor && donorKey == publishedDonor.fingerprint()) {
                pendingJunctions.put(secondaryKey, new PendingJunction(current.road(), publishedDonor, published));
            }
            return new RoadChunkChanges(published.footprint().worldChunkKeys(), changes.changed(), changes.reopened(),
                    Set.of(secondaryKey));
        } finally {
            mutationLock.unlock();
        }
    }

    /** 连接表已接纳支路。之后的主动删路不再撤销当初的接坡。 */
    public void acceptJunction(RoadData branch) {
        mutationLock.lock();
        try {
            if (pendingJunctions.isEmpty()) return;
            long key = RoadFingerprint.compute(branch);
            var pending = pendingJunctions.get(key);
            if (pending != null && pending.branch().road().equals(branch)) pendingJunctions.remove(key);
        } finally {
            mutationLock.unlock();
        }
    }

    public RoadChunkChanges replaceRoads(Collection<RoadReplacement> replacements) {
        if (replacements == null || replacements.isEmpty()) return RoadChunkChanges.EMPTY;
        var valid = replacements.stream().filter(Objects::nonNull).filter(r -> isValidRoad(r.newRoad())).toList();
        return replaceValidatedRoads(valid, false);
    }

    /** 路口两条路须同时通过发布校验，普通批次允许逐条跳过。写入时只消费已验收的记录。 */
    private RoadChunkChanges replaceValidatedRoads(Collection<RoadReplacement> replacements, boolean addingConstructionGaps) {
        if (replacements.isEmpty()) return RoadChunkChanges.EMPTY;
        mutationLock.lock();
        try {
            ensureLoadedLocked();
            RoadSnapshot previous = snapshot.get();
            LinkedHashMap<Long, RoadSnapshot.Entry> entries = new LinkedHashMap<>(previous.entries());
            long nextGeneration = nextGeneration();
            boolean changed = false;
            // 旧条目和新条目的占地并集覆盖所有需要刷新分片引用的区块。
            Set<Long> affectedChunks = new LinkedHashSet<>();
            Set<Long> rewrittenRoads = new LinkedHashSet<>();
            Set<Long> replacementTargets = new LinkedHashSet<>();
            for (RoadReplacement replacement : replacements) {
                // 调用方已验收记录，整批只冻结和提交一次；施工缺口沿用原施工版本。
                RoadData frozen = RoadSnapshot.freezeForStorage(replacement.newRoad());
                long newFingerprint = RoadFingerprint.compute(frozen);
                RoadSnapshot.Entry existing = entries.get(newFingerprint);
                if (replacement.oldFingerprint() == newFingerprint
                        && existing != null
                        && existing.road().equals(frozen)) {
                    continue;
                }

                RoadSnapshot.Entry removed = entries.remove(replacement.oldFingerprint());
                RoadSnapshot.Entry superseded = entries.remove(newFingerprint);
                RoadSnapshot.Entry created = addingConstructionGaps
                        ? newEntry(newFingerprint, frozen, nextGeneration, existing.constructionVersion())
                        : newEntry(newFingerprint, frozen, nextGeneration);
                entries.put(newFingerprint, created);
                if (!addingConstructionGaps) {
                    rewrittenRoads.add(newFingerprint);
                    if (removed != null && removed.fingerprint() != newFingerprint) {
                        // 换中线会换键。旧键用来撤账，新键要派发自己覆盖的区块。
                        rewrittenRoads.add(removed.fingerprint());
                        replacementTargets.add(newFingerprint);
                    }
                }
                changed = true;

                if (removed != null) affectedChunks.addAll(removed.footprint().chunkKeys());
                // 指纹不含占地列；即使指纹相同，也要覆盖被替换条目的旧区块。
                if (superseded != null) affectedChunks.addAll(superseded.footprint().chunkKeys());
                affectedChunks.addAll(created.footprint().chunkKeys());
            }
            var reopened = new LinkedHashSet<Long>();
            if (!changed || !publish(previous, RoadSnapshot.fromEntryChanges(previous, entries, affectedChunks), nextGeneration, affectedChunks,
                    rewrittenRoads, replacementTargets, reopened))
                return RoadChunkChanges.EMPTY;
            return RoadChunkChanges.committed(Set.of(), affectedChunks, reopened);
        } finally {
            mutationLock.unlock();
        }
    }

    /** 施工线程只报告拒建站。持锁读最新道路，避免用区块持有的旧副本覆盖同路的缺口。 */
    public GapCommit mergeConstructionGaps(java.util.Map<Long, java.util.function.UnaryOperator<RoadData>> reports) {
        long started = System.nanoTime();
        mutationLock.lock();
        try {
            ensureLoadedLocked();
            if (readOnlyDegraded) return new GapCommit(GapOutcome.FAILED, Set.of());
            var current = snapshot.get();
            var afterRoads = new LinkedHashMap<Long, RoadData>();
            for (var entry : current.entries().entrySet()) afterRoads.put(entry.getKey(), entry.getValue().road());
            var changes = new ArrayList<RoadChange>(reports.size());
            var updatedFingerprints = new LinkedHashSet<Long>();
            long dependencyCandidates = 0;
            long indexedRoads = 0;
            int retryReports = 0;
            for (var report : reports.entrySet()) {
                long fingerprint = report.getKey();
                var road = current.byFingerprint(fingerprint);
                var updated = report.getValue().apply(road);
                // 过期道路留给新计划重试，不能连带丢掉同块其它道路已经观察到的真实断口。
                if (updated == null || !RoadDataValidator.isValidFinalRoad(updated)) {
                    retryReports++;
                    LOGGER.info("【施工缺口报告待重试】 [ROAD-GAP-RETRY] road={} stop={}",
                            fingerprint, updated == null ? "stale_plan" : "invalid_gap_record");
                    continue;
                }
                if (updated != road) {
                    afterRoads.put(fingerprint, updated);
                    updatedFingerprints.add(fingerprint);
                    changes.add(new RoadChange(road, updated));
                }
            }

            // 同一事务把借道供体与失去支撑的分支一起改成可见缺口，避免重开后分支仍跳过施工。
            for (int cursor = 0; cursor < changes.size(); cursor++) {
                var change = changes.get(cursor);
                var candidates = new LinkedHashSet<>(current.overlappingRoadFingerprints(change.before()));
                // 本事务的新版本可能改变占地，始终补入，不能仅相信旧快照的空间索引。
                candidates.addAll(updatedFingerprints);
                var nearby = new ArrayList<Map.Entry<Long, RoadData>>(candidates.size());
                for (var entry : afterRoads.entrySet()) {
                    if (!candidates.contains(entry.getKey())) continue;
                    dependencyCandidates++;
                    var branch = entry.getValue();
                    // 仅借道站会因供体缺口停铺。普通道路仍可在下方的实体支撑集合中接替供体。
                    if (branch == change.before() || branch == change.after() || !branch.hasNetworkReuse()) continue;
                    nearby.add(Map.entry(entry.getKey(), branch));
                }
                if (nearby.isEmpty()) continue;
                // 同一借道横断面可在另一列接触相邻区块供体，支撑集合须覆盖待查支路的完整占地。
                var supportCandidates = new LinkedHashSet<>(updatedFingerprints);
                for (var entry : nearby) {
                    supportCandidates.addAll(current.overlappingRoadFingerprints(entry.getValue()));
                }
                var supportingRoads = supportCandidates.stream().map(afterRoads::get).toList();
                var support = new NetworkJunctionDependencies.ReuseSupport(change.before(), change.after(), supportingRoads);
                for (var entry : nearby) {
                    long fingerprint = entry.getKey();
                    RoadData branch = entry.getValue();
                    var lost = support.lostStations(branch);
                    RoadData updated = NetworkJunctionDependencies.retainLostReuseGaps(branch, lost);
                    if (updated == branch) continue;
                    if (!RoadDataValidator.isValidFinalRoad(updated)) {
                        LOGGER.warn("【共桥借道缺口无法原子发布】 [ROAD-GAP-DEPENDENCY] donor={} branch={} stations={} stop=invalid_gap_record",
                                RoadFingerprint.compute(change.after()), fingerprint, lost);
                        return new GapCommit(GapOutcome.FAILED, Set.of());
                    }
                    afterRoads.put(fingerprint, updated);
                    updatedFingerprints.add(fingerprint);
                    changes.add(new RoadChange(branch, updated));
                }
                indexedRoads += support.indexedRoads();
            }

            var replacements = new ArrayList<RoadReplacement>(afterRoads.size());
            for (var entry : afterRoads.entrySet()) {
                var old = current.byFingerprint(entry.getKey());
                if (old != entry.getValue()) replacements.add(new RoadReplacement(entry.getKey(), entry.getValue()));
            }
            if (replacements.isEmpty()) return new GapCommit(retryReports == 0 ? GapOutcome.UNCHANGED : GapOutcome.FAILED, Set.of());
            long preparedAt = System.nanoTime();
            var changed = replaceValidatedRoads(replacements, true).changed();
            long finishedAt = System.nanoTime();
            // 发布耗时包括快照、台账撤销和同步落盘，仍是事务内不可暂停的一段。
            LOGGER.info("【施工缺口事务完成】 [ROAD-GAP-COMMIT-COST] roads={} reports={} updates={} dependencyCandidates={} changedChunks={} prepareMs={} publishMs={} totalMs={} indexedRoads={}",
                    current.entries().size(), reports.size(), replacements.size(), dependencyCandidates,
                    changed.size(), (preparedAt - started) / 1_000_000L,
                    (finishedAt - preparedAt) / 1_000_000L, (finishedAt - started) / 1_000_000L, indexedRoads);
            if (retryReports > 0) LOGGER.info("【施工缺口按有效报告提交，其余道路保留重试】 [ROAD-GAP-COMMIT] reports={} updates={} retry={} changedChunks={}",
                    reports.size(), replacements.size(), retryReports, changed.size());
            return new GapCommit(retryReports > 0 || changed.isEmpty() ? GapOutcome.FAILED : GapOutcome.APPLIED, changed);
        } finally {
            mutationLock.unlock();
        }
    }

    private record RoadChange(RoadData before, RoadData after) {}

    public enum GapOutcome { UNCHANGED, APPLIED, FAILED }
    public record GapCommit(GapOutcome outcome, Set<Long> changedChunks) {}

    public Set<Long> deleteRoad(long fingerprint) {
        return deleteRoad(fingerprint, null);
    }

    public Set<Long> deleteRoad(long fingerprint, RoadData expected) {
        return deleteRoadDetailed(fingerprint, expected).changed();
    }

    /** 删除与失去支撑的支路一次提交，调用方用原支路所有者安排重新规划。 */
    public record Deletion(Set<Long> changed, Set<Long> reopened, List<RoadData> invalidated) {
        public static final Deletion EMPTY = new Deletion(Set.of(), Set.of(), List.of());
    }

    /** 取消生成只撤销预期版本，借道依赖按实际路面逐级失效。 */
    public Deletion deleteRoadDetailed(long fingerprint, RoadData expected) {
        mutationLock.lock();
        try {
            ensureLoadedLocked();
            RoadSnapshot previous = snapshot.get();
            var old = previous.entries().get(fingerprint);
            if (old == null || expected != null && !old.road().equals(expected)) return Deletion.EMPTY;
            var entries = new LinkedHashMap<>(previous.entries());
            var removed = new ArrayList<RoadData>();
            var affected = new LinkedHashSet<Long>();
            var rewritten = new LinkedHashSet<Long>();
            removed.add(old.road());
            for (int i = 0; i < removed.size(); i++) {
                var road = removed.get(i);
                var entry = entries.remove(RoadFingerprint.compute(road));
                if (entry == null) continue;
                rewritten.add(entry.fingerprint());
                affected.addAll(entry.footprint().chunkKeys());
                var remaining = entries.values().stream().map(RoadSnapshot.Entry::road).toList();
                var pending = pendingJunctions.get(entry.fingerprint());
                if (pending != null && pending.branch() == entry
                        && entries.get(pending.lowered().fingerprint()) == pending.lowered()
                        && NetworkJunctionDependencies.dependentsLosingSupport(
                                pending.lowered().road(), pending.original(), remaining).isEmpty()) {
                    // 支路撤销与主路复原共用一次落盘。已有新路依赖降高路面时保留该路面。
                    long key = pending.lowered().fingerprint();
                    var restored = newEntry(key, pending.original(), nextGeneration());
                    entries.put(key, restored);
                    rewritten.add(key);
                    affected.addAll(pending.lowered().footprint().chunkKeys());
                    affected.addAll(restored.footprint().chunkKeys());
                    remaining = entries.values().stream().map(RoadSnapshot.Entry::road).toList();
                }
                for (var dependent : NetworkJunctionDependencies.dependentsLosingSupport(road, null, remaining)) {
                    if (!removed.contains(dependent)) removed.add(dependent);
                }
            }
            var reopened = new LinkedHashSet<Long>();
            if (!publish(previous, RoadSnapshot.fromEntryMap(entries), nextGeneration(), affected,
                    rewritten, Set.of(), reopened)) return Deletion.EMPTY;
            return new Deletion(RoadFootprint.toWorldKeys(affected), Set.copyOf(reopened),
                    List.copyOf(removed.subList(1, removed.size())));
        } finally {
            mutationLock.unlock();
        }
    }

    /** 写入操作已经同步落盘；flush 用于确保首次加载和待修复元数据已经完成。 */
    public void flush() {
        ensureLoaded();
    }

    public void clear() {
        mutationLock.lock();
        try {
            if (!allowsWrites()) return;
            ensureLoadedLocked();
            FileStorageIO.deleteTree(root, LOGGER, "清理道路 ChunkPos 分片失败");
            if (!Files.notExists(root)) throw new java.io.UncheckedIOException(
                    new IOException("道路目录未清理完成，保留当前内存视图 " + root));
            snapshot.set(RoadSnapshot.empty());
            pendingJunctions.clear();
            generation = 0L;
            loaded = true;
            readOnlyDegraded = false;
            uncommittedChunks = List.of();
            pendingShardRepair = null;
        } finally {
            mutationLock.unlock();
        }
    }

    @Override
    public void close() {
        // 等前一笔写入结束再卸载。旧任务即便持有实例，也不能在下一次启动后恢复写入。
        mutationLock.lock();
        try {
            closed = true;
        } finally {
            mutationLock.unlock();
        }
    }

    private void ensureLoaded() {
        if (loaded) return;
        mutationLock.lock();
        try {
            ensureLoadedLocked();
        } finally {
            mutationLock.unlock();
        }
    }

    private void ensureLoadedLocked() {
        if (loaded || closed) return;
        lastRecoveryAttempt = System.nanoTime();
        loadSnapshotLocked();
    }

    private void loadSnapshotLocked() {
        LoadedSnapshot loadedSnapshot;
        try {
            loadedSnapshot = files.read();
            if (loadedSnapshot.readFailure()) LOGGER.warn("道路数据尚未读全，保留原索引并等待重读：{}", root);
        } catch (IOException e) {
            LOGGER.error("道路索引暂时无法读取，保留原文件并等待重读：{}", root, e);
            loadedSnapshot = new LoadedSnapshot(RoadSnapshot.empty(), 0L, false, true, null);
        }
        snapshot.set(loadedSnapshot.snapshot());
        generation = loadedSnapshot.generation();
        if (loadedSnapshot.rewriteMetadata() && !loadedSnapshot.readFailure() && allowsWrites()) {
            long repairGeneration = generation == 0L ? 1L : generation;
            pendingShardRepair = loadedSnapshot.shards();
            try {
                // 聚合根已从磁盘完整读出，修复只需更新索引与校验未通过的分片。
                persist(loadedSnapshot.snapshot(), loadedSnapshot.snapshot(), repairGeneration,
                        pendingShardRepair.rebuild());
                generation = repairGeneration;
            } catch (IOException e) {
                LOGGER.warn("修复道路 ChunkPos 分片元数据失败: {}", root, e);
            }
        }
        // 先发布完整快照，再让恢复线程看见可用状态。
        if (readOnlyDegraded && !loadedSnapshot.readFailure()) reloadedAfterReadFailure = true;
        readOnlyDegraded = loadedSnapshot.readFailure();
        loaded = true;
    }

    /** 持写锁调用。正常提交直接复用本次占地，失败重试时才合并历次未提交的区块。 */
    private void persist(RoadSnapshot previous, RoadSnapshot next, long nextGeneration,
                         Collection<Long> affectedChunks) throws IOException {
        boolean forceShards = pendingShardRepair != null || !uncommittedChunks.isEmpty();
        if (!uncommittedChunks.isEmpty()) {
            var retry = new LinkedHashSet<>(uncommittedChunks);
            retry.addAll(affectedChunks);
            affectedChunks = retry;
        }
        uncommittedChunks = affectedChunks;
        files.persist(previous, next, nextGeneration, forceShards, affectedChunks, pendingShardRepair);
        uncommittedChunks = List.of();
        pendingShardRepair = null;
    }

    /** 校验写入生命周期后持久化并发布新快照，失败保留旧快照。 */
    private boolean publish(RoadSnapshot previous, RoadSnapshot next, long nextGeneration,
                            Set<Long> affectedChunks, Set<Long> rewrittenRoads,
                            Set<Long> replacementTargets, Set<Long> reopened) {
        // 提交前核对停服写闸，工作线程取消本身不能阻止磁盘写入。
        if (!allowsWrites()) {
            LOGGER.warn("【服务端正在停止，跳过当前代次道路发布】 " + "RoadWeaver road chunk publish skipped: server is stopping (generation {} dropped)", nextGeneration);
            return false;
        }
        // 读取尚不完整时拒绝写回，等待恢复入口取得完整快照。
        if (readOnlyDegraded) {
            throw new IllegalStateException(
                    "road chunk store is in read-only degraded mode "
                            + "(initial load failed; refusing to overwrite the real index): " + root);
        }
        var revocations = constructionRevocations(previous, next, rewrittenRoads, replacementTargets, reopened);
        // 台账先落盘。即使后续索引写失败，也只会重试旧路，不能让新路误读旧的完工。
        if (!revocations.isEmpty() && !constructionLedger.revoke(revocations, reopened)) {
            throw new IllegalStateException("施工台账撤销未落盘，拒绝替换道路：" + root);
        }
        // 旧路独占区块撤账即可。补建只能施工当前索引里的道路。
        if (!replacementTargets.isEmpty()) {
            reopened.removeIf(worldKey -> !next.chunkReferences().containsKey(Long.rotateLeft(worldKey, 32)));
        }
        try {
            persist(previous, next, nextGeneration, affectedChunks);
        } catch (IOException e) {
            throw new IllegalStateException("failed to persist road ChunkPos snapshot", e);
        }
        generation = nextGeneration;
        snapshot.set(next);
        // 用条目身份区分同一指纹上的不同施工版本，旧任务不能撤销并发改写。
        pendingJunctions.values().removeIf(pending -> next.entries().get(pending.branch().fingerprint()) != pending.branch()
                || next.entries().get(pending.lowered().fingerprint()) != pending.lowered());
        if (CONSTRUCTION_SHADOW) {
            try {
                reportConstructionChanges(previous, next);
            } catch (RuntimeException failure) {
                // 道路已经写完；取证错误不能让上层以为保存失败而重试。
                LOGGER.warn("【施工内容变化影子检查失败】 " + "RoadWeaver construction content shadow failed at generation {}", nextGeneration, failure);
            }
        }
        return true;
    }

    private static Map<Long, Set<Long>> constructionRevocations(RoadSnapshot previous, RoadSnapshot next,
                                                                 Set<Long> rewrittenRoads,
                                                                 Set<Long> replacementTargets, Set<Long> reopened) {
        Map<Long, Set<Long>> byChunk = new LinkedHashMap<>();
        for (long fingerprint : rewrittenRoads) {
            var before = previous.entries().get(fingerprint);
            var after = next.entries().get(fingerprint);
            if (before == after) continue;
            boolean replacement = replacementTargets.contains(fingerprint);
            if (before == null && !replacement) continue;
            if (before != null && after != null
                    && RoadFingerprint.constructionChanges(before.road(), after.road()).isEmpty()) continue;
            // 改单个桥头也能影响整段甲板及附属构件。按道路占地撤销，不牵连同区块其他道路。
            if (before != null) addReplayChunks(byChunk, before.footprint(), fingerprint);
            if (after != null) {
                // 换回曾用过的指纹时，旧档残留的结案不能挡住这次落块。
                addReplayChunks(byChunk, after.footprint(), fingerprint);
                if (replacement) reopened.addAll(after.footprint().worldChunkKeys());
            }
        }
        return byChunk;
    }

    private static void addReplayChunks(Map<Long, Set<Long>> byChunk, RoadFootprint footprint, long fingerprint) {
        for (long key : footprint.worldChunkKeys()) {
            byChunk.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(fingerprint);
        }
    }

    private static void reportConstructionChanges(RoadSnapshot previous, RoadSnapshot next) {
        int changed = 0;
        for (var current : next.entries().values()) {
            var old = previous.entries().get(current.fingerprint());
            if (old == null || old == current) continue;
            var delta = RoadFingerprint.constructionChanges(old.road(), current.road());
            if (delta.isEmpty()) continue;
            // 这里统计所有施工内容变化，包含施工流程自己追加的保护缺口。
            if (++changed <= 8) {
                LOGGER.info("【同一道路身份的施工内容变化对照】 " + "[CONSTRUCTION-CONTENT-SHADOW] sameFingerprint={} changes={} oldChunks={} newChunks={}",
                        current.fingerprint(), delta, old.footprint().chunkKeys().size(),
                        current.footprint().chunkKeys().size());
            }
        }
        if (changed > 8) LOGGER.info("【其余施工内容变化未逐项列出】 " + "[CONSTRUCTION-CONTENT-SHADOW] {} other changes not listed", changed - 8);
    }

    private long nextGeneration() {
        return generation == Long.MAX_VALUE ? 1L : generation + 1L;
    }

    private static RoadSnapshot.Entry newEntry(long fingerprint, RoadData road, long generation) {
        return newEntry(fingerprint, road, generation, new Object());
    }

    private static RoadSnapshot.Entry newEntry(long fingerprint, RoadData road, long generation, Object constructionVersion) {
        String fileName = Long.toUnsignedString(fingerprint)
                + ".g" + Long.toUnsignedString(generation) + ".nbt";
        return new RoadSnapshot.Entry(fingerprint, road, RoadFootprint.forConstruction(road), fileName,
                constructionVersion);
    }

    private static boolean isValidRoad(RoadData road) {
        var result = RoadDataValidator.validateForPublication(road);
        if (!result.valid()) LOGGER.warn("【定稿写入被拒绝，原有道路保留】 [ROAD-PUBLISH-FOOTPRINT] owners={}->{} reason={} station={} pos={} detail={}",
                road == null ? null : road.ownerA2dKey(), road == null ? null : road.ownerB2dKey(),
                result.reason(), result.index(), result.position(), result.detail());
        return result.valid();
    }

}
