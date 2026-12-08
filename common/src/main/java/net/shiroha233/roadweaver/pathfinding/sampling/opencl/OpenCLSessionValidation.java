/* 文件职责：协调粗采样首次会话校验，失败后释放等待者并允许重试。 */
package net.shiroha233.roadweaver.pathfinding.sampling.opencl;

import java.util.concurrent.CancellationException;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** 同一会话只采纳一次成功校验，显式全量校验模式逐次执行。 */
final class OpenCLSessionValidation {
    private boolean running;
    private boolean validated;

    <T> T sample(boolean validateEveryRequest, Supplier<T> sampling, UnaryOperator<T> validation) {
        if (validateEveryRequest) return validation.apply(sampling.get());
        boolean owner = begin();
        boolean completed = false;
        try {
            T result = sampling.get();
            if (owner) result = validation.apply(result);
            completed = true;
            return result;
        } finally {
            if (owner) finish(completed);
        }
    }

    private synchronized boolean begin() {
        while (running) {
            try {
                wait();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                var cancelled = new CancellationException("等待粗采样会话校验时被中断");
                cancelled.initCause(interrupted);
                throw cancelled;
            }
        }
        if (validated) return false;
        running = true;
        return true;
    }

    private synchronized void finish(boolean completed) {
        validated = completed;
        running = false;
        notifyAll();
    }
}
