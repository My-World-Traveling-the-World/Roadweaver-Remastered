/* 文件职责：BuildFrame 缓存的正确性测试 —— 重点是「发出去的副本不许和缓存串味」。 */
package net.shiroha233.roadweaver.pathlogic.construction;


import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;

import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeRangeCalculator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BuildFrame} 的测试。
 *
 * <h2>为什么这条「串味」测试是重点</h2>
 * <p>缓存的收益是省一次 O(站数) 计算；风险却是<b>把可变数组共享出去</b>。
 * {@code RangeResult} 里是 {@code boolean[]} 与 {@code List<int[]>}，
 * 区块生成会就地改这些掩码（比如按运行期水位把某段提升成桥）。</p>
 *
 * <p>如果缓存把同一份数组发两次，第二个区块就会读到被第一个区块改过的掩码 ——
 * 这种 bug 只在「同一片区域生成顺序特殊」时出现，几乎不可能靠试玩复现。
 * 所以这里必须显式验证：<b>改副本不影响缓存</b>。</p>
 */
final class BuildFrameTest {

    @BeforeEach
    void reset() {
        BuildFrame.clear();
    }

    private static List<RoadSegmentPlacement> stations(int n) {
        List<RoadSegmentPlacement> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            BlockPos p = new BlockPos(i, 64, 0);
            out.add(new RoadSegmentPlacement(p, List.of(p)));
        }
        return out;
    }

    @Test
    void frequentlyUsedFrameSurvivesColdKeysPastTheCapacityBoundary() {
        var road = List.copyOf(stations(1024));
        var spans = List.of(span(5, 99, SpanType.BRIDGE));
        var config = new ModConfig();
        config.bridge().setMaxLengthBlocks(0);
        var current = BuildFrame.of(63_001L, road, spans, config);
        var expected = current.copyForUser();
        var cold = List.copyOf(stations(4));
        int rebuilt = 0;
        for (int i = 0; i < 1100; i++) {
            BuildFrame.of(100_000L + i, cold, List.of(), config);
            var next = BuildFrame.of(63_001L, road, spans, config);
            if (next != current) {
                rebuilt++;
            }
            current = next;
        }
        System.out.printf("CACHE_HOT_STREAM cache=BuildFrame cold=1100 hotRebuilds=%d size=%d%n",
                rebuilt, BuildFrame.size());
        org.junit.jupiter.api.Assertions.assertArrayEquals(expected.isBridge(), current.isBridge());
        org.junit.jupiter.api.Assertions.assertArrayEquals(expected.skipSegments(), current.skipSegments());
        assertEquals(0, rebuilt, "不断访问的整路建造帧不能因冷键流整表失效");
        assertTrue(BuildFrame.size() <= 512);
    }

    @Test
    void concurrentFramesKeepTheirOwnInputAndRemainBounded() throws Exception {
        var source = List.copyOf(stations(16));
        var config = new ModConfig();
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var tasks = new ArrayList<java.util.concurrent.Callable<Void>>();
            for (int worker = 0; worker < 8; worker++) {
                int start = worker * 100;
                tasks.add(() -> {
                    for (int i = start; i < start + 100; i++) {
                        var spans = List.of(span(i % 4, 10, i % 2 == 0 ? SpanType.BRIDGE : SpanType.TUNNEL));
                        var actual = BuildFrame.of(200_000L + i, source, spans, config);
                        assertEquals(source.stream().map(RoadSegmentPlacement::middlePos).toList(),
                                actual.middlePositions());
                        var expected = BridgeRangeCalculator.compute(BridgeRangeCalculator.Settings.from(config),
                                actual.middlePositions(), spans);
                        org.junit.jupiter.api.Assertions.assertArrayEquals(expected.isBridge(), actual.isBridge());
                    }
                    return null;
                });
            }
            for (var result : workers.invokeAll(tasks)) {
                result.get();
            }
        }
        assertTrue(BuildFrame.size() <= 512);
    }

    @Test
    void failedReplacementKeepsThePreviouslyComputedFrame() {
        var source = List.copyOf(stations(16));
        var config = new ModConfig();
        var first = BuildFrame.of(250_000L, source, List.of(), config);
        var invalid = new ArrayList<>(source);
        invalid.set(5, new RoadSegmentPlacement(null, List.of()));
        assertThrows(NullPointerException.class,
                () -> BuildFrame.of(250_000L, invalid, List.of(), config));
        assertSame(first, BuildFrame.of(250_000L, source, List.of(), config),
                "替换计算失败不得丢掉此前仍可供原道路复用的建造帧");
    }

    @Test
    void 同一条路只算一次() {
        BuildFrame.Frames a = BuildFrame.of(1234L, stations(10), List.of(), null);
        BuildFrame.Frames b = BuildFrame.of(1234L, stations(10), List.of(), null);
        assertSame(a, b, "case=cache-hit-same-instance");
        assertEquals(1, BuildFrame.size(), "case=one-entry");
        assertEquals(10, a.middlePositions().size(), "case=stations");
    }

    @Test
    void cachedLampSpacingPreservesLegacyChoicesForIrregularStationOrder() {
        // 斜线、逆序和重合站能区分水平里程、站号、Y 差与取整后的长度。
        List<BlockPos> points = new ArrayList<>();
        int x = -230, z = -17;
        for (int i = 0; i < 257; i++) {
            x += (i % 5 == 0 ? -2 : i % 2);
            z += (i % 7 == 0 ? 0 : i % 3);
            points.add(new BlockPos(x, 40 + i % 31, z));
        }
        for (List<BlockPos> ordered : List.of(points, points.reversed())) {
            var road = ordered.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
            var metrics = BuildFrame.of(703L, road, List.of(), null).stationSpacing();
            for (int spacing : new int[]{0, 4, 13, 39, 256}) {
                int lamps = 0;
                for (int i = 0; i < ordered.size(); i++) {
                    boolean isLamp = metrics.nearestToMultiple(i, spacing);
                    assertEquals(legacyLampChoice(ordered, i, spacing), isLamp,
                            "spacing=" + spacing + " station=" + i);
                    if (isLamp) lamps++;
                }
                assertTrue(lamps > 0, "每档间距都必须产生候选");
                // 一格间距会选中所有内点；大间距才需要证明对照也包含普通站。
                if (spacing > 1) assertTrue(lamps < ordered.size() - 2, "必须也有普通站");
            }
        }

        // 目标 5 两边的 4 / 6 站原来都可以放灯，不能改成只选其一。
        var tiedRoad = List.of(0, 4, 6, 10).stream().map(at -> {
            BlockPos p = new BlockPos(at, 64, 0);
            return new RoadSegmentPlacement(p, List.of(p));
        }).toList();
        var tied = BuildFrame.of(704L, tiedRoad, List.of(), null).stationSpacing();
        assertTrue(tied.nearestToMultiple(1, 5));
        assertTrue(tied.nearestToMultiple(2, 5));
    }

    /** 重放迁移前每个候选从路头重新累加的判定，作为独立对照。 */
    private static boolean legacyLampChoice(List<BlockPos> positions, int index, int interval) {
        if (index <= 0 || index >= positions.size() - 1) return false;
        int spacing = Math.max(1, interval);
        double current = 0.0D;
        for (int i = 1; i <= index; i++) {
            current += fixtureDistance(positions.get(i - 1), positions.get(i));
        }
        double previous = current - fixtureDistance(positions.get(index - 1), positions.get(index));
        double next = current + fixtureDistance(positions.get(index), positions.get(index + 1));
        long bucket = Math.round(current / spacing);
        if (bucket <= 0L) return false;
        double target = bucket * (double) spacing;
        return Math.abs(current - target) <= Math.abs(previous - target)
                && Math.abs(current - target) <= Math.abs(next - target);
    }

    private static double fixtureDistance(BlockPos a, BlockPos b) {
        double dx = b.getX() - a.getX();
        double dz = b.getZ() - a.getZ();
        return Math.sqrt(dx * dx + dz * dz);
    }

    @Test
    void 发出去的副本可以随便改且不影响缓存() {
        BuildFrame.Frames frames = BuildFrame.of(77L, stations(8), List.of(), null);

        BridgeRangeCalculator.RangeResult copy1 = frames.copyForUser();
        assertFalse(copy1.isBridge()[0], "case=initial-false");
        copy1.isBridge()[0] = true;                     // 模拟区块生成就地改掩码
        copy1.skipSegments()[3] = true;

        BridgeRangeCalculator.RangeResult copy2 = BuildFrame.of(77L, stations(8), List.of(), null)
                .copyForUser();
        assertFalse(copy2.isBridge()[0], "case=cache-not-polluted-bridge");
        assertFalse(copy2.skipSegments()[3], "case=cache-not-polluted-skip");
        assertNotSame(copy1.isBridge(), copy2.isBridge(), "case=distinct-arrays");
    }

    @Test
    void 不同指纹是不同的条目() {
        BuildFrame.Frames a = BuildFrame.of(1L, stations(5), List.of(), null);
        BuildFrame.Frames b = BuildFrame.of(2L, stations(5), List.of(), null);
        assertNotSame(a, b, "case=distinct-fingerprint");
        assertEquals(2, BuildFrame.size(), "case=two-entries");
    }

    @Test
    void 清空后重新计算() {
        BuildFrame.Frames a = BuildFrame.of(9L, stations(4), List.of(), null);
        BuildFrame.clear();
        assertEquals(0, BuildFrame.size(), "case=cleared");
        BuildFrame.Frames b = BuildFrame.of(9L, stations(4), List.of(), null);
        assertNotSame(a, b, "case=recomputed");
        assertTrue(b.middlePositions().size() == 4, "case=content-intact");
    }

    @Test
    void 中心线列表是不可变的() {
        // PathFeature 全程只读它，但「只读」应当是**被强制**的，不能靠约定。
        BuildFrame.Frames frames = BuildFrame.of(555L, stations(6), List.of(), null);
        List<net.minecraft.core.BlockPos> centers = frames.middlePositions();
        assertEquals(6, centers.size(), "case=size");
        assertThrows(UnsupportedOperationException.class,
                () -> centers.add(new net.minecraft.core.BlockPos(99, 64, 99)),
                "case=unmodifiable-add");
        assertThrows(UnsupportedOperationException.class,
                () -> centers.set(0, new net.minecraft.core.BlockPos(99, 64, 99)),
                "case=unmodifiable-set");
    }

    @Test
    void 桥区间里的int数组也是深拷贝() {
        // 打开桥配置并先断言区间非空，才能实际污染一份副本，避免空循环放过浅拷贝。
        var cfg = new ModConfig();
        var spans = List.of(span(2, 5, SpanType.BRIDGE));
        var frames = BuildFrame.of(777L, stations(8), spans, cfg);
        var first = frames.copyForUser();
        assertEquals(1, first.mergedRanges().size());
        first.mergedRanges().getFirst()[0] = 999;
        var second = BuildFrame.of(777L, stations(8), spans, cfg).copyForUser();
        assertEquals(1, second.mergedRanges().size());
        assertEquals(2, second.mergedRanges().getFirst()[0]);
    }

    @Test
    void 同旧标量的两套桥参数不能串掩码() {
        // 两个值都合法；旧乘 31 键将 (100,32) 和 (101,1) 压成同一数。
        ModConfig joined = new ModConfig();
        joined.bridge().setMaxLengthBlocks(100);
        joined.bridge().setMergeGap(32);
        ModConfig separate = new ModConfig();
        separate.bridge().setMaxLengthBlocks(101);
        separate.bridge().setMergeGap(1);
        var spans = List.of(span(0, 2, SpanType.BRIDGE), span(6, 8, SpanType.BRIDGE));
        var road = stations(12);
        assertEquals(1, BuildFrame.of(90L, road, spans, joined).copyForUser().mergedRanges().size());
        var hot = BuildFrame.of(90L, road, spans, separate).copyForUser();
        assertEquals(2, hot.mergedRanges().size());
        assertFalse(hot.isBridge()[4], "中间的陆地不能继承已合并成桥的缓存");
    }

    @Test
    void 无方向道路键的反向站序必须重映射桥下标() {
        var road = stations(12);
        var spans = List.of(span(0, 2, SpanType.BRIDGE));
        var cfg = new ModConfig();
        assertTrue(BuildFrame.of(91L, road, spans, cfg).copyForUser().isBridge()[0]);

        // 模拟存储同一个无方向指纹，掩码应该随正反站序反转。
        var reverse = BuildFrame.of(91L, road.reversed(), spans, cfg);
        assertEquals(road.getLast().middlePos(), reverse.middlePositions().getFirst());
        assertFalse(reverse.copyForUser().isBridge()[0]);
        assertTrue(reverse.copyForUser().isBridge()[11]);
    }

    private static RoadSpan span(int from, int to, SpanType type) {
        return new RoadSpan(new BlockPos(from, 64, 0), new BlockPos(to, 64, 0), type);
    }

    @Test
    void 保护缺口两侧桥跨各自符合限长时允许发布() {
        var cfg = new ModConfig();
        cfg.bridge().setMaxLengthBlocks(8);
        cfg.bridge().setMergeGap(32);
        cfg.bridge().setUseBuoysInstead(false);
        var bridge = span(0, 20, SpanType.BRIDGE);
        var gaps = List.of(bridge, span(8, 12, SpanType.PROTECTED_GAP));
        var line = stations(21);
        try (var ignored = ConfigService.useRouteSettings(cfg.snapshot())) {
            // 连续二十格桥仍超过八格上限，缺口只终止自身覆盖的施工区间。
            var continuous = new RoadData(1, 0, List.of(), List.of(), line, List.of(bridge),
                    line.stream().map(s -> s.middlePos().getY()).toList(), 1L, 2L);
            assertEquals("bridge-over-length-limit", RoadDataValidator.validateForPublication(continuous).reason());
            for (var ordered : List.of(line, line.reversed())) {
                var road = new RoadData(1, 0, List.of(), List.of(), ordered, gaps,
                        ordered.stream().map(s -> s.middlePos().getY()).toList(), 1L, 2L);
                assertTrue(RoadDataValidator.validateForPublication(road).valid(),
                        "两侧各七格的实际桥跨应能发布");
                var frame = BuildFrame.of(900L, ordered, gaps, cfg);
                assertEquals(-1, frame.firstSkippedStation());
                assertEquals(2, frame.mergedRanges().size(), "最大合并间距也不能重新跨过保护缺口");
                for (int i = 0; i < ordered.size(); i++) {
                    int x = ordered.get(i).middlePos().getX();
                    assertEquals(x < 8 || x > 12, frame.isBridge()[i], "x=" + x);
                }
            }
        }
    }

    @Test
    void 缺口外的超长桥仍按各自区间拒建() {
        var cfg = new ModConfig();
        cfg.bridge().setMaxLengthBlocks(8);
        cfg.bridge().setUseBuoysInstead(false);
        var spans = List.of(span(0, 20, SpanType.BRIDGE), span(15, 14, SpanType.PROTECTED_GAP));
        var result = BuildFrame.of(901L, stations(21), spans, cfg).copyForUser();
        assertEquals(1, result.mergedRanges().size());
        assertEquals(16, result.mergedRanges().getFirst()[0]);
        assertEquals(20, result.mergedRanges().getFirst()[1]);
        for (int i = 0; i <= 20; i++) {
            assertEquals(i <= 13, result.skipSegments()[i], "超长左侧桥应独立拒建，station=" + i);
            assertEquals(i >= 16, result.isBridge()[i], "合规右侧桥应独立保留，station=" + i);
        }
    }

    @Test
    void 全桥为缺口时不产生桥体也不产生限长拒建() {
        var cfg = new ModConfig();
        cfg.bridge().setMaxLengthBlocks(8);
        var spans = List.of(span(0, 20, SpanType.BRIDGE), span(20, 0, SpanType.PROTECTED_GAP));
        var result = BuildFrame.of(902L, stations(21), spans, cfg);
        assertTrue(result.mergedRanges().isEmpty());
        assertEquals(-1, result.firstSkippedStation());
        for (boolean bridge : result.isBridge()) assertFalse(bridge);
    }

    @Test
    void 同中心线桥改隧道不得复用旧桥掩码() {
        // 回归钉子：RoadFingerprint 只看中心线；若 BuildFrame 的键不额外纳入 spans，
        // 两次调用会拿到同一 Frames，第二条的 isBridge 会被第一条污染。
        ModConfig cfg = new ModConfig();
        BuildFrame.Frames bridge = BuildFrame.of(888L, stations(8),
                List.of(span(2, 5, SpanType.BRIDGE)), cfg);
        BuildFrame.Frames tunnel = BuildFrame.of(888L, stations(8),
                List.of(span(2, 5, SpanType.TUNNEL)), cfg);

        assertNotSame(bridge, tunnel, "case=span-type-is-part-of-key");
        assertTrue(bridge.copyForUser().isBridge()[2], "case=bridge-mask-present");
        assertFalse(tunnel.copyForUser().isBridge()[2], "case=tunnel-must-not-inherit-bridge");
        assertEquals(2, BuildFrame.size(), "case=distinct-span-content");
    }

    @Test
    void 同类型跨度改起止坐标也必须换缓存条目() {
        ModConfig cfg = new ModConfig();
        BuildFrame.Frames first = BuildFrame.of(889L, stations(10),
                List.of(span(2, 4, SpanType.BRIDGE)), cfg);
        BuildFrame.Frames moved = BuildFrame.of(889L, stations(10),
                List.of(span(6, 8, SpanType.BRIDGE)), cfg);

        assertNotSame(first, moved, "case=span-coordinates-are-part-of-key");
        assertTrue(first.copyForUser().isBridge()[2], "case=old-range-present");
        assertFalse(moved.copyForUser().isBridge()[2], "case=moved-range-dropped-old-station");
        assertTrue(moved.copyForUser().isBridge()[6], "case=moved-range-present");
    }
}
