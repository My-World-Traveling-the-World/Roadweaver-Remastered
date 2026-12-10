/* 文件职责：串行化粗采 OpenCL 会话及维护操作，保留等待取消。 */
package net.shiroha233.roadweaver.pathfinding.sampling.opencl;


import java.util.concurrent.locks.Condition;
import java.util.concurrent.CancellationException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 单设备提交闸门。
 */
final class OpenCLSubmissionGate {
    private final ReentrantLock lock = new ReentrantLock(true);
    private final Condition available = lock.newCondition();
    private boolean running;
    private int waitingSubmissions;
    private boolean closed;

    <T> T submit(OpenCLSubmissionPriority priority, Supplier<T> operation) {
        acquire(priority);
        try {
            return operation.get();
        } finally {
            release();
        }
    }

    void close() {
        lock.lock();
        try {
            closed = true;
            available.signalAll();
        } finally {
            lock.unlock();
        }
    }

    int waitingSubmissions() {
        lock.lock();
        try {
            return waitingSubmissions;
        } finally {
            lock.unlock();
        }
    }

    private void acquire(OpenCLSubmissionPriority priority) {
        boolean maintenance = priority == OpenCLSubmissionPriority.MAINTENANCE;
        if (!maintenance && Thread.currentThread().isInterrupted()) {
            throw new CancellationException("提交OpenCL任务前已被中断");
        }
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("OpenCL submission gate is closed");
            }
            waitingSubmissions++;
            while (running) {
                try {
                    if (maintenance) available.awaitUninterruptibly();
                    else available.await();
                } catch (InterruptedException interrupted) {
                    waitingSubmissions--;
                    available.signalAll();
                    Thread.currentThread().interrupt();
                    var cancelled = new CancellationException("等待OpenCL设备时被中断");
                    cancelled.initCause(interrupted);
                    throw cancelled;
                }
                if (closed) {
                    waitingSubmissions--;
                    throw new IllegalStateException("OpenCL submission gate is closed");
                }
            }
            waitingSubmissions--;
            running = true;
        } finally {
            lock.unlock();
        }
    }

    private void release() {
        lock.lock();
        try {
            running = false;
            available.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
