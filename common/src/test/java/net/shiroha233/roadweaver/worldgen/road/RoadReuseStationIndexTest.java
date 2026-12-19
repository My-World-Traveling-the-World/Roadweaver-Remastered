package net.shiroha233.roadweaver.worldgen.road;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 首末站语义直接断言，再对拍旧掩码；防止重复XZ在优化后悄悄改变跨度范围。 */
class RoadReuseStationIndexTest {
    @Test void duplicateXZPrefersNearestLayerBeforeBreakingTies() {
        var stations = List.of(at(0, 64, 0), at(-1, 64, -1), at(0, 80, 0),
                at(Integer.MIN_VALUE, 64, 0), at(Integer.MAX_VALUE, 64, Integer.MIN_VALUE));
        var index = new RoadReuseStationIndex(stations);
        assertEquals(0, index.first(new BlockPos(0, -60, 0)));
        assertEquals(0, index.last(new BlockPos(0, -60, 0)));
        assertEquals(2, index.first(new BlockPos(0, 79, 0)));
        assertEquals(0, index.first(new BlockPos(0, 72, 0)));
        assertEquals(0, index.last(new BlockPos(0, 72, 0)));
        assertEquals(1, index.first(new BlockPos(-1, 0, -1)));
        assertEquals(3, index.last(new BlockPos(Integer.MIN_VALUE, 0, 0)));
        assertEquals(4, index.first(new BlockPos(Integer.MAX_VALUE, 0, Integer.MIN_VALUE)));
        assertEquals(-1, index.first(new BlockPos(12, 64, 0)));
        assertEquals(-1, index.last(null));
    }

    @Test void oneLazyBuildServesAllHitsAndMisses() {
        var stations = new Counted(List.of(at(0, 64, 0), at(1, 64, 0), at(0, 65, 0)));
        var index = new RoadReuseStationIndex(stations);
        assertEquals(-1, index.first(null));
        assertEquals(0, stations.reads, "没有有效查询时不能提前扫描");
        for (int i = 0; i < 100; i++) {
            assertEquals(0, index.first(BlockPos.ZERO));
            assertEquals(0, index.last(BlockPos.ZERO));
            assertEquals(-1, index.first(new BlockPos(2, 0, 0)));
        }
        assertEquals(3, stations.reads, "命中和未命中均须复用同一张完整索引");
    }

    @Test void interruptedBuildCannotPublishPartialIndex() {
        var stations = new Counted(List.of(at(0, 64, 0), at(1, 64, 0)));
        stations.failOnce = true;
        var index = new RoadReuseStationIndex(stations);
        assertThrows(IllegalStateException.class, () -> index.first(BlockPos.ZERO));
        assertEquals(1, index.last(new BlockPos(1, 80, 0)));
        assertEquals(0, index.first(BlockPos.ZERO));
        assertEquals(4, stations.reads, "失败后的查询须重新完成全表，而非读半张缓存");
    }

    @Test void absentAndNullCentersAreNeverInventedAsOrigin() {
        var index = new RoadReuseStationIndex(Arrays.asList(null, new RoadSegmentPlacement(null, null),
                at(3, 64, 4)));
        assertEquals(-1, index.first(BlockPos.ZERO));
        assertEquals(2, index.first(new BlockPos(3, 90, 4)));
        assertEquals(2, index.last(new BlockPos(3, 90, 4)));
        assertEquals(-1, new RoadReuseStationIndex(List.of()).last(BlockPos.ZERO));
    }

    @Test void lowerBridgeDoesNotBlockUpperReturnTrip() {
        var stations = List.of(at(0, 64, 0), at(1, 64, 0), at(1, 80, 0), at(0, 80, 0));
        var spans = List.of(new RoadSpan(new BlockPos(1, 64, 0), new BlockPos(0, 64, 0), SpanType.BRIDGE));
        var road = new RoadData(3, 1, List.of(), List.of(), stations, spans, List.of(64, 64, 80, 80), 1, 2);
        boolean[] lower = {true, true, false, false};
        assertArrayEquals(lower, RoadChunkPlanCompiler.buildSpanMask(stations, spans, SpanType.BRIDGE));
        assertArrayEquals(lower, RoadPhysicalReuseNormalizer.physicalReuseBlocked(road, true));
    }

