/* 文件职责：通过实际 CPU 瓦片批次检查开局粗高度去重、换代和中断。 */
package net.shiroha233.roadweaver.generation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.pathfinding.sampling.CoarseHeightBatchRequest;
import net.shiroha233.roadweaver.pathfinding.sampling.CoarseHeightBatchSamplers;
import net.shiroha233.roadweaver.pathfinding.sampling.CpuCoarseHeightBatchSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.FastHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.opencl.OpenCLWorldSupport;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class InitialCpuHeightCacheTest {
    private final Density density = new Density();
    private TestLevel level;
    private boolean gpu;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void start() throws Exception {
        gpu = ConfigService.get().performance().openclCoarseSamplingEnabled();
        ConfigService.get().performance().setOpenclCoarseSamplingEnabled(false);
        level = level(density);
        SamplingTelemetry.reset();
        InitialGenManager.startGeneration(level);
    }

    @AfterEach
    void stop() {
        InitialGenManager.resetForServerStop();
        ConfigService.get().performance().setOpenclCoarseSamplingEnabled(gpu);
    }

    @Test
    void startupPolicyAndRoadPreferencesBypassOpenClBeforeGraphCompilation() throws Exception {
        var dimension = Level.class.getDeclaredField("dimension");
        dimension.setAccessible(true);
        dimension.set(level, Level.OVERWORLD);
        var performance = ConfigService.get().performance();
        String preference = performance.openclDevicePreference();
        String property = "plaincraft.autotune.openclAllowed";
        String previous = System.getProperty(property);
        var request = tile(-1, 0, 4);
        try {
            System.setProperty(property, "false");
            performance.setOpenclCoarseSamplingEnabled(true);
            for (String device : List.of("GPU", "AUTO")) {
                performance.setOpenclDevicePreference(device);
                verify(request);
            }
            assertEquals("CPU", SamplingTelemetry.snapshot(true).backend());
            assertEquals("启动策略已关闭 OpenCL", SamplingTelemetry.snapshot(true).fallbackReason());
            System.setProperty(property, "true");
            performance.setOpenclDevicePreference("CPU");
            verify(request);
            performance.setOpenclCoarseSamplingEnabled(false);
            performance.setOpenclDevicePreference("GPU");
            verify(request);
            // 测试密度函数无法编译为 OpenCL 图。任何一次误入都会把主世界标为不支持。
            assertFalse(OpenCLWorldSupport.isUnsupported());
            assertEquals(request.sampleCount(), density.evaluations.sum());
            assertEquals(4L * request.sampleCount(), SamplingTelemetry.snapshot(true).samplesDone());
        } finally {
            performance.setOpenclDevicePreference(preference);
            if (previous == null) System.clearProperty(property);
            else System.setProperty(property, previous);
            OpenCLWorldSupport.clear();
        }
    }

    @Test
    void replayStartupTilesAndRefinementInParallel() throws Exception {
        // 离线对照的 182 张步长 8 瓦片和 33 张步长 4 瓦片，含每侧 16 格边缘。
        try (var workers = Executors.newFixedThreadPool(14)) {
            var tasks = new ArrayList<Future<?>>();
            for (int z = -6; z <= 6; z++) {
                for (int x = -7; x <= 6; x++) {
                    var request = tile(x, z, 8);
                    tasks.add(workers.submit(() -> verify(request)));
                }
            }
            for (var task : tasks) task.get(15, TimeUnit.SECONDS);
            assertEquals(901L * 837L, density.evaluations.sum());
            tasks.clear();
            int[][] ranges = {{-3, -1}, {-4, 0}, {-6, 0}, {-7, -1}, {-7, -3}, {-6, -4}, {-6, -4}};
            for (int row = 0; row < ranges.length; row++) {
                for (int x = ranges[row][0]; x <= ranges[row][1]; x++) {
                    var request = tile(x, row - 2, 4);
                    tasks.add(workers.submit(() -> verify(request)));
                }
            }
            for (var task : tasks) task.get(15, TimeUnit.SECONDS);
        }
        assertEquals(1_172_177L, density.evaluations.sum());
        assertEquals(1_485_879L, SamplingTelemetry.snapshot(true).samplesDone());
    }

    @Test
    void vanillaDensityMatchesTheOriginalCpuSampler() throws Exception {
        var registries = VanillaRegistries.createLookup();
        var settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var random = RandomState.create(settings.value(), registries.lookupOrThrow(Registries.NOISE), 42L);
        level.chunks = level(random.router().initialDensityWithoutJaggedness()).chunks;
        for (int step : new int[]{8, 4, 2}) {
            var request = new CoarseHeightBatchRequest(-145, -17, step, 160 / step + 1, 80 / step + 1);
            var original = FastHeightSampler.create(level);
            int[] expected = new int[request.sampleCount()];
            int index = 0;
            for (int z = 0; z < request.sampleHeight(); z++) {
                for (int x = 0; x < request.sampleWidth(); x++) {
                    expected[index++] = original.sampleHeight(request.blockXAt(x), request.blockZAt(z));
                }
            }
            assertArrayEquals(expected, sample(level, request));
        }
    }

    @Test
    void sparseNegativeAndUnalignedSamplesUseTheSameFourBlockGrid() {
        for (int origin : new int[]{-29_999_993, -129, 29_999_893}) {
            for (int step : new int[]{12, 8, 4, 3, 2, 1}) {
                verify(new CoarseHeightBatchRequest(origin, -origin, step, 96 / step + 1, 96 / step + 1));
            }
        }
        assertEquals(3 * 25 * 25, density.evaluations.sum());
    }

    @Test
    void aLongCorridorRecomputesEvictedPagesWithoutChangingResults() {
        var corridor = new CoarseHeightBatchRequest(-20_000_001, -128, 128, 9_000, 1);
        verify(corridor);
        verify(corridor);
        assertTrue(density.evaluations.sum() >= 2 * 9_000 - 8_192);
    }

    @Test
    void worldNoiseAndWarmupBoundariesIsolateSamples() throws Exception {
        var one = new CoarseHeightBatchRequest(-1, 5, 8, 1, 1);
        try (var old = CpuCoarseHeightBatchSampler.create(level)) {
            int[] first = old.sampleHeights(one);
            assertArrayEquals(first, old.sampleHeightsForValidation(one));
            assertEquals(1, SamplingTelemetry.snapshot(true).samplesDone());
            assertArrayEquals(first, sample(level(density), one));
            assertEquals(2, density.evaluations.sum(), "不同世界即使共用密度对象也不能复用");
            var changed = new Density();
            changed.bias = 8;
            level.chunks = level(changed).chunks;
            assertEquals(first[0] + 8, sample(level, one)[0]);
            assertEquals(1, changed.evaluations.sum());
            level.chunks = level(density).chunks;
            InitialGenManager.endGeneration();
            assertNull(InitialGenManager.initialCpuHeights());
            InitialGenManager.startGeneration(level);
            assertThrows(CancellationException.class, () -> old.sampleHeights(one));
            assertArrayEquals(first, sample(level, one));
            assertEquals(3, density.evaluations.sum());
        }
    }

    @Test
    void cancelledOwnerLeavesNoPlaceholderAndRetryReusesCompletedCells() {
        var request = new CoarseHeightBatchRequest(0, 0, 4, 4, 1);
        density.onColumn = () -> {
            if (density.evaluations.sum() == 3) throw new CancellationException("模拟中止");
        };
        assertThrows(CancellationException.class, () -> sample(level, request));
        assertEquals(0, SamplingTelemetry.snapshot(true).samplesDone());
        verify(request);
        assertEquals(5, density.evaluations.sum());
    }

    @Test
    void interruptedWaiterCanLeaveBeforeOwnerFinishes() throws Exception {
        var request = new CoarseHeightBatchRequest(4, 0, 4, 1, 1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        density.onColumn = () -> {
            entered.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
        };
        try (var workers = Executors.newFixedThreadPool(2)) {
            var owner = workers.submit(() -> verify(request));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var waiting = new AtomicReference<Thread>();
                var waiter = workers.submit(() -> {
                    waiting.set(Thread.currentThread());
                    assertThrows(CancellationException.class, () -> sample(level, request));
                    assertTrue(Thread.currentThread().isInterrupted());
                });
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (waiting.get() == null || waiting.get().getState() != Thread.State.WAITING) {
                    assertTrue(System.nanoTime() < deadline);
                    Thread.sleep(1);
                }
                waiting.get().interrupt();
                waiter.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            owner.get(5, TimeUnit.SECONDS);
            verify(request);
            assertEquals(1, density.evaluations.sum());
        }
    }

    private static CoarseHeightBatchRequest tile(int x, int z, int step) {
        int side = 544 / step + 1;
        return new CoarseHeightBatchRequest(x * 512 - 16, z * 512 - 16, step, side, side);
    }

    private void verify(CoarseHeightBatchRequest request) {
        int[] actual = sample(level, request);
        int[] expected = new int[request.sampleCount()];
        int index = 0;
        for (int z = 0; z < request.sampleHeight(); z++) {
            for (int x = 0; x < request.sampleWidth(); x++) {
                expected[index++] = height(request.blockXAt(x), request.blockZAt(z));
            }
        }
        assertArrayEquals(expected, actual);
    }

    private static int[] sample(ServerLevel level, CoarseHeightBatchRequest request) {
        try (var sampler = CoarseHeightBatchSamplers.create(level, request)) {
            assertFalse(sampler.isAccelerated());
            return sampler.sampleHeights(request);
        }
    }

    private static int height(int x, int z) {
        int hash = Math.floorDiv(x, 4) * 31 ^ Math.floorDiv(z, 4) * 13;
        return Math.floorMod(hash, 21) * 8 - 64;
    }

    /** 固体面低于 128，每次二分都只在第一步经过这个高度。 */
    private static final class Density implements DensityFunction.SimpleFunction {
        final LongAdder evaluations = new LongAdder();
        Runnable onColumn = () -> {};
        int bias;

        @Override public double compute(FunctionContext point) {
            if (point.blockY() == 128) {
                evaluations.increment();
                onColumn.run();
            }
            return point.blockY() <= height(point.blockX(), point.blockZ()) + bias ? 1 : 0;
        }
        @Override public double minValue() { return 0; }
        @Override public double maxValue() { return 1; }
        @Override public KeyDispatchDataCodec<? extends DensityFunction> codec() { throw new AssertionError(); }
    }

    // 装配采样器实际读取的世界字段，复用正式高度二分与批次入口。
    private static TestLevel level(DensityFunction density) throws Exception {
        var level = allocate(TestLevel.class);
        level.chunks = allocate(TestChunks.class);
        level.chunks.state = allocate(ChunkGeneratorStructureState.class);
        var random = allocate(RandomState.class);
        var router = RandomState.class.getDeclaredField("router");
        router.setAccessible(true);
        router.set(random, new NoiseRouter(null, null, null, null, null, null, null, null, null, null,
                density, null, null, null, null));
        var field = ChunkGeneratorStructureState.class.getDeclaredField("randomState");
        field.setAccessible(true);
        field.set(level.chunks.state, random);
        return level;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    private static final class TestLevel extends ServerLevel {
        TestChunks chunks;
        private TestLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
    }

    private static final class TestChunks extends ServerChunkCache {
        ChunkGeneratorStructureState state;
        private TestChunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
        @Override public ChunkGenerator getGenerator() { return null; }
        @Override public ChunkGeneratorStructureState getGeneratorState() { return state; }
    }
}
