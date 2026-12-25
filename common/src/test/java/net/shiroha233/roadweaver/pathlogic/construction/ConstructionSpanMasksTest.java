/* 文件职责：冻结原施工掩码语义，避免缓存或共享索引改变桥头、保护缺口与近站选择。 */
package net.shiroha233.roadweaver.pathlogic.construction;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ConstructionSpanMasksTest {
    @Test void driftedEndpointsKeepTheClosestLayerThroughPublicationAndConstruction() {
        var low = new BlockPos(0, 60, 0);
        var high = low.above(8);
        var centers = List.of(low, low.east().above(), low.east(2).above(2), low.east(3).above(3),
                low.east(4).above(4), high.east(3).below(3), high.east(2).below(2), high.east().below(), high);
        var culvert = new RoadSpan(low.above(), high, SpanType.CULVERT);
        var upper = centers.get(7);
        var lower = centers.get(1);
        var junction = new RoadSpan(high, upper, SpanType.TUNNEL_JUNCTION)
                .retainedBetween(upper.below(), upper.below());
        var gap = new RoadSpan(lower.above(), lower.above(), SpanType.PROTECTED_GAP);
        for (var order : List.of(centers, centers.reversed())) {
            var data = road(order, List.of(culvert, junction, gap));
            var decoded = RoadData.CODEC.parse(com.mojang.serialization.JsonOps.INSTANCE,
                    RoadData.CODEC.encodeStart(com.mojang.serialization.JsonOps.INSTANCE, data).getOrThrow()).getOrThrow();
            var index = RoadSpanStationIndex.firstMatch(order);
            assertEquals(order.indexOf(low), index.find(culvert.start()));
            assertEquals(order.indexOf(upper), index.find(junction.start()));
            assertTrue(net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.validateFinalRoad(decoded).valid());
            var masks = ConstructionSpanMasks.of(decoded, 0);
            assertEquals(0, masks.unmatchedCount());
            assertEquals(1, masks.protectedGapCount());
            for (int i = 0; i < order.size(); i++) {
                assertEquals(order.get(i).equals(lower), masks.protectedGapAt(i));
                assertEquals(order.get(i).equals(upper), masks.junctionAt(i));
                assertTrue(masks.directCrossingAt(i));
            }
        }
    }
    static RoadData road(List<BlockPos> centers,List<RoadSpan> spans) {
        return new RoadData(3,0,List.of(),List.of(),centers.stream()
                .map(p -> new RoadSegmentPlacement(p,List.of(p))).toList(),spans,
                centers.stream().map(BlockPos::getY).toList(),1,2);
    }
    static List<BlockPos> centers(int n) {
        var out=new ArrayList<BlockPos>();for(int i=0;i<n;i++)out.add(new BlockPos(i,60+i%9,-17));return out;
    }
    @Test void frozenAlgorithmMatchesRandomCurvesReverseAndAllSpanTypes() {
        var random=new Random(4911);int marked=0;
        for(int trial=0;trial<100;trial++) {
            var centers=new ArrayList<BlockPos>();int x=-80,z=-80;
            // 冻结对拍覆盖无重叠列的曲线；重叠列的统一选站由具体预期单独覆盖。
            for(int i=0;i<80;i++){x+=1+random.nextInt(3);z+=random.nextInt(5)-2;centers.add(new BlockPos(x,40+Math.floorMod(x+z,20),z));}
            var spans=new ArrayList<RoadSpan>();
            // 涵洞开始保留正式坡度；旧类型按原算法逐位对拍，涵洞另有行为验收。
            for(var type:SpanType.values())if(type!=SpanType.CULVERT)for(int j=0;j<3;j++) {
                var a=centers.get(random.nextInt(80));var b=centers.get(random.nextInt(80));
                if(j==1)a=a.offset(1,12,1);if(j==2)b=b.offset(9,0,9);
                spans.add(new RoadSpan(a,b,type));
            }
            for(var order:List.of(centers,centers.reversed()))for(int ramps:new int[]{-1,0,2,12}) {
                var road=road(order,spans);var expected=FrozenConstructionSpanMasks.build(order,road,ramps);
                var actual=ConstructionSpanMasks.build(order,road,ramps);same(expected,actual);
                for(boolean value:actual.tunnel())if(value)marked++;
            }
        }
        assertTrue(marked>1000,"必须有真实命中，不能用全空掩码对拍");
    }
    @Test void sameColumnFallbackAndNearbyTieKeepLegacyOrder() {
        var c=List.of(new BlockPos(0,64,0),new BlockPos(2,64,0),new BlockPos(0,75,0),new BlockPos(10,64,0));
        var drift = new BlockPos(0, 100, 0);
        var sameColumn = road(c, List.of(new RoadSpan(drift, drift, SpanType.TUNNEL)));
        assertArrayEquals(new boolean[]{false,false,true,false},ConstructionSpanMasks.build(c,sameColumn,0).tunnel());
        var tie=road(c,List.of(new RoadSpan(new BlockPos(1,0,0),new BlockPos(1,99,0),SpanType.NETWORK_REUSE)));
        assertArrayEquals(new boolean[]{true,false,false,false},ConstructionSpanMasks.build(c,tie,0).networkReuse());
        var at4=road(c,List.of(new RoadSpan(new BlockPos(14,0,0),new BlockPos(14,0,0),SpanType.PROTECTED_GAP)));
        assertTrue(ConstructionSpanMasks.build(c,at4,0).protectedGap()[3]);
        var at5=road(c,List.of(new RoadSpan(new BlockPos(15,0,0),new BlockPos(15,0,0),SpanType.PROTECTED_GAP)));
        assertArrayEquals(new boolean[4],ConstructionSpanMasks.build(c,at5,0).protectedGap());
    }
    @Test void stackedSpanMasksUseTheirSavedHeightAndRespectReverseStationOrder() {
        var low = new BlockPos(0, 40, 0);
        var high = low.above(9);
        var centers = List.of(low, low.east(), low.east(2), high.east(2), high.east(), high);
        var spans = List.of(new RoadSpan(low, centers.get(2), SpanType.TUNNEL),
                new RoadSpan(high, centers.get(4), SpanType.BRIDGE));
        var forward = ConstructionSpanMasks.build(centers, road(centers, spans), 0);
        assertArrayEquals(new boolean[]{true, true, true, false, false, false}, forward.tunnel());
        assertArrayEquals(new boolean[]{false, false, false, false, true, true}, forward.preserveGrade());
        var reversed = centers.reversed();
        var backward = ConstructionSpanMasks.build(reversed, road(reversed, spans), 0);
        assertArrayEquals(new boolean[]{false, false, false, true, true, true}, backward.tunnel());
        assertArrayEquals(new boolean[]{true, true, false, false, false, false}, backward.preserveGrade());
    }
    @Test void preserveGradeRequiresExactEndpointsAndUsesClosedRampExpansion() {
        var c=centers(12);var span=new RoadSpan(c.get(7),c.get(4),SpanType.ROAD_CROSSING);
        var masks=ConstructionSpanMasks.build(c,road(c,List.of(span)),2);
        for(int i=0;i<12;i++){assertEquals(i>=2 && i<=9,masks.preserveGrade()[i]);assertEquals(i>=4 && i<=7,masks.directCrossing()[i]);}
        var moved=new RoadSpan(c.get(7).offset(0,0,1),c.get(4),SpanType.ROAD_CROSSING);
        var shifted=ConstructionSpanMasks.build(c,road(c,List.of(moved)),2);
        assertArrayEquals(new boolean[12],shifted.preserveGrade(),"桥头扩张不得偷偷套近站规则");
        // Chebyshev距离下偏一列会与前一站并列，旧近站规则选最早站6。
        assertTrue(shifted.directCrossing()[4]);assertTrue(shifted.directCrossing()[6]);assertFalse(shifted.directCrossing()[7]);
    }

    @Test void culvertDeckProtectsThePlannedGradeAndItsApproaches() {
        var c=centers(10);
        var span=new RoadSpan(c.get(4),c.get(6),SpanType.CULVERT);
        var masks=ConstructionSpanMasks.build(c,road(c,List.of(span)),1);
        for(int i=0;i<c.size();i++) {
            assertEquals(i>=3 && i<=7,masks.preserveGradeAt(i));
            assertEquals(i>=4 && i<=6,masks.directCrossingAt(i));
        }
    }
    @Test void emptyNullEndpointsAndExtremeCoordinatesKeepLegacyResults() {
        var c=List.of(new BlockPos(Integer.MIN_VALUE,64,0),new BlockPos(Integer.MAX_VALUE,64,0),new BlockPos(0,64,0));
        var road=road(c,List.of(new RoadSpan(null,c.get(2),SpanType.TUNNEL),
                new RoadSpan(new BlockPos(4,0,0),new BlockPos(4,0,0),SpanType.TUNNEL)));
        same(FrozenConstructionSpanMasks.build(c,road,2),ConstructionSpanMasks.build(c,road,2));
        same(FrozenConstructionSpanMasks.build(List.of(),road(List.of(),List.of()),0),
                ConstructionSpanMasks.build(List.of(),road(List.of(),List.of()),0));
    }

    @Test void cachedMasksAreReadOnlyAndDoNotReuseAnotherRoadInstanceOrRampSetting() {
        ConstructionSpanMasks.clear();var c=centers(16);
        var road=road(c,List.of(new RoadSpan(c.get(5),c.get(8),SpanType.ROAD_CROSSING),
                new RoadSpan(c.get(10),c.get(12),SpanType.TUNNEL)));
        var a=ConstructionSpanMasks.of(road,0);assertSame(a,ConstructionSpanMasks.of(road,-1));
        assertFalse(a.preserveGradeAt(3));var wide=ConstructionSpanMasks.of(road,2);
        assertNotSame(a,wide);assertTrue(wide.preserveGradeAt(3));assertSame(wide,ConstructionSpanMasks.of(road,2));
        assertEquals(1,ConstructionSpanMasks.size());
        var exported=wide.tunnel();exported[10]=false;assertTrue(wide.tunnelAt(10));
        assertEquals(3,wide.tunnelCount());assertEquals(0,wide.networkReuseCount());assertEquals(0,wide.protectedGapCount());
        var changed=road(c,List.of(new RoadSpan(c.get(1),c.get(2),SpanType.PROTECTED_GAP)));
        var other=ConstructionSpanMasks.of(changed,2);assertNotSame(wide,other);
        assertFalse(other.tunnelAt(10));assertTrue(other.protectedGapAt(1));assertEquals(2,other.protectedGapCount());
        var reversed=c.reversed();var reversedRoad=road(reversed,road.spans());
        var reversedMasks=ConstructionSpanMasks.of(reversedRoad,2);
        same(FrozenConstructionSpanMasks.build(reversed,reversedRoad,2),reversedMasks);
        ConstructionSpanMasks.clear();assertNotSame(wide,ConstructionSpanMasks.of(road,2));
        same(FrozenConstructionSpanMasks.build(c,road,2),ConstructionSpanMasks.of(road,2));
    }
    @Test void coldComputationBuildsOneIndexRatherThanFive() {
        var c=centers(1024);var spans=new ArrayList<RoadSpan>();
        for(var type:SpanType.values())if(type!=SpanType.CULVERT)spans.add(new RoadSpan(c.get(5),c.get(10),type));
        var road=road(c,spans);int[] gets={0};
        List<BlockPos> counted=new AbstractList<>() {
            public int size(){return c.size();}
            public BlockPos get(int i){gets[0]++;return c.get(i);}
        };
        var old=FrozenConstructionSpanMasks.build(counted,road,2);assertEquals(5*c.size(),gets[0]);
        gets[0]=0;var actual=ConstructionSpanMasks.build(counted,road,2);
        assertEquals(c.size(),gets[0],"精确匹配跨度只需要建立一次站号索引");same(old,actual);
    }
    @Test void boundedWeakCacheCanRebuildAfterActualReferenceQueueEviction() throws Exception {
        ConstructionSpanMasks.clear();var c=centers(16);var road=road(c,List.of(new RoadSpan(c.get(2),c.get(5),SpanType.TUNNEL)));
        var first=ConstructionSpanMasks.of(road,2);
        var cacheField=ConstructionSpanMasks.class.getDeclaredField("CACHE");cacheField.setAccessible(true);Object cache=cacheField.get(null);
        var valuesField=cache.getClass().getDeclaredField("values");valuesField.setAccessible(true);
        var values=(Map<?,?>)valuesField.get(cache);assertEquals(1,values.size());
        var reference=(java.lang.ref.Reference<?>)values.keySet().iterator().next();reference.clear();assertTrue(reference.enqueue());
        assertEquals(0,ConstructionSpanMasks.size(),"真实弱引用队列必须驱逐缓存，不依赖GC定时");
        var rebuilt=ConstructionSpanMasks.of(road,2);assertNotSame(first,rebuilt);
        same(FrozenConstructionSpanMasks.build(c,road,2),rebuilt);
        // 强持有夹具，避免GC把容量测试意外变成空表测试。
        var held=new ArrayList<RoadData>();for(int i=0;i<140;i++){var next=road(c,road.spans());held.add(next);ConstructionSpanMasks.of(next,2);}
        assertTrue(ConstructionSpanMasks.size()<=128);assertEquals(140,held.size());
    }
    @Test void concurrentRoadsAndConfigurationVersionsMatchFrozenResults() throws Exception {
        ConstructionSpanMasks.clear();var pool=java.util.concurrent.Executors.newFixedThreadPool(4);
        var c=centers(120);var road=road(c,List.of(new RoadSpan(c.get(20),c.get(30),SpanType.ROAD_CROSSING),
                new RoadSpan(c.get(50),c.get(70),SpanType.NETWORK_REUSE)));
        try {
            var tasks=new ArrayList<java.util.concurrent.Callable<Void>>();
            for(int i=0;i<64;i++){int ramps=i%4;tasks.add(()->{var result=ConstructionSpanMasks.of(road,ramps);
                same(FrozenConstructionSpanMasks.build(c,road,ramps),result);assertEquals(21,result.networkReuseCount());return null;});}
            var results=pool.invokeAll(tasks);assertEquals(64,results.size());for(var result:results)result.get();
        } finally {pool.shutdownNow();assertTrue(pool.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS));}
    }

    @Test void activeConstructionMasksSurviveColdRoadsBeyondCapacity() {
        ConstructionSpanMasks.clear();
        var c = centers(1024);
        var road = road(c, List.of(new RoadSpan(c.get(20), c.get(80), SpanType.TUNNEL),
                new RoadSpan(c.get(100), c.get(180), SpanType.PROTECTED_GAP)));
        var current = ConstructionSpanMasks.of(road, 2);
        var expected = FrozenConstructionSpanMasks.build(c, road, 2);
        var held = new ArrayList<RoadData>();
        int rebuilt = 0;
        for (int i = 0; i < 300; i++) {
            var cold = road(c, road.spans());
            held.add(cold);
            ConstructionSpanMasks.of(cold, 2);
            var next = ConstructionSpanMasks.of(road, 2);
            if (next != current) {
                rebuilt++;
            }
            current = next;
        }
        System.out.printf("CACHE_HOT_STREAM cache=ConstructionSpanMasks cold=300 stations=1024 hotRebuilds=%d size=%d%n",
                rebuilt, ConstructionSpanMasks.size());
        same(expected, current);
        assertEquals(0, rebuilt);
        assertEquals(128, ConstructionSpanMasks.size());
        assertEquals(300, held.size());
    }

    @Test void sameRoadColdCallsWaitTogetherWhileOtherRoadsKeepProgressing() throws Exception {
        ConstructionSpanMasks.clear();
        var c = centers(1024);
        var road = road(c, List.of(new RoadSpan(c.get(20), c.get(200), SpanType.TUNNEL),
                new RoadSpan(c.get(300), c.get(500), SpanType.PROTECTED_GAP)));
        var other = road(c, List.of(new RoadSpan(c.get(100), c.get(150), SpanType.NETWORK_REUSE)));
        var threads = new java.util.concurrent.atomic.AtomicReferenceArray<Thread>(8);
        var entered = new java.util.concurrent.CountDownLatch(8);
        var results = new ArrayList<java.util.concurrent.Future<ConstructionSpanMasks.Masks>>();
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(8);
             var independent = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            synchronized (road) {
                for (int i = 0; i < threads.length(); i++) {
                    int index = i;
                    results.add(workers.submit(() -> {
                        threads.set(index, Thread.currentThread());
                        entered.countDown();
                        return ConstructionSpanMasks.of(road, 2);
                    }));
                }
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                boolean blocked = false;
                while (System.nanoTime() < deadline) {
                    blocked = true;
                    for (int i = 0; i < threads.length(); i++) {
                        blocked &= threads.get(i).getState() == Thread.State.BLOCKED;
                    }
                    if (blocked || results.stream().allMatch(java.util.concurrent.Future::isDone)) {
                        break;
                    }
                    java.util.concurrent.locks.LockSupport.parkNanos(100_000);
                }
                assertTrue(blocked, "同路冷调用必须在共享道路监视器处复查，不能重复整路掩码计算");
                var ready = independent.submit(() -> ConstructionSpanMasks.of(other, 2))
                        .get(5, java.util.concurrent.TimeUnit.SECONDS);
                same(FrozenConstructionSpanMasks.build(c, other, 2), ready);
            }
            var first = results.getFirst().get(5, java.util.concurrent.TimeUnit.SECONDS);
            for (var result : results) {
                assertSame(first, result.get(5, java.util.concurrent.TimeUnit.SECONDS));
            }
            same(FrozenConstructionSpanMasks.build(c, road, 2), first);
            synchronized (road) {
                assertSame(first, independent.submit(() -> ConstructionSpanMasks.of(road, 2))
                        .get(5, java.util.concurrent.TimeUnit.SECONDS), "热命中无须再取得道路监视器");
            }
        }
    }

    @Test void unmatchedSpansRemainStableAcrossCacheHits() {
        ConstructionSpanMasks.clear();
        var c = centers(16);
        for (var type : List.of(SpanType.BRIDGE, SpanType.TUNNEL, SpanType.NETWORK_REUSE)) {
            var road = road(c, List.of(new RoadSpan(new BlockPos(900,64,0), new BlockPos(950,64,0), type)));
            var first = ConstructionSpanMasks.of(road, 2);
            assertEquals(1, first.unmatchedCount());
            assertSame(first, ConstructionSpanMasks.of(road, 2));
            assertEquals(1, first.unmatchedCount());
        }
    }
    static void same(FrozenConstructionSpanMasks.Masks expected,ConstructionSpanMasks.Masks actual) {
        assertArrayEquals(expected.preserveGrade(),actual.preserveGrade());assertArrayEquals(expected.directCrossing(),actual.directCrossing());
        assertArrayEquals(expected.networkReuse(),actual.networkReuse());assertArrayEquals(expected.protectedGap(),actual.protectedGap());
        assertArrayEquals(expected.tunnel(),actual.tunnel());
    }
}

