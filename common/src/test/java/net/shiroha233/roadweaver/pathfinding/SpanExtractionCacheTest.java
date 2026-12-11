package net.shiroha233.roadweaver.pathfinding;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SpanExtractionCacheTest {
    private static final BlockPos START = new BlockPos(0, 64, 0);
    private static final BlockPos END = new BlockPos(8, 64, 0);

    @Test
    void reusesEquivalentInputAndReturnsIndependentLists() {
        var cache = new PathSpanExtractor.ReuseCache();
        var terrainCache = new TerrainSamplingCache();
        var input = input(terrainCache, List.of(START, END), settings(3));
        var calls = new AtomicInteger();
        var extracted = List.of(new RoadSpan(START, END, SpanType.BRIDGE));

        var first = cache.getOrExtract(input, () -> {
            calls.incrementAndGet();
            return extracted;
        });
        first.clear();
        var second = cache.getOrExtract(input(terrainCache, List.of(new BlockPos(0, 64, 0), END), settings(3)), () -> {
            calls.incrementAndGet();
            return List.of();
        });

        assertEquals(1, calls.get());
        assertEquals(extracted, second);
    }

    @Test
    void reextractsWhenGeometrySettingsOrTerrainCacheGenerationChanges() {
        var cache = new PathSpanExtractor.ReuseCache();
        var terrainCache = new TerrainSamplingCache();
        var calls = new AtomicInteger();
        var initial = input(terrainCache, List.of(START, END), settings(3));
        cache.getOrExtract(initial, () -> extraction(calls));
        cache.getOrExtract(input(terrainCache, List.of(START, new BlockPos(8, 65, 0)), settings(3)),
                () -> extraction(calls));
        cache.getOrExtract(input(terrainCache, List.of(START, END), settings(4)), () -> extraction(calls));

        terrainCache.clear();
        cache.getOrExtract(input(terrainCache, List.of(START, END), settings(3)), () -> extraction(calls));

        assertEquals(4, calls.get());
    }

    @Test
    void reextractsWhenOnlyTheFullFootprintChanges() {
        var cache = new PathSpanExtractor.ReuseCache();
        var terrainCache = new TerrainSamplingCache();
        var calls = new AtomicInteger();
        var captured = settings(3);
        cache.getOrExtract(input(terrainCache, List.of(START, END), captured), () -> extraction(calls));
        var geometry = List.of(
                new PathSpanExtractor.ReuseCache.SegmentInput(START, List.of(START, START.offset(0, 0, 1))),
                new PathSpanExtractor.ReuseCache.SegmentInput(END, List.of(END)));
        var widened = new PathSpanExtractor.ReuseCache.InputVersion(geometry, captured, null, terrainCache,
                terrainCache.generation(), null, null, 63, false, false);
        cache.getOrExtract(widened, () -> extraction(calls));
        cache.getOrExtract(widened, () -> { throw new AssertionError("完整路幅相同时应命中现有提取结果"); });
        assertEquals(2, calls.get(), "中心线不变而路幅改变时需要重新提取");
    }

    @Test
    void reextractsWhenStreamsSessionDegrades() {
        var cache = new PathSpanExtractor.ReuseCache();
        var terrainCache = new TerrainSamplingCache();
        var calls = new AtomicInteger();

        cache.getOrExtract(input(terrainCache, List.of(START, END), settings(3), false),
                () -> extraction(calls));
        cache.getOrExtract(input(terrainCache, List.of(START, END), settings(3), true),
                () -> extraction(calls));

        assertEquals(2, calls.get());
    }

    @Test
    void failedExtractionDoesNotReplaceTheReusableResult() {
        var cache = new PathSpanExtractor.ReuseCache();
        var terrainCache = new TerrainSamplingCache();
        var initial = input(terrainCache, List.of(START, END), settings(3));
        var changed = input(terrainCache, List.of(START, END), settings(4));
        var span = new RoadSpan(START, END, SpanType.BRIDGE);
        cache.getOrExtract(initial, () -> List.of(span));

        assertThrows(IllegalStateException.class,
                () -> cache.getOrExtract(changed, () -> { throw new IllegalStateException("sampling failed"); }));
        assertEquals(List.of(span), cache.getOrExtract(initial,
                () -> { throw new AssertionError("the previous version should remain reusable"); }));
        assertEquals(List.of(), cache.getOrExtract(changed, List::of));
    }

    @Test
    void inputChangeDuringExtractionDoesNotPublishAReusableVersion() {
        var cache = new PathSpanExtractor.ReuseCache();
        var terrainCache = new TerrainSamplingCache();
        var beforeClear = input(terrainCache, List.of(START, END), settings(3));
        var calls = new AtomicInteger();

        cache.getOrExtract(beforeClear, () -> {
            calls.incrementAndGet();
            terrainCache.clear();
            return List.of();
        });
        cache.getOrExtract(input(terrainCache, List.of(START, END), settings(3)), () -> extraction(calls));

        assertEquals(2, calls.get());
    }

    private static List<RoadSpan> extraction(AtomicInteger calls) {
        calls.incrementAndGet();
        return List.of();
    }

    private static PathSpanExtractor.ReuseCache.InputVersion input(TerrainSamplingCache cache,
            List<BlockPos> centers, PathSpanExtractor.InputSettings settings) {
        return input(cache, centers, settings, false);
    }

    private static PathSpanExtractor.ReuseCache.InputVersion input(TerrainSamplingCache cache,
            List<BlockPos> centers, PathSpanExtractor.InputSettings settings, boolean streamsFailed) {
        var geometry = centers.stream().map(center -> new PathSpanExtractor.ReuseCache.SegmentInput(center, List.of(center))).toList();
        return new PathSpanExtractor.ReuseCache.InputVersion(geometry, settings, null, cache, cache.generation(),
                null, null, 63, false, streamsFailed);
    }

    private static PathSpanExtractor.InputSettings settings(int shortCrossingWidth) {
        return new PathSpanExtractor.InputSettings(3, true, 6, 2, shortCrossingWidth, 6);
    }
}
