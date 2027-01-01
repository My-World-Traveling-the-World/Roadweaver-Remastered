package net.shiroha233.roadweaver.persistence.chunk;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionFootprint;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan;
import net.shiroha233.roadweaver.worldgen.road.RoadWorldgenPlanCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 索引、落盘交付和区块计划都必须覆盖只落洞壳的邻块。 */
final class TunnelConstructionChunkCoverageTest {
    @TempDir Path temporary;

    @Test
    void rawIndexingPreservesTheFirstVisitOrderOfShellColumns() {
        for (int shape = 0; shape < 4; shape++) {
            var stations = straight(shape).roadSegmentList();
            var road = road(stations, List.of(span(stations, 0, 3, SpanType.TUNNEL),
                    span(stations, 2, 2, SpanType.PROTECTED_GAP),
                    span(stations, 5, 7, SpanType.TUNNEL_JUNCTION),
                    span(stations, 6, 7, SpanType.NETWORK_REUSE)));
            var original = new java.util.LinkedHashSet<BlockPos>();
            var indexed = new java.util.LinkedHashSet<BlockPos>();
            TunnelConstructionFootprint.of(road).visitColumns(column -> original.add(column.atY(0)));
            TunnelConstructionFootprint.visitIndexedConstructionColumns(road, column -> indexed.add(column.atY(0)));
            assertFalse(original.isEmpty());
            assertEquals(List.copyOf(original), List.copyOf(indexed));
        }
    }

    @Test
    void positiveAndNegativeBordersKeepShellOnlyChunksThroughStoreAndCompiler() throws Exception {
        for (int shape = 0; shape < 4; shape++) {
            var road = straight(shape);
            var centerChunks = new HashSet<Long>();
            road.roadSegmentList().forEach(station -> centerChunks.add(new ChunkPos(station.middlePos()).toLong()));
            var volumeChunks = volumeChunks(road);
            assertTrue(volumeChunks.size() > centerChunks.size(), "夹具必须真实跨出中心区块 shape=" + shape);
            var store = new RoadChunkStore(temporary.resolve("border-" + shape));
            var changes = store.addRoads(List.of(road));
            var entry = store.peekSnapshot().entries().values().iterator().next();
            assertTrue(entry.footprint().worldChunkKeys().containsAll(volumeChunks));
            assertEquals(entry.footprint().worldChunkKeys(), changes.delivered());
            assertFalse(RoadFootprint.from(road).worldChunkKeys().containsAll(volumeChunks),
                    "普通规划查询继续使用原铺面口径");
            var reopened = new RoadChunkStore(store.root());
            reopened.preload();
            assertEquals(entry.footprint().worldChunkKeys(),
                    reopened.peekSnapshot().entries().values().iterator().next().footprint().worldChunkKeys());
            for (long key : volumeChunks) {
                var chunk = new ChunkPos(key);
                assertEquals(1, reopened.queryChunk(chunk).size());
                assertFalse(compile(reopened.peekSnapshot(), chunk).slices().isEmpty(),
                        "正式宽查和区块编译必须生成洞壳切片 " + chunk);
            }
        }
    }

    @Test
    void diagonalSectionsUseTheActualShellAcrossBothChunkAxes() throws Exception {
        var centers = new ArrayList<BlockPos>();
        for (int i = 4; i <= 14; i++) centers.add(new BlockPos(i, 64, i));
        var stations = PathPostProcessor.rasterizeStations(centers, 5);
        var road = road(stations, List.of(new RoadSpan(stations.getFirst().middlePos(), stations.getLast().middlePos(), SpanType.TUNNEL)));
        var store = new RoadChunkStore(temporary.resolve("diagonal"));
        var changes = store.addRoads(List.of(road));
        var expected = volumeChunks(road);
        assertTrue(expected.stream().anyMatch(key -> ChunkPos.getX(key) != 0 || ChunkPos.getZ(key) != 0));
        assertTrue(changes.delivered().containsAll(expected));
        var reopened = new RoadChunkStore(store.root());
        reopened.preload();
        for (long key : expected) {
            var chunk = new ChunkPos(key);
            assertEquals(1, reopened.queryChunk(chunk).size());
            assertFalse(compile(reopened.peekSnapshot(), chunk).slices().isEmpty());
        }
    }

