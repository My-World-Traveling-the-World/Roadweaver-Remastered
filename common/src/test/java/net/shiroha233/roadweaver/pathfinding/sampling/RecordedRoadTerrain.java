/* 文件职责：把单路精采录制接入离线采样器，保留初次只读缺列，禁止给未录制坐标补造地形。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.PlannedRoute;

/** 同一连接的录制独立读入。回放局修时使用实际高度图，首轮只读未命中的列仍需显式请求。 */
public final class RecordedRoadTerrain implements AccurateHeightBackend {
    private final RoadTerrainCapture.Route route;
    private final List<List<BlockPos>> choices = new ArrayList<>();
    private final Long2ObjectOpenHashMap<AccurateHeightSample> columns = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet cold = new LongOpenHashSet();

    private RecordedRoadTerrain(RoadTerrainCapture.Route route) {
        this.route = route;
    }

    public static RecordedRoadTerrain read(Path file) throws IOException {
        try (var source = Files.newInputStream(file);
             var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(source)))) {
            String format = in.readUTF();
            boolean hasInputManifest = RoadTerrainCapture.FORMAT.equals(format);
            if (!hasInputManifest && !RoadTerrainCapture.LEGACY_FORMAT.equals(format)) {
                throw new IOException("地形录制格式不支持");
            }
            String fingerprint = in.readUTF();
            String dimension = in.readUTF();
            long seed = in.readLong();
            int seaLevel = in.readInt();
            BlockPos from = readPosition(in);
            BlockPos to = readPosition(in);
            int width = in.readInt();
            int schemaVersion = hasInputManifest ? in.readInt() : 0;
            int dataVersion = hasInputManifest ? in.readInt() : 0;
            String planningInputs = hasInputManifest ? in.readUTF() : "";
            var route = new RoadTerrainCapture.Route(fingerprint, dimension, seed, seaLevel,
                    from, to, width, schemaVersion, dataVersion, planningInputs);
            String incomplete = in.readUTF();
            if (!incomplete.isEmpty()) throw new IOException("录制不完整 " + incomplete);
            var replay = new RecordedRoadTerrain(route);
            int choices = in.readInt();
            if (choices < 0) throw new IOException("录制候选数量无效");
            for (int i = 0; i < choices; i++) replay.choices.add(readChoice(in));
            int count = in.readInt();
            if (count < 0 || count > RoadTerrainCapture.MAX_COLUMNS) throw new IOException("录制列数无效");
            for (int i = 0; i < count; i++) {
                long key = in.readLong();
                if (replay.columns.containsKey(key)) throw new IOException("录制列重复");
                if (in.readBoolean()) replay.cold.add(key);
                var sample = in.readBoolean() ? new AccurateHeightSample(in.readInt(), in.readInt(), in.readInt()) : null;
                replay.columns.put(key, sample);
            }
            // 主动读到压缩流结束，截断的尾部和损坏的校验码都必须可见。
            if (in.read() != -1) throw new IOException("录制包含额外数据");
            return replay;
        }
    }

    private static List<BlockPos> readChoice(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0) throw new IOException("录制站数无效");
        boolean planned = in.readBoolean();
        List<BlockPos> stations = new ArrayList<>();
        List<PlannedRoute.Mode> modes = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            stations.add(readPosition(in));
            if (planned) modes.add(PlannedRoute.Mode.valueOf(in.readUTF()));
        }
        return planned ? new PlannedRoute(stations, modes) : List.copyOf(stations);
    }

    private static BlockPos readPosition(DataInputStream in) throws IOException {
        return new BlockPos(in.readInt(), in.readInt(), in.readInt());
    }

    public List<List<BlockPos>> choices() { return List.copyOf(choices); }
    public int width() { return route.width(); }
    public String fingerprint() { return route.fingerprint(); }
    int schemaVersion() { return route.schemaVersion(); }
    int dataVersion() { return route.dataVersion(); }
    String planningInputs() { return route.planningInputs(); }
    public BlockPos from() { return route.from(); }
    public BlockPos to() { return route.to(); }

    public AccurateHeightSampler sampler(ServerLevel level) {
        if (route.seaLevel() != (level == null ? 63 : level.getSeaLevel())) {
            throw new IllegalArgumentException("回放海平面与录制不一致");
        }
        return new AccurateHeightSampler(level, this, new AccurateSampleStore() {
            @Override public Map<Long, AccurateHeightSample> loadSamples(Collection<Long> keys) {
                Map<Long, AccurateHeightSample> loaded = new LinkedHashMap<>();
                for (long key : keys) {
                    if (!cold.contains(key)) loaded.put(key, required((int) (key >> 32), (int) key));
                }
                return loaded;
            }

            @Override public Map<Long, AccurateHeightChunk> loadChunks(Collection<Long> keys) { return Map.of(); }
            @Override public void saveChunks(Map<Long, AccurateHeightChunk> chunks) {}
            @Override public void saveSamples(Map<Long, AccurateHeightSample> samples) {}
        });
    }

    private AccurateHeightSample required(int x, int z) {
        var sample = columns.get(AccurateHeightSample.key(x, z));
        if (sample == null) throw new IllegalArgumentException("精采录制缺少列 " + x + "," + z);
        return sample;
    }

    @Override public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
        Map<Long, AccurateHeightSample> result = new LinkedHashMap<>();
        for (var pos : positions) {
            int x = pos.getX(), z = pos.getZ();
            result.put(AccurateHeightSample.key(x, z), required(x, z));
        }
        return result;
    }

    @Override public boolean canPrefetchChunk(int chunkX, int chunkZ) {
        for (int i = 0; i < AccurateHeightChunk.COLUMN_COUNT; i++) {
            long key = AccurateHeightSample.key(chunkX * 16 + i % 16, chunkZ * 16 + i / 16);
            if (columns.get(key) == null) return false;
        }
        return true;
    }

    @Override public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
        Map<Long, AccurateHeightChunk> result = new LinkedHashMap<>();
        for (long key : keys) {
            var chunk = new ChunkPos(key);
            int[] world = new int[256], floor = new int[256], motion = new int[256];
            for (int i = 0; i < world.length; i++) {
                var sample = required(chunk.getMinBlockX() + i % 16, chunk.getMinBlockZ() + i / 16);
                world[i] = sample.worldSurfaceWg();
                floor[i] = sample.oceanFloorWg();
                motion[i] = sample.motionBlockingNoLeaves();
            }
            result.put(key, new AccurateHeightChunk(chunk.x, chunk.z, world, floor, motion));
        }
        return result;
    }

    @Override public String backendName() { return "recorded-terrain"; }
}
