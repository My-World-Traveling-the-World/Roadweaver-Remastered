package net.shiroha233.roadweaver.pathfinding.terrain.region;

import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.pathfinding.sampling.CoarseHeightBatchRequest;
import net.shiroha233.roadweaver.pathfinding.sampling.CoarseHeightBatchSampler;
import net.shiroha233.roadweaver.runtime.RuntimeLoadPolicy;
import net.shiroha233.roadweaver.runtime.RuntimePlayerActivity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 粗采样 GPU 提交间隔闸的「按逻辑瓦片计费」回归。
 *
 * <p>背景：{@code CoarseTerrainTileSampler.sampleHeightsBanded} 把一个逻辑瓦片切成
 * {@code coarseHeightBandCount} 条带，每条带都需要一次预算额度，但同一逻辑瓦片只在
 * {@code RuntimeCoarseGpuBudget.awaitTileSubmitInterval()} 处计费一次。若间隔闸仍在
 * {@code acquire} 里刷新 {@code LAST_GPU_SUBMIT}，单瓦片会被放大成 N×interval 的空等
 * （live bands=6 × active 14s ≈ 70s）。</p>
 *
 * <p>本测试用反射调用私有 {@code sampleHeightsBanded}（不依赖 Minecraft 世界 / OpenCL），
 * 用「6 带 × 150ms 间隔若逐带计费需约 750ms、逐瓦片计费应 &lt;400ms」这一时间上界
 * 钉住「一个逻辑瓦片的多带只触发一次间隔闸」。</p>
 */
final class CoarseTerrainTileSubmitIntervalBillingTest {
    @Test
    void sharedCorridorTilesKeepBothEndpointsAndSkipFarCorners() {
        var id = net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld");
        var bounds = CoarseRegionBounds.aligned(id, -1280, -1280, 1280, 1280, 4);
        var line = new CoarseTerrainRegionSampler.Corridor(-1024, -1024, 1024, 1024);
        var one = CoarseTerrainRegionSampler.corridorTileKeys(bounds, 8, java.util.List.of(line), 256);
        var two = CoarseTerrainRegionSampler.corridorTileKeys(bounds, 8, java.util.List.of(line, line), 256);
        // 重叠路线只请求一次，负坐标端点和对角线中点仍能取到地形。
        assertEquals(one, two);
        assertTrue(one.contains(CoarseTerrainTileKey.forBlock(id, -1024, -1024, 4, 8)));
        assertTrue(one.contains(CoarseTerrainTileKey.forBlock(id, 1024, 1024, 4, 8)));
        assertTrue(one.contains(CoarseTerrainTileKey.forBlock(id, 0, 0, 4, 8)));
        org.junit.jupiter.api.Assertions.assertFalse(
                one.contains(CoarseTerrainTileKey.forBlock(id, 1024, -1024, 4, 8)));
        var wider = CoarseTerrainRegionSampler.corridorTileKeys(bounds, 8, java.util.List.of(line), 640);
        assertTrue(wider.size() > one.size() && wider.containsAll(one));
    }

    @Test
    void diameterDiskAddsSideTerrainWithoutLosingTheApproaches() {
        var id = net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld");
        var bounds = CoarseRegionBounds.aligned(id, -1536, -1536, 1536, 1536, 4);
        var line = new CoarseTerrainRegionSampler.Corridor(-1024, 0, 1024, 0);
        var narrow = CoarseTerrainRegionSampler.corridorTileKeys(bounds, 8, java.util.List.of(line), 256);
        var disk = CoarseTerrainRegionSampler.roadDiskTileKeys(bounds, 8, java.util.List.of(line), 256);
        // 侧方山腰在原路带之外。端点附近的旧瓦片也须保留，避免损失原村口。
        var side = CoarseTerrainTileKey.forBlock(id, -128, 896, 4, 8);
        org.junit.jupiter.api.Assertions.assertFalse(narrow.contains(side));
        assertTrue(disk.contains(side), "圆内的侧方走廊须进入粗规划地形");
        assertTrue(disk.containsAll(narrow));
        org.junit.jupiter.api.Assertions.assertFalse(disk.contains(CoarseTerrainTileKey.forBlock(id, 896, 896, 4, 8)));
    }

    @Test
    void singleRoadRetryExpandsBothEndsOnceAtEveryGridStep() {
        var id = net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld");
        var line = new CoarseTerrainRegionSampler.Corridor(817, -27, -1149, -371);
        var roads = java.util.List.of(line);
        for (int step : new int[]{1, 2, 4, 8, 12}) {
            var endpoints = CoarseRegionBounds.aligned(id, 817, -27, -1149, -371, step);
            for (int radius : new int[]{128, 640}) {
                // 旧入口先在规划层扩展两端。倒序、负坐标和非整步半径都要覆盖同一组瓦片。
                var expanded = CoarseRegionBounds.aligned(id, -1149 - radius, -371 - radius,
                        817 + radius, -27 + radius, step);
                var expected = CoarseTerrainRegionSampler.roadDiskBounds(expanded, roads, radius);
                var actual = CoarseTerrainRegionSampler.roadDiskBounds(endpoints, roads, radius);
                assertEquals(expected, actual);
                assertTrue(actual.contains(-1149 - radius, -371 - radius));
                assertTrue(actual.contains(817 + radius, -27 + radius));
            }
        }
    }

