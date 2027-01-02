/* 文件职责：开局道路的延迟施工：等条件满足再铺，避免和预热抢线程。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.chunk.RoadFootprint;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.worldgen.road.PathFeature;
import net.shiroha233.roadweaver.worldgen.road.RoadWorldgenPlanCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** 给已加载区块补施工；预生成区可以没有玩家，因此不能只靠玩家附近的回填。 */
public final class DeferredInitialRoadConstructionService {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    // 默认不计时，避免把诊断日志 I/O 混入常态主线程耗时。
    private static final boolean TIMINGS = LoadedChunkRoadBackfill.CHUNK_TIMINGS;
    /** 空转和等待依赖时退避十刻。 */
    private static final int DRAIN_INTERVAL_TICKS = 10;
    private static final Map<ServerLevel, State> STATES = new ConcurrentHashMap<>();

    private DeferredInitialRoadConstructionService() {
    }

    /** 施工队列同时接收分片变更和路面提交，Chunky 开始时清空计划缓存也能收到首块。 */
    public static void registerListeners() {
        RoadShardStorage.setChangeListener(DeferredInitialRoadConstructionService::onRoadStorageChanged);
        PathFeature.setPavementListener(DeferredInitialRoadConstructionService::onPavementCommitted);
        PathFeature.setFirstChunkProbe((level, chunk) -> {
            State state = STATES.get(level);
            return state != null && state.coverage.awaiting(chunk.toLong());
        });
    }

    public static void enqueue(ServerLevel level, Collection<Long> chunkKeys) {
        if (!isOverworld(level) || chunkKeys == null || chunkKeys.isEmpty()) return;
        State state = STATES.computeIfAbsent(level, State::new);
        // 逐键入队，不让大批规划持锁到整张路网入队完。
        for (long key : chunkKeys) state.pending.add(key);
        RoadWorldgenPlanCache.prewarm(level, chunkKeys, ConfigService.get().snapshot());
        state.total = Math.max(state.total, state.completed + state.pending.size());
        LOGGER.info("【初始道路区块已加入延迟施工队列】 " + "RoadWeaver deferred initial construction queued: chunks={}", state.pending.size());
    }

    /**
     * 以已存整网的实际施工范围入队，包括断点恢复的旧路和桥隧向外延伸的区块。
     * 入队完成即可结束预热，方块由后续已加载区块分批施工。
     */
    public static int enqueueAllStoredRoadChunks(ServerLevel level) {
        if (!isOverworld(level)) return 0;
        var snapshot = RoadShardStorage.constructionSnapshot(level);
        if (snapshot == null || snapshot.isEmpty()) return 0;
        Set<Long> chunkKeys = snapshot.constructionChunkKeys();
        if (chunkKeys.isEmpty()) return 0;
        State state = STATES.computeIfAbsent(level, State::new);
        state.coverage.includeSnapshot(snapshot.entries().size(), chunkKeys, System.nanoTime());
        enqueue(level, chunkKeys);
        LOGGER.info("【初始道路整网施工已入队】 [INITIAL-ROAD-COVERAGE-QUEUED] roads={} chunks={} pending={}",
                snapshot.entries().size(), chunkKeys.size(), state.pending.size());
        return chunkKeys.size();
    }

    /** 内存队列不会写入存档，重开时由已存道路和施工台账补回未完工键。 */
    public static void recover(ServerLevel level) {
        if (!isOverworld(level)) return;
        State state = STATES.computeIfAbsent(level, State::new);
        RoadWorldgenPlanCache.prewarmClasses(level);
        // 启动时文件占用不能被解释成所有道路未施工；tick 会在完整重读后补做恢复。
        if (!RoadConstructionLedger.isAvailable(level) || !RoadShardStorage.readyForRecovery(level)) {
            state.needsRecovery = true;
            return;
        }
        // 仅在恢复过部分视图时清除旧计划和空块标记；健康启动的热计划和队列可直接复用。
        if (state.needsRecovery || (!state.recovered && RoadShardStorage.reloadedAfterReadFailure(level))) {
            RoadShardStorage.refreshRecoveredPlans(level);
            state.pending.clearEmptyPlans();
        }
        int recovered = 0;
        CompletedChunk completed = (chunk, fingerprint) -> RoadConstructionLedger.isSettled(level, chunk, fingerprint);
        for (var entry : RoadShardStorage.storedEntries(level)) {
            recovered += recoverUnfinished(entry.footprint(), entry.fingerprint(), state.pending, completed);
        }
        state.total = Math.max(state.total, state.completed + state.pending.size());
        state.needsRecovery = false;
        state.recovered = true;
        if (recovered > 0) {
            LOGGER.info("【已从存档恢复延迟施工队列】 " + "RoadWeaver recovered deferred construction queue after restart: chunks={}", recovered);
        }
    }

