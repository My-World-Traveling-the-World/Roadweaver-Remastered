/* 文件职责：只对周期性自适应容量请求去抖，显式阶段切换由管理器立即应用。 */
package net.shiroha233.roadweaver.runtime;

import java.util.concurrent.TimeUnit;

/** 由ThreadPoolManager持锁访问，分别记录一个工作池的稳定目标。 */
final class WorkerCapacityController {
    private static final long SETTLE_NANOS = TimeUnit.SECONDS.toNanos(3);
    private int pending = -1;
    private long since;

    boolean settled(int current, int target, long now) {
        if (current == target) {
            reset();
            return false;
        }
        if (pending != target) {
            pending = target;
            since = now;
            return false;
        }
        return now - since >= SETTLE_NANOS;
    }

    void reset() {
        pending = -1;
        since = 0;
    }
}
