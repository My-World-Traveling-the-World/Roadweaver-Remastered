package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompiler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DryRoadCutStampSafetyTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void partialCutsInspectOnlyNewOrdinaryEdgesAtTheirFinalHeight() {
        var before = road(List.of(), 64);
        before = road(List.of(span(before, 1, 16, SpanType.TUNNEL)), 64);
        var after = road(List.of(span(before, 7, 12, SpanType.TUNNEL)), 90);
        var actual = DryRoadCutStampSafety.columns(before, after, 3);
        Set<BlockPos> expected = new HashSet<>();
        for (int edge : new int[] {0, 1, 2, 3, 4, 5, 13, 14, 15, 16}) {
            RoadChunkPlanCompiler.visitTerrainStampColumns(3, after.roadSegmentList().get(edge).middlePos(), 90,
                    after.roadSegmentList().get(edge + 1).middlePos(), 90, 3,
                    (x, z, low, high) -> expected.add(new BlockPos(x, 0, z)));
        }
        assertEquals(expected, actual.keySet());
        assertFalse(actual.containsKey(new BlockPos(9, 0, 3)), "保留洞身内远离新增边圆角的列没有普通塑形");
        assertTrue(actual.values().stream().allMatch(b -> b.minY() == 83 && b.maxY() >= 89));
        assertEquals(92, actual.get(new BlockPos(2, 0, 0)).maxY());
    }

    @Test
    void retainedTunnelAndProtectedEdgesProduceNoAdditionalStamp() {
        var base = road(List.of(), 64);
        var tunnel = span(base, 1, 16, SpanType.TUNNEL);
        var before = road(List.of(tunnel), 64);
        assertTrue(DryRoadCutStampSafety.columns(before, before, 3).isEmpty());
        var after = road(List.of(span(base, 0, 17, SpanType.PROTECTED_GAP)), 64);
        assertTrue(DryRoadCutStampSafety.columns(before, after, 3).isEmpty());
    }

    @Test
    void changedStationCountCannotSilentlySkipStampValidation() {
        var before = road(List.of(), 64);
        var after = new RoadData(3, 0, List.of(), List.of(), before.roadSegmentList().subList(0, 17), List.of(),
                java.util.Collections.nCopies(17, 64), 1L, 2L);
        assertThrows(IllegalArgumentException.class, () -> DryRoadCutStampSafety.columns(before, after, 3));
    }

    private static RoadData road(List<RoadSpan> spans, int height) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 0; x < 18; x++) {
            var p = new BlockPos(x, 64, 0);
            stations.add(new RoadSegmentPlacement(p, List.of(p.north(), p, p.south())));
        }
        return new RoadData(3, 0, List.of(), List.of(), stations, spans,
                java.util.Collections.nCopies(18, height), 1L, 2L);
    }

    private static RoadSpan span(RoadData road, int first, int last, SpanType type) {
        return new RoadSpan(road.roadSegmentList().get(first).middlePos(), road.roadSegmentList().get(last).middlePos(), type);
    }
}
