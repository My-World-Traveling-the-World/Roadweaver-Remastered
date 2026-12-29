/* 文件职责：持久化「哪些路指纹已在哪些整区块施工完成」，避免重复铺装。 */
package net.shiroha233.roadweaver.persistence;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.util.FileStorageIO;
import net.shiroha233.roadweaver.util.RoadFlowDiagnostics;
import net.shiroha233.roadweaver.persistence.files.FileStoragePathResolver;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 施工台账记录区块内已施工道路版本，规划READY与台账完成是不同状态。 */
public final class RoadConstructionLedger {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int SCHEMA = 3;
    private static final Consumer<FlushTiming> FLUSH_TIMING =
            RoadFlowDiagnostics.enabled() || "on".equalsIgnoreCase(System.getProperty("roadweaver.constructionLedgerTimings", "off"))
                    ? timing -> LOGGER.info("【施工完工台账收集、排序、编码和写盘耗时】 " + "[CONSTRUCTION-LEDGER-TIMING] entries={} bytes={} written={} gatherUs={} sortUs={} serializeUs={} writeUs={}",
                            timing.entries, timing.bytes, timing.written, timing.gatherNanos / 1000,
                            timing.sortNanos / 1000, timing.serializeNanos / 1000, timing.writeNanos / 1000)
                    : null;
    private static final String FILE_NAME = "constructed-chunks-v3.txt";
    private static final String GAPS_FILE_NAME = "abandoned-chunks-v3.txt";
    // 文件被占用时不能让每一站都重读；暂停施工，最多每五秒完整重试一次。
    private static final long READ_RETRY_NANOS = 5_000_000_000L;
    private static final Map<ServerLevel, WorldState> STATES = new ConcurrentHashMap<>();
    private RoadConstructionLedger() {
    }

    public static void preload(ServerLevel level) {
        if (isOverworld(level)) state(level);
    }

    /** 未知完工状态禁止施工，不能仅禁止落盘而让恢复队列重铺旧路。 */
    public static boolean isAvailable(ServerLevel level) {
        return isOverworld(level) && state(level).isAvailable(System.nanoTime());
    }

    public static boolean isComplete(ServerLevel level, ChunkPos chunkPos, long roadFingerprint) {
        if (!isOverworld(level) || chunkPos == null) return false;
        return state(level).completed().isComplete(chunkPos, roadFingerprint);
    }

    /** 玩家踩踏查询只查已载入的完工记录，避免在空白区块读取或编译道路计划。 */
    public static boolean hasCompletedRoad(ServerLevel level, ChunkPos chunk) {
        var world = STATES.get(level);
        if (world == null) return false;
        var state = world.completed();
        return !state.readFailure && state.completed.containsKey(chunk.toLong());
    }

    /** 施工调度只需要知道该版本是否还可重试，完工统计仍只看实建记录。 */
    public static boolean isSettled(ServerLevel level, ChunkPos chunkPos, long roadFingerprint) {
        return isOverworld(level) && chunkPos != null
                && state(level).isSettled(chunkPos, roadFingerprint);
    }

    public static void markComplete(ServerLevel level, ChunkPos chunkPos, long roadFingerprint) {
        if (!RoadLifecycle.allowsWrites() || !isOverworld(level) || chunkPos == null) return;
        state(level).completed().markComplete(chunkPos, roadFingerprint);
    }

    public static void markAbandoned(ServerLevel level, ChunkPos chunkPos, long roadFingerprint) {
        if (!RoadLifecycle.allowsWrites() || !isOverworld(level) || chunkPos == null) return;
        state(level).abandoned().markComplete(chunkPos, roadFingerprint);
    }

    /** 路线索引发布新版前先撤销旧施工结论，否则同一道路身份会掩盖新版施工。 */
    public static boolean revokeForReplacement(ServerLevel level, Map<Long, Set<Long>> roadIdsByChunk,
                                               Set<Long> reopenedChunks) {
        return RoadLifecycle.allowsWrites() && isOverworld(level)
                && state(level).revokeForReplacement(roadIdsByChunk, reopenedChunks);
    }

    public static void flush(ServerLevel level) {
        if (!isOverworld(level)) return;
        WorldState state = STATES.get(level);
        if (state != null) state.flush();
    }

