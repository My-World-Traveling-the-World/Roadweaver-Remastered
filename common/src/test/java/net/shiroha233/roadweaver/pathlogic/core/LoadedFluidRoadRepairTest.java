package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.RoadFluidClearance;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class LoadedFluidRoadRepairTest {
    @Test void shiftingAWindowKeepsItsWholeBlockGradePermission() {
        var base = road();
        var placements = base.roadSegmentList().stream().map(s ->
                new net.shiroha233.roadweaver.core.model.RoadSegmentPlacement(s.middlePos(), s.positions(), true)).toList();
        var road = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(), placements,
                base.spans(), base.targetY(), base.ownerA2dKey(), base.ownerB2dKey());
        var centers = placements.stream().map(s -> s.middlePos()).toList();
        var shifted = LoadedFluidRoadRepair.shift(road, centers, 40, 48, true, 3, 4);
        assertNotNull(shifted);
        assertTrue(shifted.roadSegmentList().get(44).middlePos().getZ() > 0);
        assertTrue(shifted.roadSegmentList().stream().allMatch(s -> s.steepGrade()));
    }

    @Test void confirmedLongLavaBeltLeavesTheRestOfTheRoadBuildable() {
        var road = road();
        var hitStations = IntStream.of(234, 235, 236, 237, 238, 239, 240, 243, 244, 248, 251,
                258, 259, 260, 261, 268, 421, 422, 423, 424);
        var hits = IntStream.concat(hitStations, IntStream.rangeClosed(365, 418))
                .mapToObj(station -> hit(station, station == 424)).toList();
        var validations = new AtomicInteger();
        var candidate = LoadedFluidRoadRepair.retainHazardGaps(road, hits, checked -> {
            validations.incrementAndGet();
            return FinalRoadWaterValidator.ValidationResult.success();
        });
        assertNotSame(road, candidate);
        assertEquals(1, validations.get());
        var masks = ConstructionSpanMasks.of(candidate, 0);
        assertEquals(75, masks.protectedGapCount());
        assertTrue(masks.protectedGapAt(365) && masks.protectedGapAt(418) && masks.protectedGapAt(425));
        assertFalse(masks.protectedGapAt(364) || masks.protectedGapAt(419) || masks.protectedGapAt(426));
        assertEquals(road.targetY(), candidate.targetY());
    }

    @Test void longInteriorLavaRunRemainsALocalGapInsteadOfRejectingTheWholeRoute() {
        var road = road();
        var hits = IntStream.rangeClosed(365, 429).mapToObj(station -> hit(station, false)).toList();
        var candidate = LoadedFluidRoadRepair.retainHazardGaps(road, hits,
                checked -> FinalRoadWaterValidator.ValidationResult.success());
        assertNotSame(road, candidate);
        var gaps = ConstructionSpanMasks.of(candidate, 0);
        assertEquals(65, gaps.protectedGapCount());
        assertTrue(gaps.protectedGapAt(365) && gaps.protectedGapAt(429));
        assertFalse(gaps.protectedGapAt(364) || gaps.protectedGapAt(430));
    }

    @Test void endpointHazardStillRejectsButDoesNotPublishAnInvalidRoute() {
        var road = road();
        var hits = List.of(hit(0, false), hit(365, false));
        assertSame(road, LoadedFluidRoadRepair.retainHazardGaps(road, hits,
                checked -> fail("端点冲突不能被发布为可连接道路")));
    }

    @Test void lowerAcrossTheEntireLavaBeltAndCheckTheNewRoofBeforePublication() {
        var road = road();
        var first = hit(413, true);
        var next = hit(424, true);
        var validations = new AtomicInteger();
        var bypass = LoadedFluidRoadRepair.planBypass(road, List.of(first, next), -64, candidate -> {
            if (validations.incrementAndGet() == 1) {
                return new FinalRoadWaterValidator.ValidationResult(false, RoadFluidClearance.REFUSAL, next);
            }
            return FinalRoadWaterValidator.ValidationResult.success();
        }, candidate -> List.of(new FinalRoadWaterValidator.Collision(424, new BlockPos(424, 106, 0),
                candidate.targetY().get(424), Integer.MIN_VALUE, Integer.MIN_VALUE, SpanType.TUNNEL, "lower_pool")),
                (base, shifted) -> shifted, candidate -> candidate.targetY().get(424) + RoadTunnelBuilder.roofOffset() < 106);
        assertNotSame(road, bypass);
        assertEquals(2, validations.get());
        var masks = ConstructionSpanMasks.of(bypass, 0);
        for (int i = 413; i <= 424; i++) assertTrue(masks.tunnelAt(i));
        assertEquals(0, masks.protectedGapCount());
        assertEquals(110, bypass.targetY().getFirst());
        assertEquals(110, bypass.targetY().getLast());
        for (int i = 7; i < bypass.targetY().size(); i++) {
            assertTrue(Math.abs(bypass.targetY().get(i) - bypass.targetY().get(i - 7)) <= 1);
        }
    }

    @Test void failedUnderpassLeavesOriginalGeometryForTheLateralDetour() {
        var road = road();
        var hits = List.of(hit(413, true));
        var rejected = LoadedFluidRoadRepair.planBypass(road, hits, -64,
                candidate -> FinalRoadWaterValidator.ValidationResult.success(),
                candidate -> fail("流体验证已通过"), (base, shifted) -> shifted, candidate -> false);
        assertSame(road, rejected);
        assertSame(road, FluidTunnelBypass.lower(road, hits, 105));
        for (var type : List.of(SpanType.JUNCTION_ANCHOR, SpanType.BRIDGE, SpanType.CULVERT,
                SpanType.ROAD_CROSSING, SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE)) {
            var stations = road.roadSegmentList();
            var span = new RoadSpan(stations.get(415).middlePos(), stations.get(419).middlePos(), type);
            var locked = new RoadData(3, 0, List.of(), List.of(), stations, List.of(span), road.targetY(), 12L, 34L);
            assertSame(locked, FluidTunnelBypass.lower(locked, hits, -64), type.name());
        }
    }

    @Test void lockedApproachKeepsOtherUnderpassesAndFitsBothDetoursTogether() {
        var source = road();
        var stations = source.roadSegmentList();
        var bridge = new RoadSpan(stations.get(70).middlePos(), stations.get(76).middlePos(), SpanType.BRIDGE);
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(bridge), source.targetY(), 12L, 34L);
        var obstacles = List.of(hit(600, true), hit(110, false), hit(35, false), hit(420, true));
        java.util.function.Function<RoadData, List<FinalRoadWaterValidator.Collision>> scan = candidate ->
                obstacles.stream().filter(hit -> {
                    int i = hit.segmentIndex();
                    return candidate.targetY().get(i) == 110 && candidate.roadSegmentList().get(i).middlePos().getZ() == 0;
                }).toList();
        var repaired = LoadedFluidRoadRepair.planBypass(road, obstacles, -64, candidate -> {
            var remaining = scan.apply(candidate);
            return remaining.isEmpty() ? FinalRoadWaterValidator.ValidationResult.success()
                    : new FinalRoadWaterValidator.ValidationResult(false, RoadFluidClearance.REFUSAL, remaining.getFirst());
        }, scan, (base, shifted) -> {
            for (int i : List.of(35, 110)) {
                assertEquals(stations.get(i), base.roadSegmentList().get(i));
                assertNotEquals(stations.get(i), shifted.roadSegmentList().get(i));
            }
            return shifted;
        }, candidate -> true);
        var masks = ConstructionSpanMasks.of(repaired, 4);
        for (int i : List.of(420, 600)) {
            assertTrue(masks.tunnelAt(i));
            assertTrue(repaired.targetY().get(i) < 110);
        }
        assertEquals(0, masks.protectedGapCount());
        assertEquals(stations.subList(66, 81), repaired.roadSegmentList().subList(66, 81));
        assertEquals(road.targetY().subList(66, 81), repaired.targetY().subList(66, 81));
        assertTrue(scan.apply(repaired).isEmpty());
    }

    @Test void shallowSourceAtTheBaseCanStayBelowTheNewPaving() {
        var road = road();
        var atStart = new FinalRoadWaterValidator.Collision(2, new BlockPos(2, 109, 0), 110,
                Integer.MIN_VALUE, Integer.MIN_VALUE, null, "loaded_non_water_fluid");
        var source = new FinalRoadWaterValidator.Collision(100, new BlockPos(100, 109, 0), 110,
                Integer.MIN_VALUE, Integer.MIN_VALUE, null, "loaded_non_water_fluid");
        // 再次复验时首端流体已消退，首端无接坡空间也不能阻断远处抬坡。
        var raised = LoadedFluidRoadRepair.planBypass(road, List.of(atStart, source), 105,
                candidate -> FinalRoadWaterValidator.ValidationResult.success(),
                candidate -> fail("无需再次扫描"), (base, shifted) -> fail("无需横移"), candidate -> true);
        assertEquals(110, raised.targetY().get(2));
        assertEquals(111, raised.targetY().get(100));
        assertEquals(110, raised.targetY().get(93));
        assertEquals(110, raised.targetY().get(107));
        assertEquals(road.roadSegmentList(), raised.roadSegmentList());
    }

    private static RoadData road() {
        var centers = IntStream.range(0, 989).mapToObj(station -> new BlockPos(station, 110, 0)).toList();
        return new RoadData(3, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(centers, 3),
                List.of(), centers.stream().map(BlockPos::getY).toList(), 12L, 34L);
    }

    private static FinalRoadWaterValidator.Collision hit(int station, boolean portal) {
        return new FinalRoadWaterValidator.Collision(station, new BlockPos(station, 110, 0), 110,
                Integer.MIN_VALUE, Integer.MIN_VALUE, null,
                portal ? "loaded_portal_excavation_fluid" : "loaded_non_water_fluid");
    }
}
