package net.shiroha233.roadweaver.pathfinding.sampling;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.postprocess.SplineHelper.CurveMode;
import net.shiroha233.roadweaver.solverbridge.BandPathfinder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

class PostProcessedRoadProductTest {
    private static final int Y = 64;

    @Test
    void 短斜路双向穿过镜像窄口且三格铺面避开村界() {
        var solver = new BandPathfinder();
        var terrain = new Terrain(false);
        var start = pos(-17, -13);
        var closed = CorridorBan.villageBoxes(new BoundingBox(-13, 0, -256, -13, 128, 256), null);
        for (int sign : new int[]{-1, 1}) {
            var end = start.offset(9, 0, sign * 4);
            // x=-13 的八格网格边只经过整步和半步处，三格宽开口落在两者之间。
            int gap = start.getZ() + sign * 2;
            var open = CorridorBan.villageBoxes(new BoundingBox(-13, 0, -256, -13, 128, gap - 2),
                    new BoundingBox(-13, 0, gap + 2, -13, 128, 256));
            for (int step : new int[]{1, 2, 4, 8}) {
                var config = new PathfindingCostConfig().withPathGridStep(step);
                for (boolean reverse : new boolean[]{false, true}) {
                    var a = reverse ? end : start;
                    var b = reverse ? start : end;
                    config.setCorridorBan(open);
                    var result = solver.findPath(a, b, 3, null, null, terrain, config);
                    assertTrue(result.success(), "步长 " + step + "，" + a + " 到 " + b);
                    assertFalse(open.intersectsPath(result.rawPath()));
                    var road = process(result.rawPath(), 3, terrain);
                    assertContinuous(List.of(a, b), road);
                    assertEquals(Set.of(gap - 1, gap, gap + 1), section(road, -13),
                            () -> "步长 " + step + "，控制点 " + result.rawPath());
                    config.setCorridorBan(closed);
                    assertFalse(solver.findPath(a, b, 3, null, null, terrain, config).success());
                }
            }
        }
    }

    @Test
    void 短斜路异高终点保留接坡且反向仍连续() {
        var terrain = new Terrain(false) {
            @Override public int height(int x, int z) { return x >= -8 ? Y + 1 : Y; }
        };
        var solver = new BandPathfinder();
        var config = new PathfindingCostConfig().withPathGridStep(8);
        var start = pos(-17, -13);
        for (int sign : new int[]{-1, 1}) {
            var end = start.offset(9, 1, sign * 4);
            for (var ends : List.of(List.of(start, end), List.of(end, start))) {
                var route = solver.findPath(ends.getFirst(), ends.getLast(), 3, null, null, terrain, config);
                assertTrue(route.success());
                assertTrue(route.rawPath().size() > 2, "异高接坡不能被平地短接覆盖");
                assertContinuous(ends, process(route.rawPath(), 3, terrain));
            }
        }
    }

    @Test
    void 中段有高差时两端平地接线也不应先向身后吸附() {
        var terrain = new Terrain(false) {
            @Override public int height(int x, int z) { return x == 238 ? Y + 1 : Y; }
        };
        var solver = new BandPathfinder();
        var config = new PathfindingCostConfig().withPathGridStep(8);
        var start = pos(0, 0);
        var end = pos(504, 200);
        for (var path : List.of(solver.findPath(start, end, 5, null, null, terrain, config).rawPath(),
                solver.findPath(end, start, 5, null, null, terrain, config).rawPath().reversed())) {
            assertEquals(start, path.getFirst());
            assertEquals(end, path.getLast());
            assertTrue(path.get(1).getX() > 0, path.subList(0, 3).toString());
            assertTrue(process(path, 5, terrain).stream().limit(5).allMatch(s -> s.middlePos().getX() >= 0));
        }
    }

    @Test
    void 平地斜路按真实首尾拟合且每个主轴坐标只占一站() {
        var terrain = new Terrain(false);
        var solver = new BandPathfinder();
        for (int step : new int[]{8, 4, 2, 1}) {
            var config = new PathfindingCostConfig().withPathGridStep(step);
            var start = pos(0, 0);
            var end = pos(504, 200);
            var forward = solver.findPath(start, end, 5, null, null, terrain, config).rawPath();
            var backward = solver.findPath(end, start, 5, null, null, terrain, config).rawPath();
            assertEquals(forward, backward.reversed());
            assertEquals(start, forward.getFirst());
            assertEquals(end, forward.getLast());
            double length = 0;
            for (int i = 1; i < forward.size(); i++) {
                var a = forward.get(i - 1);
                var b = forward.get(i);
                assertTrue(b.getX() > a.getX(), "接入真实端点时不能折返");
                assertTrue(Math.abs(b.getZ() - b.getX() * 200.0 / 504) <= 0.5);
                length += Math.sqrt(a.distSqr(b));
            }
            assertTrue(length <= Math.hypot(504, 200) * 1.01, "步长 " + step + " 弧长 " + length);
            var road = process(forward, 5, terrain);
            assertEquals(505, road.size());
            assertContinuous(forward, road);
            int lastZ = 0;
            for (int x = 0; x < road.size(); x++) {
                var station = road.get(x);
                var center = station.middlePos();
                assertEquals(x, center.getX());
                assertTrue(center.getZ() >= lastZ);
                assertTrue(Math.abs(center.getZ() - x * 200.0 / 504) <= 1);
                assertTrue(station.positions().contains(center.atY(0)));
                lastZ = center.getZ();
            }
        }
    }