    /** 刻末合并后台追加请求，任一台账仍脏就保留重试请求。 */
    public static boolean flushBackfill(ServerLevel level) {
        if (!isOverworld(level)) return true;
        WorldState state = STATES.get(level);
        return state == null || state.requestBackfill(ThreadPoolManager.roleExecutor(ThreadPoolManager.TaskRole.IDLE));
    }

    // 保持路径按需解析：干净台账直接返回，写盘失败仍保留待写标记。
    static void flush(State state, Supplier<Path> path) {
        flush(state, path, FLUSH_TIMING);
    }

    // 分别统计收集、排序、编码与实际写盘开销。
    static void flush(State state, Supplier<Path> path, Consumer<FlushTiming> timing) {
        flush(state, path, timing, false);
    }

    private static void flush(State state, Supplier<Path> path, Consumer<FlushTiming> timing, boolean backfill) {
        // 只序列化同一文件的写入。查询与记账不取得此锁，也不等待磁盘。
        state.writing.lock();
        try {
            WriteBatch batch;
            long started = timing == null ? 0L : System.nanoTime();
            synchronized (state) {
                if (state.readFailure || (!state.dirty.get() && (backfill || !state.hasBatches))) return;
                batch = snapshot(state, backfill);
            }
            writeBatch(state, path, timing, batch, started);
        } finally {
            state.writing.unlock();
        }
    }

    private static WriteBatch snapshot(State state, boolean backfill) {
        boolean append = backfill && state.appendOffset >= 0;
        return new WriteBatch(append ? new ArrayList<>(state.pending) : gatherAdditions(state),
                state.ordered, state.pending.size(), append ? state.appendOffset : -1);
    }

    private static void writeBatch(State state, Supplier<Path> path, Consumer<FlushTiming> timing,
                                   WriteBatch batch, long started) {
        long gathered = timing == null ? 0L : System.nanoTime();
        List<Entry> additions = batch.additions();
        additions.sort(ENTRY_ORDER);
        boolean append = batch.appendOffset() >= 0;
        List<Entry> entries = append ? additions : merge(batch.previous(), additions);
        long sorted = timing == null ? 0L : System.nanoTime();

        String contents = encode(entries, append);
        int count = entries.size();
        Path target = path.get();
        long writing = timing == null ? 0L : System.nanoTime();
        IOException writeFailure = null;
        try {
            if (append) {
                RoadConstructionLedgerBatches.append(target, batch.appendOffset(), contents);
            } else {
                FileStorageIO.writeStringAtomic(target, contents);
            }
            synchronized (state) {
                state.ordered = append ? null : entries;
                state.appendOffset = (append ? batch.appendOffset() : 0) + contents.length();
                state.hasBatches = append;
                state.acceptPending(batch.pendingCount());
            }
        } catch (IOException failure) {
            // 追加可能仅写出半批。下次按内存全集原子替换，避免在残尾后继续追加。
            synchronized (state) {
                state.appendOffset = -1;
                state.dirty.set(true);
            }
            writeFailure = failure;
        }
        long finished = timing == null ? 0L : System.nanoTime();
        if (writeFailure != null) {
            LOGGER.warn("【施工完工台账写盘失败，保留待重试状态】 " + "RoadWeaver could not persist constructed chunk ledger {}.", target, writeFailure);
        }
        if (timing != null) {
            // 增量时只统计本批写出的条目和字节。编码内容均为 ASCII。
            timing.accept(new FlushTiming(count, contents.length(), writeFailure == null,
                    gathered - started, sorted - gathered, writing - sorted, finished - writing));
        }
    }

    // 撤销沿用常规写盘的完整快照，把尚未刷盘的其他施工项一并保留下来。
    private static List<Entry> gatherAdditions(State state) {
        if (state.ordered != null) return new ArrayList<>(state.pending);
        List<Entry> additions = new ArrayList<>();
        for (Map.Entry<Long, Set<Long>> chunk : state.completed.entrySet()) {
            for (long fingerprint : chunk.getValue()) additions.add(new Entry(chunk.getKey(), fingerprint));
        }
        return additions;
    }

    // 完工与拒建的两份 v3 台账共用原有顺序和格式。
    private static String encode(List<Entry> entries, boolean append) {
        StringBuilder output = new StringBuilder();
        if (!append) output.append("# RoadWeaver constructed road chunks\nschema=").append(SCHEMA).append('\n');
        for (Entry entry : entries) {
            output.append("entry=")
                    .append(ChunkPos.getX(entry.chunkKey())).append(',')
                    .append(ChunkPos.getZ(entry.chunkKey())).append(',')
                    .append(entry.roadFingerprint()).append('\n');
        }
        return append ? RoadConstructionLedgerBatches.frame(output.toString()) : output.toString();
    }

