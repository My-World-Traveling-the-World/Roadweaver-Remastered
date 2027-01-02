/* 文件职责：在已加载区块内限量补建道路，并按施工台账确认进度。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.worldgen.road.PathFeature;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import net.shiroha233.roadweaver.util.ConstructionTimeBudget;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 仅回填当前已达到 FULL 的区块，后台道路不会主动加载新区块。 */
public final class LoadedChunkRoadBackfill {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    // 逐块计时只在显式诊断时开启，避免每次落块都把日志开销带入预算。
    static final boolean CHUNK_TIMINGS = RoadFlowDiagnostics.enabled() || "on".equalsIgnoreCase(
            System.getProperty("roadweaver.deferredChunkTimings", "off"));
    private static final long RANDOM_SALT = 0x524F41444241434BL;
    private static final long SAME_CHUNK_RETRY_NANOS = 5_000_000_000L;
    private static final Map<UUID, PlayerBackfillState> PLAYER_BACKFILL = new ConcurrentHashMap<>();

    private LoadedChunkRoadBackfill() {
    }

    /** 用已存施工索引筛掉擦边和已结案块，省去手绘续建的区块请求。 */
    public static void filterSettledChunks(ServerLevel level, Set<Long> chunks) {
        if (!RoadConstructionLedger.isAvailable(level) || !RoadShardStorage.readyForRecovery(level)) return;
        chunks.removeIf(key -> {
            var chunk = new ChunkPos(key);
            return RoadShardStorage.allRoadFingerprintsMatch(level, chunk,
                    fingerprint -> RoadConstructionLedger.isSettled(level, chunk, fingerprint));
        });
    }

    public static int placeLoadedChunks(ServerLevel level, Collection<Long> candidateChunkKeys) {
        return placeLoadedChunks(level, candidateChunkKeys, true, null, null, null, null);
    }

    /** 只考虑给出的键，仍然必须确认已有 FULL 区块。 */
    public static int placeLoadedChunksExact(ServerLevel level, Collection<Long> candidateChunkKeys) {
        return placeLoadedChunks(level, candidateChunkKeys, false, null, null, null, null);
    }

    // 已加载句柄仅在本轮同步处理期间有效。
    static int placeSelectedLoadedChunks(ServerLevel level, Map<Long, LevelChunk> knownLoaded) {
        return placeSelectedLoadedChunks(level, knownLoaded, new HashSet<>());
    }

    static int placeSelectedLoadedChunks(ServerLevel level, Map<Long, LevelChunk> knownLoaded, Set<Long> attempted) {
        return placeLoadedChunks(level, knownLoaded.keySet(), false, knownLoaded, null, attempted, null);
    }

    /** 手绘任务已在本轮确认区块加载完毕。仅回传台账已结案和空计划区块。 */
    public static Set<Long> placePreloadedChunks(ServerLevel level, Map<Long, LevelChunk> knownLoaded) {
        return placePreloadedChunks(level, knownLoaded, new HashSet<>());
    }

    /** 回传真正尝试过的键；预算让出的区块仍由原任务持票等待，不消费重试。 */
    public static Set<Long> placePreloadedChunks(ServerLevel level, Map<Long, LevelChunk> knownLoaded, Set<Long> attempted) {
        return placePreloadedChunks(level, knownLoaded, attempted, null);
    }

    /** 每轮手绘任务独占一个身份，撤销原票据时连同暂停中的施工一起撤销。 */
    public static final class Preload {
        private BackfillBudget budget;

        public Long pausedKey() {
            return budget != null && budget.owner == this && budget.replay.pending() ? budget.replay.key() : null;
        }

        public void release(long key) {
            Long paused = pausedKey();
            if (paused != null && paused == key) budget.cancel();
        }
    }

    public static Set<Long> placePreloadedChunks(ServerLevel level, Map<Long, LevelChunk> knownLoaded,
                                                  Set<Long> attempted, Preload preload) {
        Set<Long> verified = new HashSet<>();
        placeLoadedChunks(level, knownLoaded.keySet(), false, knownLoaded, verified, attempted, preload);
        return verified;
    }

