/* 文件职责：结构避让「准备阶段」的分段计时 —— 只记时间，不参与任何判定。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.StructureSet;

/**
 * 记录一次快照准备的阶段耗时与参与线程。阶段依赖顺序保证写入顺序，结构集耗时由原生解析线程并发更新。
 */
public final class PrepareTiming {
    private static final boolean TRACE_SETS = Boolean.getBoolean("roadweaver.structureStartTimings")
            || Boolean.getBoolean("roadweaver.preparedStartDiag");
    private Map<Holder<StructureSet>, SetCost> sets;
    private final long startedAt = System.nanoTime();
    private final java.util.Set<String> workerThreads =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile boolean ran;
    private volatile long serverInitNanos;
    private volatile long tileSampleNanos;
    private volatile long startKeyNanos;
    private volatile long structureOverlayNanos;
    private volatile long cacheWriteNanos;
    private volatile int routes;
    private volatile int starts;
    private volatile int resolvedBoxes;
    private volatile int columns;
    private volatile int obstacleTiles;
    private final LongAdder generationNanos = new LongAdder();
    private final LongAdder occupancyNanos = new LongAdder();
    private final LongAdder heightQueries = new LongAdder();
    private final LongAdder heightHits = new LongAdder();
    private final LongAdder columnQueries = new LongAdder();
    private final LongAdder columnHits = new LongAdder();
    private final LongAdder cellBuilds = new LongAdder();
    private final LongAdder cellHits = new LongAdder();

    void recordNativeReuse(int heightQueries, int heightHits, int columnQueries, int columnHits,
                           int cellBuilds, int cellHits) {
        this.heightQueries.add(heightQueries);
        this.heightHits.add(heightHits);
        this.columnQueries.add(columnQueries);
        this.columnHits.add(columnHits);
        this.cellBuilds.add(cellBuilds);
        this.cellHits.add(cellHits);
    }

    String terrainReads() {
        return "nativeHeightQueries=" + heightQueries.sum() + " nativeHeightHits=" + heightHits.sum()
                + " nativeColumnQueries=" + columnQueries.sum() + " nativeColumnHits=" + columnHits.sum()
                + " nativeCellBuilds=" + cellBuilds.sum() + " nativeCellHits=" + cellHits.sum();
    }

    /** 原生生成和实物占地提取属于解析窗口内部，并行累计耗时另列，不能再加进串行总和。 */
    void recordGeneration(Holder<StructureSet> set, long nanos) {
        generationNanos.add(Math.max(0L, nanos));
        if (sets != null) sets.computeIfAbsent(set, ignored -> new SetCost()).recordGeneration(nanos);
    }
    private final LongAdder excludedFossils = new LongAdder();
    void recordFossilExcluded() { excludedFossils.increment(); }

    void recordOccupancy(long nanos) { occupancyNanos.add(Math.max(0L, nanos)); }

    public boolean ran() {
        return ran;
    }

    void markRan() {
        ran = true;
    }

    void addServerInit(long nanos) {
        serverInitNanos += Math.max(0L, nanos);
    }

    void addTileSample(long nanos) {
        tileSampleNanos += Math.max(0L, nanos);
    }

    void addStartKeys(long nanos) {
        startKeyNanos += Math.max(0L, nanos);
    }

    void addStructureOverlay(long nanos) {
        structureOverlayNanos += Math.max(0L, nanos);
    }

    void addCacheWrite(long nanos) {
        cacheWriteNanos += Math.max(0L, nanos);
    }

    void setRoutes(int value) {
        routes = value;
    }

    void setStarts(int value) {
        starts = value;
    }

    void setResolvedBoxes(int value) {
        resolvedBoxes = value;
    }

    void setColumns(int value) {
        columns = value;
    }

    void setObstacleTiles(int value) {
        obstacleTiles = value;
    }

    void observeWorkerThread() {
        workerThreads.add(Thread.currentThread().getName());
    }

    static PrepareTiming forStructureSets(PrepareTiming timing, boolean startup) {
        if (!TRACE_SETS && !startup) return timing;
        var measured = timing == null ? new PrepareTiming() : timing;
        // 开局只输出最费时的五组，详细诊断开关额外输出所有结构集及运行期批次。
        measured.sets = new ConcurrentHashMap<>();
        return measured;
    }

    boolean collectsStructureSets() {
        return sets != null;
    }

    void recordNativeStart(PreparedStartKey start, long nanos, boolean failed) {
        sets.computeIfAbsent(start.structureSet(), ignored -> new SetCost()).record(start.chunkKey(), nanos, failed);
    }

