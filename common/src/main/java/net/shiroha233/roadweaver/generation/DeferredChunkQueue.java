/* 文件职责：只调度仍待施工的区块键，不读取世界或申请区块票据。 */
package net.shiroha233.roadweaver.generation;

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

    record Selection(List<Long> build, int settled, int hintSteps, int sweepSteps) {}

    // 单独记加载提示，避免把无关区块留下；轮询队列仍保留所有未结案键。
    private final LongLinkedOpenHashSet pending = new LongLinkedOpenHashSet();
    private final LongLinkedOpenHashSet hinted = new LongLinkedOpenHashSet();
    private boolean sweepFirst;

    synchronized boolean add(long key) {
        return pending.add(key);
    }

    synchronized boolean remove(long key) {
        hinted.remove(key);
        return pending.remove(key);
    }

    synchronized void hint(long key) {
        if (pending.contains(key)) hinted.add(key);
    }

    /** 玩家检查撞上别的入口时，把附近的已有待办移到提示前列，中心块最先处理。 */
    synchronized void hintNear(ChunkPos center, int radius) {
        if (pending.isEmpty()) return;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                long key = ChunkPos.asLong(center.x + dx, center.z + dz);
                if (pending.contains(key)) hinted.addAndMoveToFirst(key);
            }
        }
        if (pending.contains(center.toLong())) hinted.addAndMoveToFirst(center.toLong());
    }

    synchronized int size() {
        return pending.size();
    }

    synchronized boolean isEmpty() {
        return pending.isEmpty();
    }

    /** 施工次数不能代替结案结果；未完成的键继续轮转，预算未触达的键优先补回。 */
    int settle(Collection<Long> selected, Set<Long> attempted, LongPredicate settled) {
        int completed = 0;
        for (long key : selected) {
            if (!attempted.contains(key)) {
                hint(key);
            } else if (settled.test(key) && remove(key)) {
                completed++;
            }
        }
        return completed;
    }

    /**
     * 至少留一个施工位给轮询，避免连续加载的新区块饿死启动时已经加载的旧区块。
     * 区块查询、台账和落块不拿队列锁，避免和异步入队、加载事件互等。
     */
    Selection select(LongFunction<Probe> probe) {
        return select(probe, () -> false);
    }

    Selection select(LongFunction<Probe> probe, BooleanSupplier expired) {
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
            switch (probe.apply(key)) {
                case WAITING -> { /* 未加载继续留在待办。 */ }
                case SETTLED -> settled++;
                case BUILDABLE -> {
                    build.add(key);
                    if (!useHint) sweepFound = true;
                }
            }
        }
        sweepFirst = !sweepFirst && hintSteps > 0;
        return new Selection(build, settled, hintSteps, sweepSteps);
    }

    private synchronized Long takeHint() {
        return hinted.isEmpty() ? null : hinted.removeFirstLong();
    }

    private synchronized Long rotate() {
        if (pending.isEmpty()) return null;
        long key = pending.firstLong();
        pending.addAndMoveToLast(key);
        // 轮询也会查当前加载状态，同一个提示无需再查一次。
        hinted.remove(key);
        return key;
    }
}
