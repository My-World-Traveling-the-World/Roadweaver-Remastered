/* 文件职责：开局路线等待期间保留服务端线程处理回投任务的能力。 */
package net.shiroha233.roadweaver.generation;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;

/** 启动线程等待寻路时仍要处理工作线程提交的服务端任务。 */
final class InitialRoadWait {
    private static final long POLL_NANOS = 10_000_000L;
    private final Consumer<BooleanSupplier> pump;

    InitialRoadWait(Consumer<BooleanSupplier> pump) {
        this.pump = pump;
    }

    static InitialRoadWait forLevel(ServerLevel level) {
        var server = level.getServer();
        return new InitialRoadWait(server.isSameThread() ? server::managedBlock : null);
    }

    void batchProgress() {
        if (pump == null) {
            LockSupport.parkNanos(POLL_NANOS);
            return;
        }
        // 保持原 10ms 轮询节奏，让事件循环有机会办事，不必在每次泵送时重新遍历全部路线。
        long started = System.nanoTime();
        pump.accept(() -> Thread.currentThread().isInterrupted()
                || System.nanoTime() - started >= POLL_NANOS);
    }

    <T> T join(CompletableFuture<T> future) {
        // 已完成的任务无需重入事件循环；join 保留调用方原有的取消和异常语义。
        if (pump != null && !future.isDone()) pump.accept(future::isDone);
        return future.join();
    }
}
