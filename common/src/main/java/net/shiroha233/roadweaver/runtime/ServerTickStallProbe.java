/* 文件职责：长刻内分次采集现场栈，区分主线程停顿与后台施工墙钟。 */
package net.shiroha233.roadweaver.runtime;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;

/** 旁路线程只读服务端线程栈，随本次服务端关闭，不接触世界或区块。 */
public final class ServerTickStallProbe implements AutoCloseable {
    private static final long THRESHOLD = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long INTERVAL = TimeUnit.SECONDS.toNanos(30);
    private final Thread serverThread;
    private final Thread sampler;
    private volatile long started;
    private long lastSample;
    private int samples;

    public ServerTickStallProbe() {
        serverThread = Thread.currentThread();
        sampler = Thread.ofVirtual().name("RW-TickSample").start(this::observe);
    }

    public void beginTick() {
        started = System.nanoTime();
    }

    public void endTick() {
        started = 0;
    }

    private void observe() {
        try {
            while (serverThread.isAlive()) {
                Thread.sleep(250);
                long start = started;
                long now = System.nanoTime();
                int ordinal = sampleNumber(start, now, lastSample, samples);
                if (ordinal == 0) continue;
                var stack = serverThread.getStackTrace();
                // 采样期间已跨刻，不能将下一刻的栈归到前一次停顿。
                if (started != start) continue;
                lastSample = start;
                samples = ordinal;
                LoggerFactory.getLogger("roadweaver").warn(
                        "【服务端长刻采样】 [ROAD-TICK-SAMPLE] elapsedMs={} thread={} tickStartNs={} sample={} stack={}",
                        TimeUnit.NANOSECONDS.toMillis(now - start), serverThread.getName(), start, ordinal,
                        Arrays.toString(Arrays.copyOf(stack, Math.min(24, stack.length))));
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    /** 同一长刻在 0.5、1 和 2 秒处各看一次，跳过采样线程错过的时点，避免集中补抓。 */
    static int sampleNumber(long start, long now, long lastSample, int samples) {
        if (start == 0 || now - start < THRESHOLD) return 0;
        if (start != lastSample && !due(start, now, lastSample)) return 0;
        long elapsed = now - start;
        int ordinal = elapsed >= 4 * THRESHOLD ? 3 : elapsed >= 2 * THRESHOLD ? 2 : 1;
        return start == lastSample && ordinal <= samples ? 0 : ordinal;
    }

    static boolean due(long start, long now, long lastSample) {
        return start != 0 && now - start >= THRESHOLD
                && (lastSample == 0 || start - lastSample >= INTERVAL);
    }

    @Override public void close() {
        endTick();
        sampler.interrupt();
    }
}