    static boolean revoke(State state, Supplier<Path> path, Map<Long, Set<Long>> roadIdsByChunk,
                          Set<Long> reopenedChunks) {
        state.writing.lock();
        try {
            List<Entry> removed = new ArrayList<>();
            WriteBatch batch;
            synchronized (state) {
                if (state.readFailure) return false;
                roadIdsByChunk.forEach((chunk, requested) -> {
                    Set<Long> existing = state.completed.get(chunk);
                    if (existing != null) {
                        for (long fingerprint : requested) {
                            if (existing.contains(fingerprint)) removed.add(new Entry(chunk, fingerprint));
                        }
                    }
                });
                // 先查受影响的区块，没命中时不用遍历和写入整份台账。
                if (removed.isEmpty()) return true;
                batch = snapshot(state, false);
            }
            batch.additions().sort(ENTRY_ORDER);
            List<Entry> retained = new ArrayList<>(merge(batch.previous(), batch.additions()));
            retained.removeIf(entry -> {
                Set<Long> requested = roadIdsByChunk.get(entry.chunkKey());
                return requested != null && requested.contains(entry.roadFingerprint());
            });
            Path target = path.get();
            String contents = encode(retained, false);
            try {
                FileStorageIO.writeStringAtomic(target, contents);
            } catch (IOException | SecurityException failure) {
                LOGGER.warn("【撤销施工台账失败，拒绝替换道路版本】 {}", target, failure);
                return false;
            }
            synchronized (state) {
                // 持久化成功才撤销旧结论，并保留写盘期间追加的其他完工项。
                state.ordered = retained;
                state.appendOffset = contents.length();
                state.hasBatches = false;
                state.acceptPending(batch.pendingCount());
                for (Entry entry : removed) {
                    Set<Long> existing = state.completed.get(entry.chunkKey());
                    existing.remove(entry.roadFingerprint());
                    if (existing.isEmpty()) state.completed.remove(entry.chunkKey());
                    reopenedChunks.add(entry.chunkKey());
                }
            }
            return true;
        } finally {
            state.writing.unlock();
        }
    }

    private static final Comparator<Entry> ENTRY_ORDER = Comparator.comparingLong(Entry::chunkKey)
            .thenComparingLong(Entry::roadFingerprint);

    /** 已提交部分有序且去重，新增部分来自Set.add成功，无须重新比较全部旧项。 */
    private static List<Entry> merge(List<Entry> previous, List<Entry> added) {
        if (previous == null || previous.isEmpty()) return added;
        var merged = new ArrayList<Entry>(previous.size() + added.size());
        int old = 0, next = 0;
        while (old < previous.size() && next < added.size()) {
            if (ENTRY_ORDER.compare(previous.get(old), added.get(next)) < 0) merged.add(previous.get(old++));
            else merged.add(added.get(next++));
        }
        merged.addAll(previous.subList(old, previous.size()));
        merged.addAll(added.subList(next, added.size()));
        return merged;
    }

    record FlushTiming(int entries, int bytes, boolean written, long gatherNanos,
                       long sortNanos, long serializeNanos, long writeNanos) {
    }

    public static void close(ServerLevel level) {
        if (level == null) return;
        WorldState state = STATES.remove(level);
        if (state != null) state.close();
    }

    public static void clearAll() {
        STATES.values().forEach(WorldState::close);
        STATES.clear();
    }

    private static WorldState state(ServerLevel level) {
        return STATES.computeIfAbsent(level, world -> openWorld(
                FileStoragePathResolver.categoryRoot(world, "construction-ledger")));
    }

    static WorldState openWorld(Path directory) {
        return new WorldState(directory, load(directory.resolve(FILE_NAME)), load(directory.resolve(GAPS_FILE_NAME)));
    }

    /** 两份记录沿用同一 schema，现有完工文件的路径和条目语义不变。 */
    static final class WorldState {
        private final Path directory;
        private final State completed;
        private final State abandoned;
        private final AtomicBoolean backfillScheduled = new AtomicBoolean();
        private volatile boolean closed;