    @Test
    void possibleScenicGlassAloneCanDeliverANeighborChunkInEveryDirection() throws Exception {
        for (int shape = 0; shape < 4; shape++) {
            var original = straight(shape);
            int offset = shape % 2 == 0 ? -3 : 3;
            int dx = shape < 2 ? offset : 0;
            int dz = shape < 2 ? 0 : offset;
            var stations = original.roadSegmentList().stream().map(station -> {
                return new RoadSegmentPlacement(station.middlePos().offset(dx, 0, dz),
                        station.positions().stream().map(column -> column.offset(dx, 0, dz)).toList());
            }).toList();
            var road = road(stations, List.of(span(stations, 0, stations.size() - 1, SpanType.TUNNEL)));
            assertEquals(1, volumeChunks(road).size(), "本夹具的干燥洞壳自身没有跨界");
            var store = new RoadChunkStore(temporary.resolve("scenic-" + shape));
            var changes = store.addRoads(List.of(road));
            assertEquals(2, changes.delivered().size(), "潜在观景玻璃独占邻块也须派发");
            var reopened = new RoadChunkStore(store.root());
            reopened.preload();
            var entry = reopened.peekSnapshot().entries().values().iterator().next();
            assertEquals(changes.delivered(), entry.footprint().worldChunkKeys());
            for (long key : changes.delivered()) {
                var chunk = new ChunkPos(key);
                assertEquals(1, reopened.queryChunk(chunk).size());
                assertFalse(compile(reopened.peekSnapshot(), chunk).slices().isEmpty());
            }
        }
    }

    @Test
    void stationColumnsKeepSealerNeighborsAndOriginalSectionRoles() {
        var geometry = TunnelConstructionFootprint.of(straight(0));
        var section = geometry.section(4, false);
        var construction = TunnelConstructionFootprint.constructionColumns(section);
        var forward = new BlockPos(12, 64, 9);
        var backward = new BlockPos(12, 64, 7);
        assertFalse(section.shell().contains(forward));
        assertFalse(section.shell().contains(backward));
        assertTrue(construction.contains(forward));
        assertTrue(construction.contains(backward));
        assertTrue(construction.contains(new BlockPos(5, 64, 8)), "外侧玻璃最远三列");
        assertTrue(construction.contains(new BlockPos(19, 64, 8)), "另一侧玻璃最远三列");
        var visited = new ArrayList<BlockPos>();
        geometry.visitStationColumns(4, false, visited::add);
        assertEquals(construction, visited);
        assertEquals(construction.size(), construction.stream().map(column -> ChunkPos.asLong(column.getX(), column.getZ())).distinct().count());
        assertEquals(5, section.road().size(), "潜在占地不应改变原铺面和断面角色");
    }

    @Test
    void geometryReuseKeepsRebuiltHeightsAndProtectedGapsIndependent() {
        var original = straight(0);
        var geometry = TunnelConstructionFootprint.of(original);
        assertSame(geometry, TunnelConstructionFootprint.of(original), "同一冻结道路不应逐块重建索引");
        var raised = new RoadData(original.width(), original.roadType(), original.materials(), original.slabMaterials(),
                original.roadSegmentList(), original.spans(), original.targetY().stream().map(y -> y + 8).toList(),
                original.ownerA2dKey(), original.ownerB2dKey());
        var raisedGeometry = TunnelConstructionFootprint.of(raised);
        assertNotSame(geometry, raisedGeometry);
        assertEquals(geometry.section(4, false).road().stream().map(p -> p.above(8)).toList(),
                raisedGeometry.section(4, false).road(), "站位和所有者相同也必须使用新版高程");
        var spans = new ArrayList<>(original.spans());
        spans.add(span(original.roadSegmentList(), 4, 4, SpanType.PROTECTED_GAP));
        var gapped = road(original.roadSegmentList(), spans);
        assertNull(TunnelConstructionFootprint.of(gapped).section(4, true));
        assertNotNull(geometry.section(4, false), "新增缺口不能污染旧版只读索引");
    }

