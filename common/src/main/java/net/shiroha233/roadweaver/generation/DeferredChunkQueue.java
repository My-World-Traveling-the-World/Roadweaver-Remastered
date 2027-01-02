/* 文件职责：只调度仍待施工的区块键，不读取世界或申请区块票据。 */
package net.shiroha233.roadweaver.generation;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;

final class DeferredChunkQueue {
    static final int BUILD_LIMIT = 8;
    static final int HINT_PROBE_LIMIT = 32;
    static final int SWEEP_PROBE_LIMIT = 128;

    enum Probe { WAITING, SETTLED, BUILDABLE }

    record Selection(List<Long> build, int settled, int hintSteps, int sweepSteps, long revision) {}

    // 只给在队键保存版本。相同指纹换路也会重新通知，保留原顺序但换掉旧事务的结案资格。
    private final Long2LongLinkedOpenHashMap pending = new Long2LongLinkedOpenHashMap();
    private final LongLinkedOpenHashSet hinted = new LongLinkedOpenHashSet();
    private final LongOpenHashSet emptyPlans = new LongOpenHashSet();
    private long sequence;
    private boolean sweepFirst;
    private boolean loadedSinceProbe;
    private int unloadedSteps;
    private int idlePasses;

    // 已完整轮询且全未加载时，每十秒兜底重查一轮。正常调度间隔为十刻。
    private static final int IDLE_RECHECK_PASSES = 20;

    synchronized boolean add(long key) {
        emptyPlans.remove(key);
        unloadedSteps = 0;
        idlePasses = 0;
        return pending.put(key, ++sequence) == 0;
    }

    synchronized long version(long key) {
        return pending.get(key);
    }

    private synchronized long revision() {
        return sequence;
    }

    synchronized boolean remove(long key, long expected) {
        return expected != 0 && version(key) == expected && remove(key);
    }

    synchronized boolean remove(long key) {
        hinted.remove(key);
        return pending.remove(key) != 0;
    }

    /** 即时回填可能没有待办。编译期间只要收到了新通知，旧空计划就不再有效。 */
    synchronized boolean markEmpty(long key, long expected) {
        if (version(key) != expected) return false;
        remove(key);
        emptyPlans.add(key);
        return true;
    }

    synchronized boolean isMarkedEmpty(long key) {
        return emptyPlans.contains(key);
    }

    synchronized void clearEmptyPlans() {
        emptyPlans.clear();
    }

    synchronized void hint(long key) {
        if (pending.containsKey(key)) hinted.add(key);
    }

    /** 只有正式加载事件能唤醒等块的队列，距离提示和施工重试仍遵循原有预算。 */
    synchronized boolean onLoaded(long key) {
        if (!pending.containsKey(key)) return false;
        hinted.add(key);
        loadedSinceProbe = true;
        return true;
    }

    synchronized boolean takeLoadSignal() {
        boolean signalled = loadedSinceProbe;
        loadedSinceProbe = false;
        return signalled;
    }

