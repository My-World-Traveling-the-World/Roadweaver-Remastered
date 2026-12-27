/* 文件职责：核对单位站保持原路身份，并用真实稀疏见证区分站距与草稿锁高两类矛盾。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.ToolProvider;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RoadUnitStationsTest {
    @Test
    void shortenedCandidateRetainsOriginalAndAllPlanningAlternativesInOrder() {
        var endpoints = List.of(new BlockPos(0, 64, 0), new BlockPos(4, 64, 0));
        var modes = List.of(PlannedRoute.Mode.ROAD, PlannedRoute.Mode.ROAD);
        var bridge = new PlannedRoute(endpoints, List.of(PlannedRoute.Mode.ROAD, PlannedRoute.Mode.BRIDGE));
        var tunnel = new PlannedRoute(endpoints, List.of(PlannedRoute.Mode.ROAD, PlannedRoute.Mode.TUNNEL));
        var primary = new PlannedRoute(endpoints, modes).withAlternatives(List.of(bridge, tunnel));
        var choices = Road.candidates(primary, endpoints);
        assertEquals(4, choices.size());
        assertSame(endpoints, choices.get(0));
        assertSame(primary, choices.get(1));
        assertSame(bridge, choices.get(2));
        assertSame(tunnel, choices.get(3));
        assertEquals(3, Road.candidates(primary, primary).size());
    }

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void unitInputKeepsTheSameListsRoadAndStationObjects() {
        var source = stations(List.of(new BlockPos(0, 70, 0), new BlockPos(1, 70, 1), new BlockPos(2, 71, 1)));
        var road = road(source, List.of(), List.of(70, 70, 71));
        assertSame(source, RoadUnitStations.normalize(source, 5));
        assertSame(road, RoadUnitStations.normalize(road));
        assertSame(source, RoadUnitStations.normalize(RoadUnitStations.normalize(source, 5), 5));
        var empty = List.<RoadSegmentPlacement>of();
        assertSame(empty, RoadUnitStations.normalize(empty, 5));
    }

    @Test
    void insertedSectionsPreserveOriginalClippedFootprintsAndOnlyInheritJointFlags() {
        var source = new ArrayList<>(stations(List.of(new BlockPos(0, 90, 0), new BlockPos(4, 90, 0),
                new BlockPos(8, 92, 0), new BlockPos(12, 94, 0))));
        source.set(1, new RoadSegmentPlacement(source.get(1).middlePos(), List.of(new BlockPos(4, 0, 0)), true, -1));
        source.set(2, new RoadSegmentPlacement(source.get(2).middlePos(), source.get(2).positions(), true, -1));
        source.set(3, new RoadSegmentPlacement(source.get(3).middlePos(), source.get(3).positions(), false, 1));

        var normalized = RoadUnitStations.normalize(source, 5);

        assertEquals(13, normalized.size());
        for (int i = 0; i < source.size(); i++) assertSame(source.get(i), normalized.get(i * 4));
        assertEquals(List.of(new BlockPos(4, 0, 0)), normalized.get(4).positions());
        for (int i : new int[]{1, 2, 3, 9, 10, 11}) {
            assertFalse(normalized.get(i).steepGrade());
            assertEquals(0, normalized.get(i).openTunnelSide());
        }
        for (int i : new int[]{5, 6, 7}) {
            assertTrue(normalized.get(i).steepGrade());
            assertEquals(-1, normalized.get(i).openTunnelSide());
            assertTrue(normalized.get(i).positions().size() > 1, "新增站必须交出完整横断面");
        }
        assertUnitSteps(normalized);
        assertSame(normalized, RoadUnitStations.normalize(normalized, 5));
    }

    @Test
    void insertedOrdinaryMountainStationsRetainTheirApprovedSlopeWithoutNewPins() {
        var original = new ArrayList<RoadSegmentPlacement>();
        for (int x : new int[]{0, 2, 4, 6, 8}) {
            var center = new BlockPos(x, 64, 0);
            original.add(new RoadSegmentPlacement(center, List.of(center), x < 8));
        }
        var input = road(original, List.of(), List.of(64, 66, 68, 70, 70));
        var prepared = RoadUnitStations.prepare(input);
        var profile = RoadProfileRecovery.Profile.fromRoad(prepared.before());
        var revised = RoadProfileRecovery.solveRetainingExterior(original, profile,
                prepared.road().roadSegmentList(), candidate -> {
                    var centers = candidate.stream().map(RoadSegmentPlacement::middlePos).toList();
                    var pairs = RoadProfileRecovery.retainedWholeStepPairs(centers);
                    assertNotNull(pairs);
                    assertArrayEquals(new boolean[]{true, true, true, true, true, false, false}, pairs,
                            "插站只继承原山坡已许可路腿，后面的普通路不得获得许可");
                    var constraints = RoadProfileRecovery.retainHeightConstraints(centers,
                            new ProfileDpSource.Constraints(new int[candidate.size()], null, 8, null,
                                    new boolean[candidate.size()]));
                    for (int i : new int[]{1, 3, 5, 7}) {
                        assertFalse(constraints.pinned(i), "普通山坡新增列仍须按真实地形重新求坡");
                    }
                    return new RoadProfileRecovery.Profile(candidate, List.of(), prepared.road().targetY());
                });
        assertEquals(prepared.road().targetY(), revised.heights());
        assertNull(RoadProfileRecovery.retainedWholeStepPairs(revised.segments().stream()
                .map(RoadSegmentPlacement::middlePos).toList()));
    }

    @Test
    void sameColumnsAtDifferentLevelsKeepTheirOwnObjectsAndThreeDimensionalSpans() {
        var source = stations(List.of(new BlockPos(0, 64, 0), new BlockPos(4, 64, 0),
                new BlockPos(4, 80, 4), new BlockPos(0, 80, 4), new BlockPos(0, 80, 0)));
        var lower = new RoadSpan(source.get(0).middlePos(), source.get(1).middlePos(), SpanType.TUNNEL);
        var upper = new RoadSpan(source.get(3).middlePos(), source.get(4).middlePos(), SpanType.TUNNEL);
        var input = road(source, List.of(lower, upper), List.of(64, 64, 80, 80, 80));

        var normalized = RoadUnitStations.normalize(input);

        for (int i = 0; i < source.size(); i++) assertSame(source.get(i), normalized.roadSegmentList().get(i * 4));
        assertSame(lower, normalized.spans().get(0));
        assertSame(upper, normalized.spans().get(1));
        var index = RoadSpanStationIndex.firstMatch(normalized.roadSegmentList().stream()
                .map(RoadSegmentPlacement::middlePos).toList());
        assertEquals(0, index.find(lower.start()));
        assertEquals(16, index.find(upper.end()));
        assertEquals(64, normalized.targetY().get(0));
        assertEquals(80, normalized.targetY().get(16));
        assertUnitSteps(normalized.roadSegmentList());
    }

    @Test
    void insertedLowerStationCannotCaptureUpperHintEndpointAfterCodecRoundTrip() {
        var source = stations(List.of(new BlockPos(0, 150, 0), new BlockPos(4, 150, 0),
                new BlockPos(4, 150, 4), new BlockPos(2, 150, 4), new BlockPos(2, 150, 0)));
        var upper = new RoadSpan(source.get(3).middlePos(), source.get(4).middlePos(), SpanType.TUNNEL);
        var metadata = new RoadSpan(source.get(3).middlePos(), source.get(4).middlePos(), SpanType.NETWORK_REUSE);
        var input = road(source, List.of(upper, metadata), List.of(64, 64, 80, 80, 80));

        var preparation = RoadUnitStations.prepare(input);
        var normalized = preparation.road();

        assertEquals(15, normalized.roadSegmentList().size());
        assertEquals(new BlockPos(2, 64, 0), normalized.roadSegmentList().get(2).middlePos());
        assertEquals(new BlockPos(2, 80, 0), normalized.roadSegmentList().get(14).middlePos());
        int[] originals = {0, 4, 8, 10, 14};
        for (int i = 0; i < originals.length; i++) {
            var before = preparation.before().roadSegmentList().get(i);
            assertSame(before, normalized.roadSegmentList().get(originals[i]));
            assertEquals(source.get(i).positions(), before.positions());
            assertEquals(source.get(i).steepGrade(), before.steepGrade());
            assertEquals(source.get(i).openTunnelSide(), before.openTunnelSide());
            assertEquals(input.targetY().get(i), preparation.before().targetY().get(i));
        }
        assertSame(source.get(0), preparation.before().roadSegmentList().get(0));
        assertSpanEndpoints(normalized, 10, 14);
        var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, normalized).getOrThrow();
        var reopened = RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow();
        assertSpanEndpoints(reopened, 10, 14);
        assertSame(normalized, RoadUnitStations.normalize(normalized));
        assertEquals(input.targetY(), List.of(64, 64, 80, 80, 80));
        assertEquals(150, input.roadSegmentList().get(4).middlePos().getY());
    }

    @Test
    void firstCompleteProfileCanonicalizesInitialUnitHintCollisionsWithoutNewSampling() {
        var source = stations(List.of(new BlockPos(0, 150, 0), new BlockPos(4, 150, 0),
                new BlockPos(4, 150, 4), new BlockPos(2, 150, 4), new BlockPos(2, 150, 0)));
        var initial = RoadUnitStations.normalize(source, 5);
        var upper = new RoadSpan(initial.get(10).middlePos(), initial.get(14).middlePos(), SpanType.TUNNEL);
        var heights = List.of(64,64,64,64,64,68,72,76,80,80,80,80,80,80,80);
        var profile = new RoadProfileRecovery.Profile(initial, List.of(upper), heights);

        var canonical = RoadUnitStations.canonicalize(profile);

        assertEquals(initial.size(), canonical.segments().size());
        for (int i = 0; i < initial.size(); i++) assertEquals(initial.get(i).positions(), canonical.segments().get(i).positions());
        assertSame(heights, canonical.heights());
        assertSpanEndpoints(road(canonical.segments(), canonical.spans(), canonical.heights()), 10, 14);
        var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE,
                road(canonical.segments(), canonical.spans(), canonical.heights())).getOrThrow();
        assertSpanEndpoints(RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow(), 10, 14);
    }

    @Test
    void savedSpanWithExactFinalHeightCanIdentifyItsLayerEvenWhenCenterHintsCoincide() {
        var source = stations(List.of(new BlockPos(0, 150, 0), new BlockPos(1, 150, 0),
                new BlockPos(1, 150, 1), new BlockPos(0, 150, 1), new BlockPos(0, 150, 0)));
        var upper = new BlockPos(0, 80, 0);
        var input = road(source, List.of(new RoadSpan(source.get(3).middlePos(), upper, SpanType.TUNNEL),
                new RoadSpan(upper, upper, SpanType.JUNCTION_ANCHOR)), List.of(64, 68, 72, 76, 80));
        var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, input).getOrThrow();
        var normalized = RoadUnitStations.normalize(RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow());
        assertEquals(64, normalized.roadSegmentList().getFirst().middlePos().getY());
        assertEquals(upper, normalized.roadSegmentList().getLast().middlePos());
        var mask = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(normalized, 0);
        assertTrue(mask.tunnelAt(4) && mask.junctionAt(4));
        assertFalse(mask.tunnelAt(0) || mask.junctionAt(0));
    }

    @Test
    void identicalActualLayerAndUnresolvableEncodedEndpointsAreRejected() {
        var source = stations(List.of(new BlockPos(0, 150, 0), new BlockPos(4, 150, 0),
                new BlockPos(4, 150, 4), new BlockPos(2, 150, 4), new BlockPos(2, 150, 0)));
        var upper = new RoadSpan(source.get(3).middlePos(), source.get(4).middlePos(), SpanType.TUNNEL);
        var input = road(source, List.of(upper), List.of(64, 64, 64, 64, 64));
        assertThrows(ProfileConflict.Rejected.class, () -> RoadUnitStations.normalize(input));

        var duplicate = stations(List.of(new BlockPos(0, 150, 0), new BlockPos(1, 150, 0), new BlockPos(0, 150, 0)));
        var road = road(duplicate, List.of(new RoadSpan(duplicate.get(1).middlePos(), duplicate.get(2).middlePos(),
                SpanType.TUNNEL)), List.of(64, 72, 80));
        var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, road).getOrThrow();
        var reopened = RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow();
        assertThrows(ProfileConflict.Rejected.class, () -> RoadUnitStations.normalize(reopened));
    }

    @Test
    void interiorSameLayerOverlapWithoutAnAmbiguousSpanEndpointStaysForGeometryValidation() {
        var source = stations(List.of(new BlockPos(0, 150, 0), new BlockPos(4, 150, 0),
                new BlockPos(4, 150, 4), new BlockPos(2, 150, 4), new BlockPos(2, 150, 0)));
        var heights = List.of(64, 64, 64, 64, 64);
        var noSpans = assertDoesNotThrow(() -> RoadUnitStations.normalize(road(source, List.of(), heights)));
        assertEquals(new BlockPos(2, 64, 0), noSpans.roadSegmentList().get(2).middlePos());
        assertEquals(new BlockPos(2, 64, 0), noSpans.roadSegmentList().get(14).middlePos());
        assertSame(noSpans, RoadUnitStations.normalize(noSpans));

        var unrelated = new RoadSpan(source.get(1).middlePos(), source.get(2).middlePos(), SpanType.TUNNEL);
        var road = assertDoesNotThrow(() -> RoadUnitStations.normalize(road(source, List.of(unrelated), heights)));
        assertSpanEndpoints(road, 4, 8);
        var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, road).getOrThrow();
        assertSpanEndpoints(RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow(), 4, 8);
    }

    @Test
    void normalizedPointJunctionSurvivesRepeatedSameLayerStationsAndCodecReopening() {
        var shared = new BlockPos(0, 64, 0);
        var source = stations(List.of(shared, new BlockPos(1, 64, 0), new BlockPos(1, 64, 1),
                new BlockPos(0, 64, 1), shared));
        var input = road(source, List.of(new RoadSpan(shared, shared, SpanType.JUNCTION_ANCHOR)), List.of(64, 64, 64, 64, 64));
        assertEquals(1, input.spans().size());
        assertEquals(new RoadSpan(shared, shared, SpanType.JUNCTION_ANCHOR), input.spans().getFirst());

        assertSame(input, assertDoesNotThrow(() -> RoadUnitStations.normalize(input)));
        var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, input).getOrThrow();
        var reopened = RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow();
        assertSame(reopened, assertDoesNotThrow(() -> RoadUnitStations.normalize(reopened)));
    }

    @Test
    void sparsePointJunctionRebindsToItsSharedFinalLayerBeforeCodecReopening() {
        var source = stations(List.of(new BlockPos(0, 150, 0), new BlockPos(4, 150, 0),
                new BlockPos(4, 150, 4), new BlockPos(0, 150, 4), new BlockPos(0, 150, 0)));
        var pointAnchor = source.getLast().middlePos();
        var input = road(source, List.of(new RoadSpan(pointAnchor, pointAnchor, SpanType.JUNCTION_ANCHOR)),
                List.of(64, 64, 64, 64, 64));

        var preparation = assertDoesNotThrow(() -> RoadUnitStations.prepare(input));
        var normalized = preparation.road();

        assertEquals(17, normalized.roadSegmentList().size());
        var point = new BlockPos(0, 64, 0);
        assertEquals(new RoadSpan(point, point, SpanType.JUNCTION_ANCHOR), normalized.spans().getFirst());
        assertEquals(point, normalized.roadSegmentList().getFirst().middlePos());
        assertEquals(point, normalized.roadSegmentList().getLast().middlePos());
        for (int i = 0; i < source.size(); i++) {
            assertSame(preparation.before().roadSegmentList().get(i), normalized.roadSegmentList().get(i * 4));
            assertEquals(source.get(i).positions(), normalized.roadSegmentList().get(i * 4).positions());
        }
        assertUnitSteps(normalized.roadSegmentList());
        var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, normalized).getOrThrow();
        var reopened = RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow();
        assertSame(reopened, assertDoesNotThrow(() -> RoadUnitStations.normalize(reopened)));
    }

    @Test
    void pointJunctionCannotMergeDifferentFinalLayersInMemoryOrAfterCodecReopening() {
        var source = stations(List.of(new BlockPos(0, 150, 0), new BlockPos(1, 150, 0), new BlockPos(0, 150, 0)));
        var point = source.getLast().middlePos();
        var input = road(source, List.of(new RoadSpan(point, point, SpanType.JUNCTION_ANCHOR)), List.of(64, 72, 80));
        assertEquals(1, input.spans().size());
        assertThrows(ProfileConflict.Rejected.class, () -> RoadUnitStations.normalize(input));
        var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, input).getOrThrow();
        var reopened = RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow();
        assertThrows(ProfileConflict.Rejected.class, () -> RoadUnitStations.normalize(reopened));
    }

    @Test
    void insertedStationAtAnotherLayerCannotJoinTheSharedPointJunction() {
        var source = stations(List.of(new BlockPos(0, 150, 0), new BlockPos(4, 150, 0),
                new BlockPos(4, 150, 4), new BlockPos(-4, 150, -4), new BlockPos(-4, 150, 0), new BlockPos(0, 150, 0)));
        var point = source.getLast().middlePos();
        var input = road(source, List.of(new RoadSpan(point, point, SpanType.JUNCTION_ANCHOR)), List.of(64, 64, 80, 80, 64, 64));
        assertEquals(1, input.spans().size());
        assertThrows(ProfileConflict.Rejected.class, () -> RoadUnitStations.prepare(input),
                "原站两次经过同为64，插站新增的80路层仍不得共享该点锚");
    }

    @Test
    void physicalAndNonPointJunctionSpansStillRejectRepeatedEndpoints() {
        var source = stations(List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(0, 64, 0)));
        var point = source.getLast().middlePos();
        for (var type : SpanType.values()) {
            if (type == SpanType.JUNCTION_ANCHOR) continue;
            var input = road(source, List.of(new RoadSpan(point, point, type)), List.of(64, 64, 64));
            assertThrows(ProfileConflict.Rejected.class, () -> RoadUnitStations.normalize(input), type.name());
        }
        var nonPoint = road(source, List.of(new RoadSpan(point, source.get(1).middlePos(), SpanType.JUNCTION_ANCHOR)),
                List.of(64, 64, 64));
        assertThrows(ProfileConflict.Rejected.class, () -> RoadUnitStations.normalize(nonPoint));
    }

    @Test
    void sameLayerRepeatedSelfIntersectionSpanExposesARecoverableStationWitness() {
        var source = stations(List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0),
                new BlockPos(2, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0),
                new BlockPos(3, 64, 0), new BlockPos(4, 64, 0)));
        var input = road(source, List.of(new RoadSpan(source.get(1).middlePos(),
                source.get(2).middlePos(), SpanType.TUNNEL)),
                List.of(64, 64, 64, 64, 64, 64, 64));
        var failure = assertThrows(ProfileConflict.Rejected.class, () -> RoadUnitStations.normalize(input));
        assertTrue(failure.conflict().limitingStation() >= 0,
                "自交端点必须携带第二冲突站，交给外层局修绕开");
    }

    @Test
    void sharedPointJunctionStillEntersFullFootprintRecovery() {
        var source = stations(PathPostProcessor.densifyStationGaps(List.of(new BlockPos(0, 64, 0),
                new BlockPos(4, 64, 0), new BlockPos(4, 64, 4), new BlockPos(0, 64, 4), new BlockPos(0, 64, 0)), 1));
        var heights = List.of(64, 64, 64, 64, 64, 65, 66, 67, 68, 67, 66, 65, 64, 64, 64, 64, 64);
        var point = source.getLast().middlePos();
        var input = road(source, List.of(new RoadSpan(point, point, SpanType.JUNCTION_ANCHOR)), heights);
        var prepared = assertDoesNotThrow(() -> RoadUnitStations.prepare(input)).road();
        assertNotNull(RoadDataValidator.findFootprintClash(prepared, List.of(), ignored -> false));
        var searches = new java.util.concurrent.atomic.AtomicInteger();
        var failure = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.repairFinalFootprint(prepared,
                candidate -> RoadProfileRecovery.Profile.fromRoad(prepared),
                (line, station, conflict, accept) -> searches.incrementAndGet(), (profile, conflict) -> {}));
        assertEquals(ProfileConflict.Reason.SLOPE_WINDOW, failure.conflict().reason());
        assertTrue(searches.get() > 0, "同层单点路口锚必须继续接受完整路幅局部恢复");
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.requireFinalFootprint(prepared,
                (profile, conflict) -> {}));
    }

    @Test
    void consecutiveSameColumnStationsKeepEachOriginalIdentityBeforeLaterValidation() {
        var source = stations(List.of(new BlockPos(0, 70, 0), new BlockPos(0, 78, 0),
                new BlockPos(2, 78, 0), new BlockPos(2, 90, 0), new BlockPos(4, 90, 0)));
        var input = road(source, List.of(), List.of(70, 78, 78, 90, 90));

        var normalized = RoadUnitStations.normalize(input);

        int[] indices = {0, 1, 3, 4, 6};
        assertEquals(7, normalized.roadSegmentList().size());
        for (int i = 0; i < source.size(); i++) {
            assertSame(source.get(i), normalized.roadSegmentList().get(indices[i]));
            assertEquals(input.targetY().get(i), normalized.targetY().get(indices[i]));
        }
        assertEquals(List.of(70, 78, 78, 78, 90, 90, 90), normalized.targetY());
        // 相邻同列升八格仍由后续坡限拒绝；规范化不能偷偷合并两个身份来掩盖无解。
        assertUnitSteps(normalized.roadSegmentList());
    }

    @Test
    void protectedReuseAndJunctionMetadataRetainTheirOriginalAnchorsAndOrder() {
        var source = stations(List.of(new BlockPos(0, 70, 0), new BlockPos(2, 70, 0),
                new BlockPos(4, 70, 0), new BlockPos(6, 70, 0), new BlockPos(8, 70, 0)));
        var spans = List.of(new RoadSpan(source.get(0).middlePos(), source.get(1).middlePos(), SpanType.PROTECTED_GAP),
                new RoadSpan(source.get(1).middlePos(), source.get(3).middlePos(), SpanType.NETWORK_REUSE),
                new RoadSpan(source.get(3).middlePos(), source.get(4).middlePos(), SpanType.JUNCTION_ANCHOR));
        var input = road(source, spans, List.of(70, 70, 70, 70, 70));

        var normalized = RoadUnitStations.normalize(input);

        assertEquals(17L, normalized.ownerA2dKey());
        assertEquals(42L, normalized.ownerB2dKey());
        for (int i = 0; i < spans.size(); i++) assertSame(spans.get(i), normalized.spans().get(i));
        var index = RoadSpanStationIndex.firstMatch(normalized.roadSegmentList().stream()
                .map(RoadSegmentPlacement::middlePos).toList());
        assertEquals(2, index.find(spans.get(1).start()));
        assertEquals(6, index.find(spans.get(1).end()));
        for (int i = 0; i < source.size(); i++) assertSame(source.get(i), normalized.roadSegmentList().get(i * 2));
    }

    @Test
    void finalizedHeightsAreInterpolatedSeparatelyFromCenterTerrainHints() {
        var source = stations(List.of(new BlockPos(0, 150, 0), new BlockPos(2, 150, 0), new BlockPos(4, 150, 0)));
        var input = road(source, List.of(), List.of(-8, -7, -6));

        var normalized = RoadUnitStations.normalize(input);

        assertEquals(List.of(-8, -7, -7, -6, -6), normalized.targetY());
        assertEquals(150, normalized.roadSegmentList().get(1).middlePos().getY());
        assertEquals(List.of(-8, -7, -6), input.targetY());
        assertSame(input.roadSegmentList().get(1), normalized.roadSegmentList().get(2));
    }

    @Test
    void insertedCentersAndTheirWidthsUseTheExistingPreciseSamplingBatch() {
        var source = stations(List.of(new BlockPos(0, 150, 0), new BlockPos(2, 150, 0), new BlockPos(4, 150, 0)));
        var normalized = RoadUnitStations.normalize(source, 5);
        var centers = normalized.stream().map(RoadSegmentPlacement::middlePos).toList();
        var sampled = new ArrayList<BlockPos>();

        var input = TargetTerrainInputs.sample(normalized, centers, 0, positions -> {
            sampled.addAll(positions);
            var samples = new java.util.HashMap<Long, AccurateHeightSample>();
            for (var position : positions) {
                int height = position.getX() == 1 ? 95 : 70;
                samples.put(AccurateHeightSample.key(position.getX(), position.getZ()),
                        new AccurateHeightSample(height, height, height));
            }
            return samples;
        }, AccurateHeightSample::worldSurfaceWg, ignored -> { throw new AssertionError("完整精采不应回读世界"); });

        assertEquals(95, input.terrainY()[1], "新增列必须读真实精采，不能沿用150的插值提示");
        assertEquals(70, input.terrainY()[2]);
        // 精采按水平列取地形。同一列可以来自不同高度的中心站或相邻路肩。
        var expected = java.util.stream.Stream.concat(centers.stream(),
                normalized.stream().flatMap(station -> station.positions().stream()))
                .map(p -> AccurateHeightSample.key(p.getX(), p.getZ())).collect(java.util.stream.Collectors.toSet());
        var actual = sampled.stream().map(p -> AccurateHeightSample.key(p.getX(), p.getZ())).toList();
        assertEquals(expected, new java.util.HashSet<>(actual), "所有新增站和整幅路肩必须进入精采");
        assertEquals(expected.size(), actual.size(), "每个水平列只请求一次");
        assertTrue(sampled.stream().allMatch(p -> p.getX() >= -3 && p.getX() <= 7 && Math.abs(p.getZ()) <= 3),
                "只精采本路线已有走廊和路幅");
    }

    @Test
    void realSparseWitnessNeedsUnitStationsAndReleaseOfConflictingDraftHeights() {
        // .300 E17 profile-05121886 的317..360，44原站全部为两格边。新增列地形在本数学守卫
        // 中仅作线性提示，正式入口仍须精采；这里不能代替新增路幅施工验收。
        int[][] sample = {
                {1392,1530,136}, {1394,1528,136}, {1396,1526,135}, {1394,1526,135},
                {1392,1524,134}, {1390,1522,133}, {1392,1522,132}, {1394,1522,132},
                {1396,1520,131}, {1394,1520,130}, {1392,1520,130}, {1390,1520,129},
                {1388,1520,128}, {1386,1520,129}, {1384,1518,128}, {1382,1518,128},
                {1380,1516,127}, {1382,1516,125}, {1380,1514,124}, {1382,1514,124},
                {1384,1514,122}, {1386,1514,121}, {1384,1512,120}, {1382,1510,120},
                {1380,1508,120}, {1380,1506,120}, {1380,1504,119}, {1380,1502,119},
                {1380,1500,118}, {1382,1502,117}, {1384,1504,116}, {1386,1502,115},
                {1386,1500,115}, {1386,1498,114}, {1384,1496,114}, {1382,1494,114},
                {1380,1492,112}, {1382,1490,112}, {1384,1488,111}, {1386,1486,110},
                {1388,1484,109}, {1386,1482,109}, {1384,1480,108}, {1383,1478,108}
        };
        var points = Arrays.stream(sample).map(p -> new BlockPos(p[0], p[2], p[1])).toList();
        var source = stations(points);
        var heights = new ArrayList<>(points.stream().map(BlockPos::getY).toList());
        heights.set(heights.size() - 1, 106);
        var normalized = RoadUnitStations.normalize(road(source, List.of(), heights));
        assertEquals(87, normalized.roadSegmentList().size());
        int[] rawTerrain = points.stream().mapToInt(BlockPos::getY).toArray();
        int[] rawPins = heights.stream().mapToInt(Integer::intValue).toArray();
        var rawFixed = new boolean[rawTerrain.length];
        Arrays.fill(rawFixed, true);
        assertFalse(feasible(rawTerrain, rawPins, rawFixed));
        Arrays.fill(rawFixed, false);
        rawFixed[0] = rawFixed[rawFixed.length - 1] = true;
        assertFalse(feasible(rawTerrain, rawPins, rawFixed), "释放草稿不能弥补被压半的施工步数");
        int[] unitTerrain = normalized.roadSegmentList().stream().mapToInt(s -> s.middlePos().getY()).toArray();
        int[] unitPins = normalized.targetY().stream().mapToInt(Integer::intValue).toArray();
        var unitFixed = new boolean[unitTerrain.length];
        for (int i = 0; i < unitFixed.length; i += 2) unitFixed[i] = true;
        assertFalse(feasible(unitTerrain, unitPins, unitFixed), "旧草稿仍含未授权的局部整格跳变");
        Arrays.fill(unitFixed, false);
        unitFixed[0] = unitFixed[unitFixed.length - 1] = true;
        assertTrue(feasible(unitTerrain, unitPins, unitFixed));
        assertUnitSteps(normalized.roadSegmentList());
    }

    @Test
    void productionNormalizesBeforeRecoveryAndPreciselyResolvesPostprocessedInsertions() throws Exception {
        Path sourceRoot = Files.isDirectory(Path.of("src/main/java"))
                ? Path.of("src/main/java") : Path.of("common/src/main/java");
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null,
                    files.getJavaFileObjects(sourceRoot.resolve("net/shiroha233/roadweaver/pathlogic/core/Road.java"),
                            sourceRoot.resolve("net/shiroha233/roadweaver/pathlogic/core/EarlyTunnelProfileRecovery.java")));
            var methods = new ArrayList<MethodTree>();
            new TreeScanner<Void, Void>() {
                @Override public Void visitMethod(MethodTree method, Void unused) {
                    methods.add(method);
                    return super.visitMethod(method, unused);
                }
            }.scan(task.parse(), null);
            var initial = calls(methods.stream().filter(m -> m.getName().contentEquals("tryGenerateRoadCandidate")).findFirst().orElseThrow());
            int trim = callIndex(initial, "StructureRoadOffsetService.trimPathNearStructure");
            int normalize = callIndex(initial, "RoadUnitStations.normalize");
            int preparationCall = callIndex(initial, "prepareInitialRoadProfile");
            int spanWriteback = callIndex(initial, "RoadSpanProfileOps.applySpanWriteback");
            int finalizationCall = callIndex(initial, "prepareRoadForStructureFinalization");
            int structureFinalizer = callIndex(initial, "RoadStructureFinalizer.finish");
            assertTrue(trim < normalize && normalize < preparationCall);
            assertTrue(callIndex(initial, "SegmentPaver.pavementMode") < preparationCall,
                    "真实选材后的铺面模式必须先于初稿求解进入恢复入口");
            assertTrue(preparationCall < spanWriteback && spanWriteback < finalizationCall
                            && finalizationCall < structureFinalizer,
                    "初稿求解、跨度回写、施工涉水收尾与结构定稿必须保持阶段顺序");
            assertEquals("legacyProfile", initial.get(finalizationCall).getArguments().get(6).toString(),
                    "后续阶段必须沿用本次路线开始时读取的求坡模式");
            var preparation = calls(methods.stream().filter(m -> m.getName().contentEquals("prepareInitialRoadProfile")).findFirst().orElseThrow());
            callIndex(preparation, "RoadProfileRecovery.solve");
            preparation.stream().filter(call -> call.getMethodSelect().toString().equals("solveInitialProfile"))
                    .forEach(call -> assertEquals("pavementMode", call.getArguments().get(6).toString(),
                            "普通与整格候选都要交接同一条路的真实铺面模式"));
            assertEquals(List.of("segments", "width"), initial.get(normalize).getArguments().stream().map(Object::toString).toList());
            var finalization = calls(methods.stream().filter(m -> m.getName().contentEquals("prepareRoadForStructureFinalization"))
                    .findFirst().orElseThrow());
            int constructionRepair = callIndex(finalization, "RoadPathCalculator.repairFinalHeightConflict");
            int reconcile = callIndex(finalization, "reconcileSpans");
            var reconciliation = calls(methods.stream().filter(m -> m.getName().contentEquals("reconcileSpans"))
                    .findFirst().orElseThrow());
            var reconcileCall = reconciliation.get(callIndex(reconciliation, "RoadPlanConsistencyService.reconcile"));
            assertEquals("routeBridgeMinWaterDepth()", reconcileCall.getArguments().get(5).toString());
            assertEquals("spanExtractionCache", reconcileCall.getArguments().get(6).toString());
            int finalHeightRepair = callIndex(finalization, "RoadDataValidator.repairFinalHeightSteps");
            int finalValidation = callIndex(finalization, "RoadDataValidator.validateFinalRoad");
            int waterFinalizer = callIndex(finalization, "RoadWaterFinalizer.finish");
            assertTrue(constructionRepair < reconcile && reconcile < finalHeightRepair
                            && finalHeightRepair < finalValidation && finalValidation < waterFinalizer,
                    "施工回落、跨度一致性、末次修高、最终数据验证与涉水验收必须按原序执行");

            var post = calls(methods.stream().filter(m -> m.getName().contentEquals("repairPostprocessedFootprint")).findFirst().orElseThrow());
            int postNormalize = callIndex(post, "RoadUnitStations.prepare");
            int retaining = callIndex(post, "RoadProfileRecovery.solveRetainingExterior");
            int fullWidth = callIndex(post, "RoadProfileRecovery.repairFinalFootprint");
            assertTrue(postNormalize < retaining && retaining < fullWidth);
            assertEquals("baseline.roadSegmentList()", post.get(retaining).getArguments().getFirst().toString());
            var callback = assertInstanceOf(LambdaExpressionTree.class, post.get(retaining).getArguments().get(3));
            var statements = assertInstanceOf(BlockTree.class, callback.getBody()).getStatements();
            var solved = assertInstanceOf(VariableTree.class, statements.getFirst());
            var direct = assertInstanceOf(MethodInvocationTree.class, solved.getInitializer());
            assertEquals("solveInitialProfile", direct.getMethodSelect().toString());
            var profile = calls(methods.stream().filter(m -> m.getName().contentEquals("finish")).findFirst().orElseThrow());
            assertTrue(callIndex(profile, "RoadProfileRecovery.finish") < callIndex(profile, "RoadUnitStations.canonicalize"),
                    "首轮求解完成后必须将临时同提示路层改成可存档的真实三维端点");
            callIndex(profile, "RoadProfileRecovery.retainPermittedSteepStations");
            var settled = calls(methods.stream().filter(m -> m.getName().contentEquals("settleProfile")).findFirst().orElseThrow());
            callIndex(settled, "RoadProfileRecovery.retainPermittedSteepStations");
            assertEquals(List.of("candidate", "level", "cache", "terrain", "streams", "steep", "pavementMode", "baseline"),
                    direct.getArguments().stream().map(Object::toString).toList());
            var solveCalls = calls(methods.stream().filter(m -> m.getName().contentEquals("solveInitialProfile")).findFirst().orElseThrow());
            assertTrue(callIndex(solveCalls, "EarlyTunnelProfileRecovery.solve") >= 0);
            var computation = calls(methods.stream().filter(m -> m.getName().contentEquals("compute")).findFirst().orElseThrow());
            callIndex(computation, "context.owner().computeTargetY");
            assertTrue(methods.stream().filter(m -> m.getName().contentEquals("computeTargetY"))
                    .flatMap(m -> calls(m).stream()).anyMatch(c -> c.getMethodSelect().toString().equals("TargetYComputation.computeTargetY")));
        }
    }

    private static List<MethodInvocationTree> calls(Tree tree) {
        var result = new ArrayList<MethodInvocationTree>();
        new TreeScanner<Void, Void>() {
            @Override public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
                result.add(invocation);
                return super.visitMethodInvocation(invocation, unused);
            }
        }.scan(tree, null);
        return result;
    }

    private static int callIndex(List<MethodInvocationTree> calls, String name) {
        for (int i = 0; i < calls.size(); i++) {
            if (calls.get(i).getMethodSelect().toString().equals(name)) return i;
        }
        fail("缺少正式入口调用 " + name);
        return -1;
    }

    private static boolean feasible(int[] terrain, int[] pins, boolean[] fixed) {
        var constraints = new ProfileDpSource.Constraints(pins, null, 8, null, fixed);
        var bounds = ProfileDpSource.prepareBounds(terrain, new boolean[terrain.length], 5, 4, 1, 1, constraints);
        return ProfileFeasibility.project(terrain, bounds.lo(), bounds.hi(), 1, 1).isPresent();
    }

    private static List<RoadSegmentPlacement> stations(List<BlockPos> centers) {
        return PathPostProcessor.rasterizeStations(centers, 5);
    }

    private static RoadData road(List<RoadSegmentPlacement> placements, List<RoadSpan> spans, List<Integer> heights) {
        return new RoadData(5, 0, List.of(), List.of(), placements, spans, heights, 17L, 42L);
    }

    private static void assertUnitSteps(List<RoadSegmentPlacement> placements) {
        for (int i = 1; i < placements.size(); i++) {
            BlockPos a = placements.get(i - 1).middlePos(), b = placements.get(i).middlePos();
            assertTrue(Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ())) <= 1);
        }
    }

    private static void assertSpanEndpoints(RoadData road, int start, int end) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var first = RoadSpanStationIndex.firstMatch(centers);
        var last = new RoadSpanStationIndex();
        for (int i = 0; i < centers.size(); i++) last.add(centers.get(i), i);
        for (var span : road.spans()) {
            assertEquals(start, first.find(span.start()));
            assertEquals(end, first.find(span.end()));
            assertEquals(start, last.find(span.start()));
            assertEquals(end, last.find(span.end()));
        }
    }
}