    @Test
    void onlyActualTunnelStationsContributeShellBeyondTheOrdinaryFootprint() {
        var original = straight(0);
        var stations = original.roadSegmentList();
        var spans = List.of(span(stations, 1, 3, SpanType.TUNNEL),
                span(stations, 2, 2, SpanType.NETWORK_REUSE), span(stations, 3, 3, SpanType.PROTECTED_GAP));
        var mixed = road(stations, spans);
        var footprint = RoadFootprint.forConstruction(mixed);
        assertTrue(footprint.intersectsRect(19, 5, 19, 5));
        assertFalse(footprint.intersectsRect(19, 6, 19, 12), "借道、缺口和普通站都不扩洞壳");
        var tunnel = TunnelConstructionFootprint.of(mixed);
        assertNotNull(tunnel.section(1, false));
        assertNull(tunnel.section(2, false));
        assertNull(tunnel.section(3, false));
        assertNull(tunnel.section(4, false));
        assertFalse(tunnel.stationTouchesChunk(2, new ChunkPos(1, 0), true), "动态路口不能夺回借道归属");
        assertFalse(tunnel.stationTouchesChunk(3, new ChunkPos(1, 0), true), "动态路口不能填掉显式缺口");
    }

    @Test
    void explicitAndCompilerSuppliedTunnelJunctionsReuseTheSameSectionGeometry() throws Exception {
        var original = straight(0);
        var stations = original.roadSegmentList();
        var junction = road(stations, List.of(span(stations, 4, 5, SpanType.TUNNEL_JUNCTION)));
        var store = new RoadChunkStore(temporary.resolve("junction"));
        var changes = store.addRoads(List.of(junction));
        assertTrue(changes.delivered().contains(new ChunkPos(1, 0).toLong()));
        assertFalse(compile(store.peekSnapshot(), new ChunkPos(1, 0)).slices().isEmpty());
        var ordinary = road(stations, List.of());
        var geometry = TunnelConstructionFootprint.of(ordinary);
        assertFalse(geometry.stationTouchesChunk(4, new ChunkPos(1, 0)));
        assertTrue(geometry.stationTouchesChunk(4, new ChunkPos(1, 0), true));
        assertEquals(TunnelConstructionFootprint.of(junction).section(4, false).shell(), geometry.section(4, true).shell());
    }

    @Test
    void ordinaryAndCompletelyReusedOrGappedRoadsKeepTheirOriginalIndex() {
        var original = straight(0);
        var stations = original.roadSegmentList();
        var ordinary = road(stations, List.of());
        assertEquals(RoadFootprint.from(ordinary).worldChunkKeys(), RoadFootprint.forConstruction(ordinary).worldChunkKeys());
        for (var skip : List.of(SpanType.NETWORK_REUSE, SpanType.PROTECTED_GAP)) {
            var skipped = road(stations, List.of(span(stations, 0, stations.size() - 1, SpanType.TUNNEL),
                    span(stations, 0, stations.size() - 1, skip)));
            assertEquals(RoadFootprint.from(skipped).worldChunkKeys(), RoadFootprint.forConstruction(skipped).worldChunkKeys());
        }
    }

