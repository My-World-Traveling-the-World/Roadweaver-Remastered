package net.shiroha233.roadweaver.runtime.progress;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 使用受控时钟验证停止采样、终态冻结和下一轮重置，无需等待真实时间。 */
final class SamplingProgressClockTest {
    @Test void idleSnapshotsClearThePreviousSamplingRate() {
        var now = new AtomicLong(1000);
        var clock = new SamplingProgressClock(now::get);
        clock.reset();
        now.set(2000);
        clock.sampled(100);
        assertEquals(100.0, clock.read(100).samplesPerSecond());
        now.set(3000);
        assertEquals(0.0, clock.read(100).samplesPerSecond());
        assertEquals(2000, clock.read(100).elapsedMillis());
    }

    @Test void finishingFreezesTimeAndPreventsLateSamplesFromRevivingTheRate() {
        var now = new AtomicLong(1000);
        var clock = new SamplingProgressClock(now::get);
        clock.reset();
        now.set(2500);
        clock.finish();
        now.set(60000);
        clock.sampled(999);
        clock.finish();
        assertEquals(1500, clock.read(999).elapsedMillis());
        assertEquals(0.0, clock.read(999).samplesPerSecond());
    }

    @Test void resettingForANewWorldRemovesThePreviousEndAndRate() {
        var now = new AtomicLong(1000);
        var clock = new SamplingProgressClock(now::get);
        clock.reset();
        now.set(2000);
        clock.finish();
        now.set(5000);
        clock.reset();
        now.set(6000);
        clock.sampled(200);
        var next = clock.read(200);
        assertEquals(5000, next.startedAt());
        assertEquals(1000, next.elapsedMillis());
        assertEquals(200.0, next.samplesPerSecond());
    }

    @Test void aCacheOnlyBatchDoesNotInheritThePreviousRate() {
        var now = new AtomicLong(1000);
        var clock = new SamplingProgressClock(now::get);
        clock.reset();
        now.set(2000);
        clock.sampled(500);
        assertEquals(500.0, clock.read(500).samplesPerSecond());
        clock.resetRate(500);
        assertEquals(0.0, clock.read(500).samplesPerSecond());
    }
}
