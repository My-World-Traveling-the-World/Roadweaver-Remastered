package net.shiroha233.roadweaver.pathfinding.sampling;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 以计数后端验证精确地形缓存复用，包括重复请求、分片容量竞争，以及稀疏缺列不扩大为整块。
 */
final class AccurateHeightSamplerCacheTest {

    @Test
    void constructionUsesTheSameCachedColumnsAndChunksWithoutCallingTheBackend() {
        var backend = new CountingBackend();
        var sampler = sampler(backend);
        sampler.putColumnCached(AccurateHeightSample.key(23, -49), new AccurateHeightSample(81, 73, 81));
        assertEquals(81, sampler.constructionSurface(23, -49));
        var point = new BlockPos(-17, 0, 7);
        sampler.sampleChunks(List.of(ChunkPos.asLong(point.getX() >> 4, point.getZ() >> 4)));
        int before = backend.chunkCalls.get();
        assertEquals(sampler.cachedWorldSurfaceWg(point.getX(), point.getZ()).intValue(),
                sampler.constructionSurface(point.getX(), point.getZ()));
        assertEquals(before, backend.chunkCalls.get());
        sampler.clear();
        assertThrows(IllegalStateException.class, () -> sampler.constructionSurface(23, -49));
    }

    /** 只统计调用次数并返回确定性高度的后端。 */
    private static final class CountingBackend implements AccurateHeightBackend {
        private final AtomicInteger chunkCalls = new AtomicInteger();
        private final AtomicInteger positionCalls = new AtomicInteger();
        private final AtomicInteger columnsRequested = new AtomicInteger();

        @Override
        public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> chunkKeys) {
            chunkCalls.incrementAndGet();
            Map<Long, AccurateHeightChunk> result = new LinkedHashMap<>();
            for (long key : chunkKeys) {
                int chunkX = ChunkPos.getX(key);
                int chunkZ = ChunkPos.getZ(key);
                int[] worldSurface = new int[AccurateHeightChunk.COLUMN_COUNT];
                int[] oceanFloor = new int[AccurateHeightChunk.COLUMN_COUNT];
                int[] motionBlocking = new int[AccurateHeightChunk.COLUMN_COUNT];
                for (int index = 0; index < AccurateHeightChunk.COLUMN_COUNT; index++) {
                    int value = 64 + Math.floorMod((chunkX * 16 + (index & 15)) * 31
                            + (chunkZ * 16 + (index >> 4)) * 17, 24);
                    worldSurface[index] = value;
                    oceanFloor[index] = value - 4;
                    motionBlocking[index] = value;
                }
                result.put(key, new AccurateHeightChunk(chunkX, chunkZ, worldSurface, oceanFloor, motionBlocking));
            }
            return result;
        }

