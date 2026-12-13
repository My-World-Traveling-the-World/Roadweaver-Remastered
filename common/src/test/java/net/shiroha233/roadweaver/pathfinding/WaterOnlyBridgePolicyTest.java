/* 文件职责：验证桥涵跨度的水样、配置快照、岸侧扩展和干洼地分类。 */
package net.shiroha233.roadweaver.pathfinding;

import dev.streamsreflowing.api.RiverPlanApi;
import net.minecraft.core.BlockPos;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.shiroha233.roadweaver.compat.StreamsSamplingFixture;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PlanningConfig.TerrainProfileMode;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;

import java.util.List;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 验证桥涵按完整路幅、水深与水平宽度分类，并核对配置快照和河湖故障回退。 */
public final class WaterOnlyBridgePolicyTest {
    private WaterOnlyBridgePolicyTest() {}

    /** 表面高度（centers 与 targetY 的基准）。 */
    private static final int SURFACE = 64;

    @Test
    void specialSpanMaskReusesOneIndexAndKeepsStackedLayersAfterCodec() {
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0),
                new BlockPos(3, 64, 0), new BlockPos(4, 64, 0), new BlockPos(4, 68, 1), new BlockPos(4, 72, 2),
                new BlockPos(4, 76, 3), new BlockPos(4, 80, 4), new BlockPos(3, 80, 4), new BlockPos(2, 80, 4),
                new BlockPos(2, 80, 3), new BlockPos(2, 80, 2), new BlockPos(2, 80, 1), new BlockPos(2, 80, 0));
        var spans = List.of(new RoadSpan(centers.get(0), centers.get(4), SpanType.BRIDGE),
                new RoadSpan(centers.get(6), centers.get(8), SpanType.NETWORK_REUSE),
                new RoadSpan(centers.get(10), centers.get(14), SpanType.PROTECTED_GAP));
        var counted = new CountedCenters(centers);

        var mask = FillBridgeExtender.specialSpanMask(spans, counted);

        assertEquals(centers.size(), counted.reads, "同轮多跨度只能读取一遍中心建立索引");
        for (int i = 0; i < mask.length; i++) {
            assertEquals(i != 5 && i != 9, mask[i], "站=" + i);
        }
        var placements = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.atY(0)))).toList();
        var road = new RoadData(5, 0, List.of(), List.of(), placements, spans,
                centers.stream().map(BlockPos::getY).toList(), 17, 42);
        var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, road).getOrThrow();
        var reopened = RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow();
        assertEquals(road, reopened);
        var reopenedCenters = new CountedCenters(reopened.roadSegmentList().stream()
                .map(RoadSegmentPlacement::middlePos).toList());
        assertArrayEquals(mask, FillBridgeExtender.specialSpanMask(reopened.spans(), reopenedCenters));
        assertEquals(centers.size(), reopenedCenters.reads);

        var unused = new CountedCenters(centers);
        FillBridgeExtender.specialSpanMask(List.of(new RoadSpan(centers.get(0), centers.get(4), SpanType.JUNCTION_ANCHOR)), unused);
        assertEquals(0, unused.reads, "没有相关跨度时不分配整路索引");
    }

    @Test
    void corridorExtensionReusesOneIndexAndKeepsUnchangedBridges() throws Exception {
        var centers = line(40);
        var spans = List.of(new RoadSpan(centers.get(3), centers.get(7), SpanType.BRIDGE),
                new RoadSpan(centers.get(20), centers.get(25), SpanType.BRIDGE));
        var counted = new CountedCenters(centers);

        assertEquals(spans, extendWithDryBanks(spans, counted));

        assertEquals(centers.size(), counted.reads, "多个既有桥接岸只建立一个全路索引");
        var unused = new CountedCenters(centers);
        var tunnels = List.of(new RoadSpan(centers.get(3), centers.get(7), SpanType.TUNNEL));
        assertEquals(tunnels, extendWithDryBanks(tunnels, unused));
        assertEquals(0, unused.reads, "无桥的兼容入口无须建立索引");
        var drifted = List.of(new RoadSpan(centers.get(3).below(4), centers.get(7).below(4), SpanType.BRIDGE));
        assertEquals(drifted, extendWithDryBanks(drifted, centers), "既有同列高程漂移仍按原接岸回退");
    }

    @Test
    void bridgeIndexKeepsTemporaryHintLayersAndRejectsMissingReferences() throws Exception {
        var original = List.of(new BlockPos(0, 150, 0), new BlockPos(4, 150, 0), new BlockPos(4, 150, 4),
                new BlockPos(2, 150, 4), new BlockPos(2, 150, 0));
        var centers = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.densifyStationGaps(original, 1);
        var upper = new RoadSpan(original.get(3), original.get(4), SpanType.BRIDGE);
        var mask = FillBridgeExtender.specialSpanMask(List.of(upper), centers);
        for (int i = 0; i < mask.length; i++) {
            assertEquals(i >= 10, mask[i], "临时上层端点不能落到前方新站，站=" + i);
        }
        assertEquals(List.of(upper), extendWithDryBanks(List.of(upper), centers));
        var unresolved = new RoadSpan(original.get(3), new BlockPos(2, 150, 0), SpanType.BRIDGE);
        assertThrows(ProfileConflict.Rejected.class, () -> FillBridgeExtender.specialSpanMask(List.of(unresolved), centers));
        var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> extendWithDryBanks(List.of(unresolved), centers));
        assertInstanceOf(ProfileConflict.Rejected.class, failure.getCause());
        assertArrayEquals(new boolean[]{true, true, true}, FillBridgeExtender.specialSpanMask(
                List.of(new RoadSpan(new BlockPos(0, 60, 0), new BlockPos(2, 60, 0), SpanType.CULVERT)),
                line(3)), "掩码定位也保留同列漂移回退");
    }

    private static Object extendWithDryBanks(List<RoadSpan> spans, List<BlockPos> centers) throws Exception {
        var columnType = Class.forName(FillBridgeExtender.class.getName() + "$BankColumn");
        var dry = java.util.Arrays.stream(columnType.getEnumConstants())
                .filter(value -> value.toString().equals("DRY")).findFirst().orElseThrow();
        var method = FillBridgeExtender.class.getDeclaredMethod("extendBridgesIntoCorridor",
                List.class, List.class, IntFunction.class);
        method.setAccessible(true);
        return method.invoke(null, spans, centers, (IntFunction<Object>) ignored -> dry);
    }

    private static final class CountedCenters extends AbstractList<BlockPos> {
        private final List<BlockPos> values;
        private int reads;

        private CountedCenters(List<BlockPos> values) {
            this.values = values;
        }

        @Override
        public BlockPos get(int index) {
            reads++;
            return values.get(index);
        }

        @Override
        public int size() {
            return values.size();
        }
    }

    @Test void rejectsIsolatedPeakAndOneSidedCliffButCrossesADeepNotch() {
        // 落差形状相同，但孤峰在岸外立即下降，不能冒充连续的岸。
        int[] peak = {70,70,70,70,97,70,70,70,70,70,70};
        int[] fakeBanks = {70,70,97,97,70,70,70,97,97,70,70};
        int[] cliff = {95,95,95,95,10,10,10,10,10,10,10};
        int[] notch = {95,95,95,95,-32,-32,-32,99,99,99,99};
        var path = IntStream.range(0, notch.length).mapToObj(i -> new BlockPos(i, 0, 0)).toList();
        var clear = new boolean[notch.length];
        assertTrue(ShortCrossingGeometry.dryNotches(path, peak, 6, clear, 12).isEmpty());
        assertTrue(ShortCrossingGeometry.dryNotches(path, fakeBanks, 6, clear, 12).isEmpty());
        assertTrue(ShortCrossingGeometry.dryNotches(path, cliff, 6, clear, 12).isEmpty());
        assertEquals(List.of(new ShortCrossingGeometry.Notch(3, 7)),
                ShortCrossingGeometry.dryNotches(path, notch, 6, clear, 12));
    }

    @Test void fullWetWidthDecidesShortSpanEvenWithDeepMiddle() {
        var path = line(51);
        var segments = path.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var streams = StreamsSamplingFixture.open((x, z) -> {
            if (x >= 7 && x <= 10 || x >= 20 && x <= 36 || x >= 47) {
                int depth = x == 9 || x == 26 ? 42 : 2;
                return new RiverPlanApi.Column(true, true, 59, 59 - depth, 0.0, 6.0);
            }
            return StreamsSamplingFixture.NO_RIVER;
        }, (x, z) -> StreamsSamplingFixture.NO_LAKE);
        var samples = new PathSpanExtractor.WaterSamples(null, null, new WetReach(0), null, Map.of(), streams);
        var selected = new ArrayList<RoadSpan>();
        PathSpanExtractor.collectBridgeSpans(selected, segments, path, samples,
                new PathSpanExtractor.InputSettings(4, true, 6, 2, 12, 6));

        // 前两段只在中间一列变深，末段直到路线终点都浅，须独立按涵洞收尾。
        assertEquals(List.of(SpanType.ROAD_CROSSING, SpanType.BRIDGE, SpanType.CULVERT),
                selected.stream().map(RoadSpan::type).toList());
        assertEquals(new RoadSpan(path.get(47), path.getLast(), SpanType.CULVERT), selected.getLast());
    }

    @Test void changingConfiguredWidthReclassifiesTheSameDeepWaterInProduction() {
        var config = net.shiroha233.roadweaver.config.ConfigService.get().planning();
        int saved = config.shortCrossingMaxWidthBlocks();
        var terrain = new WetReach(16);
        var centers = IntStream.range(0, 24).mapToObj(x -> new BlockPos(x, terrain.height(x, 0), 0)).toList();
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        try {
            // 两个方向的干岸都已取证，改变门槛是本夹具唯一改变的输入。
            for (int limit : new int[]{15, 16}) {
                config.setShortCrossingMaxWidthBlocks(limit);
                var spans = new ArrayList<RoadSpan>();
                PathSpanExtractor.collectBridgeSpans(spans, segments, centers,
                        new PathSpanExtractor.WaterSamples(null, null, terrain, null, Map.of(), null),
                        PathSpanExtractor.InputSettings.capture(4));
                assertEquals(List.of(new RoadSpan(centers.get(3), centers.get(20),
                        limit == 15 ? SpanType.BRIDGE : SpanType.ROAD_CROSSING)), spans);
            }
        } finally {
            config.setShortCrossingMaxWidthBlocks(saved);
        }
    }

    @Test void actualWaterSpanCollectionReachesBothStableBanksInEitherDirection() {
        for (int width : new int[]{4, 16}) {
            var terrain = new WetReach(width);
            var forward = IntStream.range(0, width + 8)
                    .mapToObj(x -> new BlockPos(x, terrain.height(x, 0), 0)).toList();
            for (var centers : List.of(forward, forward.reversed())) {
                var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
                var spans = new ArrayList<RoadSpan>();
                // 旱岸各四站，湿段结束时仅走到第一站。调用正式提取入口，避免预填夹具直接绕开扫描顺序。
                PathSpanExtractor.collectBridgeSpans(spans, segments, centers,
                        new PathSpanExtractor.WaterSamples(null, null, terrain, null, Map.of(), null),
                        PathSpanExtractor.InputSettings.capture(4));
                assertEquals(List.of(new RoadSpan(centers.get(3), centers.get(width + 4),
                        width == 4 ? SpanType.ROAD_CROSSING : SpanType.BRIDGE)), spans);
            }
        }
    }

    @Test void routeRetainsBridgeDepthAndCulvertPolicyThroughSpanRebuilds() {
        var settings = ConfigService.captureRouteSettings();
        settings.planning().setTerrainProfileMode(TerrainProfileMode.BRIDGE_FIRST);
        settings.roadAppearance().setCulvertEnabled(false);
        settings.roadAppearance().setCulvertMaxWaterDepth(3);
        var baseline = PathSpanExtractor.InputSettings.capture(4);
        try (var scope = ConfigService.useRouteSettings(settings)) {
            var rebuilt = PathSpanExtractor.InputSettings.capture(4);
            assertEquals(1, rebuilt.effectiveBridgeMinWaterDepth());
            assertFalse(rebuilt.culvertEnabled());
            assertEquals(3, rebuilt.culvertMaxWaterDepth());
        }
        assertEquals(baseline, PathSpanExtractor.InputSettings.capture(4));
    }

    @Test void capturedBridgeSettingsSurviveLaterConfigurationChanges() {
        var planning = net.shiroha233.roadweaver.config.ConfigService.get().planning();
        int saved = planning.shortCrossingMaxWidthBlocks();
        var terrain = new WetReach(16);
        var centers = IntStream.range(0, 24).mapToObj(x -> new BlockPos(x, terrain.height(x, 0), 0)).toList();
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var water = new PathSpanExtractor.WaterSamples(null, null, terrain, null, Map.of(), null);
        try {
            planning.setShortCrossingMaxWidthBlocks(15);
            var captured = PathSpanExtractor.InputSettings.capture(4);
            planning.setShortCrossingMaxWidthBlocks(16);
            var original = new ArrayList<RoadSpan>();
            PathSpanExtractor.collectBridgeSpans(original, segments, centers, water, captured);
            assertEquals(List.of(new RoadSpan(centers.get(3), centers.get(20), SpanType.BRIDGE)), original,
                    "同一批提取沿用已经捕获的桥涵配置");
            var next = new ArrayList<RoadSpan>();
            PathSpanExtractor.collectBridgeSpans(next, segments, centers, water, PathSpanExtractor.InputSettings.capture(4));
            assertEquals(List.of(new RoadSpan(centers.get(3), centers.get(20), SpanType.ROAD_CROSSING)), next,
                    "下一批提取使用新的配置快照");
        } finally {
            planning.setShortCrossingMaxWidthBlocks(saved);
        }
    }

    @Test void fullFootprintWaterSamplingKeepsSideColumnsAndWetCounts() {
        var terrain = new WetReach(4);
        var center = new BlockPos(3, 64, 0);
        var wet = new BlockPos(4, 64, 0);
        var station = new RoadSegmentPlacement(center,
                java.util.Arrays.asList(center, null, wet, new BlockPos(8, 64, 0)));
        var water = new PathSpanExtractor.WaterSamples(null, null, terrain, null, Map.of(), null);
        var columns = new int[2];
        assertEquals(new PathSpanExtractor.BridgeWaterSample(true, 64, 40), water.segment(station, 4, columns));
        assertArrayEquals(new int[]{3, 1}, columns, "湿列统计包含完整路幅，并跳过空位置");
        assertEquals(64, PathSpanExtractor.footprintWaterSurfaceY(station, null, null, terrain, null, Map.of(), null),
                "公开甲板水位入口也应看到中心线外的水面");
        assertEquals(new PathSpanExtractor.BridgeWaterSample(true, 64, 40),
                water.segment(new RoadSegmentPlacement(wet, List.of()), 4, columns));
        assertArrayEquals(new int[]{1, 1}, columns, "空路幅沿用中心列采样");
        assertFalse(water.segment(new RoadSegmentPlacement(center, List.of(center)), 4, columns).water());
        assertArrayEquals(new int[]{1, 0}, columns, "下一站的湿列统计独立更新");
    }

    @Test void removingACrossingRequiresWaterAndCoverOverEveryWetShellColumn() {
        var water = new PathSpanExtractor.WaterSamples(null, null, new WetReach(4), null, Map.of(), null);
        var shell = List.of(List.of(new BlockPos(3, 64, 0)),
                List.of(new BlockPos(4, 30, 0), new BlockPos(4, 32, 1)),
                List.of(new BlockPos(5, 30, 0), new BlockPos(5, 33, 1)));
        boolean[] tunnel = {false, true, true};
        for (var type : List.of(SpanType.BRIDGE, SpanType.ROAD_CROSSING, SpanType.CULVERT)) {
            assertFalse(SpanConflictResolver.tunnelPassesUnderWater(type, 0, 0, tunnel, shell, water, 4),
                    "干沟没有水列证据，保留地表跨越");
            assertTrue(SpanConflictResolver.tunnelPassesUnderWater(type, 0, 1, tunnel, shell, water, 4),
                    "水下两列最高岩层到39，低于首个水格40");
            assertFalse(SpanConflictResolver.tunnelPassesUnderWater(type, 0, 2, tunnel, shell, water, 4),
                    "末站侧壁岩层达到40，中心列安全也不能撤销水跨");
            assertFalse(SpanConflictResolver.tunnelPassesUnderWater(type, 0, 1,
                    new boolean[]{true, false, true}, shell, water, 4), "湿站必须属于隧道");
        }
    }

    @Test void preciseWaterPreservesTerrainOnFailedPlanQueriesAndSession() {
        var streams = StreamsSamplingFixture.open((x, z) -> {
            if (x == 1 || x == 4) throw new IllegalStateException("河流提供方查询失败");
            if (x == 8) return new RiverPlanApi.Column(true, true, 72, 71, 0.0, 6.0);
            return StreamsSamplingFixture.NO_RIVER;
        }, (x, z) -> {
            if (x == 2 || x == 5) throw new IllegalStateException("湖泊提供方查询失败");
            return StreamsSamplingFixture.NO_LAKE;
        });
        var terrain = new WetReach(4);
        for (int x : new int[]{1, 2, 4, 5, 8}) {
            var sample = new PathSpanExtractor.WaterSamples(null, null, terrain, null, Map.of(), streams)
                    .column(new BlockPos(x, 0, 0), 4);
            // 两类故障都不能让旱列变湿，也不能把地形的真实水位换成海平面或哨兵。
            if (x == 1 || x == 2) {
                assertFalse(sample.water());
            } else if (x == 8) {
                assertEquals(new PathSpanExtractor.BridgeWaterSample(true, 73, 72, true), sample,
                        "已确认的浅河即使不够桥深也必须纳入跨越");
            } else {
                assertEquals(new PathSpanExtractor.BridgeWaterSample(true, 64, 40), sample);
            }
        }
        var failed = StreamsSamplingFixture.failedSession();
        assertTrue(failed.isFailed());
        assertEquals(new PathSpanExtractor.BridgeWaterSample(true, 64, 40),
                new PathSpanExtractor.WaterSamples(null, null, terrain, null, Map.of(), failed)
                        .column(new BlockPos(5, 0, 0), 4), "会话不可用时仍需对地形水面分类");
    }

    @Test void bankExtensionOnlyReadsNearbyStationsAndStopsAtAnUnknownColumn() {
        var observed = java.util.concurrent.ConcurrentHashMap.<Integer>newKeySet();
        var wet = Set.of(397, 399, 601, 603);
        var streams = StreamsSamplingFixture.open((x, z) -> {
            observed.add(x);
            if (x == 602) throw new IllegalStateException("河岸查询失败");
            if (wet.contains(x)) return new RiverPlanApi.Column(false, true, 70, 68, 1.0, 6.0);
            return StreamsSamplingFixture.NO_RIVER;
        }, (x, z) -> fail("接岸只询问已存在桥的河廊"));
        var centers = line(1001);
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var span = new RoadSpan(centers.get(400), centers.get(600), SpanType.BRIDGE);
        var extended = FillBridgeExtender.extendExistingStreamsBridgeApproaches(List.of(span), segments, streams);
        // 左侧跨一个已确认干格后接稳岸，右侧不能越过故障去借用更远的河廊。
        assertEquals(List.of(new RoadSpan(centers.get(396), centers.get(601), SpanType.BRIDGE)), extended);
        assertEquals(Set.of(394, 395, 396, 397, 398, 399, 601, 602), observed);
    }

    /** 两侧连续旱地高于水面，深水只改变短跨的类型，不改变宽度判据。 */
    private record WetReach(int width) implements PathTerrainField {
        public int seaLevel() { return 63; }
        public int height(int x, int z) { return isColumnWater(x, z) ? 64 : 72; }
        public int oceanFloor(int x, int z) { return isColumnWater(x, z) ? 40 : 72; }
        public boolean isColumnWater(int x, int z) { return x >= 4 && x < width + 4; }
        public boolean isNearWater(int x, int z, int distance) { return isColumnWater(x, z); }
        public Holder<Biome> biome(int x, int z) { return null; }
        public boolean contains(int x, int z) { return true; }
        public int step() { return 1; }
        public boolean hasAccurateSample(int x, int z) { return true; }
    }

    /** 实际生效的干洼地架桥门槛（默认 6，玩家可在配置里改到 2..16）。 */
    private static int depthThreshold() {
        try {
            return Math.max(1, net.shiroha233.roadweaver.config.ConfigService.get()
                    .planning().dryDepressionBridgeDepth());
        } catch (Throwable t) {
            return 6;
        }
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        int t = depthThreshold();
        System.out.println("WaterOnlyBridgePolicyTest: dryDepressionBridgeDepth=" + t);

        assertShallowNarrowDepressionStaysOrdinary(t);
        assertNarrowDepressionUsesDirectCrossing(t);
        assertWideDepressionUsesBridge(t);
        assertFlatTerrainRemainsOrdinary(t);

        System.out.println("WaterOnlyBridgePolicyTest: PASS");
    }

    /** 低于干洼地门槛的窄沟由普通路面整平。 */
    private static void assertShallowNarrowDepressionStaysOrdinary(int threshold) {
        int floor = SURFACE - Math.max(1, threshold - 1);
        List<BlockPos> centers = line(12);
        List<RoadSpan> result = FillBridgeExtender.refineFinalFillBridgeSpans(
                List.of(), centers, endpointHeights(12, SURFACE + 1, SURFACE - 2),
                dryDepression(12, 1, 10, floor));
        if (!result.isEmpty()) {
            throw new AssertionError("a dry depression of depth " + (threshold - 1)
                    + " (below the " + threshold + " threshold) produced "
                    + result.size() + " span(s) instead of being graded: " + result);
        }
    }

    /** 达到门槛的窄干洼地采用短跨。 */
    private static void assertNarrowDepressionUsesDirectCrossing(int threshold) {
        int floor = SURFACE - threshold;
        List<BlockPos> centers = line(12);
        List<RoadSpan> result = FillBridgeExtender.refineFinalFillBridgeSpans(
                List.of(), centers, endpointHeights(12, SURFACE + 1, SURFACE - 2),
                dryDepression(12, 1, 10, floor));
        if (result.stream().noneMatch(span -> span.type() == SpanType.ROAD_CROSSING)
                || result.stream().anyMatch(span -> span.type() == SpanType.BRIDGE)) {
            throw new AssertionError("narrow (10-block) depression at the depth threshold"
                    + " was not kept as a direct crossing: " + result);
        }
    }

    /** 达到门槛的宽干洼地采用桥梁。 */
    private static void assertWideDepressionUsesBridge(int threshold) {
        int floor = SURFACE - threshold;
        List<BlockPos> centers = line(21);
        List<RoadSpan> result = FillBridgeExtender.refineFinalFillBridgeSpans(
                List.of(), centers, endpointHeights(21, SURFACE + 1, SURFACE - 2),
                dryDepression(21, 1, 19, floor));
        if (result.stream().noneMatch(span -> span.type() == SpanType.BRIDGE)) {
            throw new AssertionError("wide (18-block) dry depression did not create a bridge span: "
                    + result);
        }
    }

    /** 平坦地形保持普通路面。 */
    private static void assertFlatTerrainRemainsOrdinary(int threshold) {
        List<BlockPos> centers = line(8);
        List<RoadSpan> result = FillBridgeExtender.refineFinalFillBridgeSpans(
                List.of(), centers, constantHeights(8, SURFACE), constantTerrain(8, SURFACE));
        if (!result.isEmpty()) {
            throw new AssertionError("flat terrain created a crossing span: " + result);
        }
    }

    private static List<BlockPos> line(int count) {
        java.util.ArrayList<BlockPos> result = new java.util.ArrayList<>(count);
        for (int x = 0; x < count; x++) result.add(new BlockPos(x, SURFACE, 0));
        return result;
    }

    private static List<Integer> constantHeights(int count, int height) {
        return java.util.Collections.nCopies(count, height);
    }

    private static List<Integer> endpointHeights(int count, int start, int end) {
        java.util.ArrayList<Integer> result = new java.util.ArrayList<>(
                constantHeights(count, SURFACE));
        result.set(0, start);
        result.set(count - 1, end);
        return result;
    }

    private static int[] constantTerrain(int count, int height) {
        int[] result = new int[count];
        java.util.Arrays.fill(result, height);
        return result;
    }

    private static int[] dryDepression(int count, int start, int end, int floor) {
        int[] result = constantTerrain(count, SURFACE);
        for (int i = start; i <= end; i++) result[i] = floor;
        return result;
    }
}
