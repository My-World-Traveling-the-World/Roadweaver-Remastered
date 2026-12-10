package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TunnelSpanStateTest {
    @Test
    void clippedTunnelSpanRecognizesTheLanternStationsUsedByConstruction() {
        var centers = java.util.stream.IntStream.range(0, 25)
                .mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        var segments = centers.stream().map(center -> new RoadSegmentPlacement(center, List.of(center))).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), segments, List.of(),
                centers.stream().map(BlockPos::getY).toList(), 1, 2);
        var state = new SpanState();
        state.prepareLanterns(road, centers, road.targetY().stream().mapToInt(Integer::intValue).toArray(),
                new Span(5, 23), 2);
        var lantern = net.minecraft.world.level.block.Blocks.LANTERN.defaultBlockState();
        assertTrue(PortalSafetyRules.isOwnedTunnelLantern(lantern, centers.get(10).above(2), state.plannedLanterns),
                "施工按全路站号挂灯，裁切后的跨度仍须识别原灯位");
        assertTrue(PortalSafetyRules.isOwnedTunnelLantern(lantern, centers.get(20).above(2), state.plannedLanterns));
        assertFalse(PortalSafetyRules.isOwnedTunnelLantern(lantern, centers.get(5).above(2), state.plannedLanterns));
    }

    @Test
    void aChangedProfileOrClearanceGetsItsOwnLanternPreparationAndDomeHeight() {
        var center = new BlockPos(0, 64, 0);
        var road = new RoadData(3, 0, List.of(), List.of(),
                List.of(new RoadSegmentPlacement(center, List.of(center))), List.of(), List.of(64), 1, 2);
        var changed = new RoadData(3, 0, List.of(), List.of(), road.roadSegmentList(), List.of(), List.of(60), 1, 2);
        var config = ConfigService.get().roadAppearance();
        int before = config.tunnelClearHeight();
        try {
            var span = new Span(0, 0);
            var state = PlannedSectionBuilder.spanState(null, road, span, List.of(center));
            assertSame(state, PlannedSectionBuilder.spanState(null, road, span, List.of(center)));
            assertNotSame(state, PlannedSectionBuilder.spanState(null, changed, span, List.of(center)));
            int spring = RoadTunnelBuilder.domeSpring();
            config.setTunnelClearHeight(before + 2);
            assertEquals(spring + 2, RoadTunnelBuilder.domeSpring());
            assertNotSame(state, PlannedSectionBuilder.spanState(null, road, span, List.of(center)));
        } finally {
            config.setTunnelClearHeight(before);
            RoadTunnelBuilder.clearAll();
        }
    }
}
