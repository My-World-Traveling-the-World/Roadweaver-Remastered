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

    @Test void excessiveLavaRunStillRejectsWithoutPublishingAPatch() {
        var road = road();
        var hits = IntStream.rangeClosed(365, 429).mapToObj(station -> hit(station, false)).toList();
        assertSame(road, LoadedFluidRoadRepair.retainHazardGaps(road, hits,
                checked -> fail("超过连续缺口预算时不得进入发布复验")));
    }

    @Test void lowerAcrossTheEntireLavaBeltAndCheckTheNewRoofBeforePublication() {
        var road = road();
        var first = hit(413, true);
        var next = hit(424, true);
        var validations = new AtomicInteger();
        var bypass = LoadedFluidRoadRepair.tryUnderpass(road, List.of(first, next), -64, candidate -> {
            if (validations.incrementAndGet() == 1) {
                return new FinalRoadWaterValidator.ValidationResult(false, RoadFluidClearance.REFUSAL, next);
            }
            return FinalRoadWaterValidator.ValidationResult.success();
        }, candidate -> List.of(new FinalRoadWaterValidator.Collision(424, new BlockPos(424, 106, 0),
                candidate.targetY().get(424), Integer.MIN_VALUE, Integer.MIN_VALUE, SpanType.TUNNEL, "lower_pool")),
                candidate -> candidate.targetY().get(424) + RoadTunnelBuilder.roofOffset() < 106);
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
        var rejected = LoadedFluidRoadRepair.tryUnderpass(road, hits, -64,
                candidate -> FinalRoadWaterValidator.ValidationResult.success(),
                candidate -> fail("流体验证已通过"), candidate -> false);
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
