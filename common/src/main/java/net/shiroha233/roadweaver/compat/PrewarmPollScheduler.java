/* 文件职责：统一持有道路与长城预热门的轮询线程和未完成等待。 */
package net.shiroha233.roadweaver.compat;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.shiroha233.roadweaver.util.ComputeService;

/** 每个服务端生命周期按需创建，停服取消等待并释放轮询线程。 */
final class PrewarmPollScheduler {
    private static final Set<CompletableFuture<Void>> PENDING = ConcurrentHashMap.newKeySet();
    private static ScheduledThreadPoolExecutor executor;

    private PrewarmPollScheduler() {}

    static synchronized void schedule(Runnable task, long delayMillis) {
        if (ComputeService.isStopping()) throw new java.util.concurrent.RejectedExecutionException("预热轮询正在停止");
        if (executor == null) {
            executor = new ScheduledThreadPoolExecutor(1, work -> {
                Thread thread = new Thread(work, "RW-PrewarmPoll");
                thread.setDaemon(true);
                return thread;
            });
            executor.setRemoveOnCancelPolicy(true);
        }
        executor.schedule(task, delayMillis, TimeUnit.MILLISECONDS);
    }

    static synchronized CompletableFuture<Void> track(CompletableFuture<Void> future) {
        PENDING.add(future);
        future.whenComplete((ignored, failure) -> PENDING.remove(future));
        if (ComputeService.isStopping()) future.cancel(false);
        return future;
    }

    static synchronized void shutdown() {
        PENDING.forEach(future -> future.cancel(false));
        PENDING.clear();
        if (executor != null) executor.shutdownNow();
        executor = null;
    }
}
