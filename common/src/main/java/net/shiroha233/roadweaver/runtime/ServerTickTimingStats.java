/* 文件职责：按服务端实例汇总完整 Tick 调用耗时，保留异常 Tick 与停服尾窗。 */
package net.shiroha233.roadweaver.runtime;

import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 每个服务端独享诊断窗口，计时包住 tickServer 调用及其同步回调。 */
public final class ServerTickTimingStats {
    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver");
    private static final int WINDOW_TICKS = 200;
    private static final String PROPERTY = "roadweaver.serverTickTimings";

    record Distribution(long p50, long p95, long p99, long maximum, int over50ms) {}

    record Summary(long windowTicks, long windowTotalNanos, Distribution distribution, long windowFailedTicks,
                   long totalTicks, long totalNanos, long maximumNanos, long totalFailedTicks) {
        long windowMaxNanos() { return distribution.maximum(); }
    }

    private final LongSupplier nanoTime;
    private final Consumer<Summary> sink;
    private final long[] samples = new long[WINDOW_TICKS];
    private int windowTicks, over50ms;
    private long windowTotalNanos, windowFailedTicks;
    private long totalTicks, totalNanos, maximumNanos, totalFailedTicks;

    /** 默认关闭，不为未启用诊断的服务端创建逐 Tick 计时状态。 */
    public static ServerTickTimingStats createIfEnabled() {
        return "on".equalsIgnoreCase(System.getProperty(PROPERTY))
                ? new ServerTickTimingStats(System::nanoTime, ServerTickTimingStats::logSummary) : null;
    }

    ServerTickTimingStats(LongSupplier nanoTime, Consumer<Summary> sink) {
        this.nanoTime = nanoTime;
        this.sink = sink;
    }

    public void measureTick(Runnable tick) {
        long started = nanoTime.getAsLong();
        boolean completed = false;
        try {
            tick.run();
            completed = true;
        } finally {
            try {
                record(Math.max(0L, nanoTime.getAsLong() - started), !completed);
            } catch (Throwable diagnosticFailure) {
                // 诊断输出失败不能改写原 Tick 的结果，尤其不能遮住原来的崩溃见证。
            }
        }
    }

    public void flush() {
        if (windowTicks == 0) return;
        try {
            Arrays.sort(samples, 0, windowTicks);
            var distribution = new Distribution(percentile(50), percentile(95), percentile(99),
                    samples[windowTicks - 1], over50ms);
            sink.accept(new Summary(windowTicks, windowTotalNanos, distribution, windowFailedTicks,
                    totalTicks, totalNanos, maximumNanos, totalFailedTicks));
        } catch (Throwable diagnosticFailure) {
            // 停服补尾窗也只是诊断，日志实现异常不能打断正常停服。
        } finally {
            windowTicks = over50ms = 0;
            windowTotalNanos = windowFailedTicks = 0L;
        }
    }

    /** 每窗独立取向上取整的秩，停服尾窗只统计已写入的样本。 */
    private long percentile(int percent) {
        return samples[Math.ceilDiv(windowTicks * percent, 100) - 1];
    }

    private void record(long elapsed, boolean failed) {
        samples[windowTicks++] = elapsed;
        if (elapsed > 50_000_000L) over50ms++;
        windowTotalNanos += elapsed;
        totalTicks++;
        totalNanos += elapsed;
        maximumNanos = Math.max(maximumNanos, elapsed);
        if (failed) {
            windowFailedTicks++;
            totalFailedTicks++;
        }
        if (windowTicks >= WINDOW_TICKS) flush();
    }

    private static void logSummary(Summary summary) {
        var window = summary.distribution();
        LOGGER.info("【完整服务端 Tick 调用耗时，含原版及全部 Fabric 同步回调】 [ROAD-SERVER-TICK] windowTicks={} windowTotalMs={} windowMaxMs={} windowFailedTicks={} totalTicks={} totalMs={} maxMs={} totalFailedTicks={} "
                        + "windowP50Ms={} windowP95Ms={} windowP99Ms={} windowOver50ms={}",
                summary.windowTicks(), summary.windowTotalNanos() / 1_000_000.0,
                summary.windowMaxNanos() / 1_000_000.0, summary.windowFailedTicks(), summary.totalTicks(),
                summary.totalNanos() / 1_000_000.0, summary.maximumNanos() / 1_000_000.0, summary.totalFailedTicks(),
                window.p50() / 1_000_000.0, window.p95() / 1_000_000.0, window.p99() / 1_000_000.0, window.over50ms());
    }
}
