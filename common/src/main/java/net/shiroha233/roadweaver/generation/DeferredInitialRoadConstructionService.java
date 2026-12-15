/* 文件职责：开局道路的延迟施工：等条件满足再铺，避免和预热抢线程。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.chunk.RoadFootprint;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.util.TaskFailures;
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
    private static final boolean TIMINGS = "on".equalsIgnoreCase(
            System.getProperty("roadweaver.deferredChunkTimings", "off"));
    /** 两轮选块至少相隔十刻。其他入口已耗尽额度时保留队首，下一刻再试。 */
    private static final int DRAIN_INTERVAL_TICKS = 10;
    private static final Map<ServerLevel, State> STATES = new ConcurrentHashMap<>();
    /** 空计划只在当前会话和当前道路占地内有效。新路经过此块时重新排队。 */
    private static final Map<ServerLevel, Set<Long>> NO_CONSTRUCTION_REQUIRED = new ConcurrentHashMap<>();

    private DeferredInitialRoadConstructionService() {
    }

    public static void enqueue(ServerLevel level, Collection<Long> chunkKeys) {
        if (!isOverworld(level) || chunkKeys == null || chunkKeys.isEmpty()) return;
        State state = STATES.computeIfAbsent(level, ignored -> new State());
        // 逐键入队，不让大批规划持锁到整张路网入队完。
        for (long key : chunkKeys) state.pending.add(key);
        state.total = Math.max(state.total, state.completed + state.pending.size());
        LOGGER.info("【初始道路区块已加入延迟施工队列】 " + "RoadWeaver deferred initial construction queued: chunks={}", state.pending.size());
    }

    /** 内存队列不会写入存档，重开时由已存道路和施工台账补回未完工键。 */
    public static void recover(ServerLevel level) {
        if (!isOverworld(level)) return;
        State state = STATES.computeIfAbsent(level, ignored -> new State());
        // 启动时文件占用不能被解释成所有道路未施工；tick 会在完整重读后补做恢复。
        if (!RoadConstructionLedger.isAvailable(level) || !RoadShardStorage.readyForRecovery(level)) {
            state.needsRecovery = true;
            return;
        }
        // 仅在恢复过部分视图时清除旧计划和空块标记；健康启动的热计划和队列可直接复用。
        if (state.needsRecovery || (!state.recovered && RoadShardStorage.reloadedAfterReadFailure(level))) {
            RoadShardStorage.refreshRecoveredPlans(level);
            NO_CONSTRUCTION_REQUIRED.remove(level);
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
        if (state != null) state.pending.hint(chunkKey);
    }

    static void hintNear(ServerLevel level, ChunkPos center, int radius) {
        State state = STATES.get(level);
        if (state != null) state.pending.hintNear(center, radius);
    }

    static LoadedChunkRoadBackfill.BackfillBudget budget(ServerLevel level) {
        return STATES.computeIfAbsent(level, ignored -> new State()).budget;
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
        if (!RoadConstructionLedger.isAvailable(level)) {
            state.budget.cancel();
            return 0;
        }
        // 续跑与常规采样使用同一刻的预算，冷却仍按真实经过的刻数推进。
        boolean cooling = state.cooldownTicks > 0;
        if (cooling) state.cooldownTicks--;
        int resumed = 0;
        if (state.budget.pendingBackfill()) {
            var budget = LoadedChunkRoadBackfill.budget(level);
            long key = budget.replay.key();
            try {
                resumed = LoadedChunkRoadBackfill.resume(level, budget);
                if (!budget.replay.pending() && isComplete(level, key) && state.pending.remove(key)) {
                    state.completed++;
                    logDrainedIfIdle(level, state, resumed, 1);
                }
            } catch (RuntimeException failure) {
                budget.cancel();
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                LOGGER.warn("【续跑区块复核失败，保留待办重试】 chunk={}", new ChunkPos(key), failure);
                return resumed;
            }
        }
        if (state.needsRecovery) {
            recover(level);
            if (state.needsRecovery) return resumed;
        }
        if (state.pending.isEmpty() || cooling) return resumed;
        // 其他入口已用完额度时保留原队首，下一刻立即重试。
        var budget = LoadedChunkRoadBackfill.budget(level);
        if (!budget.allowQueued()) return resumed;
        long startedAt = TIMINGS ? System.nanoTime() : 0;
        // 按选中顺序保留本次服务端线程已拿到的 FULL 区块，回填不再重查加载状态。
        var loadedForThisDrain = new LinkedHashMap<Long, LevelChunk>();
        var selection = state.pending.select(key -> {
            // 事件与施工之间可能卸载；只有当前可取的区块才查台账或施工。
            LevelChunk loaded = level.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key));
            if (loaded == null) {
                return DeferredChunkQueue.Probe.WAITING;
            }
            if (isMarkedNoConstructionRequired(level, key) || isComplete(level, key)) {
                if (state.pending.remove(key)) {
                    return DeferredChunkQueue.Probe.SETTLED;
                }
                return DeferredChunkQueue.Probe.WAITING;
            }
            loadedForThisDrain.put(key, loaded);
            return DeferredChunkQueue.Probe.BUILDABLE;
        }, budget::expired);
        var sample = selection.build();
        int settled = selection.settled();
        if (TIMINGS) {
            LOGGER.info("【延迟施工候选选择次数与耗时】 " + "[DEFERRED-CHUNK-TIMING] pending={} hintSteps={} sweepSteps={} buildable={} settled={} selectUs={}",
                    state.pending.size(), selection.hintSteps(), selection.sweepSteps(), sample.size(), settled,
                    (System.nanoTime() - startedAt) / 1_000L);
        }
        state.completed += settled;
        if (sample.isEmpty()) {
            state.cooldownTicks = DRAIN_INTERVAL_TICKS - 1;
            logDrainedIfIdle(level, state, 0, settled);
            return resumed;
        }
        var attempted = new java.util.HashSet<Long>();
        int placed = LoadedChunkRoadBackfill.placeSelectedLoadedChunks(level, loadedForThisDrain, attempted);
        int settledNow = state.pending.settle(sample, attempted,
                key -> isMarkedNoConstructionRequired(level, key) || isComplete(level, key));
        state.completed += settledNow;
        state.cooldownTicks = DRAIN_INTERVAL_TICKS - 1;
        LOGGER.info("【本轮延迟施工处理结果】 RoadWeaver deferred initial construction drain: pending={} sample={} placed={} settled={}",
                state.pending.size(), sample.size(), placed, settled + settledNow);
        logDrainedIfIdle(level, state, placed, settledNow);
        return resumed + placed;
    }

    private static void logDrainedIfIdle(ServerLevel level, State state, int placed, int settled) {
        if (!state.pending.isEmpty() || state.total <= 0) return;
        LOGGER.info("【延迟施工队列已排空】 " + "RoadWeaver deferred initial construction queue is empty: settled={} lastPlaced={} lastSettled={}",
                state.completed, placed, settled);
        state.total = 0;
    }

    public static void clear(ServerLevel level) {
        if (level != null) {
            State state = STATES.remove(level);
            NO_CONSTRUCTION_REQUIRED.remove(level);
            if (state != null) state.budget.cancel();
        }
    }

    public static void clearAll() {
        STATES.values().forEach(state -> state.budget.cancel());
        STATES.clear();
        NO_CONSTRUCTION_REQUIRED.clear();
    }

    /** 服务端线程确认计划为空后移出待办，后续回填可直接跳过。 */
    public static void markNoConstructionRequired(ServerLevel level, Collection<Long> chunkKeys) {
        if (!isOverworld(level) || chunkKeys == null || chunkKeys.isEmpty()) return;
        Set<Long> marked = NO_CONSTRUCTION_REQUIRED.computeIfAbsent(level, ignored -> ConcurrentHashMap.newKeySet());
        State state = STATES.get(level);
        int newlyMarked = 0;
        for (Long key : chunkKeys) {
            if (key == null) continue;
            if (marked.add(key)) newlyMarked++;
            if (state != null) {
                state.pending.remove(key);
            }
        }
        if (newlyMarked > 0) {
            LOGGER.info("【编译计划为空，区块标记为无需施工】 " + "RoadWeaver marked {} chunk(s) no-construction-required (empty compiled plan; terminal).",
                    newlyMarked);
        }
    }

    /** 只在已证明不需施工时认定区块无道路工作，不能用未加载代替无工作。 */
    public static boolean isMarkedNoConstructionRequired(ServerLevel level, long chunkKey) {
        if (level == null) return false;
        Set<Long> marked = NO_CONSTRUCTION_REQUIRED.get(level);
        return marked != null && marked.contains(chunkKey);
    }

    /** 道路落盘时解除旧空计划并唤醒已加载区块，返回本次实际解除标记的数量。 */
    private static int unmarkNoConstructionRequired(ServerLevel level, Collection<Long> chunkKeys) {
        if (!isOverworld(level) || chunkKeys == null || chunkKeys.isEmpty()) return 0;
        Set<Long> marked = NO_CONSTRUCTION_REQUIRED.get(level);
        if (marked == null || marked.isEmpty()) return 0;
        int removed = 0;
        State state = null;
        for (Long key : chunkKeys) {
            if (key != null && marked.remove(key)) {
                // 标空时已从待办移除；仅解除标记不会唤醒已经加载的区块。
                if (state == null) state = STATES.computeIfAbsent(level, ignored -> new State());
                state.pending.add(key);
                removed++;
            }
        }
        if (state != null) {
            state.total = Math.max(state.total, state.completed + state.pending.size());
            LOGGER.info("【新道路使旧空计划失效，撤销无需施工标记】 " + "RoadWeaver cleared {} chunk(s) from no-construction-required "
                    + "(new road data landed; the earlier empty-plan conclusion is stale).",
                    removed);
        }
        return removed;
    }

    /** 唤醒旧空块、撤销结案和换指纹的新占地，沿用已有预算及区块加载筛选。 */
    public static void onRoadStorageChanged(ServerLevel level, Collection<Long> changed, Collection<Long> reopened) {
        Set<Long> affected = new java.util.LinkedHashSet<>(changed);
        affected.addAll(reopened);
        unmarkNoConstructionRequired(level, affected);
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
        private int completed;
        private int total;
        private boolean needsRecovery;

        private State() {
            total = 0;
        }
    }
}