        WorldState(Path directory, State completed, State abandoned) {
            this.directory = directory;
            this.completed = completed;
            this.abandoned = abandoned;
        }

        State completed() { return completed; }
        State abandoned() { return abandoned; }

        boolean isAvailable(long now) {
            return ensureAvailable(completed, () -> directory.resolve(FILE_NAME), now)
                    && ensureAvailable(abandoned, () -> directory.resolve(GAPS_FILE_NAME), now);
        }

        boolean isSettled(ChunkPos chunk, long fingerprint) {
            return completed.isComplete(chunk, fingerprint) || abandoned.isComplete(chunk, fingerprint);
        }

        boolean revokeForReplacement(Map<Long, Set<Long>> roadIdsByChunk, Set<Long> reopenedChunks) {
            // 先确认两份台账都能读，避免已知故障时改写另一份。部分写成功后只会让旧路补建。
            return isAvailable(System.nanoTime())
                    && revoke(completed, () -> directory.resolve(FILE_NAME), roadIdsByChunk, reopenedChunks)
                    && revoke(abandoned, () -> directory.resolve(GAPS_FILE_NAME), roadIdsByChunk, reopenedChunks);
        }

        boolean requestBackfill(Executor executor) {
            if (closed || clean()) return true;
            if (backfillScheduled.compareAndSet(false, true)) {
                try {
                    executor.execute(new FutureTask<Void>(() -> {
                        if (!closed) flushBackfill();
                        return null;
                    }) {
                        @Override protected void done() {
                            backfillScheduled.set(false);
                        }
                    });
                } catch (RuntimeException failure) {
                    backfillScheduled.set(false);
                    net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(failure);
                    LOGGER.warn("【施工台账后台提交未接收，保留刻末重试】", failure);
                }
            }
            return clean();
        }

        boolean flushBackfill() {
            return flush(true);
        }

        boolean flush() {
            return flush(false);
        }

        private boolean flush(boolean backfill) {
            RoadConstructionLedger.flush(completed, () -> directory.resolve(FILE_NAME), FLUSH_TIMING, backfill);
            RoadConstructionLedger.flush(abandoned, () -> directory.resolve(GAPS_FILE_NAME), FLUSH_TIMING, backfill);
            return clean();
        }

        private boolean clean() {
            return !completed.dirty.get() && !abandoned.dirty.get();
        }

        void close() {
            // 队列中的旧请求随后只会退出，正在写入的请求由文件写锁排空后保存为完整快照。
            closed = true;
            flush();
        }
    }

    static State load(Path path) {
        State state = new State();
        String contents;
        long size;
        try {
            // notExists 为 false 还可能是权限未知，必须真实读取后才能决定是否降级。
            if (Files.notExists(path)) return state;
            size = Files.size(path);
            contents = Files.readString(path, StandardCharsets.UTF_8);
        } catch (java.nio.charset.CharacterCodingException malformed) {
            return corruptState(path);
        } catch (IOException failure) {
            state.readFailure = true;
            state.lastRetryAtNanos = System.nanoTime();
            LOGGER.warn("【施工台账暂时无法读取，等待重试】 {}", path, failure);
            return state;
        }
        try {
            int schema = 0;
            List<Entry> entries = new ArrayList<>();
            int end = RoadConstructionLedgerBatches.committedEnd(contents);
            var lines = contents.substring(0, end).lines().iterator();
            while (lines.hasNext()) {
                String line = lines.next();
                String value = line.trim();
                if (value.isEmpty() || value.startsWith("#")) continue;
                if (value.startsWith("schema=")) {
                    schema = Integer.parseInt(value.substring("schema=".length()).trim());
                } else if (value.startsWith("entry=")) {
                    String[] parts = value.substring("entry=".length()).split(",", 3);
                    if (parts.length != 3) throw new IllegalArgumentException("施工台账条目不完整");
                    int chunkX = Integer.parseInt(parts[0].trim());
                    int chunkZ = Integer.parseInt(parts[1].trim());
                    long roadFingerprint = Long.parseLong(parts[2].trim());
                    entries.add(new Entry(ChunkPos.asLong(chunkX, chunkZ), roadFingerprint));
                }
            }
            if (schema == 0) throw new IllegalArgumentException("施工台账缺少 schema");
            if (schema != SCHEMA) {
                LOGGER.info("【施工完工台账版本过旧，未加载旧格式内容】 " + "RoadWeaver ignored stale constructed chunk ledger schema={}.", schema);
                return state;
            }
            for (Entry entry : entries) {
                state.completed.computeIfAbsent(
                        entry.chunkKey(), ignored -> ConcurrentHashMap.newKeySet())
                        .add(entry.roadFingerprint());
            }
            state.hasBatches = RoadConstructionLedgerBatches.hasBatches(contents);
            // 没有末尾换行的旧文件或截断的批次头，下次先完整写出，避免新行补全残留标记。
            if (end == contents.length() && contents.endsWith("\n")) state.appendOffset = size;
        } catch (RuntimeException failure) {
            return corruptState(path);
        }
        return state;
    }

