/* 文件职责：统一异步道路任务的取消、中断与致命错误传播。 */
package net.shiroha233.roadweaver.util;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** 异步边界统一保留取消、中断和致命错误，普通单任务异常由调用方处理。 */
public final class TaskFailures {
    private TaskFailures() {}

    /** 取消检查保留中断标记，调用方不可把未完成结果当作正常数据发布。 */
    public static void throwIfInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("道路任务被中断");
    }

    public static Throwable unwrap(Throwable failure) {
        while ((failure instanceof CompletionException || failure instanceof ExecutionException)
                && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    public static void rethrowIfCancelledOrFatal(Throwable failure) {
        Throwable cause = unwrap(failure);
        if (cause instanceof Error fatal) throw fatal;
        if (cause instanceof CancellationException cancelled) throw cancelled;
        if (cause instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
            Thread.currentThread().interrupt();
            var cancelled = new CancellationException("道路任务被中断");
            cancelled.initCause(cause);
            throw cancelled;
        }
    }
}