    /** 对已加载的道路影响块执行有预算的即时补建，剩余块由延迟队列继续。 */
    public static int placeLoadedRoad(ServerLevel level, RoadData road) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension()) || road == null || road.roadSegmentList().isEmpty()) return 0;
        if (!budget(level).allowImmediate()) return 0;
        Set<Long> routeChunks = new LinkedHashSet<>();
        for (RoadSegmentPlacement segment : road.roadSegmentList()) {
            if (segment == null) continue;
            addChunk(routeChunks, segment.middlePos());
            if (segment.positions() != null) {
                segment.positions().forEach(position -> addChunk(routeChunks, position));
            }
        }
        // 手绘桥的甲板或玻璃可能只落在邻块。仍只回填已经加载的区块。
        BridgeSegment.visitPlannedConstructionColumns(road, position -> addChunk(routeChunks, position));
        return placeLoadedChunksExact(level, routeChunks);
    }

    /** 补充候选使用同一回填边界，避免保留候选触发额外加载。 */
    public static int placeLoadedConnection(ServerLevel level, BlockPos from, BlockPos to) {
        if (level == null || from == null || to == null) return 0;
        long fromKey = PlanningUtils.pos2dKey(from);
        long toKey = PlanningUtils.pos2dKey(to);
        int placed = 0;
        for (RoadData road : RoadShardStorage.loadAll(level)) {
            if (road == null || !road.hasOwnerPair()) continue;
            boolean sameDirection = road.ownerA2dKey() == fromKey && road.ownerB2dKey() == toKey;
            boolean reverseDirection = road.ownerA2dKey() == toKey && road.ownerB2dKey() == fromKey;
            if (sameDirection || reverseDirection) placed += placeLoadedRoad(level, road);
        }
        return placed;
    }

    private static void addChunk(Set<Long> chunks, BlockPos position) {
        if (position == null) return;
        chunks.add(ChunkPos.asLong(position.getX() >> 4, position.getZ() >> 4));
    }

    static BackfillBudget budget(ServerLevel level) {
        if (!level.getServer().isSameThread()) {
            throw new IllegalStateException("loaded road backfill must run on the server thread");
        }
        return DeferredInitialRoadConstructionService.budget(level).beginTick(level.getServer().getTickCount(), System::nanoTime);
    }

    /** 普通回填与已持票预加载共用预算、台账检查及结案流程。 */
    private static int placeLoadedChunks(ServerLevel level, Collection<Long> candidateChunkKeys,
                                         boolean expandNeighbors, Map<Long, LevelChunk> knownLoaded,
                                         Set<Long> verified, Set<Long> attempted, Preload preload) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())
                || candidateChunkKeys == null || candidateChunkKeys.isEmpty()) return 0;
        var limits = budget(level);
        boolean resuming = preload != null && limits.owner == preload && limits.replay.pending();
        if (!resuming && (knownLoaded == null ? !limits.allowImmediate() : !limits.allowQueued())) return 0;
        // 手绘/延迟队列的已加载重载也必须经过台账闸门，不能只守最外层公共入口。
        if (!RoadConstructionLedger.isAvailable(level)) {
            limits.cancel();
            return 0;
        }
        long backfillStartedAt = System.nanoTime();
        Collection<Long> expanded = expandNeighbors ? expand(candidateChunkKeys) : candidateChunkKeys;
        // 单块计时看不到选块和复核台账，另记分段时间；刻末提交由台账独立计时。
        long selectionDoneAt = CHUNK_TIMINGS ? System.nanoTime() : 0;
        BackfillPass pass = runBackfill(expanded, limits, knownLoaded,
                key -> level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key)),
                key -> DeferredInitialRoadConstructionService.isMarkedNoConstructionRequired(level, key)
                        || DeferredInitialRoadConstructionService.isConstructionComplete(level, new ChunkPos(key)),
                (key, chunk) -> replayTimed(level, key, chunk, limits, preload, verified == null || preload != null),
                verified, attempted);
        // 延迟队列按轮到次数轮转；手绘持票任务仍把依赖等待与真正施工区分开。
        if (attempted != null && verified == null) attempted.addAll(pass.deferred());
        long replayDoneAt = CHUNK_TIMINGS ? System.nanoTime() : 0;
        if (verified != null) {
            for (long key : pass.noConstruction()) {
                if (DeferredInitialRoadConstructionService.isMarkedNoConstructionRequired(level, key)) verified.add(key);
            }
        }
        long finishedAt = CHUNK_TIMINGS ? System.nanoTime() : 0;
        if (pass.placed() > 0 || !pass.noConstruction().isEmpty()) {
            LOGGER.info("【已加载区块回填的查询、施工和结案统计】 " + "RoadWeaver loaded-chunk construction backfill: candidates={} loaded={} processed={} "
                            + "placed={} noConstruction={} fullLookups={} elapsedMs={}",
                    expanded.size(), pass.loaded(), pass.processed(), pass.placed(), pass.noConstruction().size(),
                    pass.fullLookups(), (System.nanoTime() - backfillStartedAt) / 1_000_000L);
        }
        if (CHUNK_TIMINGS) {
            LOGGER.info("【道路回填分段耗时】 [BACKFILL-PASS-TIMING] candidates={} loaded={} processed={} "
                            + "flushRequested={} selectionUs={} checkAndReplayUs={} settlementUs={} totalUs={}",
                    expanded.size(), pass.loaded(), pass.processed(), pass.processed() > 0,
                    (selectionDoneAt - backfillStartedAt) / 1_000L,
                    (replayDoneAt - selectionDoneAt) / 1_000L,
                    (finishedAt - replayDoneAt) / 1_000L, (finishedAt - backfillStartedAt) / 1_000L);
        }
        return pass.placed();
    }

    private static PathFeature.LoadedPlacement replayTimed(ServerLevel level, long key, LevelChunk chunk,
                                                           BackfillBudget budget, Preload preload, boolean incremental) {
        long start = CHUNK_TIMINGS ? System.nanoTime() : 0;
        boolean resuming = budget.replay.pending();
        PathFeature.LoadedPlacement outcome = null;
        try {
            if (!RoadLifecycle.allowsWrites()) {
                budget.cancel();
                outcome = PathFeature.LoadedPlacement.DEFERRED;
                return outcome;
            }
            // 旧手绘接口没有可持有的票据身份，仍在本次调用内返回最终结果。
            var queue = DeferredInitialRoadConstructionService.queue(level);
            long expected = queue.version(key);
            outcome = budget.replay.advance(level, chunk, level.getSeed() ^ key ^ RANDOM_SALT,
                    incremental ? budget::expired : () -> false);
            // 直接在本次编译的版本上标空，不能等整批施工结束后再移除同键的新路。
            if (outcome == PathFeature.LoadedPlacement.EMPTY_PLAN && !queue.markEmpty(key, expected)) {
                outcome = PathFeature.LoadedPlacement.DEFERRED;
            }
            if (outcome == PathFeature.LoadedPlacement.DEFERRED) TaskFailures.throwIfInterrupted();
            return outcome;
        } catch (RuntimeException failure) {
            budget.cancel();
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("【区块施工异常，保留待办重试】 chunk={}", chunk.getPos(), failure);
            return PathFeature.LoadedPlacement.DEFERRED;
        } finally {
            budget.owner = budget.replay.pending() ? preload : null;
            if (budget.owner != null) budget.owner.budget = budget;
            // 异常单独计时，便于从正常无落块中定位失败的区块。
            if (CHUNK_TIMINGS) {
                LOGGER.info("【单区块道路回填耗时】 [CHUNK-REPLAY-TIMING] chunk={} outcome={} replayUs={} paused={} tick={} resumed={} preloaded={}",
                        chunk.getPos(), outcome == null ? "exception" : outcome,
                        (System.nanoTime() - start) / 1_000L, budget.replay.pending(), budget.tick, resuming, preload != null);
            }
        }
    }

    /** 续跑占本刻一个施工位，重新检查当前 FULL 句柄，禁止按旧坐标申请加载。 */
    static int resume(ServerLevel level, BackfillBudget budget) {
        long key = budget.replay.key();
        if (!budget.pendingBackfill() || !budget.claim(key)) return 0;
        var chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
        if (chunk == null) {
            // 游标随即取消，此处只报一次卸载，避免把续跑入口调用误认成有效施工。
            String world = level.dimension().location() + "/level-" + Integer.toHexString(System.identityHashCode(level));
            RoadFlowDiagnostics.log("deferred-construction-resume", world,
                    "event=unloaded chunk=" + new ChunkPos(key));
            budget.cancel();
            return 0;
        }
        if (DeferredInitialRoadConstructionService.isConstructionComplete(level, chunk.getPos())) {
            budget.cancel();
            return 0;
        }
        return replayTimed(level, key, chunk, budget, null, true) == PathFeature.LoadedPlacement.PLACED ? 1 : 0;
    }

    record BackfillPass(int loaded, int processed, int placed, List<Long> noConstruction,
                        int fullLookups, Set<Long> deferred) {}

    @FunctionalInterface
    interface Replay<T> {
        PathFeature.LoadedPlacement place(long key, T loaded);
    }

    /** 仅服务端线程使用。同一世界每刻最多放行一次超时首块，后续入口共用剩余时间和次数。 */
    static final class BackfillBudget {
        private final int chunks;
        final PathFeature.LoadedReplay replay = new PathFeature.LoadedReplay();
        private Preload owner;
        private final Set<Long> replayed = new HashSet<>();
        private ConstructionTimeBudget time;
        private int tick;
        private Integer queuedAt;
        private boolean flushPending;
        private Integer retryTick;

        BackfillBudget(int chunks, ConstructionTimeBudget time) {
            this.chunks = chunks;
            this.time = time;
        }

        boolean pendingBackfill() {
            return replay.pending() && owner == null;
        }

        void cancel() {
            owner = null;
            try {
                replay.cancel();
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                LOGGER.warn("【施工游标释放异常，继续清理其余票据】 chunk={}", new ChunkPos(replay.key()), failure);
            }
        }

        BackfillBudget beginTick(int current, LongSupplier clock) {
            if (time == null || tick != current) {
                tick = current;
                replayed.clear();
                time = new ConstructionTimeBudget(clock);
            }
            return this;
        }

        boolean exhausted() {
            return replay.pending() || !replayed.isEmpty() && (replayed.size() >= chunks || expired());
        }

        boolean expired() {
            return time != null && time.exhausted();
        }

        // 自动生成完成回调可能早于每刻的固定调度，不能连续抢走已被挡住的待办首块。
        boolean allowImmediate() {
            return !replay.pending() && (queuedAt == null || tick - queuedAt != 1) && replayed.size() < chunks && !expired();
        }

        boolean allowQueued() {
            if (!exhausted()) return true;
            queuedAt = tick;
            return false;
        }

        private boolean claim(long key) {
            if (!replayed.add(key)) return false;
            // 单块内部可能先写完工或拒建台账再抛错，必须在调用前登记提交。
            flushPending = true;
            return true;
        }

        void finishTick(int current, BooleanSupplier flush) {
            if (!flushPending || retryTick != null && current - retryTick < 0) return;
            flushPending = !flush.getAsBoolean();
            // 持续写失败时限频，空闲刻也会重试；卸载和换路仍走同步强制提交。
            retryTick = flushPending ? current + 20 : null;
        }
    }

    static <T> BackfillPass runBackfill(Collection<Long> keys, BackfillBudget budget, Map<Long, T> knownLoaded,
                                         LongFunction<T> loadedNow, LongPredicate settled, Replay<T> replay,
                                         Set<Long> verified, Set<Long> attempted) {
        // 预算只改变本轮推进量，未尝试的键由调用方保留，不能当作失败或已完成。
        List<Long> replayed = verified == null ? null : new ArrayList<>();
        int loaded = 0, processed = 0, placed = 0, fullLookups = 0;
        List<Long> noConstruction = new ArrayList<>();
        Set<Long> deferred = new HashSet<>();
        for (long key : keys) {
            // 即时回填还有存档待办兜底，空区块和结案前缀也要受探测时间限制。
            // 持票任务把暂停键排在首位，仍须通过本刻去重，其他入口等待该事务退出。
            boolean resuming = budget.replay.pending() && budget.replay.key() == key;
            if (!resuming && (knownLoaded == null ? !budget.allowImmediate() : budget.exhausted())) break;
            if (knownLoaded == null) fullLookups++;
            T chunk = knownLoaded == null ? loadedNow.apply(key) : knownLoaded.get(key);
            if (chunk == null) continue;
            loaded++;
            // 前一块可能写台账或保护缺口；只能复用 FULL 句柄，不能复用排队时的施工资格。
            if (settled.test(key)) {
                if (resuming) budget.cancel();
                if (attempted != null) attempted.add(key);
                if (verified != null) verified.add(key);
                continue;
            }
            if (!budget.claim(key)) continue;
            PathFeature.LoadedPlacement outcome = replay.place(key, chunk);
            if (attempted != null && outcome != PathFeature.LoadedPlacement.DEFERRED) attempted.add(key);
            if (replayed != null && outcome != PathFeature.LoadedPlacement.EMPTY_PLAN
                    && outcome != PathFeature.LoadedPlacement.DEFERRED) replayed.add(key);
            switch (outcome) {
                case PLACED -> placed++;
                case EMPTY_PLAN -> noConstruction.add(key);
                case NO_PLACEMENT -> { /* 保留重试资格，不能把失败记成空计划。 */ }
                case DEFERRED -> deferred.add(key);
            }
            processed++;
        }
        if (replayed != null) {
            // PLACED 也有可能只完成了同区块的一部分道路；重查台账才能确认结案。
            for (long key : replayed) {
                if (settled.test(key)) verified.add(key);
            }
        }
        return new BackfillPass(loaded, processed, placed, List.copyOf(noConstruction), fullLookups,
                Set.copyOf(deferred));
    }

    public static int placeLoadedSpawnChunks(ServerLevel level, int radiusChunks) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return 0;
        return placeNear(level, new ChunkPos(level.getSharedSpawnPos()), Math.max(1, radiusChunks) + 1);
    }

    public static int placeLoadedPlayerChunks(ServerPlayer player, int radiusChunks) {
        if (player == null || !Level.OVERWORLD.equals(player.serverLevel().dimension())
                || !RoadGenerationService.runtimeGenerationEnabled(player.serverLevel())) return 0;
        ChunkPos center = player.chunkPosition();
        long currentChunk = center.toLong();
        long now = System.nanoTime();
        PlayerBackfillState previous = PLAYER_BACKFILL.get(player.getUUID());
        if (previous != null && previous.chunkKey() == currentChunk && now < previous.retryAfterNanos()) {
            return 0;
        }
        PLAYER_BACKFILL.put(player.getUUID(), new PlayerBackfillState(
                currentChunk, now + SAME_CHUNK_RETRY_NANOS));
        return placeNear(player.serverLevel(), center, Math.max(0, radiusChunks) + 1);
    }

    private static int placeNear(ServerLevel level, ChunkPos center, int radius) {
        var limits = budget(level);
        DeferredInitialRoadConstructionService.hintNear(level, center, radius);
        if (!limits.allowImmediate()) return 0;
        // 正方形直接计入边缘一圈，避免逐块重复展开九个邻居。
        Set<Long> candidates = new LinkedHashSet<>();
        candidates.add(center.toLong());
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                candidates.add(ChunkPos.asLong(center.x + dx, center.z + dz));
            }
        }
        return placeLoadedChunksExact(level, candidates);
    }

    public static void clearRuntime() {
        PLAYER_BACKFILL.clear();
    }

    private static Set<Long> expand(Collection<Long> chunkKeys) {
        Set<Long> expanded = new LinkedHashSet<>();
        for (long chunkKey : chunkKeys) {
            int chunkX = ChunkPos.getX(chunkKey);
            int chunkZ = ChunkPos.getZ(chunkKey);
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    expanded.add(ChunkPos.asLong(chunkX + dx, chunkZ + dz));
                }
            }
        }
        return expanded;
    }

    /** 保留短期回填重试窗口，覆盖道路晚发布及区块稍后达到FULL的情况。 */
    private record PlayerBackfillState(long chunkKey, long retryAfterNanos) {
    }
}
