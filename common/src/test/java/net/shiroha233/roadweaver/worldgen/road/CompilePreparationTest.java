/* 文件职责：对拍完整区块计划和物理归属，并实测准备数据复用，不能只比较空结果。 */
package net.shiroha233.roadweaver.worldgen.road;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.*;
import net.shiroha233.roadweaver.persistence.chunk.RoadFingerprint;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class CompilePreparationTest {
    @Test void neighboringChunksShareOnlyTheSameOrderedRoadsAndReadCurrentStorageVersions() {
        var first = rangeRoad(512, false);
        var second = road(-128, -20, 70, 3);
        var cache = new RoadChunkIntersection.GeometryCache();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.UnaryOperator<List<RoadData>> normalize = roads -> {
            calls.incrementAndGet();
            return RoadPhysicalReuseNormalizer.normalizePhysicalOverlaps(roads);
        };
        var originals = List.of(first, second);
        for (int i = 0; i < 4; i++) {
            var version = new Object();
            var chunk = new ChunkPos(-8 + i, -2);
            var actual = RoadChunkPlanCompiler.compile(chunk, originals, i % 2 == 0, 4 + i, i, cache,
                    normalize, key -> new RoadChunkSlice.Source(first, version));
            var expected = RoadChunkPlanCompiler.compile(chunk, originals, i % 2 == 0, 4 + i, i);
            same(expected, actual);
            assertFalse(actual.slices().isEmpty());
            for (var slice : actual.slices()) assertSame(version, slice.source().version());
        }
        assertEquals(1, calls.get(), "相邻四块共享一次整组归属计算");
        var chunk = new ChunkPos(-8, -2);
        RoadChunkPlanCompiler.compile(chunk, List.of(second, first), false, 4, 5, cache, normalize);
        assertEquals(2, calls.get(), "重新排序后必须重新核对同序归属");
        var raised = new RoadData(first.width(), first.roadType(), first.materials(), first.slabMaterials(),
                first.roadSegmentList(), first.spans(), Collections.nCopies(512, 83), first.ownerA2dKey(), first.ownerB2dKey());
        assertEquals(RoadFingerprint.compute(first), RoadFingerprint.compute(raised));
        var updated = List.of(second, raised);
        var plan = RoadChunkPlanCompiler.compile(chunk, updated, false, 4, 6, cache, normalize);
        assertEquals(3, calls.get());
        same(RoadChunkPlanCompiler.compile(chunk, updated, false, 4, 6), plan);
        assertEquals(83, plan.densityStamp().targetY(5, 8));
        RoadChunkPlanCompiler.compile(chunk, List.of(raised), false, 4, 7, cache, normalize);
        assertEquals(4, calls.get(), "移除参照道路后要收回失去支撑的借道");
    }

    @Test void emptyChunkSkipsNormalizationButTouchedChunkKeepsTheWholeGroup() {
        var roads = List.of(road(0, 0, 64, 1), road(0, 400, 64, 2));
        var empty = new ChunkPos(0, 60);
        var touched = new ChunkPos(0, 0);
        var actual = RoadChunkPlanCompiler.compile(empty, roads, false, 7, 91, null,
                ignored -> fail("确定不相交的区块不应执行整路归一化"));
        assertTrue(actual.isEmpty());
        same(FrozenRoadChunkPlanCompiler.compile(empty, roads, false, 7, 91), actual);
        actual = RoadChunkPlanCompiler.compile(touched, roads, false, 7, 91, null, candidates -> {
            // 即便邻路不在区块边界内，也必须进入同一组的归属裁决。
            assertEquals(roads, candidates);
            return RoadPhysicalReuseNormalizer.normalizePhysicalOverlaps(candidates);
        });
        assertFalse(actual.slices().isEmpty());
        same(FrozenRoadChunkPlanCompiler.compile(touched, roads, false, 7, 91), actual);
    }

    /** 距离快路必须保留八格边界及远处宽占地后备，不能只把更多路口标成开口。 */
    @Test void externalTunnelJunctionsKeepDistanceBoundaryWideFootprintsAndVerticalBranches() {
        for(int offset:new int[]{8,9,12})for(boolean wide:new boolean[]{false,true}) {
            var stations=new ArrayList<RoadSegmentPlacement>();
            for(int x=-32;x<=-16;x++) {
                var point=new BlockPos(x,64,-8);stations.add(new RoadSegmentPlacement(point,List.of(point)));
            }
            var trunk=new RoadData(1,0,List.of(),List.of(),stations,
                    List.of(new RoadSpan(stations.getFirst().middlePos(),stations.getLast().middlePos(),SpanType.TUNNEL)),
                    Collections.nCopies(stations.size(),64),301,401);
            var markerStations=new ArrayList<RoadSegmentPlacement>();
            for(int x=-26;x<=-22;x+=2) {
                var point=new BlockPos(x,78,-8+offset);
                var footprint=wide?List.of(point,new BlockPos(x,78,-8)):List.of(point);
                markerStations.add(new RoadSegmentPlacement(point,footprint));
            }
            var junction=markerStations.get(1).middlePos();
            var marker=new RoadData(1,0,List.of(),List.of(),markerStations,
                    List.of(new RoadSpan(junction,junction,SpanType.TUNNEL_JUNCTION)),Collections.nCopies(3,78),302,402);
            var roads=List.of(trunk,marker);var chunk=new ChunkPos(-2,-1);
            var expected=FrozenRoadChunkPlanCompiler.compile(chunk,roads,false,7,199);
            var actual=RoadChunkPlanCompiler.compile(chunk,roads,false,7,199);same(expected,actual);
            var slice=actual.slices().stream().filter(v->v.road().roadSegmentList().getFirst().middlePos().getY()==64).findFirst().orElseThrow();
            assertEquals(offset==8||wide,slice.isTunnelJunction(8),"offset="+offset+" wide="+wide);
            if(offset==8||wide) {
                assertTrue(slice.isTunnelJunction(7));assertTrue(slice.isTunnelJunction(9));
            }
            var own=RoadChunkPlanCompiler.compile(chunk,List.of(trunk),false,7,199);
            assertFalse(own.slices().getFirst().isTunnelJunction(8),"没有外路标记不能凭隧道自身创建路口");
        }
    }

    static RoadData road(int x,int z,int y,int id) {
        var stations=new ArrayList<RoadSegmentPlacement>();var heights=new ArrayList<Integer>();
        for(int i=0;i<80;i++){var p=new BlockPos(x+i,y,z);stations.add(new RoadSegmentPlacement(p,List.of(p,p.offset(0,0,1))));heights.add(y);}
        var spans=new ArrayList<RoadSpan>();int from=4;
        for(var type:SpanType.values()){spans.add(new RoadSpan(stations.get(from).middlePos(),stations.get(from+3).middlePos(),type));from+=8;}
        return new RoadData(3,0,List.of(),List.of(),stations,spans,heights,id,id+100);
    }
    @Test void sixExactMasksBuildOneIndexAndKeepNullAndFirstDuplicate() {
        var road=road(-35,-17,64,1);int[] reads={0};var stations=road.roadSegmentList();
        List<RoadSegmentPlacement> counted=new AbstractList<>(){public int size(){return stations.size();}
            public RoadSegmentPlacement get(int i){reads[0]++;return stations.get(i);}};
        var inputs=new RoadChunkPlanCompiler.ExactSpans(counted,road.spans());int found=0;
        for(var type:SpanType.values()) {
            var actual=inputs.mask(type);assertArrayEquals(FrozenRoadChunkPlanCompiler.buildSpanMask(stations,road.spans(),type),actual);
            assertSame(actual,inputs.mask(type));if(actual!=null)found++;
        }
        assertEquals(8,found);assertEquals(stations.size(),reads[0]);
        assertNull(new RoadChunkPlanCompiler.ExactSpans(stations,List.of()).mask(SpanType.TUNNEL));
        var duplicate=List.of(stations.getFirst(),stations.get(1),stations.getFirst());
        var mask=new RoadChunkPlanCompiler.ExactSpans(duplicate,List.of(new RoadSpan(stations.getFirst().middlePos(),stations.getFirst().middlePos(),SpanType.TUNNEL))).mask(SpanType.TUNNEL);
        assertArrayEquals(new boolean[]{true,false,false},mask);
    }
    @Test void completePlansMatchFrozenCompilerForMixedSpansAndNegativeChunks() {
        int nonempty=0;
        for(int seed=0;seed<12;seed++) {
            // 分离各路的无主借道段。几条路同时收回同一段的旧行为由独立回归纠正。
            // 保护缺口的圆头回写已有独立密度反例，冻结编译器只对拍本轮未改变的跨度。
            var roads=List.of(road(-38,-17,64,seed+1),road(-38,-23,64,seed+20),road(-34,-17,75,seed+40))
                    .stream().map(CompilePreparationTest::withoutProtectedGaps).toList();
            for(int x=-3;x<=3;x++)for(boolean include:new boolean[]{false,true}) {
                var chunk=new ChunkPos(x,-2);var a=FrozenRoadChunkPlanCompiler.compile(chunk,roads,include,7,91);
                var b=RoadChunkPlanCompiler.compile(chunk,roads,include,7,91);same(a,b);if(!b.isEmpty())nonempty++;
            }
        }
        assertTrue(nonempty>20);
    }
    private static RoadData withoutProtectedGaps(RoadData road) {
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(), road.roadSegmentList(),
                road.spans().stream().filter(span -> span.type() != SpanType.PROTECTED_GAP).toList(),
                road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }
    @Test void sharedFingerprintCannotSilentlyChangeThePhysicalOwnerOrder() {
        // 三条路共用同一组跨零站点，只有归属端点不同。固定有符号指纹顺序，独立检查两套归一器。
        var a = road(-40, 0, 64, 100);
        var b = road(-40, 0, 64, 101);
        var c = road(-40, 0, 64, 102);
        assertEquals(0xe42d3b6f46c7402eL, RoadFingerprint.compute(a));
        assertEquals(0x96cd05a8d747fdceL, RoadFingerprint.compute(b));
        assertEquals(0x018a2276ae20b46eL, RoadFingerprint.compute(c));
        var expected = List.of(101L, 100L, 102L);
        for (var input : List.of(List.of(a, b, c), List.of(c, b, a))) {
            var frozen = FrozenRoadPhysicalReuseNormalizer.normalizePhysicalOverlaps(input);
            var actual = RoadPhysicalReuseNormalizer.normalizePhysicalOverlaps(input);
            assertEquals(expected, frozen.stream().map(RoadData::ownerA2dKey).toList());
            assertEquals(expected, actual.stream().map(RoadData::ownerA2dKey).toList());
        }
    }

    @Test void physicalOwnershipMatchesFrozenForNewNormalizedRoadsOrphanReuseAndDirections() {
        int reused=0;
        for(int trial=0;trial<30;trial++) {
            var roads = new ArrayList<RoadData>();
            roads.add(road(-40, -20, 64, 100));
            for (int i = 1; i < 5; i++) {
                var base = road(-40 + trial, 0, 64 + i % 2, 100 + i);
                // 旧版会把桥涵两侧隔空连接的站点并入普通借道。这里只对拍连续普通路面。
                roads.add(new RoadData(3, 0, List.of(), List.of(), base.roadSegmentList(), List.of(),
                        base.targetY(), base.ownerA2dKey(), base.ownerB2dKey()));
            }
            if(trial%2==0)Collections.reverse(roads);
            var expected=FrozenRoadPhysicalReuseNormalizer.normalizePhysicalOverlaps(roads);
            var actual=RoadPhysicalReuseNormalizer.normalizePhysicalOverlaps(roads);assertEquals(expected,actual);
            for(var road:actual)for(var span:road.spans())if(span.type()==SpanType.NETWORK_REUSE)reused++;
        }
        assertTrue(reused>0);
    }
    @Test void mixedSpansKeepARealBuilderAtEverySharedStation() {
        for (int trial = 0; trial < 3; trial++) {
            var roads = new ArrayList<RoadData>();
            for (int i = 0; i < 5; i++) roads.add(road(-40 + i, trial + i % 2, 64 + i % 2, 100 + i));
            var actual = RoadPhysicalReuseNormalizer.normalizePhysicalOverlaps(roads);
            var paved = new HashSet<Long>();
            var borrowed = new ArrayList<RoadSegmentPlacement>();
            for (var road : actual) {
                var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(road, 0);
                for (int i = 0; i < masks.size(); i++) {
                    if (masks.protectedGapAt(i)) continue;
                    var station = road.roadSegmentList().get(i);
                    if (masks.networkReuseAt(i)) borrowed.add(station);
                    else for (var point : station.positions()) paved.add(CoordKeys.blockXz(point));
                }
            }
            assertFalse(borrowed.isEmpty());
            // 相邻两条路的公共列位于较大 Z 一侧，允许中心旁的一格提供接点。
            for (var station : borrowed) {
                assertTrue(station.positions().stream().allMatch(p -> paved.contains(CoordKeys.blockXz(p))),
                        "借道没有铺面站 " + station.middlePos());
            }
        }
    }
    @Test void preparationUsesIdentityAndKeepsReuseModesSeparate() {
        var road=road(0,0,64,1);var prep=new RoadPhysicalReuseNormalizer.Preparation();
        assertSame(prep.owner(road),prep.owner(road));
        assertSame(prep.secondary(road,true),prep.secondary(road,true));
        assertNotSame(prep.secondary(road,true),prep.secondary(road,false));
        var equal=road(0,0,64,1);assertEquals(road,equal);assertNotSame(prep.owner(road),prep.owner(equal));
    }
    @Test void indexedWindowsMatchFrozenPlansAtSplitEdgesFootprintsAndBridges() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        var heights = new ArrayList<Integer>();
        for (int i = 0; i < 387; i++) {
            int x = i < 32 ? -450 + i : 200 + i - 32;
            int y = 68 + i % 3;
            var middle = new BlockPos(x, y, -40);
            var outside = i == 200 ? new BlockPos(-93, y, -75) : middle.offset(0, 0, 2);
            stations.add(new RoadSegmentPlacement(middle, List.of(middle, outside)));
            heights.add(y + i % 2);
        }
        var spans = new ArrayList<RoadSpan>();
        int i = 2;
        for (var type : SpanType.values()) {
            if (type == SpanType.PROTECTED_GAP) continue;
            // 跨区块桥模板独立于长边夹具，其他跨度放在长边之后。
            int from = type == SpanType.BRIDGE ? 3 : 64 + 22 * i++;
            spans.add(new RoadSpan(stations.get(from).middlePos(), stations.get(from + 9).middlePos(), type));
        }
        var road = new RoadData(7, 0, List.of(), List.of(), stations, spans, heights, 31, 131);
        var cache = new RoadChunkIntersection.GeometryCache();
        for (boolean bridgeDensities : new boolean[]{false, true}) {
            ChunkPos cross = new ChunkPos(-7, -3), edge = new ChunkPos(-6, -5), bridge = new ChunkPos(-28, -4);
            int nonempty = 0;
            for (var chunk : List.of(cross, edge, bridge, new ChunkPos(-28, -3), new ChunkPos(13, -3),
                    new ChunkPos(16, -3), new ChunkPos(20, -3), new ChunkPos(25, -3), new ChunkPos(34, -3), new ChunkPos(39, -8))) {
                var expected = FrozenRoadChunkPlanCompiler.compile(chunk, List.of(road), bridgeDensities, 7, 519);
                var actual = RoadChunkPlanCompiler.compile(chunk, List.of(road), bridgeDensities, 7, 519, cache);
                same(expected, actual);
                if (!actual.isEmpty()) nonempty++;
                if (chunk.equals(cross)) {
                    var slice = actual.slices().getFirst();
                    var indices = new HashSet<Integer>();
                    for (int n = 0; n < slice.segmentCount(); n++) indices.add(slice.segmentIndexAt(n));
                    assertTrue(indices.containsAll(List.of(31, 32)));
                }
                if (chunk.equals(edge)) assertTrue(actual.densityStamp().isOccupied(3, 5));
                if (chunk.equals(bridge)) assertFalse(actual.slices().isEmpty(), "桥外扩实际跨到相邻块");
            }
            assertTrue(nonempty > 6);
        }
    }

    @Test void onlyLongSpreadOutRoutesSelectRemoteStationsAndNewGeometryDoesNotReuseTheirBounds() {
        var longRoad = rangeRoad(1024, false);
        var cache = new RoadChunkIntersection.GeometryCache();
        var chunk = new ChunkPos(-5, -2);
        int margin = RoadChunkIntersection.queryMargin(3);
        var selection = cache.near(longRoad.roadSegmentList(), chunk, margin);
        assertNotNull(selection);
        assertEquals(1, RoadStationBounds.Selection.count(selection));
        assertEquals(64, RoadStationBounds.Selection.end(selection, 0, 1024)
                - RoadStationBounds.Selection.start(selection, 0));
        var moved = rangeRoad(1024, true);
        assertNull(cache.near(moved.roadSegmentList(), chunk, margin), "不同的紧凑站列不得命中长路索引");
        assertNull(cache.near(rangeRoad(80, false).roadSegmentList(), chunk, margin), "短路无需查索引");
        var noSelection = cache.near(longRoad.roadSegmentList(), new ChunkPos(-500, 30), margin);
        assertEquals(0, RoadStationBounds.Selection.count(noSelection));
    }

    static RoadData rangeRoad(int size, boolean compact) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        var heights = new ArrayList<Integer>();
        for (int i = 0; i < size; i++) {
            var middle = new BlockPos(compact ? -128 + i % 15 : -128 + i, 64, compact ? -24 + i / 15 % 10 : -24);
            stations.add(new RoadSegmentPlacement(middle, List.of(middle.offset(0, 0, -1), middle, middle.offset(0, 0, 1))));
            heights.add(64);
        }
        return new RoadData(5, 0, List.of(), List.of(), stations, List.of(), heights, 106, 208);
    }

    static void same(RoadChunkPlan a,RoadChunkPlan b) {
        assertEquals(a.chunkPos(),b.chunkPos());
        assertEquals(a.revision(),b.revision());
        for (var frozen : a.slices()) {
            var actual = b.slices().stream().filter(slice -> slice.road().equals(frozen.road())).findFirst().orElseThrow();
            for (int station = 0; station < frozen.road().roadSegmentList().size(); station++) {
                assertEquals(frozen.isTunnelJunction(station), actual.isTunnelJunction(station));
            }
        }
        for (var actual : b.slices()) {
            var frozen = a.slices().stream().filter(slice -> slice.road().equals(actual.road())).findFirst().orElse(null);
            var expected = new TreeSet<Integer>();
            if (frozen != null) for (int i = 0; i < frozen.segmentCount(); i++) expected.add(frozen.segmentIndexAt(i));
            addTunnelShellStations(actual, expected);
            assertFalse(expected.isEmpty(), "新增切片须有实际洞壳触达，不能扩派普通道路");
            assertEquals(new ArrayList<>(expected), java.util.stream.IntStream.range(0, actual.segmentCount())
                    .map(actual::segmentIndexAt).boxed().toList(), "旧站序保留，仅补洞壳触达及其两站施工邻域");
        }
        var x=a.densityStamp();var y=b.densityStamp();
        for(int z=0;z<16;z++)for(int i=0;i<16;i++){
            assertEquals(x.targetY(i,z),y.targetY(i,z));assertEquals(x.isOccupied(i,z),y.isOccupied(i,z));
            assertEquals(x.fillLateral(i,z),y.fillLateral(i,z));assertEquals(x.carveLateral(i,z),y.carveLateral(i,z));
            for(int h=50;h<90;h++)assertEquals(x.density(a.chunkPos().getMinBlockX()+i,h,a.chunkPos().getMinBlockZ()+z),y.density(b.chunkPos().getMinBlockX()+i,h,b.chunkPos().getMinBlockZ()+z));
        }
    }

    private static void addTunnelShellStations(RoadChunkSlice slice, Set<Integer> expected) {
        var road = slice.road();
        var stations = road.roadSegmentList();
        var centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().size() == stations.size()
                ? road.targetY().stream().mapToInt(Integer::intValue).toArray() : new int[stations.size()];
        var tunnel = FrozenRoadChunkPlanCompiler.buildSpanMask(stations, road.spans(), SpanType.TUNNEL);
        var reuse = FrozenRoadChunkPlanCompiler.buildSpanMask(stations, road.spans(), SpanType.NETWORK_REUSE);
        var gap = FrozenRoadChunkPlanCompiler.buildSpanMask(stations, road.spans(), SpanType.PROTECTED_GAP);
        for (int station = 0; station < stations.size(); station++) {
            if (!(tunnel != null && tunnel[station]) && !slice.isTunnelJunction(station)) continue;
            if (reuse != null && reuse[station] || gap != null && gap[station]) continue;
            var section = net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder.plannedSection(
                    stations.get(station), station, centers, profile, station);
            if (section == null || !shellTouches(section, slice.chunkPos())) continue;
            // 旧编译器仍提供原站序和密度的独立期望，新增范围从断面按方向枚举。
            expected.add(station);
            for (int neighbor = Math.max(0, station - 2); neighbor <= Math.min(stations.size() - 1, station + 2); neighbor++) {
                if (reuse == null || !reuse[neighbor]) expected.add(neighbor);
            }
        }
    }

    private static boolean shellTouches(net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSection section, ChunkPos chunk) {
        var columns = new HashSet<>(section.shell());
        for (var interior : section.interior()) {
            columns.add(interior.north());
            columns.add(interior.south());
            columns.add(interior.east());
            columns.add(interior.west());
        }
        for (var wall : section.walls()) {
            var nearest = section.interior().stream().min(Comparator.comparingLong(column -> {
                long dx = (long) wall.getX() - column.getX();
                long dz = (long) wall.getZ() - column.getZ();
                return dx * dx + dz * dz;
            })).orElse(null);
            if (nearest == null) continue;
            int dx = Integer.compare(wall.getX(), nearest.getX());
            int dz = Integer.compare(wall.getZ(), nearest.getZ());
            if (dx == 0 && dz == 0) dx = 1;
            for (int offset = 0; offset <= net.shiroha233.roadweaver.decoration.ScenicGlassShell.RADIUS; offset++) {
                columns.add(wall.offset(dx * offset, 0, dz * offset));
            }
        }
        return columns.stream().anyMatch(position -> new ChunkPos(position).equals(chunk));
    }
}