    /** 每次重读都使用真实施工台账：只把尚未完成、尚未排队的区块加回来。 */
    static int recoverUnfinished(RoadFootprint footprint, long fingerprint, DeferredChunkQueue pending, CompletedChunk completed) {
        int recovered = 0;
        for (long key : footprint.worldChunkKeys()) {
            if (!completed.test(new ChunkPos(key), fingerprint) && pending.add(key)) recovered++;
        }
        return recovered;
    }

    interface CompletedChunk {
        boolean test(ChunkPos chunk, long fingerprint);
    }

    /** 加载事件只提示已待施工的键，避免在事件栈里读台账或落块。 */
    public static void onChunkLoaded(ServerLevel level, long chunkKey) {
        State state = STATES.get(level);
        if (state != null && state.pending.onLoaded(chunkKey) && RoadGenerationService.runtimeGenerationEnabled(level)) {
            RoadWorldgenPlanCache.prewarm(level, List.of(chunkKey), ConfigService.get().snapshot());
        }
    }

    static void hintNear(ServerLevel level, ChunkPos center, int radius) {
        State state = STATES.get(level);
        if (state != null) state.pending.hintNear(center, radius);
    }

    static LoadedChunkRoadBackfill.BackfillBudget budget(ServerLevel level) {
        return STATES.computeIfAbsent(level, State::new).budget;
    }

    static DeferredChunkQueue queue(ServerLevel level) {
        return STATES.computeIfAbsent(level, State::new).pending;
    }

    /** 同一刻的手绘、玩家和延迟回填合并提交。没有新任务时仍处理失败重试。 */
    public static void finishTick(ServerLevel level) {
        State state = STATES.get(level);
        if (state != null) {
            state.budget.finishTick(level.getServer().getTickCount(), () -> RoadConstructionLedger.flushBackfill(level));
        }
    }

