/* 文件职责：在主线程长时间停留于同一刻时采集一次现场栈，区分主线程停顿与后台施工墙钟。 */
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
                if (!due(start, now, lastSample)) continue;
                var stack = serverThread.getStackTrace();
                // 采样期间已跨刻，不能将下一刻的栈归到前一次停顿。
                if (started != start) continue;
                lastSample = start;
                LoggerFactory.getLogger("roadweaver").warn(
                        "【服务端长刻采样】 [ROAD-TICK-SAMPLE] elapsedMs={} thread={} stack={}",
                        TimeUnit.NANOSECONDS.toMillis(now - start), serverThread.getName(),
                        Arrays.toString(Arrays.copyOf(stack, Math.min(24, stack.length))));
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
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