    /** 玩家检查撞上别的入口时，把附近的已有待办移到提示前列，中心块最先处理。 */
    synchronized void hintNear(ChunkPos center, int radius) {
        if (pending.isEmpty()) return;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                long key = ChunkPos.asLong(center.x + dx, center.z + dz);
                if (pending.containsKey(key)) hinted.addAndMoveToFirst(key);
            }
        }
        if (pending.containsKey(center.toLong())) hinted.addAndMoveToFirst(center.toLong());
    }

    synchronized int size() {
        return pending.size();
    }

    synchronized boolean isEmpty() {
        return pending.isEmpty();
    }

    /** 只跳过上次整圈均未加载的候选。加载、玩家提示、预算让步和换路都能提前唤醒。 */
    private synchronized boolean skipIdleSweep() {
        if (!hinted.isEmpty()) idlePasses = 0;
        if (idlePasses == 0) return false;
        idlePasses--;
        return true;
    }

    private synchronized void recordSweep(long revision, int steps, boolean allUnloaded) {
        if (!allUnloaded || sequence != revision || pending.isEmpty()) {
            unloadedSteps = 0;
            return;
        }
        unloadedSteps += steps;
        if (unloadedSteps >= pending.size()) {
            unloadedSteps = 0;
            idlePasses = IDLE_RECHECK_PASSES - 1;
        }
    }

    /** 施工次数不能代替结案结果；未完成的键继续轮转，预算未触达的键优先补回。 */
    int settle(Collection<Long> selected, Set<Long> attempted, LongPredicate settled, long revision) {
        int completed = 0;
        for (long key : selected) {
            if (!attempted.contains(key)) {
                hint(key);
            } else {
                long expected = version(key);
                if (expected != 0 && expected <= revision && settled.test(key) && remove(key, expected)) completed++;
            }
        }
        return completed;
    }

    int settle(Collection<Long> selected, Set<Long> attempted, LongPredicate settled) {
        return settle(selected, attempted, settled, revision());
    }

    /**
     * 至少留一个施工位给轮询，避免连续加载的新区块饿死启动时已经加载的旧区块。
     * 区块查询、台账和落块不拿队列锁，避免和异步入队、加载事件互等。
     */
    Selection select(LongFunction<Probe> probe) {
        return select(probe, () -> false);
    }

    Selection select(LongFunction<Probe> probe, BooleanSupplier expired) {
        // 整批只保存一个入队序号上界，选中后收到的换路通知留到下一批。
        long revision = revision();
        if (skipIdleSweep()) return new Selection(List.of(), 0, 0, 0, revision);
        List<Long> build = new ArrayList<>(BUILD_LIMIT);
        LongOpenHashSet visited = new LongOpenHashSet();
        int settled = 0;
        int hintSteps = 0;
        int sweepSteps = 0;
        // 一块就超时时，预留最后一个名额仍会饿死轮询。两路交替拿到首个试铺机会。
        int sweepBudget = Math.min(SWEEP_PROBE_LIMIT, size());
        boolean hintsAvailable = true;
        boolean sweepFound = false;
        while (build.size() < BUILD_LIMIT && (hintSteps + sweepSteps == 0 || !expired.getAsBoolean())) {
            boolean reserveSweep = !sweepFound && (sweepFirst || build.size() == BUILD_LIMIT - 1);
            boolean useHint = hintsAvailable && hintSteps < HINT_PROBE_LIMIT && (!reserveSweep || sweepSteps >= sweepBudget);
            Long key;
            if (useHint) {
                key = takeHint();
                if (key == null) {
                    hintsAvailable = false;
                    continue;
                }
                hintSteps++;
            } else {
                if (sweepSteps >= sweepBudget) break;
                key = rotate();
                if (key == null) break;
                sweepSteps++;
            }
            if (!visited.add(key.longValue())) continue;
            long expected = version(key);
            switch (probe.apply(key)) {
                case WAITING -> { /* 未加载继续留在待办。 */ }
                case SETTLED -> {
                    if (remove(key, expected)) settled++;
                }
                case BUILDABLE -> {
                    build.add(key);
                    if (!useHint) sweepFound = true;
                }
            }
        }
        sweepFirst = !sweepFirst && hintSteps > 0;
        recordSweep(revision, sweepSteps, build.isEmpty() && settled == 0);
        return new Selection(build, settled, hintSteps, sweepSteps, revision);
    }

    private synchronized Long takeHint() {
        return hinted.isEmpty() ? null : hinted.removeFirstLong();
    }

    private synchronized Long rotate() {
        if (pending.isEmpty()) return null;
        long key = pending.firstLongKey();
        pending.getAndMoveToLast(key);
        // 轮询也会查当前加载状态，同一个提示无需再查一次。
        hinted.remove(key);
        return key;
    }
}
