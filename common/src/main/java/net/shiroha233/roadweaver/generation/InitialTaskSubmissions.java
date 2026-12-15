/* 文件职责：开局批量提交中途失败时取消已提交任务，完整提交后交给原收集入口。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.IntFunction;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 道路生成与高度预取共用提交边界，保持任务顺序和原异常。 */
final class InitialTaskSubmissions {
    private InitialTaskSubmissions() {}

    /** 后台只申领一个道路名额。共桥、补边和精采仍按批交付，每次只投递一个子任务。 */
    static <F extends Future<?>> List<F> submit(int count, boolean background, IntFunction<F> submit) {
        var futures = new ArrayList<F>(count);
        try {
            for (int index = 0; index < count; index++) {
                if (background) {
                    if (!futures.isEmpty()) awaitPrevious(futures.getLast());
                    RuntimeLoadPolicy.beforeBackgroundUnit(false);
                }
                futures.add(submit.apply(index));
            }
        } catch (RuntimeException | Error failure) {
            for (F future : futures) if (!future.isDone()) future.cancel(true);
            throw failure;
        }
        return futures;
    }

    private static void awaitPrevious(Future<?> previous) {
        try {
            previous.get();
        } catch (InterruptedException | ExecutionException failure) {
            // 普通单路异常留给原收集器记录，取消或致命错误立即停止投递。
            TaskFailures.rethrowIfCancelledOrFatal(failure);
        }
    }
}