    @Test
    void 粗格之间的单列水体和高坎阻止平地拟合() {
        var config = new PathfindingCostConfig().withPathGridStep(8);
        var solver = new BandPathfinder();
        var start = pos(0, 0);
        var end = pos(64, 24);
        var straight = solver.findPath(start, end, 5, null, null, new Terrain(false), config).rawPath();
        assertEquals(pos(8, 3), straight.get(1));
        for (boolean wet : new boolean[]{false, true}) {
            var terrain = new Terrain(false) {
                @Override public boolean isColumnWater(int x, int z) { return wet && x == 5 && z == 2; }
                @Override public int height(int x, int z) { return !wet && x == 5 && z == 2 ? Y + 6 : Y; }
            };
            var result = solver.findPath(start, end, 5, null, null, terrain, config);
            assertTrue(result.success());
            assertNotEquals(straight, result.rawPath(), "网格内的地形变化应交回原求解流程");
        }
    }

    @Test
    void 负坐标纵向直路正反一致且斜桥和坡路保留原采样() {
        var line = List.of(pos(-8, -32), pos(-5, -24), pos(-2, -16), pos(1, -8), pos(4, 0));
        var road = process(line, 5, new Terrain(false));
        var reverse = process(line.reversed(), 5, new Terrain(false));
        assertEquals(33, road.size());
        assertEquals(road.stream().map(RoadSegmentPlacement::middlePos).toList(),
                reverse.reversed().stream().map(RoadSegmentPlacement::middlePos).toList());
        for (boolean wet : new boolean[]{false, true}) {
            var input = wet ? line : List.of(line.getFirst(), line.get(2).above(), line.getLast());
            var sampler = new AccurateHeightSampler(null, new FlatHeight());
            var reference = net.shiroha233.roadweaver.pathlogic.postprocess.LegacyCurveRasterReference.process(
                    input, 5, new Terrain(wet), sampler, CurveMode.CATMULL_ROM);
            assertEquals(reference, process(input, 5, new Terrain(wet)));
        }
    }

    @ParameterizedTest
    @EnumSource(CurveMode.class)
    void productionCurveEntryMatchesFrozenSuffixForDryAndWetRoads(CurveMode mode) {
        var routes = List.of(
                List.of(new BlockPos(-24, 66, -8), new BlockPos(-16, 68, -6), new BlockPos(-8, 70, -2),
                        new BlockPos(0, 72, 0), new BlockPos(8, 71, 1), new BlockPos(16, 70, 0)),
                List.of(pos(0, 0), pos(8, 8), pos(16, 16), pos(8, 24), pos(0, 32)),
                List.of(pos(0, 0), pos(8, 4), pos(16, 6), pos(24, 4), pos(32, 0)));
        int compared = 0;
        for (var input : routes) for (boolean wet : new boolean[]{false, true}) for (int width : new int[]{1, 2, 5}) {
            var expectedSampler = new AccurateHeightSampler(null, new FlatHeight(), AccurateSampleStore.noop());
            var sampler = new AccurateHeightSampler(null, new FlatHeight(), AccurateSampleStore.noop());
            // 仅世界读口使用原平地Backend，生产四阶段入口真实执行；后半段与冻结算法独立对拍。
            var expected = net.shiroha233.roadweaver.pathlogic.postprocess.LegacyCurveRasterReference.process(
                    input, width, new Terrain(wet), expectedSampler, mode);
            var actual = PathPostProcessor.process(input, width, null, null, new Terrain(wet), 1, mode, sampler);
            assertTrue(expected.size() > 2);
            assertEquals(expected, actual, "最终逐站中心、铺装列归属和顺序必须一致 mode=" + mode + " wet=" + wet + " width=" + width);
            assertEquals(input.getFirst(), actual.getFirst().middlePos());
            assertEquals(input.getLast(), actual.getLast().middlePos());
            compared++;
        }
        assertEquals(18, compared, "必须实际执行三路形×水陆×三档宽度，不能空集合跳过");
    }

