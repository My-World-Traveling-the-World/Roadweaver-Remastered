package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.tunnel.DryRoadCutFinalizer;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class EarlyTunnelProfileRecoveryTest {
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
    void successfulProfileAdaptsWithoutEnumeratingOrSpendingRecoveryTrials() {
        var profile = profile();
        var expected = profile();
        var adapted = new AtomicInteger();
        assertSame(expected, EarlyTunnelProfileRecovery.recover(() -> profile,
                () -> { fail("成功求坡不应再生成重复整路候选"); return List.of(); },
                v -> { fail("成功求坡不应重跑"); return null; },
                p -> { assertSame(profile, p); adapted.incrementAndGet(); return expected; },
                () -> { fail("纯断面比较不扣求坡预算"); return false; }));
        assertEquals(1, adapted.get());
    }

    @Test
    void trueRejectionUsesAtMostThreeSharedTrialsAndKeepsItsOriginalWitness() {
        var failure = rejected();
        var calls = new AtomicInteger();
        var budget = new AtomicInteger();
        var thrown = assertThrows(ProfileConflict.Rejected.class, () -> EarlyTunnelProfileRecovery.recover(
                () -> { throw failure; }, () -> List.of(variant(), variant(), variant(), variant()),
                v -> { calls.incrementAndGet(); throw rejected(); }, p -> p,
                () -> { budget.incrementAndGet(); return true; }));
        assertSame(failure, thrown);
        assertEquals(3, calls.get());
        assertEquals(3, budget.get());
    }

    @Test
    void exhaustedBudgetPreventsTheAdditionalWholeRouteSolve() {
        var failure = rejected();
        assertSame(failure, assertThrows(ProfileConflict.Rejected.class, () -> EarlyTunnelProfileRecovery.recover(
                () -> { throw failure; }, () -> List.of(variant()),
                v -> { fail("额度耗尽不能继续求坡"); return null; }, p -> p, () -> false)));
    }

    @Test
    void optionalSamplingFailurePreservesTheOriginalProfileFailure() {
        var failure = rejected();
        assertSame(failure, assertThrows(ProfileConflict.Rejected.class, () -> EarlyTunnelProfileRecovery.recover(
                () -> { throw failure; }, () -> { throw new IllegalStateException("missing terrain"); },
                v -> profile(), p -> p, () -> true)));
    }

    @Test
    void cancellationPropagatesFromSamplingAndVariantSolving() {
        var cancelled = new CancellationException("stop");
        assertSame(cancelled, assertThrows(CancellationException.class, () -> EarlyTunnelProfileRecovery.recover(
                () -> { throw rejected(); }, () -> { throw cancelled; }, v -> profile(), p -> p, () -> true)));
        assertSame(cancelled, assertThrows(CancellationException.class, () -> EarlyTunnelProfileRecovery.recover(
                () -> { throw rejected(); }, () -> List.of(variant()), v -> { throw cancelled; }, p -> p, () -> true)));
    }

    @Test
    void asynchronousFailuresCannotBeMistakenForRejectedTunnelVariants() {
        var cancelled = new CancellationException("stop");
        assertSame(cancelled, assertThrows(CancellationException.class, () -> EarlyTunnelProfileRecovery.recover(
                () -> { throw rejected(); }, () -> { throw new CompletionException(cancelled); },
                v -> profile(), p -> p, () -> true)));
        var fatal = new AssertionError("terrain");
        assertSame(fatal, assertThrows(AssertionError.class, () -> EarlyTunnelProfileRecovery.recover(
                () -> { throw rejected(); }, () -> List.of(variant()),
                v -> { throw new CompletionException(fatal); }, p -> p, () -> true)));
    }

    @Test
    void interruptedSamplingStopsTheSearchAndRestoresTheInterruptFlag() {
        var interrupted = new InterruptedException("sampling");
        try {
            var cancelled = assertThrows(CancellationException.class, () -> EarlyTunnelProfileRecovery.recover(
                    () -> { throw rejected(); }, () -> { throw new CompletionException(interrupted); },
                    v -> profile(), p -> p, () -> true));
            assertSame(interrupted, cancelled.getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void candidateAndItsAcceptanceRunInsideTheOriginalRecoveryScope() {
        var profile = profile();
        var budget = new AtomicInteger(1);
        var calls = new AtomicInteger();
        var result = ProfileCandidateScope.inRoute(() -> budget.getAndDecrement() > 0,
                () -> EarlyTunnelProfileRecovery.recover(() -> { throw rejected(); }, () -> List.of(variant()),
                        v -> { calls.incrementAndGet(); return profile; }, p -> p, ProfileCandidateScope::takeRecoveryTrial));
        assertSame(profile, result);
        assertEquals(1, calls.get());
        assertEquals(0, budget.get());
        assertFalse(ProfileCandidateScope.takeRecoveryTrial());
    }

    @Test
    void firstRejectionClassifiesRawRoadBeforeEnumeratingDrySections() {
        var raw = unclassifiedMountain();
        assertTrue(raw.spans().stream().noneMatch(span -> span.type() == SpanType.TUNNEL));
        var callbacks = new AtomicInteger();
        var result = EarlyTunnelProfileRecovery.recover(() -> { throw rejected(); },
                () -> EarlyTunnelProfileRecovery.dryVariants(raw, null, null, classified -> {
                    callbacks.incrementAndGet();
                    assertTrue(classified.spans().stream().anyMatch(span -> span.type() == SpanType.TUNNEL),
                            "首轮失败只有水域跨度，必须先从当前参考剖面识别实际洞段");
                    assertTrue(classified.spans().containsAll(raw.spans()));
                    assertSame(raw.roadSegmentList(), classified.roadSegmentList());
                    return List.of(classified);
                }), variant -> RoadProfileRecovery.Profile.fromRoad(variant.selected()), p -> p, () -> true);
        assertEquals(1, callbacks.get());
        assertTrue(result.spans().stream().anyMatch(span -> span.type() == SpanType.TUNNEL));
        assertEquals(raw.targetY(), result.heights());
    }

    @Test
    void drySectionsUseTheActiveReferenceWithoutRebuildingLegacyProposal() {
        var raw = unclassifiedMountain();
        var centers = raw.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] reference = new int[centers.size()];
        java.util.Arrays.fill(reference, 64);
        var variants = ProfileCandidateScope.vertical(centers, reference,
                () -> EarlyTunnelProfileRecovery.dryVariants(raw, null, null, classified -> {
                    assertEquals(java.util.Arrays.stream(reference).boxed().toList(), classified.targetY());
                    assertTrue(classified.spans().stream().anyMatch(span -> span.type() == SpanType.TUNNEL));
                    assertTrue(classified.spans().containsAll(raw.spans()));
                    assertSame(raw.roadSegmentList(), classified.roadSegmentList());
                    return List.of(classified);
                }));
        assertEquals(1, variants.size());
        assertArrayEquals(reference, variants.getFirst().reference());
        assertEquals(raw.roadSegmentList(), variants.getFirst().selected().roadSegmentList());
        assertTrue(variants.getFirst().selected().roadSegmentList().get(0).steepGrade());
        assertEquals(1, variants.getFirst().selected().roadSegmentList().get(0).openTunnelSide());
        var legacy = ProfileCandidateScope.legacy(centers,
                () -> EarlyTunnelProfileRecovery.dryVariants(raw, null, null, List::of));
        assertEquals(raw.targetY(), legacy.getFirst().selected().targetY());
        assertNull(legacy.getFirst().reference());
    }

    @Test
    void variantSafetyCheckUsesTheAdaptedFullFootprint() {
        var solved = profile();
        var adapted = profile();
        var order = new ArrayList<String>();
        var result = EarlyTunnelProfileRecovery.recover(() -> { throw rejected(); }, () -> List.of(variant()),
                variant -> { order.add("solve"); return solved; },
                profile -> { assertSame(solved, profile); order.add("adapt"); return adapted; }, () -> true,
                (variant, profile) -> {
                    order.add("check");
                    assertSame(adapted, profile, "断面转换前的洞壳争用不能抢先否决可修复候选");
                });
        assertSame(adapted, result);
        assertEquals(List.of("solve", "adapt", "check"), order);
    }

    @Test
    void variantSafetyFailureKeepsOriginalWitnessAndPropagatesCancellation() {
        var original = rejected();
        assertSame(original, assertThrows(ProfileConflict.Rejected.class,
                () -> EarlyTunnelProfileRecovery.recover(() -> { throw original; }, () -> List.of(variant()),
                        variant -> profile(), p -> p, () -> true, (variant, profile) -> { throw rejected(); })));
        var cancelled = new CancellationException("stop final check");
        assertSame(cancelled, assertThrows(CancellationException.class,
                () -> EarlyTunnelProfileRecovery.recover(() -> { throw original; }, () -> List.of(variant()),
                        variant -> profile(), p -> p, () -> true, (variant, profile) -> { throw cancelled; })));
    }

    @Test
    void solvedEarlyVariantHandsItsFootprintConflictToOuterRecoveryAndKeepsPublicationGate() {
        var road = foldedRoad();
        var geometry = RoadDataValidator.validateForPublication(road);
        assertEquals("full-width-clearance-conflict", geometry.reason());
        var profile = RoadProfileRecovery.Profile.fromRoad(road);
        var safetyCalls = new AtomicInteger();
        var result = EarlyTunnelProfileRecovery.recover(() -> { throw rejected(); },
                () -> List.of(new EarlyTunnelProfileRecovery.Variant("folded", road, road, null)),
                v -> profile, p -> p, () -> true, (variant, solved) -> {
                    var failure = EarlyTunnelProfileRecovery.checkGeometryAndSafety(road, true, () -> {
                        safetyCalls.incrementAndGet();
                        return null;
                    });
                    assertNull(failure);
                });
        assertSame(profile, result);
        assertEquals(1, safetyCalls.get());
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.checkedProfile(result, road.width()),
                "交回外层只允许继续修复，未经修复仍然不能通过最终全幅验收");
        var strict = EarlyTunnelProfileRecovery.checkGeometryAndSafety(road, false,
                () -> { fail("固定高度断面不能绕过全幅验收"); return null; });
        assertEquals("full-width-clearance-conflict", strict.reason());
    }

    @Test
    void footprintHandoffStillRejectsOtherGeometryAndAllSafetyFailures() {
        var shortRoad = road(64, 64, 64);
        var malformed = EarlyTunnelProfileRecovery.checkGeometryAndSafety(shortRoad, true,
                () -> { fail("非法几何不能交给后续安全验收"); return null; });
        assertEquals("road-too-short", malformed.reason());
        for (String reason : List.of("undersea-insufficient-rock", "protected-structure", "construction-height")) {
            var failure = new DryRoadCutFinalizer.Rejection(reason, new BlockPos(2, 80, 0));
            assertSame(failure, EarlyTunnelProfileRecovery.checkGeometryAndSafety(foldedRoad(), true, () -> failure));
        }
    }

    @Test
    void buildableLaterVariantPrecedesAnEarlierPendingFootprintRepair() {
        var folded = foldedRoad();
        var pending = RoadProfileRecovery.Profile.fromRoad(folded);
        var ready = profile();
        var first = new EarlyTunnelProfileRecovery.Variant("folded", folded, folded, null);
        var second = variant();
        var calls = new AtomicInteger();
        var result = ProfileCandidateScope.inRoute(() -> {
            var selected = EarlyTunnelProfileRecovery.recover(() -> { throw rejected(); }, () -> List.of(first, second),
                    candidate -> {
                        assertEquals(3, ProfileCandidateScope.remainingMinorGradeExceptions());
                        calls.incrementAndGet();
                        ProfileCandidateScope.rememberMinorGradeExceptions(candidate == first ? 2 : 1);
                        return candidate == first ? pending : ready;
                    }, p -> p, () -> true, (candidate, solved) -> {});
            assertEquals(2, ProfileCandidateScope.remainingMinorGradeExceptions());
            return selected;
        });
        assertSame(ready, result);
        assertEquals(2, calls.get());
    }

    @Test
    void rejectedInitialAndSectionRestoreTheirGradeAllowanceAndPermissions() {
        var first = variant();
        var second = variant();
        var ready = profile();
        var centers = ready.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
        ProfileCandidateScope.inRoute(() -> {
            var result = EarlyTunnelProfileRecovery.recover(() -> {
                ProfileCandidateScope.rememberMinorGradeExceptions(2);
                ProfileCandidateScope.rememberGradePermissions(centers, new boolean[]{true});
                throw rejected();
            }, () -> List.of(first, second), candidate -> {
                assertEquals(3, ProfileCandidateScope.remainingMinorGradeExceptions());
                assertNull(ProfileCandidateScope.approvedGradePairs(centers));
                ProfileCandidateScope.rememberMinorGradeExceptions(1);
                ProfileCandidateScope.rememberGradePermissions(centers, new boolean[]{true});
                return ready;
            }, p -> p, () -> true, (candidate, solved) -> {
                if (candidate == first) throw new IllegalStateException("section not buildable");
            });
            assertSame(ready, result);
            assertEquals(2, ProfileCandidateScope.remainingMinorGradeExceptions());
            assertArrayEquals(new boolean[]{true}, ProfileCandidateScope.approvedGradePairs(centers));
            return null;
        });
    }

    @Test
    void retainingPendingFootprintRestoresOnlyThatSelectedSectionsGradeState() {
        var folded = foldedRoad();
        var pending = RoadProfileRecovery.Profile.fromRoad(folded);
        var first = new EarlyTunnelProfileRecovery.Variant("folded", folded, folded, null);
        ProfileCandidateScope.inRoute(() -> {
            var selected = EarlyTunnelProfileRecovery.recover(() -> { throw rejected(); },
                    () -> List.of(first, variant()), candidate -> {
                        assertEquals(3, ProfileCandidateScope.remainingMinorGradeExceptions());
                        ProfileCandidateScope.rememberMinorGradeExceptions(candidate == first ? 2 : 1);
                        if (candidate != first) throw rejected();
                        return pending;
                    }, p -> p, () -> true);
            assertSame(pending, selected);
            assertEquals(1, ProfileCandidateScope.remainingMinorGradeExceptions());
            return null;
        });
    }

    @Test
    void fullRouteSectionAcceptanceAlsoConsumesTheSharedBudget() throws Exception {
        Path root = Path.of("").toAbsolutePath();
        while (!Files.isDirectory(root.resolve("common/src/main/java"))) root = root.getParent();
        String source = Files.readString(root.resolve("common/src/main/java/net/shiroha233/roadweaver/pathlogic/core/EarlyTunnelProfileRecovery.java"));
        int loop = source.indexOf("for (var candidate : choices)");
        int budget = source.indexOf("if (!ProfileCandidateScope.takeRecoveryTrial()) return profile;", loop);
        int check = source.indexOf("rejection = check(context, before, candidate);", loop);
        assertTrue(loop >= 0 && budget > loop && check > budget,
                "完整断面终验必须先取共同预算，候选枚举不能偷偷增加整路验收次数");
        assertTrue(source.contains("variant=section budget=shared"));
        assertTrue(source.contains("compute(context, segments, mutable, filter)"));
        assertTrue(source.contains("PathSpanExtractor.refineTunnelSpans(mutable, segments, heights"),
                "保留模式回写的已选桥隧必须进入后续细分");
        assertTrue(source.contains("PathSpanExtractor.refineTunnelSpans(settled, planned, profile"));
        assertTrue(source.contains("checkGeometryAndSafety(selected, true, () -> checkSafety(context, variant.before(), selected))"),
                "早期已定高候选须先核验水与保护，再将全幅冲突交回外层");
    }

    @Test
    void ordinaryPerTwoLimitRequiresAllThreeQualifiedStations() {
        var base = road(60, 61, 62, 62);
        assertFalse(EarlyTunnelProfileRecovery.gradeFits(base, true, 1));
        var stations = new ArrayList<>(base.roadSegmentList());
        for (int i = 0; i < 3; i++) {
            var p = stations.get(i);
            stations.set(i, new RoadSegmentPlacement(p.middlePos(), p.positions(), true, 0));
        }
        var permitted = copy(base, stations, List.of());
        assertTrue(EarlyTunnelProfileRecovery.gradeFits(permitted, true, 1));
        var middle = stations.get(1);
        stations.set(1, new RoadSegmentPlacement(middle.middlePos(), middle.positions(), false, 0));
        assertFalse(EarlyTunnelProfileRecovery.gradeFits(copy(base, stations, List.of()), true, 1));
    }

    @Test
    void newlyAddedUnderseaTunnelRequiresRockAtEverySideColumnAndDryPortals() {
        var before = road(40, 40, 40, 40, 40, 40);
        var tunnel = new RoadSpan(before.roadSegmentList().getFirst().middlePos(), before.roadSegmentList().getLast().middlePos(), SpanType.TUNNEL);
        var after = copy(before, before.roadSegmentList(), List.of(tunnel));
        CulvertPlanner.Probe deepWater = (x, z) -> x == 0 || x == 5 ? CulvertPlanner.Water.dry() : CulvertPlanner.Water.wet(80, 60);
        assertNull(EarlyTunnelProfileRecovery.newTunnelWaterRejection(before, after, deepWater, (x, z, roof) -> false));
        var shallowSide = EarlyTunnelProfileRecovery.newTunnelWaterRejection(before, after,
                (x, z) -> x == 2 && z == 3 ? CulvertPlanner.Water.wet(80, 42) : deepWater.at(x, z), (x, z, roof) -> false);
        assertEquals("undersea-insufficient-rock", shallowSide.reason());
        assertEquals(new BlockPos(2, 40, 3), shallowSide.position());
        assertNotNull(EarlyTunnelProfileRecovery.newTunnelWaterRejection(before, after,
                (x, z) -> CulvertPlanner.Water.wet(80, 60), (x, z, roof) -> false));
        assertNotNull(EarlyTunnelProfileRecovery.newTunnelWaterRejection(before, after,
                (x, z) -> x == 2 && z == 3 ? CulvertPlanner.Water.unavailable() : deepWater.at(x, z), (x, z, roof) -> false));
    }

    private static EarlyTunnelProfileRecovery.Variant variant() {
        var road = road(64, 64, 64);
        return new EarlyTunnelProfileRecovery.Variant("test", road, road, null);
    }

    private static RoadProfileRecovery.Profile profile() {
        return RoadProfileRecovery.Profile.fromRoad(road(64, 64, 64));
    }

    private static ProfileConflict.Rejected rejected() {
        return new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 2, 70, 64));
    }

    private static RoadData road(int... heights) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        var profile = new ArrayList<Integer>();
        for (int i = 0; i < heights.length; i++) {
            var center = new BlockPos(i, heights[i], 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center.north(), center, center.south())));
            profile.add(heights[i]);
        }
        return new RoadData(3, 0, List.of(), List.of(), stations, List.of(), profile, 1L, 2L);
    }

    private static RoadData unclassifiedMountain() {
        int[] terrain = new int[181];
        java.util.Arrays.fill(terrain, 64);
        for (int i = 60; i <= 120; i++) terrain[i] = 128;
        var base = road(terrain);
        var stations = new ArrayList<>(base.roadSegmentList());
        var first = stations.getFirst();
        stations.set(0, new RoadSegmentPlacement(first.middlePos(), first.positions(), true, 1));
        var spans = List.of(new RoadSpan(stations.get(3).middlePos(), stations.get(6).middlePos(), SpanType.BRIDGE),
                new RoadSpan(stations.get(9).middlePos(), stations.get(10).middlePos(), SpanType.PROTECTED_GAP));
        return copy(base, stations, spans);
    }

    private static RoadData foldedRoad() {
        int[][] turn = {{0,0,0},{1,1,0},{2,1,0},{3,2,0},{4,2,0},{5,3,0},{6,3,0},
                {7,4,1},{8,4,1},{7,5,0},{6,5,-1},{5,6,-2},{4,6,-3},{4,7,-4}};
        var points = new ArrayList<BlockPos>();
        for (int i = 28; i > 0; i--) points.add(new BlockPos(-i, 80, 0));
        for (int[] point : turn) points.add(new BlockPos(point[0], 80 + point[1], point[2]));
        var last = points.getLast();
        for (int i = 1; i <= 28; i++) points.add(last.north(i));
        var stations = PathPostProcessor.rasterizeStations(points, 5);
        return new RoadData(5, 0, List.of(), List.of(), stations, List.of(),
                stations.stream().map(station -> station.middlePos().getY()).toList(), 1L, 2L);
    }

    private static RoadData copy(RoadData road, List<RoadSegmentPlacement> stations, List<RoadSpan> spans) {
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(), stations, spans,
                road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }
}
