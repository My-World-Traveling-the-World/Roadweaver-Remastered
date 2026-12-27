/* 文件职责：汇总单批粗采瓦片的请求、等待与采样耗时。 */
package net.shiroha233.roadweaver.pathfinding.terrain.region;

import java.util.concurrent.atomic.AtomicLongArray;

/** 同一片区域的并行任务共享一份计数。等待者只记自己的等待，采样工作归实际加载者。 */
final class TileLoadTiming {
    enum Metric {
        MEMORY_HITS, DISK_HITS, SAMPLED, IN_FLIGHT_WAITS, IN_FLIGHT_TIMEOUTS, IN_FLIGHT_TAKEOVERS,
        DUPLICATE_LOADS, DISK_LOAD_NANOS, SAMPLE_NANOS, SAVE_NANOS,
        TILES, HEIGHT_BATCH_NANOS, BIOME_NANOS, NEAR_WATER_NANOS
    }

    private static final int SIZE = Metric.values().length;
    static final TileLoadTiming TOTAL = new TileLoadTiming();
    private final AtomicLongArray counts = new AtomicLongArray(SIZE);

    void increment(Metric metric) {
        add(metric, 1);
    }

    void add(Metric metric, long value) {
        counts.addAndGet(metric.ordinal(), value);
        if (this != TOTAL) TOTAL.counts.addAndGet(metric.ordinal(), value);
    }

    private long get(Metric metric) {
        return counts.get(metric.ordinal());
    }

    CoarseTerrainTileCache.TimingSnapshot cacheSnapshot() {
        return new CoarseTerrainTileCache.TimingSnapshot(
                get(Metric.MEMORY_HITS), get(Metric.DISK_HITS), get(Metric.SAMPLED),
                get(Metric.IN_FLIGHT_WAITS), get(Metric.IN_FLIGHT_TIMEOUTS), get(Metric.IN_FLIGHT_TAKEOVERS),
                get(Metric.DUPLICATE_LOADS), get(Metric.DISK_LOAD_NANOS), get(Metric.SAMPLE_NANOS), get(Metric.SAVE_NANOS));
    }

    CoarseTerrainTileSampler.TimingSnapshot samplerSnapshot() {
        return new CoarseTerrainTileSampler.TimingSnapshot(get(Metric.TILES), get(Metric.HEIGHT_BATCH_NANOS),
                get(Metric.BIOME_NANOS), get(Metric.NEAR_WATER_NANOS));
    }
}