    @Test void legacyZeroHeightTiesUseTheSameRoadLegForKindAndCoverage() {
        var stations = List.of(at(0, 64, 0), at(1, 64, 0), at(1, 80, 0), at(0, 80, 0));
        var spans = List.of(new RoadSpan(BlockPos.ZERO, new BlockPos(1, 0, 0), SpanType.BRIDGE));
        var road = new RoadData(3, 1, List.of(), List.of(), stations, spans, List.of(64, 64, 80, 80), 1, 2);
        assertArrayEquals(new boolean[]{true, true, false, false}, RoadPhysicalReuseNormalizer.physicalReuseBlocked(road, true));
        assertEquals("[OTHER, OTHER, ORDINARY, ORDINARY]", Arrays.toString(RoadPhysicalReuseNormalizer.spanKinds(road)));
    }

    @Test void legacyZeroHeightMasksMatchFrozenForMixedTypesRepeatedStationsAndReversedEndpoints() {
        var random = new Random(78120);
        for (int run = 0; run < 200; run++) {
            var stations = new ArrayList<RoadSegmentPlacement>();
            for (int i = 0; i < 48; i++) stations.add(at(random.nextInt(12) - 6, 64 + i, 0));
            var spans = new ArrayList<RoadSpan>();
            for (var type : SpanType.values()) {
                spans.add(new RoadSpan(stations.get(random.nextInt(48)).middlePos().atY(0),
                        stations.get(random.nextInt(48)).middlePos().atY(0), type));
            }
            spans.add(new RoadSpan(new BlockPos(999, 64, 0), stations.getFirst().middlePos(), SpanType.BRIDGE));
            var road = new RoadData(1, 1, List.of(), List.of(), stations, spans,
                    Collections.nCopies(48, 64), 1, 2);
            // 冻结版阻挡用末站、分类用首站。反转输入输出单独计算统一首站后的阻挡预期。
            var reversed = new RoadData(1, 1, List.of(), List.of(), stations.reversed(), spans,
                    Collections.nCopies(48, 64), 1, 2);
            for (boolean blockReuse : List.of(false, true)) {
                assertArrayEquals(reverse(FrozenRoadPhysicalReuseNormalizer.physicalReuseBlocked(reversed, blockReuse)),
                        RoadPhysicalReuseNormalizer.physicalReuseBlocked(road, blockReuse));
                Object[] expected = FrozenRoadPhysicalReuseNormalizer.spanKinds(road, blockReuse);
                assertEquals(Arrays.asList(expected).toString(),
                        Arrays.toString(RoadPhysicalReuseNormalizer.spanKinds(road, blockReuse)));
            }
        }
    }

    private static boolean[] reverse(boolean[] values) {
        var result = new boolean[values.length];
        for (int i = 0; i < result.length; i++) result[i] = values[values.length - 1 - i];
        return result;
    }

    private static RoadSegmentPlacement at(int x, int y, int z) {
        var pos = new BlockPos(x, y, z);
        return new RoadSegmentPlacement(pos, List.of(pos));
    }

    private static final class Counted extends AbstractList<RoadSegmentPlacement> {
        final List<RoadSegmentPlacement> values;
        int reads;
        boolean failOnce;
        Counted(List<RoadSegmentPlacement> values) { this.values = values; }
        @Override public int size() { return values.size(); }
        @Override public RoadSegmentPlacement get(int index) {
            reads++;
            if (index == 1 && failOnce) {
                failOnce = false;
                throw new IllegalStateException("模拟索引读取中断，验证不能发布部分结果");
            }
            return values.get(index);
        }
    }
}
