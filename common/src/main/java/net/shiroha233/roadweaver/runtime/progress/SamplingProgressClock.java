/* 文件职责：记录本轮预热时钟、采样速率空窗及冻结后的终态耗时。 */
package net.shiroha233.roadweaver.runtime.progress;

import java.util.function.LongSupplier;

/** 管理一轮预热的计时与短窗吞吐率，停止采样后由读取端结算空窗，终态冻结耗时。 */
final class SamplingProgressClock {
    private final LongSupplier clock;
    private boolean started;
    private boolean finished;
    private long startedAt;
    private long endedAt;
    private long rateAt;
    private long rateCount;
    private double rate;

    SamplingProgressClock(LongSupplier clock) { this.clock = clock; }

    synchronized void reset() {
        started = true;
        finished = false;
        startedAt = clock.getAsLong();
        endedAt = 0L;
        resetRate(0L);
    }

    synchronized void resetRate(long completed) {
        rateAt = clock.getAsLong();
        rateCount = completed;
        rate = 0.0;
    }

    synchronized void sampled(long completed) {
        if (!finished) updateRate(completed, clock.getAsLong());
    }

    synchronized void finish() {
        if (finished) return;
        endedAt = clock.getAsLong();
        finished = true;
        rate = 0.0;
    }

    synchronized Reading read(long completed) {
        long now = clock.getAsLong();
        if (!finished) updateRate(completed, now);
        long elapsed = started ? Math.max(0L, (finished ? endedAt : now) - startedAt) : 0L;
        return new Reading(startedAt, elapsed, finished ? 0.0 : rate);
    }

    private void updateRate(long completed, long now) {
        long elapsed = now - rateAt;
        if (elapsed < 500L) return;
        rate = Math.max(0L, completed - rateCount) * 1000.0 / elapsed;
        rateAt = now;
        rateCount = completed;
    }

    record Reading(long startedAt, long elapsedMillis, double samplesPerSecond) { }
}