    /** 原生工作量只归属首次发起解析的批次，结果和引用路线按本批去重，命中缓存也计入非空率。 */
    void reportStructureSets(String stage, SnapshotPreparation preparation,
            Map<PreparedStartKey, List<OwnedStructureBox>> resolved) {
        if (sets == null) return;
        for (var start : preparation.uniqueStarts()) {
            if (start.structureSet() == null) continue;
            SetCost cost = sets.computeIfAbsent(start.structureSet(), ignored -> new SetCost());
            cost.candidates++;
            var boxes = resolved.get(start);
            if (boxes != null && !boxes.isEmpty()) {
                cost.nonempty++;
                cost.boxes += boxes.size();
            }
        }
        for (var route : preparation.routePlans().values()) {
            var seen = new HashSet<Holder<StructureSet>>();
            for (var start : route.starts()) {
                var boxes = resolved.get(start);
                if (start.structureSet() == null) continue;
                var cost = sets.get(start.structureSet());
                cost.references++;
                if (boxes != null && !boxes.isEmpty() && seen.add(start.structureSet())) cost.routesWithBoxes++;
            }
        }
        sets.entrySet().stream().sorted(Comparator.comparingLong(entry -> -entry.getValue().workNanos))
                .limit(TRACE_SETS ? Long.MAX_VALUE : 5)
                .forEach(entry -> {
                    var holder = entry.getKey();
                    String id = holder.unwrapKey().map(key -> key.location().toString())
                            .orElseGet(() -> "direct@" + Integer.toHexString(System.identityHashCode(holder)));
                    StructureAvoidanceService.LOGGER.info("【结构集起点解析耗时与保护盒引用】 [STRUCTURE-START-TIMING] stage={} set={} {}",
                            stage, id, entry.getValue().describe());
                });
        // 扩域重试会沿用同一个阶段计时对象，结构集明细每批重新开始。
        sets.clear();
    }

    /** 原生工作时间包含失败尝试和实物盒提取，排队和真实区块回退只影响窗口耗时。 */
    static final class SetCost {
        int candidates, nonempty, boxes, routesWithBoxes, references;
        private final LongOpenHashSet nativeChunks = new LongOpenHashSet();
        private int attempts, failures, generationCalls;
        private long generationNanos;
        private long workNanos, slowestNanos, slowestChunk;

        synchronized void recordGeneration(long nanos) {
            generationCalls++;
            generationNanos += nanos;
        }

        synchronized void record(long chunk, long nanos, boolean failed) {
            nativeChunks.add(chunk);
            attempts++;
            if (failed) failures++;
            workNanos += nanos;
            if (attempts == 1 || nanos > slowestNanos) {
                slowestNanos = nanos;
                slowestChunk = chunk;
            }
        }

        String describe() {
            double percent = candidates == 0 ? 0 : nonempty * 100.0 / candidates;
            return String.format(Locale.ROOT, "candidates=%d nonempty=%d nonemptyPct=%.2f boxes=%d routesWithBoxes=%d "
                            + "nativeAttempts=%d nativeFailures=%d workMs=%.3f maxMs=%.3f slowestChunk=%s "
                            + "references=%d nativeChunks=%d generationCalls=%d generationMs=%.3f",
                    candidates, nonempty, percent, boxes, routesWithBoxes, attempts, failures,
                    workNanos / 1e6, slowestNanos / 1e6, attempts == 0 ? "none" : new ChunkPos(slowestChunk),
                    references, nativeChunks.size(), generationCalls, generationNanos / 1e6);
        }
    }

    /** 五个串行阶段的耗时之和，单位为纳秒。 */
    public long segmentNanos() {
        return serverInitNanos + tileSampleNanos + startKeyNanos
                + structureOverlayNanos + cacheWriteNanos;
    }

    /** 窗口总时长（纳秒），自本对象创建起算。 */
    public long totalNanos() {
        return Math.max(0L, System.nanoTime() - startedAt);
    }

    /**
     * 子段之和 ≤ 父段。纯函数，单测直接钉 —— 计时重复累加会立刻违反它。
     */
    public static boolean segmentsWithinTotal(long parentNanos, long... segments) {
        if (segments == null) return parentNanos >= 0L;
        long sum = 0L;
        for (long segment : segments) {
            sum += Math.max(0L, segment);
        }
        return sum <= Math.max(0L, parentNanos);
    }

    /** {@code [PLAN-SNAPSHOT-BREAKDOWN]} 一行的字段串（不含前缀）。 */
    public String describe() {
        long total = totalNanos();
        return "totalMs=" + total / 1_000_000L
                + " tileSampleMs=" + tileSampleNanos / 1_000_000L
                + " corridorSnapshotMs=0"
                + " structureOverlayMs=" + structureOverlayNanos / 1_000_000L
                + " cacheWriteMs=" + cacheWriteNanos / 1_000_000L
                + " serverInitMs=" + serverInitNanos / 1_000_000L
                + " startKeyMs=" + startKeyNanos / 1_000_000L
                + " segmentsMs=" + segmentNanos() / 1_000_000L
                + " threads=" + workerThreads.size()
                + " columns=" + columns
                + " routes=" + routes
                + " starts=" + starts
                + " resolvedBoxes=" + resolvedBoxes
                + " obstacleTiles=" + obstacleTiles
                + " excludedFossilColumns=" + excludedFossils.sum()
                + " nativeGenerationWorkMs=" + generationNanos.sum() / 1_000_000L
                + " " + terrainReads()
                + " occupancyExtractionWorkMs=" + occupancyNanos.sum() / 1_000_000L
                + " corridorNote=corridor-snapshot-not-on-this-path";
    }
}