    private static State corruptState(Path path) {
        net.shiroha233.roadweaver.util.FileStorageIO.quarantineCorrupt(
                path, LOGGER, "施工台账内容损坏，已隔离并重新记录施工结果");
        State state = new State();
        state.readFailure = !Files.notExists(path);
        state.lastRetryAtNanos = System.nanoTime();
        return state;
    }

    static boolean ensureAvailable(State state, Supplier<Path> path, long now) {
        if (!state.readFailure) return true;
        // 同一文件只允许一次重读。其他施工让出当前轮次，关闭世界仍由文件锁排空读写。
        if (!state.writing.tryLock()) return false;
        try {
            if (!state.readFailure) return true;
            if (now - state.lastRetryAtNanos < READ_RETRY_NANOS) return false;
            state.lastRetryAtNanos = now;
            State reloaded = load(path.get());
            if (reloaded.readFailure) return false;
            // 降级期间不接受新的完工项，成功快照可以一次替换而不合并未知旧内容。
            state.completed.clear();
            state.completed.putAll(reloaded.completed);
            state.ordered = null;
            state.pending.clear();
            state.appendOffset = reloaded.appendOffset;
            state.hasBatches = reloaded.hasBatches;
            state.readFailure = false;
            LOGGER.info("【施工完工台账完整重读成功，恢复施工和写盘】 chunks={}", state.completed.size());
            return true;
        } finally {
            state.writing.unlock();
        }
    }

    private static boolean isOverworld(ServerLevel level) {
        return level != null && Level.OVERWORLD.equals(level.dimension());
    }

    private record Entry(long chunkKey, long roadFingerprint) {
    }

    /** 捕获后只由写线程排序；pendingCount只确认本次已写前缀，后续记账继续留待提交。 */
    private record WriteBatch(List<Entry> additions, List<Entry> previous, int pendingCount, long appendOffset) {}

    static final class State {
        private final ReentrantLock writing = new ReentrantLock();
        private final ConcurrentHashMap<Long, Set<Long>> completed = new ConcurrentHashMap<>();
        private final AtomicBoolean dirty = new AtomicBoolean();
        private volatile boolean readFailure;
        private long lastRetryAtNanos;
        // 仅完整快照持有排序表。追加后丢弃旧顺序，下一次显式保存再从内存全集排序。
        private List<Entry> ordered;
        private final List<Entry> pending = new ArrayList<>();
        // 只有读到完整 v3 文件或成功写出快照后，刻末才可以从已知字节边界追加。
        private long appendOffset = -1;
        private boolean hasBatches;

        private void acceptPending(int count) {
            pending.subList(0, count).clear();
            dirty.set(!pending.isEmpty());
        }

        boolean isComplete(ChunkPos chunkPos, long roadFingerprint) {
            // 禁止把未知悄悄降成 false，遗漏入口守卫时也应有明确失败而非错误重铺。
            if (readFailure) throw new IllegalStateException("施工完工台账未完整读取");
            Set<Long> roads = completed.get(chunkPos.toLong());
            return roads != null && roads.contains(roadFingerprint);
        }

        synchronized void markComplete(ChunkPos chunkPos, long roadFingerprint) {
            if (readFailure) throw new IllegalStateException("施工完工台账未完整读取，禁止记账");
            Set<Long> roads = completed.computeIfAbsent(
                    chunkPos.toLong(), ignored -> ConcurrentHashMap.newKeySet());
            // 重复完成不能触发重复写盘；只有新增条目才改变磁盘快照。
            if (roads.add(roadFingerprint)) {
                pending.add(new Entry(chunkPos.toLong(), roadFingerprint));
                dirty.set(true);
            }
        }
    }
}