        @Override
        public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
            positionCalls.incrementAndGet();
            columnsRequested.addAndGet(positions == null ? 0 : positions.size());
            Map<Long, AccurateHeightSample> result = new LinkedHashMap<>();
            for (BlockPos position : positions) {
                if (position == null) continue;
                int value = 64 + Math.floorMod(position.getX() * 31 + position.getZ() * 17, 24);
                result.put(AccurateHeightSample.key(position.getX(), position.getZ()),
                        new AccurateHeightSample(value, value - 4, value));
            }
            return result;
        }

        @Override
        public String backendName() {
            return "counting";
        }
    }

    private static AccurateHeightSampler sampler(CountingBackend backend) {
        return new AccurateHeightSampler(null, backend, AccurateSampleStore.noop());
    }

    @Test
    void pointHeightsReusePrefetchedColumnsAcrossChunks() {
        var backend = new CountingBackend();
        var sampler = sampler(backend);
        var path = new ArrayList<BlockPos>();
        for (int i = 0; i < 12; i++) path.add(new BlockPos(-1 - i * 16, 0, 7));
        try {
            var prefetched = sampler.samplePositions(path);
            for (var point : path) {
                int x = point.getX(), z = point.getZ();
                var expected = prefetched.get(AccurateHeightSample.key(x, z));
                assertEquals(sampler.surfaceHeight(expected), sampler.surfaceHeight(x, z));
                assertEquals(expected.worldSurfaceWg(), sampler.worldSurfaceWg(x, z));
                assertEquals(expected.oceanFloorWg(), sampler.oceanFloorWg(x, z));
                assertEquals(expected.motionBlockingNoLeaves(), sampler.motionBlockingNoLeaves(x, z));
            }
            assertEquals(0, backend.chunkCalls.get(), "沿途已有精采列，逐点复查不能再生成整块");
            assertEquals(path.size(), backend.columnsRequested.get());
        } finally {
            sampler.clear();
        }
    }

    @Test
    void pointHeightsReuseStoredChannelsAndOnlyLoadAChunkForAColdPoint() {
        var backend = new CountingBackend();
        var store = new ColumnStore();
        store.saveSamples(Map.of(AccurateHeightSample.key(-17, -1), new AccurateHeightSample(81, 51, 65),
                AccurateHeightSample.key(-16, -1), new AccurateHeightSample(89, 74, 78)));
        var sampler = new AccurateHeightSampler(null, backend, store);
        try {
            assertEquals(81, sampler.surfaceHeight(-17, -1));
            assertEquals(51, sampler.oceanFloorWg(-17, -1));
            assertEquals(65, sampler.motionBlockingNoLeaves(-17, -1));
            assertEquals(89, sampler.worldSurfaceWg(-16, -1));
            assertEquals(78, sampler.surfaceHeight(-16, -1));
            assertEquals(2, store.columnsRead);
            assertEquals(0, backend.chunkCalls.get());

            int cold = sampler.worldSurfaceWg(-33, -1);
            assertEquals(cold - 4, sampler.oceanFloorWg(-33, -1));
            assertEquals(1, backend.chunkCalls.get());
            assertEquals(0, backend.positionCalls.get());
        } finally {
            sampler.clear();
        }
    }

    private static Path onlyCapture(Path folder) throws IOException {
        try (var files = Files.list(folder)) {
            var paths = files.toList();
            assertEquals(1, paths.size());
            return paths.getFirst();
        }
    }

    @Test
    void replayUsesOnlyTheRecordedColumnWhenAnotherRouteWarmedAColdPoint(@TempDir Path folder) throws Exception {
        var point = new BlockPos(-17, 0, 7);
        var neighbor = point.west();
        var route = List.of(point, neighbor);
        var backend = new CountingBackend();
        var source = sampler(backend);
        int surface;
        try (var outer = AccurateSamplerFixture.capture(folder.resolve("outer"), route, 3)) {
            assertNull(source.cachedSample(-17, 7));
            try (var inner = AccurateSamplerFixture.capture(folder.resolve("inner"), route.reversed(), 3)) {
                source.samplePositions(List.of(point));
            }
            surface = source.surfaceHeight(-17, 7);
            assertEquals(0, backend.chunkCalls.get());
        } finally {
            source.clear();
        }

        var replay = RecordedRoadTerrain.read(onlyCapture(folder.resolve("outer"))).sampler(null);
        try {
            assertNull(replay.cachedSample(-17, 7));
            assertEquals(surface, replay.surfaceHeight(-17, 7));
            assertEquals(surface - 4, replay.oceanFloorWg(-17, 7));
            assertEquals(0, replay.cachedChunkCount());
            assertThrows(IllegalArgumentException.class, () -> replay.surfaceHeight(neighbor.getX(), neighbor.getZ()));
        } finally {
            replay.clear();
        }
    }

    @Test
    void capturesCachedShouldersAndNewlyQueriedColumnsWithoutRefetching(@TempDir Path folder) throws Exception {
        var backend = new CountingBackend();
        var source = sampler(backend);
        var start = new BlockPos(0, 3024, 0);
        var end = new BlockPos(16, 2800, -4);
        var route = new PlannedRoute(List.of(start, end), List.of(PlannedRoute.Mode.ROAD, PlannedRoute.Mode.TUNNEL));
        assertFalse(RoadTerrainCapture.matches("off", start, end));
        assertTrue(RoadTerrainCapture.matches("16,-4", end, start));
        assertTrue(RoadTerrainCapture.matches("16,-4", start, end));
        var first = new AccurateHeightSample(3030, 3002, 3024);
        source.putColumnCached(0, first);
        var shoulder = start.east(2);
        var request = new AccurateHeightGridRequest(30, -6, 3, 2, 2);
        Map<Long, AccurateHeightSample> expected;
        AccurateHeightGrid grid;
        try (var capture = AccurateSamplerFixture.capture(folder, route, 5)) {
            assertEquals(first, source.cachedSample(0, 0));
            assertTrue(source.cachedSamples(List.of(shoulder)).isEmpty());
            source.sampleByChunk(List.of(shoulder));
            expected = source.sampleValidationColumns(List.of(start, shoulder, end), count -> assertEquals(1, count)).samples();
            grid = source.sampleGrid(request);
            source.samplePositions(List.of(start, shoulder, end));
        }
        assertEquals(8, backend.columnsRequested.get(), "额外请求只来自两个新列及网格本身");
        var reopened = RecordedRoadTerrain.read(onlyCapture(folder));
        assertEquals(start, reopened.from());
        assertEquals(end, reopened.to());
        assertEquals(5, reopened.width());
        assertEquals("fixture", reopened.fingerprint());
        assertEquals(2, reopened.schemaVersion());
        assertEquals(4189, reopened.dataVersion());
        assertEquals("{\"fixture\":true}", reopened.planningInputs());
        assertEquals(route, reopened.choices().getFirst());
        assertEquals(PlannedRoute.Mode.TUNNEL, ((PlannedRoute) reopened.choices().getFirst()).modeAt(1));
        var playback = reopened.sampler(null);
        assertEquals(first, playback.cachedSample(0, 0));
        assertTrue(playback.cachedSamples(List.of(shoulder)).isEmpty());
        assertEquals(expected, playback.samplePositions(List.of(start, shoulder, end)));
        assertTrue(java.util.Arrays.equals(grid.oceanFloor(), playback.sampleGrid(request).oceanFloor()));
        var missing = assertThrows(IllegalArgumentException.class, () -> playback.sampleByChunk(List.of(end.west())));
        assertTrue(missing.getMessage().contains("15,-4"));
        playback.clear();
        source.clear();
    }

    @Test
    void readsTerrainCapturesWrittenBeforeTheInputManifestWasAdded(@TempDir Path folder) throws Exception {
        var file = folder.resolve("legacy.rwterrain.gz");
        var start = new BlockPos(1, 64, 2);
        var end = new BlockPos(17, 70, 2);
        try (var out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(file)))) {
            out.writeUTF(RoadTerrainCapture.LEGACY_FORMAT);
            out.writeUTF("legacy-world");
            out.writeUTF("minecraft:overworld");
            out.writeLong(42L);
            out.writeInt(63);
            writePosition(out, start);
            writePosition(out, end);
            out.writeInt(3);
            out.writeUTF("");
            out.writeInt(0);
            out.writeInt(1);
            out.writeLong(AccurateHeightSample.key(start.getX(), start.getZ()));
            out.writeBoolean(false);
            out.writeBoolean(true);
            out.writeInt(65);
            out.writeInt(58);
            out.writeInt(64);
        }

        var replay = RecordedRoadTerrain.read(file);
        assertEquals(start, replay.from());
        assertEquals(end, replay.to());
        assertEquals("legacy-world", replay.fingerprint());
        assertEquals(0, replay.schemaVersion());
        assertEquals(0, replay.dataVersion());
        assertEquals("", replay.planningInputs());
        assertEquals(new AccurateHeightSample(65, 58, 64), replay.samplePositions(List.of(start)).values().iterator().next());
    }

    private static void writePosition(DataOutputStream out, BlockPos position) throws IOException {
        out.writeInt(position.getX());
        out.writeInt(position.getY());
        out.writeInt(position.getZ());
    }

    @Test
    void parallelWindowsRemainInsideTheirOwningRouteAndPoolThreadsAreReleased(@TempDir Path folder) throws Exception {
        var a = new BlockPos(0, 0, 0);
        var b = a.west(17);
        var c = a.east(17);
        var source = sampler(new CountingBackend());
        try (var pool = Executors.newFixedThreadPool(2);
             var outer = AccurateSamplerFixture.capture(folder.resolve("outer"), List.of(a, b), 3)) {
            var left = CompletableFuture.supplyAsync(RoadTerrainCapture.propagate(
                    () -> source.samplePositions(List.of(a, b))), pool);
            var right = CompletableFuture.supplyAsync(RoadTerrainCapture.propagate(
                    () -> source.samplePositions(List.of(a, c))), pool);
            try (var inner = AccurateSamplerFixture.capture(folder.resolve("inner"), List.of(c, a), 3)) {
                source.samplePositions(List.of(a.north()));
            }
            CompletableFuture.allOf(left, right).join();
            assertNull(CompletableFuture.supplyAsync(() -> RoadTerrainCapture.current(null), pool).join());
            source.samplePositions(List.of(a.south()));
        }
        var outer = RecordedRoadTerrain.read(onlyCapture(folder.resolve("outer")));
        assertEquals(4, outer.samplePositions(List.of(a, b, c, a.south())).size());
        assertThrows(IllegalArgumentException.class, () -> outer.samplePositions(List.of(a.north())));
        var inner = RecordedRoadTerrain.read(onlyCapture(folder.resolve("inner")));
        assertThrows(IllegalArgumentException.class, () -> inner.samplePositions(List.of(b)));
        assertEquals(1, inner.samplePositions(List.of(a.north())).size());
        source.clear();
    }

    @Test
    void unstartedWindowAndCorruptFileCannotMasqueradeAsCompleteInputs(@TempDir Path folder) throws Exception {
        var path = List.of(BlockPos.ZERO, BlockPos.ZERO.south());
        try (var capture = AccurateSamplerFixture.capture(folder.resolve("pending"), path, 3)) {
            RoadTerrainCapture.propagate(() -> true);
        }
        var pending = onlyCapture(folder.resolve("pending"));
        var failure = assertThrows(IOException.class, () -> RecordedRoadTerrain.read(pending));
        assertTrue(failure.getMessage().contains("unfinished_requests"));
        try (var capture = AccurateSamplerFixture.capture(folder.resolve("complete"), path, 3)) {
            sampler(new CountingBackend()).samplePositions(path);
        }
        var file = onlyCapture(folder.resolve("complete"));
        byte[] original = Files.readAllBytes(file);
        Files.write(file, java.util.Arrays.copyOf(original, original.length - 2));
        assertThrows(IOException.class, () -> RecordedRoadTerrain.read(file));
    }

    @Test
    void diagonalAndGridColumnsSurviveBetweenPrefetchAndValidation() {
        var backend = new CountingBackend();
        var sampler = sampler(backend);
        var points = new ArrayList<BlockPos>();
        for (int i = 1; i <= AccurateHeightSampler.COLUMN_SHARD_CAPACITY + 128; i++) {
            points.add(new BlockPos(-i, 0, -i));
            points.add(new BlockPos(i * 16, 0, 0));
        }
        try {
            var first = sampler.samplePositions(points);
            assertEquals(points.size(), sampler.cachedSamples(points).size());
            assertEquals(first, sampler.samplePositions(points));
            assertEquals(points.size(), backend.columnsRequested.get(), "整幅复查应复用两条路线的预取列");
        } finally {
            sampler.clear();
        }
    }

    @Test
    void fullyCachedBatchKeepsFirstOccurrenceOrderAndReadOnlyResults() {
        var backend = new CountingBackend();
        var sampler = sampler(backend);
        var first = new BlockPos(-5, 70, 3);
        var second = new BlockPos(4, 65, -9);
        sampler.samplePositions(List.of(first, second));
        int calls = backend.positionCalls.get();
        var cached = sampler.samplePositions(List.of(second, first, second.above()));
        assertEquals(List.of(AccurateHeightSample.key(4, -9), AccurateHeightSample.key(-5, 3)),
                List.copyOf(cached.keySet()));
        assertThrows(UnsupportedOperationException.class, cached::clear);
        assertEquals(calls, backend.positionCalls.get());
    }

    @Test
    void chunkPrefetchCountsOnlyDistinctUncachedColumns() {
        var backend = new CountingBackend();
        var sampler = sampler(backend);
        var first = new BlockPos(-15, 0, -1);
        var second = first.east();
        var third = second.east();
        var cached = sampler.samplePositions(List.of(first, second));

        var hot = sampler.sampleByChunk(List.of(first.above(), first, second));
        assertEquals(0, backend.chunkCalls.get(), "已有两列精采时不应再预取整块");
        assertEquals(cached, hot);
        var mixed = sampler.sampleByChunk(List.of(first, second, third, third.above()));
        assertEquals(0, backend.chunkCalls.get(), "同一列的不同高度只算一个缺口");
        assertEquals(3, backend.columnsRequested.get(), "第二批只补一列");
        assertEquals(3, mixed.size());
        assertEquals(mixed, sampler.samplePositions(List.of(first, second, third)));

        var dense = sampler.sampleByChunk(List.of(first, third.east(), third.east(2)));
        assertEquals(0, backend.chunkCalls.get(), "同块两个新缺口不能扩大为 256 列");
        assertEquals(5, backend.columnsRequested.get(), "已有三列应继续复用，仅补两列");
        assertEquals(3, dense.size());
        assertEquals(cached.get(AccurateHeightSample.key(-15, -1)), dense.get(AccurateHeightSample.key(-15, -1)));
    }

    @Test
    void chunkPrefetchReusesStoredColumnsAfterReopeningTheSampler() {
        var backend = new CountingBackend();
        var store = new ColumnStore();
        var points = List.of(new BlockPos(-15, 0, -1), new BlockPos(-14, 0, -1));
        var previous = new AccurateHeightSampler(null, backend, store);
        var expected = previous.samplePositions(points);
        previous.clear();
        var reopened = new AccurateHeightSampler(null, backend, store);
        try {
            assertEquals(expected, reopened.sampleByChunk(points));
            assertEquals(0, backend.chunkCalls.get(), "磁盘列已齐全，不应启动整块后端");
            assertEquals(2, backend.columnsRequested.get());
        } finally {
            reopened.clear();
        }
    }

    @Test
    void chunkPrefetchCombinesStoredAndMemoryColumnsBeforeFillingOneMissingColumn() {
        var backend = new CountingBackend();
        var store = new ColumnStore();
        var stored = new BlockPos(2, 0, 3);
        var memory = stored.east();
        var missing = memory.east();
        var savedSample = new AccurateHeightSample(92, 87, 92);
        var memorySample = new AccurateHeightSample(91, 86, 91);
        store.saveSamples(Map.of(AccurateHeightSample.key(stored.getX(), stored.getZ()), savedSample));
        var sampler = new AccurateHeightSampler(null, backend, store);
        sampler.putColumnCached(AccurateHeightSample.key(memory.getX(), memory.getZ()), memorySample);
        try {
            var points = List.of(stored, memory, missing, stored.above(), missing.below());
            var result = sampler.sampleByChunk(points);
            assertEquals(3, result.size());
            assertEquals(savedSample, result.get(AccurateHeightSample.key(stored.getX(), stored.getZ())));
            assertEquals(memorySample, result.get(AccurateHeightSample.key(memory.getX(), memory.getZ())));
            assertEquals(0, backend.chunkCalls.get(), "内存和磁盘命中后只剩一列，不能扩大为整块");
            assertEquals(1, backend.columnsRequested.get());
            assertEquals(result, sampler.sampleByChunk(points));
            assertEquals(1, backend.positionCalls.get(), "补齐结果应被后续请求复用");
            assertEquals(2, store.columnsRead, "首次只需查询一列磁盘命中与一列缺口，批内发布无需重查");
        } finally {
            sampler.clear();
        }
    }

    /** 只持久化逐列记录，重开时不提供整块缓存，模拟正式网格和逐列采样的保存方式。 */
    private static final class ColumnStore implements AccurateSampleStore {
        private final Map<Long, AccurateHeightSample> samples = new LinkedHashMap<>();
        private int columnsRead;

        @Override public Map<Long, AccurateHeightChunk> loadChunks(Collection<Long> keys) { return Map.of(); }

        @Override public Map<Long, AccurateHeightSample> loadSamples(Collection<Long> keys) {
            columnsRead += keys.size();
            var result = new LinkedHashMap<Long, AccurateHeightSample>();
            for (long key : keys) {
                var sample = samples.get(key);
                if (sample != null) result.put(key, sample);
            }
            return result;
        }

        @Override public void saveChunks(Map<Long, AccurateHeightChunk> chunks) {}
        @Override public void saveSamples(Map<Long, AccurateHeightSample> values) { samples.putAll(values); }
    }

    @Test
    void identicalRequestHitsCacheWithoutResampling() {
        CountingBackend backend = new CountingBackend();
        AccurateHeightSampler sampler = sampler(backend);
        List<BlockPos> positions = new ArrayList<>();
        for (int index = 0; index < 64; index++) {
            positions.add(new BlockPos(index * 3, 0, index * 5));
        }

        Map<Long, AccurateHeightSample> first = sampler.samplePositions(positions);
        int callsAfterFirst = backend.positionCalls.get();
        Map<Long, AccurateHeightSample> second = sampler.samplePositions(positions);

        assertEquals(positions.size(), first.size(), "first request must resolve every column");
        assertEquals(first, second, "second request must return identical samples");
        assertEquals(1, callsAfterFirst);
        assertEquals(callsAfterFirst, backend.positionCalls.get(), "重复请求应复用上次取得的所有列");
    }

    @Test
    void targetChunkSurvivesCacheChurnAcrossManyChunks() {
        CountingBackend backend = new CountingBackend();
        AccurateHeightSampler sampler = sampler(backend);
        // 目标 chunk 的一列：先取一次，让它进入缓存。
        BlockPos target = new BlockPos(16, 0, 16);
        sampler.sampleByChunk(List.of(target));
        int callsAfterTarget = backend.chunkCalls.get();
        assertTrue(sampler.cachedSample(target.getX(), target.getZ()) != null,
                "target chunk column must be cached right after the first request");

        // 显式预取数百个整块，验证整块分片竞争不会挤掉独立的逐列缓存。
        List<Long> churn = new ArrayList<>();
        for (int index = 0; index < 300; index++) {
            churn.add(ChunkPos.asLong(256 + index, 256));
        }
        sampler.sampleChunks(churn);
        int callsAfterChurn = backend.chunkCalls.get();
        assertEquals(callsAfterTarget + 1, callsAfterChurn,
                "churn request must be one batch call (no per-column fallback)");

        // 目标 chunk 仍应命中内存缓存：cachedSample 不会触发采样，
        // 缓存被挤出时它会返回 null 而不是重新采样。
        assertTrue(sampler.cachedSample(target.getX(), target.getZ()) != null,
                "target chunk column must stay cached after churn");
        assertEquals(callsAfterChurn, backend.chunkCalls.get(),
                "cache lookup must never trigger a backend call");
        assertTrue(sampler.cachedChunkCount() > 1, "chunk cache must retain multiple chunks");
        assertTrue(sampler.cachedColumnCount() >= 1, "column cache must retain samples");
    }

    @Test
    void sampleByChunkOnlyComputesTheRequestedSparseColumns() {
        CountingBackend backend = new CountingBackend();
        var store = new ColumnStore();
        var sampler = new AccurateHeightSampler(null, backend, store);
        // 12 个区块各需 6 列，应只补 72 列，不能扩大成 3072 列。
        List<BlockPos> positions = new ArrayList<>();
        for (int chunk = 0; chunk < 12; chunk++) {
            int baseX = chunk * 32;
            for (int column = 0; column < 6; column++) {
                positions.add(new BlockPos(baseX + column, 0, 7));
            }
        }

        Map<Long, AccurateHeightSample> samples = sampler.sampleByChunk(positions);

        assertEquals(positions.size(), samples.size(), "every requested column must resolve");
        assertEquals(0, backend.chunkCalls.get(), "窄路采样不能隐式预取整块");
        assertEquals(1, backend.positionCalls.get(), "所有缺列共用一个批次");
        assertEquals(72, backend.columnsRequested.get());
        assertEquals(samples, sampler.sampleByChunk(positions));
        assertEquals(1, backend.positionCalls.get(), "复查应复用首次结果");
        assertEquals(72, store.columnsRead, "冷请求每列只查盘一次，暖请求命中内存");
        assertEquals(0, sampler.cachedChunkCount());
    }

    @Test
    void validationReadsMissingColumnsOnceAndRechecksOnlyAfterAnotherPublication() {
        var backend = new CountingBackend();
        var store = new ColumnStore();
        var sampler = new AccurateHeightSampler(null, backend, store);
        var first = new BlockPos(-15, 0, -2);
        var second = first.east();
        var third = second.east();
        try {
            var cold = sampler.sampleValidationColumns(List.of(first, first.above()), count -> assertEquals(1, count));
            assertEquals(1, cold.missing());
            assertEquals(1, store.columnsRead);
            var points = List.of(first, second, third, second.above());
            var mixed = sampler.sampleValidationColumns(points, count -> {
                assertEquals(2, count);
                // 模拟另一批在查盘之后、认领之前完成一列。清掉持久记录，必须能复用刚发布的内存列。
                sampler.samplePositions(List.of(second));
                store.samples.clear();
            });
            assertEquals(2, mixed.missing(), "缺列统计采用首次快照");
            assertEquals(3, mixed.samples().size());
            assertEquals(3, backend.columnsRequested.get(), "并发发布的第二列不能计算两次");
            assertEquals(5, store.columnsRead, "首批一列，次批两列，并发一列，复查仅剩一列");
            assertEquals(mixed.samples(), sampler.sampleValidationColumns(points, count -> assertEquals(0, count)).samples());
            assertEquals(5, store.columnsRead);
        } finally {
            sampler.clear();
        }
    }

    @Test
    void wholeChunkAndSparseNeighborShareOneLookupWithoutDroppingColumns() {
        var backend = new CountingBackend();
        var sampler = sampler(backend);
        var points = new ArrayList<BlockPos>();
        for (int i = 0; i < 256; i++) points.add(new BlockPos(i & 15, 0, i >> 4));
        var neighbor = new BlockPos(16, 0, 0);
        points.add(neighbor);
        points.add(neighbor.above());
        try {
            var result = sampler.sampleByChunk(points);
            assertEquals(257, result.size());
            assertEquals(1, backend.chunkCalls.get());
            assertEquals(1, backend.columnsRequested.get());
            assertEquals(result, sampler.cachedSamples(points));
        } finally {
            sampler.clear();
        }
    }

    @Test
    void routeValidationRetainsNaturalColumnsAcrossSharedEvictionAndRecordsTheirReuse(@TempDir Path folder)
            throws Exception {
        var backend = new CountingBackend();
        var sampler = sampler(backend);
        var cache = routeCache(sampler);
        var first = new BlockPos(-15, 100, -2);
        var second = first.east();
        try {
            var initial = cache.sampleValidationColumns(null, List.of(first), n -> assertEquals(1, n));
            sampler.columnShards.forEach(AccurateHeightSampler.Shard::clear);
            var route = new PlannedRoute(List.of(first, second),
                    List.of(PlannedRoute.Mode.ROAD, PlannedRoute.Mode.ROAD));
            try (var capture = AccurateSamplerFixture.capture(folder, route, 3)) {
                var mixed = cache.sampleValidationColumns(null, List.of(first.above(), second),
                        n -> assertEquals(1, n));
                assertEquals(initial.samples().get(AccurateHeightSample.key(-15, -2)),
                        mixed.samples().get(AccurateHeightSample.key(-15, -2)));
                assertEquals(2, backend.columnsRequested.get(), "复验只补变化窗口新增的一列");
            }
            var recorded = RecordedRoadTerrain.read(onlyCapture(folder));
            assertEquals(2, recorded.samplePositions(List.of(first, second)).size(),
                    "逐路命中的自然列也必须写入回放证据");
            cache.clear();
            var replacement = sampler(new CountingBackend());
            setAccurate(cache, replacement);
            try {
                cache.sampleValidationColumns(null, List.of(first), n -> assertEquals(1, n));
            } finally { replacement.clear(); }
        } finally { sampler.clear(); }
    }

    @Test
    void routeValidationHasOneBoundedCapacityForAllValidationCallers() throws Exception {
        var backend = new CountingBackend();
        var sampler = sampler(backend);
        var cache = routeCache(sampler);
        try {
            var positions = new ArrayList<BlockPos>();
            for (int i = 0; i < (1 << 16); i++) positions.add(new BlockPos(i, 0, -31));
            cache.sampleValidationColumns(null, positions, n -> assertEquals(1 << 16, n));
            cache.sampleValidationColumns(null, List.of(new BlockPos(1 << 16, 0, -31)),
                    n -> assertEquals(1, n));
            sampler.columnShards.forEach(AccurateHeightSampler.Shard::clear);
            cache.sampleValidationColumns(null, List.of(positions.getLast()), n -> assertEquals(0, n));
            cache.sampleValidationColumns(null, List.of(positions.getFirst()), n -> assertEquals(1, n));
            assertEquals((1 << 16) + 2, backend.columnsRequested.get());
        } finally { sampler.clear(); }
    }

    private static TerrainSamplingCache routeCache(AccurateHeightSampler sampler) throws Exception {
        var cache = new TerrainSamplingCache();
        setAccurate(cache, sampler);
        return cache;
    }

    private static void setAccurate(TerrainSamplingCache cache, AccurateHeightSampler sampler) throws Exception {
        var field = TerrainSamplingCache.class.getDeclaredField("accurateSampler");
        field.setAccessible(true);
        field.set(cache, sampler);
    }

    @Test
    void sampleByChunkKeepsSparseDenseAndNegativeCoordinateResultsEquivalent() {
        for (int count : new int[]{2, 127, 128, 255, 256}) {
            var backend = new CountingBackend();
            var sampler = sampler(backend);
            var points = new ArrayList<BlockPos>();
            for (int column = 0; column < count; column++) {
                points.add(new BlockPos(-32 + (column & 15), 70, -16 + (column >> 4)));
            }
            try {
                var result = sampler.sampleByChunk(points);
                assertEquals(count, result.size());
                for (var point : points) {
                    int value = 64 + Math.floorMod(point.getX() * 31 + point.getZ() * 17, 24);
                    assertEquals(new AccurateHeightSample(value, value - 4, value),
                            result.get(AccurateHeightSample.key(point.getX(), point.getZ())));
                }
                assertEquals(count == 256 ? 1 : 0, backend.chunkCalls.get());
                assertEquals(count == 256 ? 0 : count, backend.columnsRequested.get());
                assertEquals(result, sampler.sampleByChunk(points));
                assertEquals(count == 256 ? 1 : 0, backend.chunkCalls.get());
                assertEquals(count == 256 ? 0 : 1, backend.positionCalls.get());
            } finally {
                sampler.clear();
            }
        }
    }

    @Test
    void keepsBatchResultsEvenWhenSharedCacheHasNoSample() {
        var hit = new AccurateHeightSample(77, 72, 75);
        var sparse = new AccurateHeightSample(90, 89, 88);
        var xz = new BlockPos(-1, 300, -17);
        var sparsePos = new BlockPos(17, 0, 1);
        int[] surface = new int[256], floor = new int[256], motion = new int[256];
        // 负坐标的末列对应块内索引 255，必须保留三种不同高度而非只保留路面高度。
        surface[255] = -10; floor[255] = -23; motion[255] = -13;
        var chunk = new AccurateHeightChunk(-1, -2, surface, floor, motion);
        long denseKey = AccurateHeightSample.key(-1, -17);
        long sparseKey = AccurateHeightSample.key(17, 1);
        var sampler = sampler(new CountingBackend());
        sampler.putCached(chunk.chunkKey(), chunk);
        sampler.putColumnCached(0L, hit);
        sampler.putColumnCached(sparseKey, sparse);
        var kept = sampler.sampleValidationColumns(List.of(BlockPos.ZERO, xz, sparsePos),
                count -> assertEquals(0, count)).samples();
        sampler.clear();
        assertEquals(3, kept.size());
        assertSame(hit, kept.get(0L));
        assertSame(sparse, kept.get(sparseKey));
        assertEquals(new AccurateHeightSample(-10, -23, -13),
                kept.get(denseKey));
    }
}
