/* 文件职责：让弦线和绕行走廊共享同一瓦片的结构预测。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.search.StructurePredictor.AvoidanceStructureCandidate;
import net.shiroha233.roadweaver.util.TaskFailures;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/** 只有已完成瓦片参与容量淘汰。预测线程自行计算，其他批次只等同键的结果。 */
final class ObstacleTileCache {
    private final int capacity;
    private final LinkedHashMap<ObstacleTileKey, List<AvoidanceStructureCandidate>> ready = new LinkedHashMap<>();
    private final Map<ObstacleTileKey, CompletableFuture<List<AvoidanceStructureCandidate>>> pending = new HashMap<>();
    private long pendingEpoch;

    ObstacleTileCache(int capacity) {
        this.capacity = capacity;
    }

    /** 一个批次只在自己的预测线程上累加，避免把其他路线同时做的工作算进本批。 */
    static final class Batch {
        final long epoch;
        int predictions;
        int hits;
        int shared;
        long candidates;
        long corridorCandidates;

        Batch(long epoch) {
            this.epoch = epoch;
        }
    }

    List<AvoidanceStructureCandidate> load(ObstacleTileKey key, Batch batch,
                                          Supplier<List<AvoidanceStructureCandidate>> predict) {
        CompletableFuture<List<AvoidanceStructureCandidate>> future;
        boolean owner;
        synchronized (this) {
            ThreadPoolManager.requireCurrentEpoch(batch.epoch);
            // 返回主世界可以复用已完成的瓦片。旧线程尚未退出时，新请求也要能直接预测。
            if (pendingEpoch != batch.epoch) {
                cancelPending();
                pendingEpoch = batch.epoch;
            }
            var cached = ready.get(key);
            if (cached != null) {
                batch.hits++;
                return cached;
            }
            future = pending.get(key);
            owner = future == null;
            if (owner) {
                future = new CompletableFuture<>();
                pending.put(key, future);
                batch.predictions++;
            } else {
                batch.shared++;
            }
        }
        if (!owner) return await(future, batch.epoch);

        try {
            var result = List.copyOf(predict.get());
            synchronized (this) {
                ThreadPoolManager.requireCurrentEpoch(batch.epoch);
                // 清理后同种子重开可能已有新任务，旧计算只能摘除自己的占位。
                if (!pending.remove(key, future)) throw new CancellationException("结构瓦片已失效");
                ready.put(key, result);
                if (ready.size() > capacity) ready.pollFirstEntry();
                batch.candidates += result.size();
                future.complete(result);
            }
            return result;
        } catch (Throwable failure) {
            synchronized (this) {
                pending.remove(key, future);
            }
            future.completeExceptionally(failure);
            throw failure;
        }
    }

    /** 等待者中断只撤回自己的请求，计算方和其他等待者继续共用该瓦片。 */
    private static List<AvoidanceStructureCandidate> await(
            CompletableFuture<List<AvoidanceStructureCandidate>> future, long epoch) {
        try {
            var result = future.get();
            ThreadPoolManager.requireCurrentEpoch(epoch);
            return result;
        } catch (InterruptedException | ExecutionException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            var cause = TaskFailures.unwrap(failure);
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new CompletionException(cause);
        }
    }

    synchronized void clear() {
        ready.clear();
        cancelPending();
    }

    private void cancelPending() {
        pending.values().forEach(future -> future.cancel(false));
        pending.clear();
    }
}
