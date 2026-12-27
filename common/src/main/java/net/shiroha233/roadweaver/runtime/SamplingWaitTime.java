/* 文件职责：按本次终验的调用线程记录精采等待，避免并行线程的累计时间超过墙钟。 */
package net.shiroha233.roadweaver.runtime;

/** 游玩期逐块采样在调用线程执行。预热分发给其他线程的计算计入整批用时。 */
public final class SamplingWaitTime implements AutoCloseable {
    private static final ThreadLocal<SamplingWaitTime> CURRENT = new ThreadLocal<>();
    private final SamplingWaitTime previous;
    private long interaction;
    private long recovery;
    private long pressure;
    private long admission;

    public SamplingWaitTime() {
        previous = CURRENT.get();
        CURRENT.set(this);
    }

    static void recordPause(long nanos, boolean interacting, boolean cooling) {
        SamplingWaitTime sample = CURRENT.get();
        if (sample == null) return;
        if (interacting) sample.interaction += nanos;
        else if (cooling) sample.recovery += nanos;
        else sample.pressure += nanos;
    }

    static void recordAdmission(long nanos) {
        SamplingWaitTime sample = CURRENT.get();
        if (sample != null) sample.admission += nanos;
    }

    public long interactionUs() { return interaction / 1_000L; }
    public long recoveryUs() { return recovery / 1_000L; }
    public long pressureUs() { return pressure / 1_000L; }
    public long otherPermitUs() { return Math.max(0, admission - interaction - recovery - pressure) / 1_000L; }
    public long activeUs(long wallNanos) { return Math.max(0, wallNanos - admission) / 1_000L; }

    @Override
    public void close() {
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
    }
}