    /** 当前已加载才尝试施工，未加载留在队列；返回本轮真正铺出道路的区块数。 */
    public static int tick(ServerLevel level) {
        if (!isOverworld(level) || !level.getServer().isSameThread()) return 0;
        State state = STATES.get(level);
        if (state == null) return 0;
        // 旧档恢复可以先登记待办，但自动补建也须等本世界的河流和长城放行。
        if (!RoadGenerationService.runtimeGenerationEnabled(level) || !RoadConstructionLedger.isAvailable(level)) {
            state.budget.cancel();
            return 0;
        }
        // 区块可能只短暂驻留。空等期间收到目标块的加载事件，下刻可试铺，仍共用本刻预算。
        if (state.pending.takeLoadSignal() && state.waitingForLoad && state.cooldownTicks > 0) {
            state.cooldownTiming.flush("target-loaded", state.pending.size());
            state.cooldownTicks = 0;
            state.loadWakeups++;
        }
        boolean cooling = state.cooldownTicks > 0;
        if (cooling) state.cooldownTicks--;
        int resumed = 0;
        int resumedSettled = 0;
        boolean resumedSlice = state.budget.pendingBackfill();
        if (resumedSlice) {
            var budget = LoadedChunkRoadBackfill.budget(level);
            long key = budget.replay.key();
            long expected = state.pending.version(key);
            try {
                resumed = LoadedChunkRoadBackfill.resume(level, budget);
                if (!budget.replay.pending() && isComplete(level, key) && state.pending.remove(key, expected)) {
                    state.completed++;
                    resumedSettled = 1;
                }
            } catch (RuntimeException failure) {
                budget.cancel();
                if (cooling) state.cooldownTiming.tick(false, true, state.pending.size());
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                LOGGER.warn("【续跑区块复核失败，保留待办重试】 chunk={}", new ChunkPos(key), failure);
                return resumed;
            }
        }
        if (state.needsRecovery) {
            recover(level);
            if (state.needsRecovery) {
                if (cooling) state.cooldownTiming.tick(false, resumedSlice, state.pending.size());
                return resumed;
            }
        }
        if (state.pending.isEmpty() || cooling) {
            if (cooling) state.cooldownTiming.tick(!state.pending.isEmpty(), resumedSlice, state.pending.size());
            if (state.pending.isEmpty()) {
                state.cooldownTiming.flush("queue-drained", 0);
                logDrainedIfIdle(level, state, resumed, resumedSettled);
            }
            return resumed;
        }
        // 其他入口已用完额度时保留原队首，下一刻立即重试。
        var budget = LoadedChunkRoadBackfill.budget(level);
        if (!budget.allowQueued()) return resumed;
        long startedAt = TIMINGS ? System.nanoTime() : 0;
        // 按选中顺序保留本次服务端线程已拿到的 FULL 区块，回填不再重查加载状态。
        var loadedForThisDrain = new LinkedHashMap<Long, LevelChunk>();
        int[] waitingProbes = {0};
        var selection = state.pending.select(key -> {
            // 事件与施工之间可能卸载；只有当前可取的区块才查台账或施工。
            LevelChunk loaded = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
            if (loaded == null) {
                waitingProbes[0]++;
                return DeferredChunkQueue.Probe.WAITING;
            }
            if (isComplete(level, key)) return DeferredChunkQueue.Probe.SETTLED;
            loadedForThisDrain.put(key, loaded);
            return DeferredChunkQueue.Probe.BUILDABLE;
        }, budget::expired);
        var sample = selection.build();
        boolean idleSweep = selection.hintSteps() == 0 && selection.sweepSteps() == 0;
        state.waitingForLoad = sample.isEmpty() && (waitingProbes[0] > 0 || idleSweep);
        state.waitingProbes += waitingProbes[0];
        state.loadedSelections += sample.size();
        int settled = selection.settled();
        if (TIMINGS) {
            LOGGER.info("【延迟施工候选选择次数与耗时】 " + "[DEFERRED-CHUNK-TIMING] pending={} hintSteps={} sweepSteps={} buildable={} settled={} selectUs={}",
                    state.pending.size(), selection.hintSteps(), selection.sweepSteps(), sample.size(), settled,
                    (System.nanoTime() - startedAt) / 1_000L);
        }
        state.completed += settled;
        if (sample.isEmpty()) {
            state.cooldownTicks = DRAIN_INTERVAL_TICKS - 1;
            String reason = state.waitingForLoad ? "waiting-loaded-chunks" : "no-buildable-chunk";
            state.cooldownTiming.begin(reason, state.cooldownTicks, state.pending.size(), waitingProbes[0]);
            logDrainedIfIdle(level, state, 0, settled);
            return resumed;
        }
        var attempted = new java.util.HashSet<Long>();
        int placed = LoadedChunkRoadBackfill.placeSelectedLoadedChunks(level, loadedForThisDrain, attempted);
        int settledNow = state.pending.settle(sample, attempted, key -> isComplete(level, key), selection.revision());
        state.completed += settledNow;
        state.cooldownTicks = cooldown(sample.size(), attempted.size(), settledNow, budget.pendingBackfill());
        String reason = budget.pendingBackfill() ? "slice-pending"
                : settledNow == 0 ? "unsettled-construction" : "batch-interval";
        state.cooldownTiming.begin(reason, state.cooldownTicks, state.pending.size(), waitingProbes[0]);
        LOGGER.info("【本轮延迟施工处理结果】 RoadWeaver deferred initial construction drain: pending={} sample={} placed={} settled={}",
                state.pending.size(), sample.size(), placed, settled + settledNow);
        logDrainedIfIdle(level, state, placed, settledNow);
        return resumed + placed;
    }

    /** 跨刻施工或已结案时，预算未触达的余块下刻接着排。依赖阻塞仍退避，避免无效轮询。 */
    static int cooldown(int selected, int attempted, int settled, boolean paused) {
        if (attempted < selected && (paused || settled > 0)) return 0;
        if (selected == DeferredChunkQueue.BUILD_LIMIT && settled > 0) return 0;
        return DRAIN_INTERVAL_TICKS - 1;
    }

    /** 只认整网范围内成功提交的铺面事务。跨刻补建的事务墙钟包含各次让步。 */
    private static void onPavementCommitted(ServerLevel level, ChunkPos chunk, boolean backfill, long started) {
        var state = STATES.get(level);
        if (state == null || !state.coverage.waitingForPavement()) return;
        long now = System.nanoTime();
        long elapsed = state.coverage.recordFirstPlacement(chunk.toLong(), now);
        if (elapsed < 0) return;
        LOGGER.info("【初始道路首块路面已提交】 [INITIAL-ROAD-FIRST-CHUNK] elapsedMs={} source={} chunk={},{} transactionWallUs={}",
                elapsed, backfill ? "loaded" : "worldgen", chunk.x, chunk.z, (now - started) / 1_000L);
    }

    private static void logDrainedIfIdle(ServerLevel level, State state, int placed, int settled) {
        if (!state.pending.isEmpty() || state.total <= 0) return;
        state.cooldownTiming.flush("queue-drained", 0);
        LOGGER.info("【延迟施工队列已排空】 " + "RoadWeaver deferred initial construction queue is empty: settled={} lastPlaced={} lastSettled={}",
                state.completed, placed, settled);
        if (state.coverage.active()) {
            long now = System.nanoTime();
            LOGGER.info("【初始道路整网施工计时】 [INITIAL-ROAD-COVERAGE-TIMING] roads={} chunks={} firstChunkMs={} drainMs={}",
                    state.coverage.roads(), state.coverage.chunks(),
                    state.coverage.firstChunkMillis(), state.coverage.drainMillis(now));
            state.coverage.reset();
        }
        state.total = 0;
    }