    @Test
    void stackedSpanEndpointsSelectTheirOwnLayerBeforeColumnFallback() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int height : new int[]{64, 80}) {
            for (int z = 4; z <= 8; z++) {
                var center = new BlockPos(12, height, z);
                stations.add(new RoadSegmentPlacement(center, List.of(center.offset(-2, 0, 0), center.offset(-1, 0, 0),
                        center, center.offset(1, 0, 0), center.offset(2, 0, 0))));
            }
        }
        var stacked = road(stations, List.of(span(stations, 5, 9, SpanType.TUNNEL), span(stations, 0, 4, SpanType.NETWORK_REUSE)));
        var geometry = TunnelConstructionFootprint.of(stacked);
        for (int station = 0; station < 5; station++) assertNull(geometry.section(station, false));
        for (int station = 5; station < 10; station++) assertNotNull(geometry.section(station, false));
        assertTrue(RoadFootprint.forConstruction(stacked).touchesChunk(1, 0));
    }

    @Test
    void aLegacyRoadWithoutTargetHeightsStillIndexesItsHorizontalTunnelShell() {
        var original = straight(0);
        var legacy = new RoadData(original.width(), original.roadType(), original.materials(), original.slabMaterials(),
                original.roadSegmentList(), original.spans(), List.of(), original.ownerA2dKey(), original.ownerB2dKey());
        var snapshot = RoadSnapshot.from(List.of(legacy));
        var entry = snapshot.entries().values().iterator().next();
        assertTrue(entry.road().targetY().isEmpty(), "水平索引不能伪造旧档定高");
        assertTrue(entry.footprint().touchesChunk(1, 0));
    }

    private static Set<Long> volumeChunks(RoadData road) {
        var chunks = new HashSet<Long>();
        var context = new RoadConstructionVolumePlanner.Context(new ModConfig(), (x, z) -> 128, (x, z) -> false, null);
        assertTrue(RoadConstructionVolumePlanner.visit(road, context, volume -> {
            chunks.add(ChunkPos.asLong(volume.x() >> 4, volume.z() >> 4));
            return true;
        }));
        return chunks;
    }

    private static RoadData straight(int shape) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int along = 4; along <= 12; along++) {
            int x = shape < 2 ? shape == 0 ? 12 : -13 : along;
            int z = shape < 2 ? along : shape == 2 ? 12 : -13;
            var center = new BlockPos(x, 64, z);
            var columns = new ArrayList<BlockPos>();
            for (int across = -2; across <= 2; across++) columns.add(shape < 2 ? center.offset(across, 0, 0) : center.offset(0, 0, across));
            stations.add(new RoadSegmentPlacement(center, columns));
        }
        return road(stations, List.of(span(stations, 0, stations.size() - 1, SpanType.TUNNEL)));
    }

    private static RoadData road(List<RoadSegmentPlacement> stations, List<RoadSpan> spans) {
        return new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()),
                stations, spans, stations.stream().map(station -> station.middlePos().getY()).toList(), 309_501, 309_502);
    }

    private static RoadSpan span(List<RoadSegmentPlacement> stations, int first, int last, SpanType type) {
        return new RoadSpan(stations.get(first).middlePos(), stations.get(last).middlePos(), type);
    }

    private static RoadChunkPlan compile(RoadSnapshot snapshot, ChunkPos chunk) throws Exception {
        // 跨包只注入两处真实存储读取，仍执行生产缓存入口的宽查、回查和正式编译全文。
        var queryClass = Class.forName("net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompiler$Query");
        var rectangleClass = Class.forName("net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompiler$Rectangle");
        var rectangle = Proxy.newProxyInstance(rectangleClass.getClassLoader(), new Class<?>[]{rectangleClass},
                (proxy, method, args) -> snapshot.queryRect((int) args[0], (int) args[1], (int) args[2], (int) args[3]));
        var queryConstructor = queryClass.getDeclaredConstructor(rectangleClass, Function.class);
        queryConstructor.setAccessible(true);
        Function<ChunkPos, List<RoadData>> exact = position -> snapshot.queryChunk(position.x, position.z);
        var query = queryConstructor.newInstance(rectangle, exact);
        var configClass = Class.forName("net.shiroha233.roadweaver.worldgen.road.RoadWorldgenPlanCache$PlanConfig");
        var configConstructor = configClass.getDeclaredConstructor(int.class, boolean.class);
        configConstructor.setAccessible(true);
        var compile = RoadWorldgenPlanCache.class.getDeclaredMethod("compile", ChunkPos.class, configClass, long.class, queryClass);
        compile.setAccessible(true);
        return (RoadChunkPlan) compile.invoke(null, chunk, configConstructor.newInstance(4, true), 1L, query);
    }
}
