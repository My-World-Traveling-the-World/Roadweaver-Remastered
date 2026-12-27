package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 0.8.435 / C1-①：窄水道改涵洞。
 *
 * <p>钉住四件事：①路面被抬到「水面 + 2」而不是填平成坝、也不是留缺口；②两侧按两站最多差 1 格起坡
 * 接回原高度，所以路能走上去；③太宽或太深的水道不硬塞涵洞（那是桥的活）；④没命中时返回同一个
 * 对象，调用方可以据此判断「什么都没改」。
 */
final class CulvertPlannerTest {
    @Test void oneWaterProbePerColumnIncludesTheDryBankAfterEachCrossing() {
        var road = straightRoad(151, GROUND);
        var calls = new int[151];
        var result = CulvertPlanner.cross(road, 6, 2, (x, z) -> {
            calls[x]++;
            return (x >= 48 && x <= 52) || (x >= 98 && x <= 102)
                    ? CulvertPlanner.Water.wet(WATER_SURFACE, BED)
                    : CulvertPlanner.Water.dry();
        });
        assertEquals(2, result.runs());
        assertEquals(10, result.stations());
        for (int x = 0; x < calls.length; x++) assertEquals(1, calls[x], "重复探测第 " + x + " 列");
    }

    @Test void sparseStationsCannotTurnAWideRiverIntoACulvert() {
        var base = straightRoad(101, GROUND);
        var sparse = base.roadSegmentList().stream().map(station -> {
            var center = station.middlePos();
            var moved = new BlockPos(center.getX() * 8, center.getY(), center.getZ());
            return new RoadSegmentPlacement(moved, List.of(moved));
        }).toList();
        var road = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                sparse, base.spans(), base.targetY(), 1, 2);
        var water = waterBetween(48 * 8, 52 * 8, WATER_SURFACE, BED);
        assertFalse(CulvertPlanner.cross(road, 6, 2, 1, 12, water).changed());
        assertTrue(CulvertPlanner.crossObserved(road, new CulvertPlanner.CrossingLimits(12, 0, 1),
                1, 8, water).changed());
    }

    @Test void observedBridgeUsesSnapshotLengthCapWithoutBlockingShortCrossings() {
        var road = straightRoad(101, 64);
        var water = waterBetween(38, 60, 64, 62);
        assertSame(road, CulvertPlanner.crossObserved(road, new CulvertPlanner.CrossingLimits(12, 16, 1),
                1, 8, water).road());
        assertTrue(CulvertPlanner.crossObserved(road, new CulvertPlanner.CrossingLimits(12, 0, 1),
                1, 8, water).changed());
        assertTrue(CulvertPlanner.crossObserved(road, new CulvertPlanner.CrossingLimits(12, 1, 1),
                1, 8, waterBetween(48, 50, 64, 62)).changed());
    }

    @Test void longDryBanksCanReachTheCulvertAndObservedCrossingAtTheOrdinaryGrade() {
        var road = straightRoad(101, GROUND);
        var water = waterBetween(48, 52, WATER_SURFACE, BED);
        for (var result : List.of(CulvertPlanner.cross(road, 6, 2, water),
                CulvertPlanner.crossObserved(road, 6, 1, 8, water))) {
            assertTrue(result.changed());
            var heights = result.road().targetY();
            assertEquals(WATER_SURFACE + CulvertPlanner.DECK_ABOVE_WATER, heights.get(50));
            for (int i = 7; i < heights.size(); i++) {
                assertTrue(Math.abs(heights.get(i) - heights.get(i - 7)) <= 1, "接坡超出七格窗 " + i);
            }
        }
    }

    @Test
    void observedLongWaterUsesConfiguredBridgeClearance() {
        for (int clearance : new int[]{1, 4}) {
            var result = CulvertPlanner.crossObserved(straightRoad(80, 64), 12, 1, 8,
                    clearance, waterBetween(30, 48, 64, 60));
            assertTrue(result.changed());
            assertEquals(SpanType.BRIDGE, result.road().spans().getFirst().type());
            assertEquals(64 + clearance, result.road().targetY().get(39));
        }
    }

    @Test
    void observedShortWaterKeepsOpenWaterSpaceUnderTheDeck() {
        var result = CulvertPlanner.crossObserved(straightRoad(40, 64), 12, 1, 8,
                8, waterBetween(18, 20, 64, 63));
        assertTrue(result.changed());
        assertEquals(SpanType.ROAD_CROSSING, result.road().spans().getFirst().type());
        assertEquals(66, result.road().targetY().get(19));
    }

    @Test
    void observedWaterOnAnExistingBridgeRetainsItsConfiguredClearance() {
        var base = straightRoad(80, 64);
        var bridge = new RoadSpan(base.roadSegmentList().get(25).middlePos(),
                base.roadSegmentList().get(55).middlePos(), SpanType.BRIDGE);
        var road = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                base.roadSegmentList(), List.of(bridge), base.targetY(), 1, 2);
        var result = CulvertPlanner.crossObserved(road, 12, 1, 8, 4, waterBetween(38, 40, 64, 60));
        assertTrue(result.changed());
        assertEquals(68, result.road().targetY().get(39));
        var limits = new CulvertPlanner.CrossingLimits(12, 0, 4);
        assertSame(road, CulvertPlanner.crossSampled(road, limits, 1, 8, waterBetween(38, 40, 64, 60)).road(),
                "精采只能补缺失的跨度，不能用预测水面改写已有桥面");
    }

    @Test void aLowCulvertCanClimbFromTheBridgeWithoutCreatingOverlappingSpans() {
        var base = straightRoad(150, 63);
        var segments = base.roadSegmentList();
        var bridge = new RoadSpan(segments.get(10).middlePos(), segments.get(70).middlePos(), SpanType.BRIDGE);
        var culvert = new RoadSpan(segments.get(71).middlePos(), segments.get(72).middlePos(), SpanType.CULVERT);
        var road = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                segments, List.of(bridge, culvert), base.targetY(), 1, 2);
        var limits = new CulvertPlanner.CrossingLimits(12, 0, 4);
        var water = waterBetween(15, 71, 63, 60);
        var raised = CulvertPlanner.crossSampled(road, limits, 1, 8, water).road();
        assertEquals(65, raised.targetY().get(71));
        assertEquals(63, raised.targetY().get(30));
        assertEquals(road.spans(), raised.spans());
        assertSame(raised, CulvertPlanner.crossSampled(raised, limits, 1, 8, water).road());
        for (var type : List.of(SpanType.NETWORK_REUSE, SpanType.JUNCTION_ANCHOR, SpanType.PROTECTED_GAP,
                SpanType.TUNNEL)) {
            var anchor = new RoadSpan(segments.get(69).middlePos(), segments.get(70).middlePos(), type);
            var fixed = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                    segments, List.of(bridge, culvert, anchor), base.targetY(), 1, 2);
            assertSame(fixed, CulvertPlanner.crossSampled(fixed, limits, 1, 8, water).road(), type.name());
        }
    }

    @Test void aCliffBeyondProtectedGapsDoesNotBlockTheMiddleWaterCrossing() {
        var base = straightRoad(72, 64);
        var segments = base.roadSegmentList();
        var heights = new ArrayList<>(base.targetY());
        java.util.Collections.fill(heights.subList(0, 18), 90);
        java.util.Collections.fill(heights.subList(51, 72), 75);
        var spans = List.of(
                new RoadSpan(segments.get(17).middlePos(), segments.get(17).middlePos(), SpanType.PROTECTED_GAP),
                new RoadSpan(segments.get(31).middlePos(), segments.get(42).middlePos(), SpanType.ROAD_CROSSING),
                new RoadSpan(segments.get(51).middlePos(), segments.get(51).middlePos(), SpanType.PROTECTED_GAP));
        var road = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                segments, spans, heights, 1, 2);
        var limits = new CulvertPlanner.CrossingLimits(12, 0, 4);
        var result = CulvertPlanner.crossSampled(road, limits, 1, 8, waterBetween(33, 35, 63, 62));

        assertEquals(1, result.runs());
        assertEquals(List.of(65, 65, 65), result.road().targetY().subList(33, 36));
        assertEquals(heights.subList(0, 19), result.road().targetY().subList(0, 19));
        assertEquals(heights.subList(50, 72), result.road().targetY().subList(50, 72));
        assertEquals(spans, result.road().spans());
    }

    @Test void sampledWaterCompletesAWideCrossingBesideACulvertWithinTheLengthLimit() {
        var base = straightRoad(201, 64);
        CulvertPlanner.Probe water = (x, z) -> (x >= 38 && x <= 42) || (x >= 100 && x <= 120)
                ? CulvertPlanner.Water.wet(64, 63) : CulvertPlanner.Water.dry();
        var culvert = CulvertPlanner.cross(base, 6, 2, water);
        assertEquals(1, culvert.runs());
        var limited = new CulvertPlanner.CrossingLimits(12, 19, 2);
        assertSame(culvert.road(), CulvertPlanner.crossSampled(culvert.road(), limited, 1, 8, water).road());
        var limits = new CulvertPlanner.CrossingLimits(12, 20, 2);
        var result = CulvertPlanner.crossSampled(culvert.road(), limits, 1, 8, water);
        assertEquals(1, result.runs());
        assertEquals(SpanType.BRIDGE, result.road().spans().getLast().type());
        assertEquals(66, result.road().targetY().get(110));
        assertEquals(culvert.road().targetY().subList(0, 60), result.road().targetY().subList(0, 60));
        assertTrue(result.road().spans().containsAll(culvert.road().spans()));
    }

    @Test
    void aDeckAtOrOneBlockAboveWaterStillNeedsCulvertClearance() {
        for (int roadY : new int[]{64, 65}) {
            var road = straightRoad(40, roadY);
            var result = CulvertPlanner.cross(road, 6, 2, waterBetween(18, 20, 64, 63));
            assertTrue(result.changed(), "净空不足的贴水路面也应接入涵洞修复");
            assertEquals(66, result.road().targetY().get(19));
            assertEquals(roadY, result.road().targetY().getFirst());
            assertEquals(roadY, result.road().targetY().getLast());
        }
    }

    @Test
    void reuseAndJunctionAnchorsCannotBeRaisedByACulvert() {
        for (var type : List.of(SpanType.NETWORK_REUSE, SpanType.JUNCTION_ANCHOR, SpanType.TUNNEL_JUNCTION)) {
            var base = straightRoad(32, GROUND);
            var span = new RoadSpan(base.roadSegmentList().get(8).middlePos(), base.roadSegmentList().get(22).middlePos(), type);
            var road = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                    base.roadSegmentList(), List.of(span), base.targetY(), base.ownerA2dKey(), base.ownerB2dKey());
            assertSame(road, CulvertPlanner.cross(road, 6, 2, waterBetween(14, 16, WATER_SURFACE, BED)).road());
        }
    }

    @Test
    void theHighestWaterColumnSetsTheDeckEvenWhenAnotherColumnIsDeeper() {
        var base = straightRoad(40, GROUND);
        var stations = base.roadSegmentList().stream().map(station -> new RoadSegmentPlacement(station.middlePos(),
                List.of(station.middlePos(), station.middlePos().south()))).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(), base.targetY(), 1, 2);
        var result = CulvertPlanner.cross(road, 6, 4, (x, z) -> x >= 18 && x <= 20
                ? z == 0 ? CulvertPlanner.Water.wet(64, 61) : CulvertPlanner.Water.wet(65, 64)
                : CulvertPlanner.Water.dry());
        assertTrue(result.changed());
        assertEquals(67, result.road().targetY().get(19));
    }

    @Test
    void observedWaterQueriesThePlannedRoadLayer() {
        var road = straightRoad(40, 64);
        var probe = new CulvertPlanner.Probe() {
            @Override public CulvertPlanner.Water at(int x, int z) {
                throw new AssertionError("立体路线不能只按最高地表水查列");
            }
            @Override public CulvertPlanner.Water at(int x, int roadY, int z) {
                return x >= 15 && x <= 20 && roadY == 64 ? CulvertPlanner.Water.wet(64, 63) : CulvertPlanner.Water.dry();
            }
        };
        var raised = CulvertPlanner.crossObserved(road, 20, 1, 8, probe);
        assertTrue(raised.changed());
        assertEquals(66, raised.road().targetY().get(17));
        assertFalse(CulvertPlanner.crossObserved(straightRoad(40, 90), 20, 1, 8, probe).changed());
    }

    private static final int STATIONS = 24;
    private static final int GROUND = 63;
    private static final int WATER_SURFACE = 64;
    private static final int BED = 63;

    private static RoadData straightRoad(int stations, int surfaceY) {
        List<RoadSegmentPlacement> segments = new ArrayList<>();
        List<Integer> targetY = new ArrayList<>();
        for (int i = 0; i < stations; i++) {
            BlockPos middle = new BlockPos(i, surfaceY, 0);
            segments.add(new RoadSegmentPlacement(middle, List.of(middle)));
            targetY.add(surfaceY);
        }
        return new RoadData(3, 0, List.of(), List.of(), segments, List.of(), targetY,
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
    }

    private static CulvertPlanner.Probe waterBetween(int from, int to, int surfaceY, int bedY) {
        return (x, z) -> x >= from && x <= to
                ? CulvertPlanner.Water.wet(surfaceY, bedY)
                : CulvertPlanner.Water.dry();
    }

    @Test
    void aNarrowStreamIsCarriedOverInsteadOfFilledOrSkipped() {
        RoadData road = straightRoad(STATIONS, GROUND);

        CulvertPlanner.Result result = CulvertPlanner.cross(road, 6, 2,
                waterBetween(10, 12, WATER_SURFACE, BED));

        assertTrue(result.changed());
        assertEquals(1, result.runs());
        assertEquals(3, result.stations());
        assertNotSame(road, result.road(), "a changed route must be a new value, never a mutated one");

        List<Integer> heights = result.road().targetY();
        for (int x = 10; x <= 12; x++) {
            assertEquals(WATER_SURFACE + CulvertPlanner.DECK_ABOVE_WATER, heights.get(x),
                    "the deck must clear the water at station " + x);
        }
        assertEquals(65, heights.get(9), "引道每两站最多抬升一格");
        assertEquals(65, heights.get(8));
        assertEquals(64, heights.get(7));
        assertEquals(65, heights.get(13));
        assertEquals(65, heights.get(14));
        assertEquals(64, heights.get(15));
        for (int i = 2; i < heights.size(); i++) {
            assertTrue(Math.abs(heights.get(i) - heights.get(i - 2)) <= 1, "涵洞不能违反隔站坡限");
        }

        List<RoadSpan> spans = result.road().spans();
        assertEquals(1, spans.size());
        RoadSpan span = spans.getFirst();
        assertEquals(SpanType.CULVERT, span.type());
        assertEquals(new BlockPos(9, GROUND, 0), span.start(),
                "the span covers the raised approaches, so it can never name one station twice");
        assertEquals(new BlockPos(13, GROUND, 0), span.end());
    }

    @Test
    void aOneStationPuddleStillNamesTwoStations() {
        RoadData road = straightRoad(STATIONS, GROUND);

        CulvertPlanner.Result result = CulvertPlanner.cross(road, 6, 2,
                waterBetween(10, 10, WATER_SURFACE, BED));

        assertTrue(result.changed());
        assertEquals(1, result.runs());
        assertEquals(WATER_SURFACE + CulvertPlanner.DECK_ABOVE_WATER, result.road().targetY().get(10));
        RoadSpan span = result.road().spans().getFirst();
        assertEquals(new BlockPos(9, GROUND, 0), span.start());
        assertEquals(new BlockPos(11, GROUND, 0), span.end());
    }

    @Test
    void aWideWatercourseStaysABridgeJob() {
        RoadData road = straightRoad(STATIONS, GROUND);

        CulvertPlanner.Result result = CulvertPlanner.cross(road, 6, 2,
                waterBetween(8, 16, WATER_SURFACE, BED));

        assertFalse(result.changed());
        assertSame(road, result.road(), "nothing may be rewritten when the run is too wide");
    }

    @Test
    void deepWaterIsLeftToTheBridge() {
        RoadData road = straightRoad(STATIONS, GROUND);

        CulvertPlanner.Result result = CulvertPlanner.cross(road, 6, 2,
                waterBetween(10, 12, WATER_SURFACE, WATER_SURFACE - 4));

        assertFalse(result.changed(), "a 5-deep channel needs walls a culvert cannot carry");
        assertSame(road, result.road());
    }

    @Test
    void aDryRouteIsUntouched() {
        RoadData road = straightRoad(STATIONS, GROUND);

        CulvertPlanner.Result result = CulvertPlanner.cross(road, 6, 2, (x, z) -> CulvertPlanner.Water.dry());

        assertFalse(result.changed());
        assertSame(road, result.road());
    }

    @Test
    void refusesARampThatWouldRaiseTheFixedRouteEndpoint() {
        var road = straightRoad(STATIONS, GROUND);
        // 距离入口只有两站，原入口无法接到这段高位涵洞。
        assertSame(road, CulvertPlanner.cross(road, 6, 2,
                waterBetween(2, 4, WATER_SURFACE, BED)).road());
    }

    @Test
    void observedWaterExtendsAcrossTheOldBridgeApproach() {
        var base = straightRoad(40, 64);
        var centers = base.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var bridge = new RoadSpan(centers.get(8), centers.get(18), SpanType.BRIDGE);
        var road = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                base.roadSegmentList(), List.of(bridge), base.targetY(), base.ownerA2dKey(), base.ownerB2dKey());
        var result = CulvertPlanner.crossObserved(road, 20, 1, 8, waterBetween(19, 26, 64, 62));
        assertTrue(result.changed(), "旧桥的接岸范围也可能被真实山溪淹没");
        assertTrue(result.road().targetY().get(18) >= 65);
        assertTrue(result.road().targetY().get(19) >= 66);
        assertEquals(64, result.road().targetY().getFirst());
        assertEquals(64, result.road().targetY().getLast());
        for (int i = 2; i < 40; i++) {
            assertTrue(Math.abs(result.road().targetY().get(i) - result.road().targetY().get(i - 2)) <= 1);
        }
    }

    @Test
    void aRisingMountainStreamUsesItsLocalWaterLevels() {
        var segments = new ArrayList<RoadSegmentPlacement>();
        var heights = new ArrayList<Integer>();
        for (int i = 0; i < 110; i++) {
            var center = new BlockPos(i, 64 + Math.clamp(i - 15, 0, 70) / 2, 0);
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
            heights.add(center.getY());
        }
        var road = new RoadData(3, 0, List.of(), List.of(), segments, List.of(), heights, 41L, 42L);
        var result = CulvertPlanner.crossObserved(road, 20, 1, 8, (x, z) ->
                x >= 20 && x <= 79 ? CulvertPlanner.Water.wet(heights.get(x), heights.get(x) - 1)
                        : CulvertPlanner.Water.dry());
        assertTrue(result.changed(), "连续上升的水带不能统一抬成最高处的水平甲板");
        assertEquals(SpanType.BRIDGE, result.road().spans().getFirst().type());
        for (int i = 20; i <= 79; i++) assertTrue(result.road().targetY().get(i) >= heights.get(i) + 2);
        assertTrue(result.road().targetY().get(20) < result.road().targetY().get(79));
        for (int i = 2; i < 110; i++) {
            assertTrue(Math.abs(result.road().targetY().get(i) - result.road().targetY().get(i - 2)) <= 1);
        }
    }
}