    public static void clear(ServerLevel level) {
        if (level != null) {
            State state = STATES.remove(level);
            if (state != null) {
                state.close();
            }
        }
    }

    public static void clearAll() {
        STATES.values().forEach(State::close);
        STATES.clear();
    }

    /** 服务端线程确认计划为空后移出待办，后续回填可直接跳过。 */
    public static void markNoConstructionRequired(ServerLevel level, Collection<Long> chunkKeys) {
        if (!isOverworld(level) || chunkKeys == null || chunkKeys.isEmpty()) return;
        var queue = queue(level);
        for (Long key : chunkKeys) {
            if (key != null) queue.markEmpty(key, queue.version(key));
        }
    }

    /** 只在已证明不需施工时认定区块无道路工作，不能用未加载代替无工作。 */
    public static boolean isMarkedNoConstructionRequired(ServerLevel level, long chunkKey) {
        if (level == null) return false;
        State state = STATES.get(level);
        return state != null && state.pending.isMarkedEmpty(chunkKey);
    }

    /** 唤醒旧空块、撤销结案和换指纹的新占地，沿用已有预算及区块加载筛选。 */
    public static void onRoadStorageChanged(ServerLevel level, Collection<Long> changed, Collection<Long> reopened) {
        Set<Long> affected = new java.util.LinkedHashSet<>(changed);
        affected.addAll(reopened);
        enqueue(level, affected);
    }

    /** 支撑丢失的支路交回原连接重算，旧空块和待施工块使用同一存储通知。 */
    public static void onRoadStorageChanged(ServerLevel level, Set<Long> changed, Set<Long> reopened,
                                            List<net.shiroha233.roadweaver.core.model.RoadData> invalidated) {
        onRoadStorageChanged(level, changed, reopened);
        RoadDependencyReplanner.replan(level, invalidated);
    }

    /** 覆盖该区块的所有道路分片都须台账完成，不能只检查第一条路。 */
    public static boolean isConstructionComplete(ServerLevel level, ChunkPos chunkPos) {
        return level != null && chunkPos != null
                && isComplete(level, ChunkPos.asLong(chunkPos.x, chunkPos.z));
    }

    private static boolean isComplete(ServerLevel level, long key) {
        if (!RoadConstructionLedger.isAvailable(level)) return false;
        ChunkPos chunk = new ChunkPos(key);
        // 落盘及读回时已计算同一个指纹；回填按区块查完工，无需反复遍历长路的站点。
        return RoadShardStorage.allRoadFingerprintsMatch(level, chunk,
                fingerprint -> RoadConstructionLedger.isSettled(level, chunk, fingerprint));
    }

    private static boolean isOverworld(ServerLevel level) {
        return level != null && Level.OVERWORLD.equals(level.dimension());
    }

    private static final class State {
        private boolean recovered;
        private final DeferredChunkQueue pending = new DeferredChunkQueue();
        private final LoadedChunkRoadBackfill.BackfillBudget budget =
                new LoadedChunkRoadBackfill.BackfillBudget(DeferredChunkQueue.BUILD_LIMIT, null);
        /** 采样节流（见 {@link #DRAIN_INTERVAL_TICKS}）。 */
        private int cooldownTicks;
        private boolean waitingForLoad;
        private long waitingProbes, loadedSelections, loadWakeups;
        private int completed;
        private int total;
        private boolean needsRecovery;
        /** 只对整网覆盖批次记录首块与排空耗时，普通运行期增量不混入开局指标。 */
        private final InitialRoadCoverageTiming coverage = new InitialRoadCoverageTiming();
        /** 连续同因退避合并统计，续跑切片与空等分别计数。 */
        private final DeferredConstructionCooldownTiming cooldownTiming;

        private State(ServerLevel level) {
            total = 0;
            String world = level.dimension().location() + "/level-" + Integer.toHexString(System.identityHashCode(level));
            cooldownTiming = new DeferredConstructionCooldownTiming(world);
        }

        private void close() {
            cooldownTiming.flush("world-cleared", pending.size());
            budget.cancel();
            LOGGER.info("【延迟施工退出统计，探测为次数】 [ROAD-BACKFILL-EXIT] pending={} unloadedProbes={} loadedSelections={} loadWakeups={}",
                    pending.size(), waitingProbes, loadedSelections, loadWakeups);
        }
    }
}
