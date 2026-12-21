/* 文件职责：按连接录制精采高度、世界生成身份、规划配置和粗稿站序，供离线重放核对。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.zip.GZIPOutputStream;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprintService;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 只观察当前连接的精采门面，命中旧缓存与后端新算的列都保留。采样器由整个世界共享，
 * 所以录制会话跟随调用栈和显式提交的修坡任务。锁内仅合并已返回的值，关账后才写压缩文件。
 * 现场没有查询的地形留空，录制不会触发补采，也不会把高程外推到整片山地。
 */
public final class RoadTerrainCapture implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final ThreadLocal<RoadTerrainCapture> CURRENT = new ThreadLocal<>();
    private static final AtomicInteger OPEN = new AtomicInteger();
    static final String LEGACY_FORMAT = "roadweaver-terrain-v1";
    static final String FORMAT = "roadweaver-terrain-v2";
    // 限制单个开启诊断的任务额外保留的内存。触顶、列值冲突、未结案请求均显式标为不完整。
    static final int MAX_COLUMNS = 1 << 20;

    record Route(String fingerprint, String dimension, long seed, int seaLevel,
                 BlockPos from, BlockPos to, int width, int schemaVersion, int dataVersion,
                 String planningInputs) {}

    private final RoadTerrainCapture previous;
    private final ServerLevel level;
    private final Path directory;
    private final Route route;
    private final Long2ObjectOpenHashMap<AccurateHeightSample> columns = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet cold = new LongOpenHashSet();
    private final LongOpenHashSet chunks = new LongOpenHashSet();
    private List<List<BlockPos>> choices = List.of();
    private int outstanding;
    private String incomplete = "";
    private boolean closed;

    /** 参数为任一端点的 x,z 时两个方向都采集，on 采集全部连接。默认关闭。 */
    public static RoadTerrainCapture begin(ServerLevel level, BlockPos from, BlockPos to, int width,
            Supplier<String> planningInputs) {
        String filter = System.getProperty("roadweaver.recordTerrain", "off");
        if (matches(filter, from, to) && level != null) {
            try {
                var folder = level.getServer().getWorldPath(LevelResource.ROOT)
                        .resolve("roadweaver-diagnostics").resolve("terrain");
                var worldgen = WorldgenFingerprintService.forLevel(level);
                var metadata = new Route(worldgen.namespace(),
                        level.dimension().location().toString(), level.getSeed(), level.getSeaLevel(),
                        from.immutable(), to.immutable(), width, worldgen.schemaVersion(), worldgen.dataVersion(),
                        planningInputs.get());
                return new RoadTerrainCapture(level, folder, metadata);
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                LOGGER.warn("【道路地形录制未能启动】 from={} to={}", from, to, failure);
            }
        }
        // 父连接中递归发起的另一条路即使未命中过滤器，也要隔离它的采样。
        return current() == null ? null : new RoadTerrainCapture(null, null, null);
    }

    static boolean matches(String filter, BlockPos from, BlockPos to) {
        return "on".equalsIgnoreCase(filter) || filter.indexOf(',') > 0
                && (filter.equals(from.getX() + "," + from.getZ()) || filter.equals(to.getX() + "," + to.getZ()));
    }

    RoadTerrainCapture(ServerLevel level, Path directory, Route route) {
        this.level = level;
        this.directory = directory;
        this.route = route;
        this.previous = current();
        OPEN.incrementAndGet();
        bind(route == null ? null : this);
    }

    private static void bind(RoadTerrainCapture capture) {
        if (capture == null) CURRENT.remove();
        else CURRENT.set(capture);
    }

    private static RoadTerrainCapture current() {
        return OPEN.get() == 0 ? null : CURRENT.get();
    }

    static RoadTerrainCapture current(ServerLevel level) {
        var capture = current();
        return capture != null && capture.level == level ? capture : null;
    }

    /** 粗规划可能在开局批次完成，也可能直接命中草稿缓存，统一以交给精修的站序为准。 */
    public static void recordChoices(List<List<BlockPos>> choices) {
        var capture = current();
        if (capture != null) capture.choices = choices.stream().map(PlannedRoute::freeze).toList();
    }

    /** 任务提交后即计入未结案数，被拒绝、取消或抛错的窗口不能伪装成完整录制。 */
    public static <T> Supplier<T> propagate(Supplier<T> work) {
        var capture = current();
        if (capture == null) return work;
        synchronized (capture) {
            capture.outstanding++;
        }
        return () -> {
            var previous = current();
            bind(capture);
            try {
                T result = work.get();
                synchronized (capture) {
                    capture.outstanding--;
                }
                return result;
            } finally {
                bind(previous);
            }
        };
    }

    /** 在调用后端之前登记请求。异常退出时保留未返回的坐标，不能把缺样当成海平面。 */
    synchronized void request(Collection<BlockPos> positions) {
        if (closed) return;
        outstanding++;
        if (positions == null) return;
        for (var pos : positions) {
            if (pos != null) remember(AccurateHeightSample.key(pos.getX(), pos.getZ()), null);
        }
    }

    synchronized void received(Map<Long, AccurateHeightSample> samples) {
        if (closed) return;
        outstanding--;
        for (var entry : samples.entrySet()) remember(entry.getKey(), entry.getValue());
    }

    synchronized void cached(long key, AccurateHeightSample sample) {
        if (closed) return;
        if (sample == null && !columns.containsKey(key) && cold.size() < MAX_COLUMNS) cold.add(key);
        remember(key, sample);
    }

    synchronized void grid(AccurateHeightGrid grid) {
        if (closed) return;
        var request = grid.request();
        for (int i = 0; i < request.sampleCount(); i++) {
            remember(AccurateHeightSample.key(request.blockX(i), request.blockZ(i)),
                    new AccurateHeightSample(grid.worldSurface()[i], grid.oceanFloor()[i], grid.motionBlocking()[i]));
        }
    }

    synchronized void chunk(AccurateHeightChunk chunk) {
        if (closed || !chunks.add(chunk.chunkKey())) return;
        for (int i = 0; i < AccurateHeightChunk.COLUMN_COUNT; i++) {
            int x = chunk.chunkX() * 16 + i % 16;
            int z = chunk.chunkZ() * 16 + i / 16;
            remember(AccurateHeightSample.key(x, z), SamplerStatics.sampleFromChunk(chunk, x, z));
        }
    }

    private void remember(long key, AccurateHeightSample value) {
        if (!incomplete.isEmpty()) return;
        if (columns.size() >= MAX_COLUMNS && !columns.containsKey(key)) {
            incomplete = "column_limit " + (int) (key >> 32) + "," + (int) key;
            return;
        }
        var existing = columns.putIfAbsent(key, value);
        if (existing == null && value != null) columns.put(key, value);
        if (existing != null && value != null && !existing.equals(value)) {
            incomplete = "column_conflict " + (int) (key >> 32) + "," + (int) key;
        }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            bind(previous);
            OPEN.decrementAndGet();
            if (route == null) return;
            if (outstanding != 0) incomplete = "unfinished_requests " + outstanding;
        }
        try {
            Path file = save();
            int missing = (int) columns.values().stream().filter(java.util.Objects::isNull).count();
            LOGGER.info("【道路精采录制】 from={} to={} file={} columns={} missing={} incomplete={}",
                    route.from(), route.to(), file, columns.size(), missing, incomplete);
        } catch (IOException | RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("【道路地形录制写入失败】 from={} to={}", route.from(), route.to(), failure);
        }
    }

    private Path save() throws IOException {
        Files.createDirectories(directory);
        String prefix = "route-" + route.from().getX() + "_" + route.from().getZ() + "-"
                + route.to().getX() + "_" + route.to().getZ() + "-";
        var temporary = Files.createTempFile(directory, prefix, ".tmp");
        try {
            try (var sink = Files.newOutputStream(temporary);
                 var out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(sink)))) {
                out.writeUTF(FORMAT);
                out.writeUTF(route.fingerprint());
                out.writeUTF(route.dimension());
                out.writeLong(route.seed());
                out.writeInt(route.seaLevel());
                writePosition(out, route.from());
                writePosition(out, route.to());
                out.writeInt(route.width());
                out.writeInt(route.schemaVersion());
                out.writeInt(route.dataVersion());
                out.writeUTF(route.planningInputs());
                out.writeUTF(incomplete);
                out.writeInt(choices.size());
                for (var choice : choices) {
                    out.writeInt(choice.size());
                    out.writeBoolean(choice instanceof PlannedRoute);
                    for (int i = 0; i < choice.size(); i++) {
                        writePosition(out, choice.get(i));
                        if (choice instanceof PlannedRoute planned) out.writeUTF(planned.modeAt(i).name());
                    }
                }
                out.writeInt(columns.size());
                for (var entry : columns.long2ObjectEntrySet()) {
                    long key = entry.getLongKey();
                    out.writeLong(key);
                    out.writeBoolean(cold.contains(key));
                    var sample = entry.getValue();
                    out.writeBoolean(sample != null);
                    if (sample != null) {
                        out.writeInt(sample.worldSurfaceWg());
                        out.writeInt(sample.oceanFloorWg());
                        out.writeInt(sample.motionBlockingNoLeaves());
                    }
                }
            }
            var target = temporary.resolveSibling(temporary.getFileName().toString().replace(".tmp", ".rwterrain.gz"));
            return Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void writePosition(DataOutputStream out, BlockPos pos) throws IOException {
        // 不能用 BlockPos.asLong，整合包世界高度可能超出其 12 位 Y。
        out.writeInt(pos.getX());
        out.writeInt(pos.getY());
        out.writeInt(pos.getZ());
    }
}
