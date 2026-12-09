package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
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
