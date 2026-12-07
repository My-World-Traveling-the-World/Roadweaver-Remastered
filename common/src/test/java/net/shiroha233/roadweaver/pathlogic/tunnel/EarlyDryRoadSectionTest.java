package net.shiroha233.roadweaver.pathlogic.tunnel;

import com.mojang.serialization.JsonOps;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EarlyDryRoadSectionTest {
    private String previousProfileMode;

    @org.junit.jupiter.api.BeforeEach
    void selectDpForDpRegression() {
        previousProfileMode = System.getProperty("roadweaver.profileSolver");
        System.setProperty("roadweaver.profileSolver", "dp");
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProfileMode() {
        if (previousProfileMode == null) System.clearProperty("roadweaver.profileSolver");
        else System.setProperty("roadweaver.profileSolver", previousProfileMode);
    }

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void shallowPartsBecomeOpenCutsWhileTheCoveredMiddleKeepsItsTunnel() {
        var before = road();
        var selected = DryRoadCutFinalizer.sectionCandidates(before, p -> p.getX() >= 7 && p.getX() <= 12 ? 84 : 65).getFirst();
        assertEquals(List.of(span(before, 7, 12, SpanType.TUNNEL)), selected.spans());
        assertEquals(before.roadSegmentList(), selected.roadSegmentList());
        assertEquals(before.targetY(), selected.targetY());
        assertTrue(RoadDataValidator.validateForPublication(selected).valid());
        assertTrue(DryRoadCutFinalizer.selectionFits(before, selected, p -> p.getX() >= 7 && p.getX() <= 12 ? 84 : 65));
    }

    @Test
    void anIsolatedCoveredStationKeepsAnAdjacentPortalStation() {
        var before = road();
        var selected = DryRoadCutFinalizer.sectionCandidates(before, p -> p.getX() == 8 ? 84 : 65).getFirst();
        assertEquals(List.of(span(before, 7, 8, SpanType.TUNNEL)), selected.spans());
        assertTrue(RoadDataValidator.validateForPublication(selected).valid());
    }

    @Test
    void protectedAndJunctionMetadataRetainTheirOriginalStations() {
        var original = road();
        var gap = span(original, 3, 4, SpanType.PROTECTED_GAP);
        var junction = span(original, 8, 9, SpanType.TUNNEL_JUNCTION);
        var spans = new ArrayList<>(original.spans());
        spans.add(gap);
        spans.add(junction);
        var before = copy(original, original.roadSegmentList(), spans, original.targetY());
        var selected = DryRoadCutFinalizer.sectionCandidates(before, p -> 65).getFirst();
        assertTrue(selected.spans().contains(gap));
        assertTrue(selected.spans().contains(junction));
        for (int i : new int[] {3, 4, 8, 9}) {
            assertSame(before.roadSegmentList().get(i), selected.roadSegmentList().get(i));
            assertTrue(selected.spans().stream().filter(s -> s.type() == SpanType.TUNNEL)
                    .anyMatch(s -> s.start().getX() <= i && s.end().getX() >= i));
        }
    }

    @Test
    void continuousShelfKeepsItsRoofAndPublishesOnlyTheOpenWallSide() {
        var before = road();
        var selected = DryRoadCutFinalizer.sectionCandidates(before, EarlyDryRoadSectionTest::shelfGround).stream()
                .filter(r -> r.spans().equals(before.spans())).findFirst().orElseThrow();
        for (int i = 2; i <= 15; i++) assertEquals(1, selected.roadSegmentList().get(i).openTunnelSide());
        assertEquals(0, selected.roadSegmentList().get(1).openTunnelSide());
        assertEquals(0, selected.roadSegmentList().get(16).openTunnelSide());
        assertTrue(DryRoadCutFinalizer.selectionFits(before, selected, EarlyDryRoadSectionTest::shelfGround));
        var rebuilt = DryRoadCutFinalizer.retainSelectedSections(before, selected, List.of());
        assertEquals(before.spans(), rebuilt);
        var json = RoadData.CODEC.encodeStart(JsonOps.INSTANCE, selected).getOrThrow();
        assertEquals(selected, RoadData.CODEC.parse(JsonOps.INSTANCE, json).getOrThrow());
    }

    @Test
    void missingDryColumnsCannotAuthorizeAnyAlternative() {
        assertTrue(DryRoadCutFinalizer.sectionCandidates(road(), p -> Integer.MIN_VALUE).isEmpty());
    }

    @Test
    void recomputedUnsupportedOrWetShelfIsRejected() {
        var before = road();
        var selected = DryRoadCutFinalizer.sectionCandidates(before, EarlyDryRoadSectionTest::shelfGround).stream()
                .filter(r -> r.spans().equals(before.spans())).findFirst().orElseThrow();
        var raised = copy(selected, selected.roadSegmentList(), selected.spans(), java.util.Collections.nCopies(18, 70));
        assertFalse(DryRoadCutFinalizer.selectionFits(before, raised, EarlyDryRoadSectionTest::shelfGround));
        assertFalse(DryRoadCutFinalizer.selectionFits(before, selected,
                p -> p.getX() == 8 && p.getZ() == 3 ? Integer.MIN_VALUE : shelfGround(p)));
    }

    @Test
    void laterTunnelRefinementCannotReopenTheSelectedCut() {
        var before = road();
        var selected = DryRoadCutFinalizer.sectionCandidates(before, p -> p.getX() >= 7 && p.getX() <= 12 ? 84 : 65).getFirst();
        assertEquals(selected.spans(), DryRoadCutFinalizer.retainSelectedSections(before, selected, before.spans()));
    }

    @Test
    void landRefinementKeepsTheExplicitlySelectedUnderseaTunnel() {
        var base = road();
        var before = copy(base, base.roadSegmentList(), List.of(span(base, 1, 16, SpanType.BRIDGE)), base.targetY());
        var selected = copy(base, base.roadSegmentList(), List.of(span(base, 1, 16, SpanType.TUNNEL)), base.targetY());
        assertEquals(selected.spans(), DryRoadCutFinalizer.retainSelectedSections(before, selected, List.of()));
    }

    private static int shelfGround(BlockPos p) {
        return p.getZ() <= -3 ? 67 : p.getZ() >= 3 ? 60 : 64;
    }

    private static RoadData road() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 0; x < 18; x++) {
            var p = new BlockPos(x, 64, 0);
            stations.add(new RoadSegmentPlacement(p, List.of(p.north(), p, p.south())));
        }
        return new RoadData(3, 0, List.of(), List.of(), stations,
                List.of(new RoadSpan(stations.get(1).middlePos(), stations.get(16).middlePos(), SpanType.TUNNEL)),
                java.util.Collections.nCopies(18, 64), 121L, 122L);
    }

    private static RoadSpan span(RoadData road, int first, int last, SpanType type) {
        return new RoadSpan(road.roadSegmentList().get(first).middlePos(), road.roadSegmentList().get(last).middlePos(), type);
    }

    private static RoadData copy(RoadData base, List<RoadSegmentPlacement> stations, List<RoadSpan> spans, List<Integer> heights) {
        return new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(), stations, spans, heights,
                base.ownerA2dKey(), base.ownerB2dKey());
    }
}