    @Test
    void 短输入在四个公开入口均不取世界也不出路() {
        // 没有世界仍能安全拒绝不足两站的输入；合法输入在下面直接跑生产的完整重载。
        List<BlockPos> single = List.of(pos(0, 0));
        assertTrue(PathPostProcessor.process(single, 5, null, null, 1).isEmpty());
        assertTrue(PathPostProcessor.process(single, 5, null, null, 1, null).isEmpty());
        assertTrue(PathPostProcessor.process(single, 5, null, null, 1, CurveMode.CATMULL_ROM, null).isEmpty());
        assertTrue(PathPostProcessor.process(single, 5, null, null, null, 1, CurveMode.CATMULL_ROM, null).isEmpty());
    }

    @Test
    void 陆地直路保留端点和宽度且不触碰紧邻的保护列() {
        List<BlockPos> input = List.of(pos(0, 0), pos(8, 0), pos(16, 0), pos(24, 0), pos(32, 0));
        var wide = process(input, 5, new Terrain(false));
        var narrow = process(input, 1, new Terrain(false));
        assertContinuous(input, wide);
        assertContinuous(input, narrow);

        // 取中段截面，避免把圆形端帽计成道路宽度。保护列紧邻预期铺装的最外一列。
        Set<Integer> wideSection = section(wide, 16);
        assertEquals(Set.of(-2, -1, 0, 1, 2), wideSection);
        assertEquals(Set.of(0), section(narrow, 16));
        Set<Integer> protectedColumns = Set.of(-3, 3);
        for (int x = 4; x <= 28; x++) {
            Set<Integer> columns = section(wide, x);
            assertTrue(columns.contains(0), "缺少中心铺装列 x=" + x);
            assertTrue(java.util.Collections.disjoint(protectedColumns, columns), "越进保护列 x=" + x);
        }
    }

    @Test
    void 水上线桥头连续且施工桥线保留五格正弦() {
        Terrain water = new Terrain(true);
        List<BlockPos> input = List.of(pos(0, 0), pos(32, 0), pos(64, 0), pos(96, 0), pos(128, 0));
        var road = process(input, 5, water);
        assertContinuous(input, road);
        assertTrue(section(road, 0).contains(0), "入桥口有实际铺装");
        assertTrue(section(road, 128).contains(0), "出桥口有实际铺装");
        assertTrue(water.depthReads >= 2, "保证走过桥掩码的取样分支");

        // ±5 格在施工的 BridgeSegment 中定义；process 只输出站序，不能把两者混为一谈。
        boolean[] bridgeMask = new boolean[road.size()];
        Arrays.fill(bridgeMask, true);
        BridgeSegment spans = new BridgeSegment(bridgeMask, road);
        var line = spans.getLine(road.size() / 2);
        assertNotNull(line);
        assertTrue(spans.isLanding(0));
        assertTrue(spans.isLanding(road.size() - 1));
        assertEquals(5.0, Math.abs(line.pointAt(0.5).z - line.pointAt(0).z), 1e-6);
        assertEquals(line.pointAt(0).z, line.pointAt(1).z, 1e-6);
    }

    @Test
    void 只绕过陆地松弛的影子必须不同且生产路面逐列不变() {
        // 缓弯保留转折又未到锐角冻结阈值，能区分执行松弛和跳过松弛两条支路。
        var input = List.of(pos(0, 0), pos(8, 4), pos(16, 6), pos(24, 4), pos(32, 0));
        var production = process(input, 5, new Terrain(false));
        var calls = new AtomicInteger();
        var returned = processShadow(input, new Terrain(false), (base, shadow) -> {
            calls.incrementAndGet();
            assertEquals(production, base);
            assertContinuous(input, shadow);
            assertNotEquals(base, shadow, "有弯的陆地必须真的绕过松弛");
            assertThrows(UnsupportedOperationException.class, () -> base.getFirst().positions().clear());
        });
        assertEquals(1, calls.get());
        assertEquals(production, returned);
    }

    @Test
    void 后处理按本轮配置读取桥梁水深并在退出后恢复() {
        int original = ConfigService.routeSettings().bridgeMinWaterDepth();
        var snapshot = ConfigService.routeSettings().snapshot();
        int depth = original == 1 ? 2 : 1;
        snapshot.bridge().setMinWaterDepth(depth);
        try (var scope = ConfigService.useRouteSettings(snapshot)) {
            assertEquals(depth, PathPostProcessor.configuredBridgeMinWaterDepth());
        }
        assertEquals(original, PathPostProcessor.configuredBridgeMinWaterDepth());
    }

