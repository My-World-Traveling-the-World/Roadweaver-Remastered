/* 文件职责：组合调用方独占的异步阶段，将取消传递给当前在途阶段。 */
package net.shiroha233.roadweaver.util;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** 仅用于独占阶段，共享缓存Future应先取得本调用的独立视图。 */
public final class TaskFutures {
    private TaskFutures() {}

    public static <T, R> CompletableFuture<R> compose(CompletableFuture<T> first,
            Function<T, CompletableFuture<R>> continuation) {
        var result = new CompletableFuture<R>();
        var next = new AtomicReference<CompletableFuture<R>>();
        result.whenComplete((value, failure) -> {
            if (!result.isCancelled()) return;
            first.cancel(true);
            var active = next.get();
            if (active != null) active.cancel(true);
        });
        first.whenComplete((value, failure) -> {
            if (failure != null) {
                result.completeExceptionally(failure);
                return;
            }
            if (result.isDone()) return;
            try {
                var active = continuation.apply(value);
                next.set(active);
                if (result.isCancelled()) active.cancel(true);
                active.whenComplete((answer, error) -> {
                    if (error == null) result.complete(answer);
                    else result.completeExceptionally(error);
                });
            } catch (Throwable error) {
                result.completeExceptionally(error);
            }
        });
        return result;
    }
}