    @Test
    void frontierLoadsOnlyNewTilesAndKeepsTheSharedFirstPassIntact() {
        var id = net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld");
        var original = CoarseTerrainTileKey.forBlock(id, 0, 0, 4, 8);
        var measured = CoarseRegionBounds.aligned(id, 0, 0, 124, 124, 4);
        var baseTile = flatTile(original, 75);
        var base = new CoarseTerrainRegion(measured, 63, java.util.Map.of(original, baseTile));
        var missing = base.new MissingTiles(2);
        missing.note(4, 0);
        missing.note(-4, 0);
        missing.note(-8, 0);
        missing.note(128, 0);
        missing.note(0, 128);
        var west = CoarseTerrainTileKey.forBlock(id, -4, 0, 4, 8);
        var east = CoarseTerrainTileKey.forBlock(id, 128, 0, 4, 8);
        // 已有瓦片和同一瓦片的重复见证都不消费预算，补采视图只加入确有证据的两侧。
        assertEquals(java.util.List.of(west, east), missing.keys());
        var expanded = missing.join(java.util.Map.of(west, flatTile(west, 85), east, flatTile(east, 95)));
        assertEquals(75, expanded.height(4, 0));
        assertEquals(85, expanded.height(-4, 0));
        assertEquals(95, expanded.height(128, 0));
        org.junit.jupiter.api.Assertions.assertFalse(expanded.contains(0, 128));
        org.junit.jupiter.api.Assertions.assertFalse(base.contains(-4, 0));
        assertEquals(base.solveTerrain().tileRevisions().get(original), expanded.solveTerrain().tileRevisions().get(original));
    }

    @Test
    void clippedViewHidesOutsideTilesAndKeepsSparseHoles() {
        var id = net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld");
        var west = CoarseTerrainTileKey.forBlock(id, -4, 0, 4, 8);
        var east = CoarseTerrainTileKey.forBlock(id, 128, 0, 4, 8);
        var bounds = CoarseRegionBounds.aligned(id, -128, 0, 252, 124, 4);
        var terrain = new CoarseTerrainRegion(bounds, 63,
                java.util.Map.of(west, flatTile(west, 80), east, flatTile(east, 90)));
        var clipped = terrain.slice(0, 0, 156, 32);
        assertFalse(clipped.contains(-4, 0), "裁剪范围外即使存在瓦片也不能参与搜索");
        assertFalse(clipped.contains(4, 0), "裁剪范围内缺失的瓦片不能参与搜索");
        assertEquals(90, clipped.height(128, 0));
        clipped.dispose();
        assertEquals(90, terrain.height(128, 0));
    }

    private static CoarseTerrainTile flatTile(CoarseTerrainTileKey key, int height) {
        int samples = key.sampleWidth() * key.sampleHeight();
        var heights = new short[samples];
        java.util.Arrays.fill(heights, (short) height);
        return new CoarseTerrainTile(key, 63, key.sampleWidth(), key.sampleHeight(), heights,
                heights, new byte[samples]);
    }

    @Test
    void compactAndSparseViewsRespectTileIdentityHolesWaterAndRelease() {
        var id = net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld");
        var west = CoarseTerrainTileKey.forBlock(id, -1, -1, 4, 3);
        var east = CoarseTerrainTileKey.forBlock(id, 0, -1, 4, 3);
        var old = new CoarseTerrainTileKey(id, 1, -1, 3, 4, east.schemaVersion() + 1);
        var wrongStep = CoarseTerrainTileKey.forBlock(id, -1, 0, 8, 3);
        var water = flatTile(east, 63);
        java.util.Arrays.fill(water.oceanFloors(), (short) 56);
        java.util.Arrays.fill(water.flags(), CoarseTerrainTile.flags(true, true, false));
        var tiles = java.util.Map.of(west, flatTile(west, 80), east, water,
                old, flatTile(old, 100), wrongStep, flatTile(wrongStep, 90));
        for (int max : new int[]{52, 1_000_000}) {
            var bounds = CoarseRegionBounds.aligned(id, -44, -44, max, max, 4);
            var view = new CoarseTerrainRegion(bounds, 63, tiles);
            assertFalse(view.contains(-45, -4));
            assertEquals(80, view.height(-1, -1));
            assertEquals(56, view.oceanFloor(0, -1));
            assertEquals(water.sampleBundle(0, -1), view.sampleBundle(0, -1));
            assertTrue(view.isWaterBiome(0, -1));
            assertTrue(view.isRoutingWater(0, -1));
            assertTrue(view.isNearWater(-4, -4, 4));
            assertFalse(view.contains(48, -1));
            assertFalse(view.contains(-1, 0));
            assertFalse(view.isNearWater(0, 0, 4), "缺片的中心不能借邻片判水");
            view.dispose();
            assertFalse(view.contains(0, -1));
            assertFalse(view.isColumnWater(0, -1));
            assertEquals(63, view.height(-1, -1));
            assertNull(view.solveTerrain());
        }
    }