    @Test
    void 影子观测收到任务取消时停止交付() {
        var input = List.of(pos(0, 0), pos(8, 4), pos(16, 6), pos(24, 4), pos(32, 0));
        assertThrows(CancellationException.class, () -> processShadow(input, new Terrain(false), (base, shadow) -> {
            throw new CancellationException();
        }));
    }

    @Test
    void 影子沿用桥掩码且观测抛错仍交付完整桥头() {
        var input = List.of(pos(0, 0), pos(32, 0), pos(64, 0), pos(96, 0), pos(128, 0));
        var normalTerrain = new Terrain(true);
        var production = process(input, 5, normalTerrain);
        var shadowTerrain = new Terrain(true);
        var calls = new AtomicInteger();
        var returned = processShadow(input, shadowTerrain, (base, shadow) -> {
            calls.incrementAndGet();
            assertContinuous(input, shadow);
            assertEquals(base, shadow, "纯桥线没有陆地松弛可跳过");
            assertEquals(Set.of(-2, -1, 0, 1, 2), section(shadow, 64));
            throw new IllegalStateException("模拟观测失败");
        });
        assertEquals(1, calls.get());
        assertTrue(normalTerrain.depthReads > 0);
        assertEquals(normalTerrain.depthReads, shadowTerrain.depthReads, "影子不再探一遍桥掩码");
        assertEquals(production, returned);
    }

    private static List<RoadSegmentPlacement> processShadow(List<BlockPos> input, Terrain terrain,
            BiConsumer<List<RoadSegmentPlacement>, List<RoadSegmentPlacement>> observer) {
        var sampler = new AccurateHeightSampler(null, new FlatHeight(), AccurateSampleStore.noop());
        return PathPostProcessor.processWithLandRelaxShadow(
                input, 5, null, null, terrain, 1, CurveMode.CATMULL_ROM, sampler, observer);
    }

    private static List<RoadSegmentPlacement> process(List<BlockPos> input, int width, Terrain terrain) {
        var sampler = new AccurateHeightSampler(null, new FlatHeight(), AccurateSampleStore.noop());
        return PathPostProcessor.process(input, width, null, null, terrain, 1, CurveMode.CATMULL_ROM, sampler);
    }

    private static void assertContinuous(List<BlockPos> input, List<RoadSegmentPlacement> output) {
        assertTrue(output.size() >= 2, "M1：合法非空路径必须产出道路");
        assertEquals(input.getFirst(), output.getFirst().middlePos());
        assertEquals(input.getLast(), output.getLast().middlePos());
        for (int i = 1; i < output.size(); i++) {
            BlockPos a = output.get(i - 1).middlePos();
            BlockPos b = output.get(i).middlePos();
            int step = Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ()));
            assertTrue(step > 0 && step <= RoadConstants.MAX_CENTER_STEP, "站距越界: " + a + " -> " + b);
        }
    }

    private static BlockPos pos(int x, int z) {
        return new BlockPos(x, Y, z);
    }

    private static Set<Integer> section(List<RoadSegmentPlacement> road, int x) {
        Set<Integer> z = new HashSet<>();
        for (RoadSegmentPlacement station : road) {
            for (BlockPos pos : station.positions()) {
                if (pos.getX() == x) z.add(pos.getZ());
            }
        }
        return z;
    }

    private static class Terrain implements PathTerrainField {
        private final boolean water;
        private int depthReads;

        private Terrain(boolean water) { this.water = water; }
        public int seaLevel() { return Y; }
        public int height(int x, int z) { return Y; }
        public int oceanFloor(int x, int z) { return water ? Y - 12 : Y; }
        public boolean isColumnWater(int x, int z) { return water; }
        public boolean isNearWater(int x, int z, int distance) { return water; }
        public Holder<Biome> biome(int x, int z) { return null; }
        public boolean contains(int x, int z) { return true; }
        public int step() { return 1; }
        public boolean hasAccurateSample(int x, int z) { return true; }
        public int waterDepth(int x, int z) {
            depthReads++;
            return height(x, z) - oceanFloor(x, z);
        }
    }

    private static final class FlatHeight implements AccurateHeightBackend {
        // 真实采样器从各区块拿平地高度；避免引入真世界或把桥分支短路。
        public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
            Map<Long, AccurateHeightChunk> samples = new HashMap<>();
            for (long key : keys) {
                int[] heights = new int[AccurateHeightChunk.COLUMN_COUNT];
                Arrays.fill(heights, Y);
                samples.put(key, new AccurateHeightChunk(ChunkPos.getX(key), ChunkPos.getZ(key),
                        heights, heights, heights));
            }
            return samples;
        }

        public String backendName() { return "flat-test"; }
    }
}
