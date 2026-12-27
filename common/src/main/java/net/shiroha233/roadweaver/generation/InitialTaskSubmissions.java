/* 文件职责：开局批量提交中途失败时取消已提交任务，完整提交后交给原收集入口。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;
import java.util.function.IntFunction;

/** 道路生成与高度预取共用提交边界，保持任务顺序和原异常。 */
final class InitialTaskSubmissions {
    private InitialTaskSubmissions() {}

    /** 先按优先顺序投递整轮工作，再由收集器等待。并行数由已有开局线程池控制。 */
    static <F extends Future<?>> List<F> submit(int count, IntFunction<F> submit) {
        var futures = new ArrayList<F>(count);
        try {
            for (int index = 0; index < count; index++) {
                futures.add(submit.apply(index));
            }
        } catch (RuntimeException | Error failure) {
            for (F future : futures) if (!future.isDone()) future.cancel(true);
            throw failure;
        }
        return futures;
    }
}