    @Test
    void firstBatchKeepsBothDisksBeyondTheRequestBoxAndDeduplicatesTheirTiles() {
        var id = net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld");
        var request = CoarseRegionBounds.aligned(id, -1024, 0, 1024, 256, 4);
        var north = new CoarseTerrainRegionSampler.Corridor(-1024, 0, 1024, 0);
        var south = new CoarseTerrainRegionSampler.Corridor(-1024, 256, 1024, 256);
        var southReverse = new CoarseTerrainRegionSampler.Corridor(1024, 256, -1024, 256);
        var roads = java.util.List.of(north, south, southReverse);
        var bounds = CoarseTerrainRegionSampler.roadDiskBounds(request, roads, 256);
        var tiles = CoarseTerrainRegionSampler.roadDiskTileKeys(bounds, 8, roads, 256);
        // 两个圆分别伸出请求框的南北边，端点互换也不能把重叠瓦片重复加入批次。
        assertTrue(bounds.contains(0, -1024));
        assertTrue(bounds.contains(0, 1280));
        assertTrue(tiles.contains(CoarseTerrainTileKey.forBlock(id, 0, -896, 4, 8)));
        assertTrue(tiles.contains(CoarseTerrainTileKey.forBlock(id, 0, 1152, 4, 8)));
        assertEquals(tiles, CoarseTerrainRegionSampler.roadDiskTileKeys(bounds, 8, roads.subList(0, 2), 256));
        assertEquals(tiles.size(), new java.util.HashSet<>(tiles).size());
    }

    private static final int BANDS = 6;
    private static final int INTERVAL_MS = 150;
    private static final int BILLED_ONCE_UPPER_BOUND_MS = 400;

    private Method sampleHeightsBanded;
    private Field lastGpuSubmit;

    @BeforeEach
    void setUp() throws Exception {
        // 把相位钉在 GAMEPLAY_IDLE：不开局、不 Chunky、无玩家活动。
        InitialGenManager.resetForServerStop();
        RuntimeLoadPolicy.setChunkyPreflightActive(false);
        RuntimePlayerActivity.reset();

        ConfigService.get().performance().setCoarseHeightBandCount(BANDS);
        ConfigService.get().performance().setRuntimeCoarseGpuMinIntervalMs(INTERVAL_MS);
        ConfigService.get().performance().setRuntimeCoarseGpuActiveMinIntervalMs(INTERVAL_MS);
        // 关闭 worker 占空比节流，避免 beforeBackgroundUnit 里混入每带约 20ms 的 sleep。
        ConfigService.get().performance().setThreadDutyCycle(100);

        sampleHeightsBanded = CoarseTerrainTileSampler.class.getDeclaredMethod(
                "sampleHeightsBanded",
                CoarseHeightBatchSampler.class, int.class, int.class, int.class, int.class, int.class);
        sampleHeightsBanded.setAccessible(true);

        lastGpuSubmit = Class.forName(
                "net.shiroha233.roadweaver.pathfinding.sampling.opencl.RuntimeCoarseGpuBudget")
                .getDeclaredField("LAST_GPU_SUBMIT");
        lastGpuSubmit.setAccessible(true);
        lastGpuSubmitAtomic().set(0L);
    }

    @AfterEach
    void tearDown() throws Exception {
        ConfigService.get().performance().setCoarseHeightBandCount(4);
        ConfigService.get().performance().setRuntimeCoarseGpuMinIntervalMs(1500);
        ConfigService.get().performance().setRuntimeCoarseGpuActiveMinIntervalMs(1500);
        ConfigService.get().performance().setThreadDutyCycle(50);
        if (lastGpuSubmit != null) {
            lastGpuSubmitAtomic().set(0L);
        }
    }

    @Test
    void multiBandTileChargesSubmitIntervalOnce() throws Exception {
        FakeGpuSampler sampler = new FakeGpuSampler();

        long startedAt = System.nanoTime();
        int[] heights = (int[]) sampleHeightsBanded.invoke(null, sampler, 0, 0, 4, 16, 48);
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;

        assertNotNull(heights, "banded sampling must return a result");
        assertEquals(16 * 48, heights.length, "result must cover the full expanded tile");
        assertEquals(BANDS, sampler.calls.get(), "a 6-band tile must submit exactly 6 bands");
        assertTrue(elapsedMs < BILLED_ONCE_UPPER_BOUND_MS,
                "one logical tile must bill the submit interval once, not per band; elapsedMs=" + elapsedMs);
        assertTrue(lastGpuSubmitAtomic().get() != 0L,
                "the tile must record its submit timestamp exactly once");
    }

    private AtomicLong lastGpuSubmitAtomic() throws Exception {
        return (AtomicLong) lastGpuSubmit.get(null);
    }

    private static final class FakeGpuSampler implements CoarseHeightBatchSampler {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public int[] sampleHeights(CoarseHeightBatchRequest request) {
            calls.incrementAndGet();
            return new int[Math.multiplyExact(request.sampleWidth(), request.sampleHeight())];
        }

        @Override
        public boolean isAccelerated() {
            return true;
        }
    }
}
