/* 文件职责：验证整路恢复预算共享，以及局部无解后保留可用路段的交付行为。 */
package net.shiroha233.roadweaver.pathlogic.core;

import net.shiroha233.roadweaver.util.RouteFailureScope;
import net.shiroha233.roadweaver.util.RouteFailureScope.Reason;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RoadRecoveryPolicyTest {
    @Test
    void candidateFailureKeepsMissingInputEvenAfterAnotherEntranceTimesOutOrConflicts() {
        var conflict = new ProfileConflict.Rejected(new ProfileConflict(
                ProfileConflict.Reason.LOCKED_HEIGHT, 4, 2, 68, 65));
        try (var scope = RouteFailureScope.open()) {
            var failures = new RoadCandidateFailures();
            failures.record(Reason.NO_FEASIBLE, conflict);
            failures.record(Reason.MISSING_INPUT, null);
            failures.record(Reason.DEADLINE, conflict);
            failures.finish();
            assertEquals(Reason.MISSING_INPUT, RouteFailureScope.reason(null));
        }
        var failures = new RoadCandidateFailures();
        failures.record(Reason.NO_FEASIBLE, conflict);
        failures.record(Reason.NO_FEASIBLE, conflict);
        assertSame(conflict, assertThrows(ProfileConflict.Rejected.class, failures::finish));
    }

    @Test
    void firstProfileFailureRetainsBuildableSectionsAndTheirSpansInBothDirections() {
        for (boolean reverse : new boolean[]{false, true}) {
            int size = 80;
            int[] terrain = java.util.stream.IntStream.range(0, size)
                    .map(i -> (i < size / 2) != reverse ? 100 : 160).toArray();
            var segments = java.util.stream.IntStream.range(0, size).mapToObj(i -> {
                var center = new BlockPos(i, terrain[i], 0);
                return new RoadSegmentPlacement(center, List.of(center));
            }).toList();
            var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
            var bridge = new net.shiroha233.roadweaver.core.model.RoadSpan(centers.get(8), centers.get(12),
                    net.shiroha233.roadweaver.core.model.SpanType.ROAD_CROSSING);
            boolean[] crossing = new boolean[size], fixed = new boolean[size];
            Arrays.fill(crossing, 8, 13, true);
            fixed[0] = fixed[size - 1] = true;
            var cfg = new net.shiroha233.roadweaver.config.ModConfig();
            var request = new TargetProfileSolver.Request(null, centers, terrain, terrain, crossing,
                    new boolean[size], fixed, terrain[0], terrain[size - 1],
                    net.shiroha233.roadweaver.config.sub.RoadGenerationConfig.from(cfg),
                    new net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits(4, 2, 4, 2, 4, 3), null);
            var repair = new TargetProfileRepair(constraints -> new TargetProfileRepair.Options(
                    null, null, false, null, crossing, null, ignored -> new boolean[size], centers, terrain));
            var mode = new net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PavementMode(false, false, false);
            var profile = ProfileCandidateScope.inRoadCandidate(() -> ProfileGapRecovery.solve(segments, 1, mode, () -> {
                try {
                    TargetProfileSolver.closeLegacyProfile(request, repair, (station, clearance) -> terrain[8], null);
                    return fail("六十格断崖不能直接接通");
                } catch (ProfileConflict.Rejected failure) {
                    ProfileCandidateScope.rememberFailedSpans(centers, List.of(bridge));
                    throw failure;
                }
            }));
            var road = profile.geometry(1);
            assertTrue(RoadDataValidator.validateForPublication(road).valid());
            assertEquals(terrain[0], road.targetY().getFirst());
            assertEquals(terrain[size - 1], road.targetY().getLast());
            assertTrue(road.spans().contains(bridge));
            var masks = ConstructionSpanMasks.of(road, 0);
            int gaps = 0;
            for (int i = 0; i < size; i++) {
                if (masks.protectedGapAt(i)) { gaps++; continue; }
                if (!crossing[i]) assertTrue(road.targetY().get(i) >= terrain[i] - 4 && road.targetY().get(i) <= terrain[i] + 2);
            }
            assertTrue(gaps > 0 && gaps < 8, "只隔离断崖，不能丢弃两侧平路");
            assertFalse(masks.protectedGapAt(0));
            assertFalse(masks.protectedGapAt(size - 1));
        }
    }

    @Test
    void missingHeightEvidenceAndCancellationCannotFabricatePartialRoads() {
        var center = BlockPos.ZERO;
        var segments = List.of(new RoadSegmentPlacement(center, List.of(center)));
        var mode = new net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PavementMode(false, false, false);
        var rejected = new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.NO_FEASIBLE_PROFILE, -1, -1, 0, 0));
        assertSame(rejected, assertThrows(ProfileConflict.Rejected.class, () -> ProfileCandidateScope.inRoadCandidate(() ->
                ProfileGapRecovery.solve(segments, 1, mode, () -> { throw rejected; }))));
        assertThrows(CancellationException.class, () -> ProfileCandidateScope.inRoadCandidate(() ->
                ProfileGapRecovery.solve(segments, 1, mode, () -> { throw new CancellationException(); })));
    }

    @Test
    void rejectedLocalCandidateRestoresItsShortGradeQuotaAndPermissions() {
        int[] terrain = {64, 64, 65, 65, 66, 66, 66, 66, 66};
        var centers = java.util.stream.IntStream.range(0, terrain.length)
                .mapToObj(i -> new BlockPos(i, terrain[i], 0)).toList();
        ProfileCandidateScope.inRoadCandidate(() -> {
            int remaining = ProfileCandidateScope.remainingMinorGradeExceptions();
            assertFalse(ProfileCandidateScope.testLocalCandidate(centers, false, candidate -> {
                shortGrade(0, false);
                return false;
            }));
            assertEquals(remaining, ProfileCandidateScope.remainingMinorGradeExceptions());
            assertNull(ProfileCandidateScope.approvedGradePairs(centers));
            assertArrayEquals(new int[]{64, 64, 65, 65, 66, 66, 66, 66, 66}, shortGrade(0, false));
            assertEquals(remaining - 1, ProfileCandidateScope.remainingMinorGradeExceptions());
            return null;
        });
    }

    @Test
    void failedNestedCandidateRestoresPreviouslyAcceptedPermissionBits() {
        var centers = List.of(BlockPos.ZERO, BlockPos.ZERO.east(), BlockPos.ZERO.east(2), BlockPos.ZERO.east(3));
        ProfileCandidateScope.inRoadCandidate(() -> {
            ProfileCandidateScope.rememberGradePermissions(centers, new boolean[]{true, false});
            var failure = new CancellationException("候选取消");
            assertSame(failure, assertThrows(CancellationException.class, () ->
                    ProfileCandidateScope.testLocalCandidate(centers, true, candidate -> {
                        ProfileCandidateScope.rememberMinorGradeExceptions(1);
                        ProfileCandidateScope.rememberGradePermissions(centers, new boolean[]{false, true});
                        throw failure;
                    })));
            assertArrayEquals(new boolean[]{true, false}, ProfileCandidateScope.approvedGradePairs(centers));
            assertEquals(3, ProfileCandidateScope.remainingMinorGradeExceptions());
            return null;
        });
    }

    @Test
    void failedInitialSteepTrialsReturnQuotaAndPermissionsBeforeTheNextCandidate() throws Exception {
        var road = sparseCorner();
        var segments = road.roadSegmentList();
        for (int outcome = 0; outcome < 3; outcome++) {
            int resultKind = outcome;
            ProfileCandidateScope.inRoadCandidate(() -> ProfileCandidateScope.inRoute(
                    () -> false, Long.MAX_VALUE, () -> {
                var failure = new ProfileConflict.Rejected(new ProfileConflict(
                        ProfileConflict.Reason.CUT_BUDGET, 4, 0, 66, 65));
                var session = new ProfileRecoverySession(road.width(), line -> { throw failure; },
                        (line, conflict, accept) -> fail("额度耗尽后不再搜索"),
                        (line, station, conflict, accept) -> fail("额度耗尽后不再搜索"),
                        (profile, conflict) -> {}, new ProfileFootprintHeightRepair.Budget(0));
                assertThrows(ProfileConflict.Rejected.class, () -> session.solve(segments, 0, line -> {
                    shortGrade(0, false);
                    ProfileCandidateScope.inRoute(() -> false, System.nanoTime() - 1L, () -> null);
                    if (resultKind == 0) return null;
                    if (resultKind == 1) throw failure;
                    return RoadProfileRecovery.Profile.fromRoad(road);
                }, false));
                assertEquals(3, ProfileCandidateScope.remainingMinorGradeExceptions());
                assertTrue(ProfileCandidateScope.gradeState().permissions().isEmpty());
                return null;
            }));
        }
    }

    @Test
    void failedMountainFallbackRestoresTheQuotaAfterItsFullWidthRecoveryFails() throws Exception {
        var road = sparseCorner();
        var attempts = new AtomicInteger();
        ProfileCandidateScope.inRoadCandidate(() -> ProfileCandidateScope.inRoute(
                () -> false, Long.MAX_VALUE, () -> {
            var witness = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0,
                    road.roadSegmentList().size() - 1, 160, 64);
            var session = new ProfileRecoverySession(road.width(),
                    line -> { throw new ProfileConflict.Rejected(witness); },
                    (line, conflict, accept) -> {},
                    (line, station, conflict, accept) -> {},
                    (profile, conflict) -> {}, new ProfileFootprintHeightRepair.Budget(0));
            assertThrows(ProfileConflict.Rejected.class, () -> session.solve(road.roadSegmentList(), 0, line -> {
                attempts.incrementAndGet();
                shortGrade(0, false);
                ProfileCandidateScope.inRoute(() -> false, System.nanoTime() - 1, () -> null);
                return RoadProfileRecovery.Profile.fromRoad(road);
            }, false));
            assertEquals(1, attempts.get(), "必须经过末尾高山锁高回落分支");
            assertEquals(3, ProfileCandidateScope.remainingMinorGradeExceptions());
            assertTrue(ProfileCandidateScope.gradeState().permissions().isEmpty());
            return null;
        }));
    }

    @Test
    void acceptedInitialSteepTrialKeepsItsQuotaAndPermission() {
        var segments = java.util.stream.IntStream.range(0, 9).mapToObj(i ->
                new RoadSegmentPlacement(new BlockPos(i, 64, 0), List.of(new BlockPos(i, 64, 0)))).toList();
        ProfileCandidateScope.inRoadCandidate(() -> {
            var session = new ProfileRecoverySession(1, line -> {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.CUT_BUDGET, 4, 0, 66, 65));
            }, (line, conflict, accept) -> fail(), (line, station, conflict, accept) -> fail(),
                    (profile, conflict) -> fail(), new ProfileFootprintHeightRepair.Budget(0));
            var result = session.solve(segments, 0, line -> new RoadProfileRecovery.Profile(
                    line, List.of(), Arrays.stream(shortGrade(0, false)).boxed().toList()), true);
            assertNotNull(result);
            assertEquals(2, ProfileCandidateScope.remainingMinorGradeExceptions());
            assertFalse(ProfileCandidateScope.gradeState().permissions().isEmpty());
            return null;
        });
    }

    @Test
    void ordinarySamplingAndSpanExtractionDoNotStartTheRecoveryWindow() {
        long duration = Math.clamp(ConfigService.routeSettings().planning().gradeRepairWindowBudgetMillis(),
                1_000L, 600_000L) * 1_000_000L;
        ProfileCandidateScope.inRoadCandidate(() -> {
            ProfileCandidateScope.inRoute(() -> false, () -> null);
            long firstCheck = System.nanoTime();
            long deadline = ProfileCandidateScope.inRoute(ProfileCandidateScope::recoveryDeadlineNanos);
            assertTrue(deadline >= firstCheck + duration && deadline <= System.nanoTime() + duration,
                    "首稿采样与跨度提取结束后，第一次实际局修才开始计时");
            assertEquals(deadline, ProfileCandidateScope.recoveryDeadlineNanos());
            assertEquals(deadline, ProfileCandidateScope.inRoute(ProfileCandidateScope::recoveryDeadlineNanos),
                    "同一候选后面的平台求坡必须共用第一次局修的截止时间");
            return null;
        });
    }

    @Test
    void sequentialAndNestedRepairsShareTheFirstDeadlineUntilCandidateExits() {
        long firstDeadline = System.nanoTime() + 1_000_000_000L;
        ProfileCandidateScope.inRoadCandidate(() -> {
            assertEquals(Long.MAX_VALUE, ProfileCandidateScope.recoveryDeadlineNanos());
            ProfileCandidateScope.inRoute(() -> true, firstDeadline, () -> {
                assertEquals(firstDeadline, ProfileCandidateScope.recoveryDeadlineNanos());
                long shortDeadline = firstDeadline - 500_000_000L;
                ProfileCandidateScope.inRoute(() -> true, shortDeadline, () -> {
                    assertEquals(shortDeadline, ProfileCandidateScope.recoveryDeadlineNanos());
                    return null;
                });
                assertEquals(firstDeadline, ProfileCandidateScope.recoveryDeadlineNanos());
                return ProfileCandidateScope.inRoute(() -> true, firstDeadline + 1_000_000L, () -> {
                    assertEquals(firstDeadline, ProfileCandidateScope.recoveryDeadlineNanos());
                    return null;
                });
            });
            assertEquals(firstDeadline, ProfileCandidateScope.recoveryDeadlineNanos());
            return ProfileCandidateScope.inRoute(() -> true, firstDeadline + 2_000_000L, () -> {
                assertEquals(firstDeadline, ProfileCandidateScope.recoveryDeadlineNanos(),
                        "后处理不能重新获得一份完整局修预算");
                return null;
            });
        });
        assertEquals(Long.MAX_VALUE, ProfileCandidateScope.recoveryDeadlineNanos());
    }

    @Test
    void expiredRecoveryCannotSpendReservedPlatformOrGeometryTrials() {
        var budget = new ProfileFootprintHeightRepair.Budget(1);
        var candidate = List.of(BlockPos.ZERO, BlockPos.ZERO.east());
        try (var failures = RouteFailureScope.open()) {
            ProfileCandidateScope.inRoute(() -> true, System.nanoTime() - 1L, () -> {
                assertFalse(budget.take());
                assertFalse(budget.takeGeometry(candidate));
                return null;
            });
            assertEquals(RouteFailureScope.Reason.DEADLINE,
                    RouteFailureScope.reason(null));
        }
        try (var failures = RouteFailureScope.open()) {
            assertTrue(budget.take(), "超时跳过的试算不能消费计数额度");
            assertFalse(budget.take());
            assertEquals(RouteFailureScope.Reason.TRIAL_LIMIT,
                    RouteFailureScope.reason(null));
        }
    }

    @Test
    void expiredRepairKeepsOnlyTheUnresolvedFootprintAsAGap() throws Exception {
        var road = sparseCorner();
        assertFalse(RoadDataValidator.validateForPublication(road).valid());
        var calls = new AtomicInteger();
        long expired = System.nanoTime() - 1L;
        var result = ProfileCandidateScope.inRoute(() -> true, expired, () ->
                RoadProfileRecovery.repairFinalFootprint(road,
                        line -> { calls.incrementAndGet(); return RoadProfileRecovery.Profile.fromRoad(road); },
                        (line, station, conflict, accept) -> fail("预算耗尽后不得重新搜索"),
                        (profile, conflict) -> {}));
        assertEquals(0, calls.get(), "已有可用剖面时不用在超时后再求整路");
        assertTrue(result.hasProtectedGap());
        assertTrue(RoadDataValidator.validateForPublication(result).valid());
        assertEquals(road.roadSegmentList(), result.roadSegmentList());
        assertEquals(road.targetY(), result.targetY());
        assertTrue(result.spans().containsAll(road.spans()), "隧道等原跨度继续保留");
        var masks = ConstructionSpanMasks.of(result, 0);
        assertFalse(masks.protectedGapAt(0));
        assertFalse(masks.protectedGapAt(result.targetY().size() - 1));
    }

    @Test
    void cancellationStillStopsTheCandidateAndRestoresItsBudget() throws Exception {
        var road = sparseCorner();
        assertThrows(CancellationException.class, () -> ProfileCandidateScope.inRoadCandidate(() ->
                RoadProfileRecovery.repairFinalFootprint(road,
                        line -> { throw new CancellationException("cancelled"); },
                        (line, station, conflict, accept) -> { throw new CancellationException("cancelled"); },
                        (profile, conflict) -> {})));
        assertEquals(Long.MAX_VALUE, ProfileCandidateScope.recoveryDeadlineNanos());
    }

    private static RoadData sparseCorner() throws Exception {
        try (var input = RoadRecoveryPolicyTest.class.getResourceAsStream("/construction/1056-sparse-corner.json");
             var reader = new InputStreamReader(java.util.Objects.requireNonNull(input), StandardCharsets.UTF_8)) {
            return RoadData.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseReader(reader).getAsJsonObject()
                    .getAsJsonObject("case").get("road")).getOrThrow();
        }
    }

    @Test
    void legacyInitialProfileTriesAShortGradeBeforeSearchingAnotherCorridor() {
        int[] terrain = {64, 64, 65, 65, 66, 66, 66, 66, 66};
        var segments = java.util.stream.IntStream.range(0, terrain.length).mapToObj(i -> {
            var center = new BlockPos(i, terrain[i], 0);
            return new RoadSegmentPlacement(center, List.of(center));
        }).toList();
        var attempts = new AtomicInteger();
        var result = RoadProfileRecovery.solve(segments, 1, true, line -> {
            throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.CUT_BUDGET, 7, 0, 66, 65));
        }, (line, conflict, accept) -> fail("短坡例外应先于换村口"),
                (line, station, conflict, accept) -> fail("短坡例外应先于几何重搜"), line -> {
                    attempts.incrementAndGet();
                    return new RoadProfileRecovery.Profile(line, List.of(), Arrays.stream(shortGrade(0, false)).boxed().toList());
                }, (profile, conflict) -> fail("短坡已可通行"));
        assertEquals(1, attempts.get());
        assertEquals(Arrays.stream(terrain).boxed().toList(), result.heights());
    }

    @Test
    void threeSeparateShortGradesCanPassInOneProjection() {
        int[] terrain = new int[90];
        for (int i = 0; i < terrain.length; i++) {
            int local = i % 30;
            terrain[i] = 64 + 2 * (i / 30) + (local >= 2 ? 1 : 0) + (local >= 4 ? 1 : 0);
        }
        ProfileCandidateScope.inRoadCandidate(() -> {
            assertArrayEquals(terrain, shortGrade(terrain, 0));
            assertFalse(ProfileCandidateScope.canUseMinorGradeException());
            return null;
        });
    }

    @Test
    void manyIndependentFootprintGapsDoNotInheritTheSearchRoundLimit() throws Exception {
        var source = sparseCorner();
        var segments = new java.util.ArrayList<RoadSegmentPlacement>();
        var spans = new java.util.ArrayList<net.shiroha233.roadweaver.core.model.RoadSpan>();
        var heights = new java.util.ArrayList<Integer>();
        for (int piece = 0; piece < 13; piece++) {
            int offset = piece * 256;
            for (var segment : source.roadSegmentList()) {
                segments.add(new RoadSegmentPlacement(segment.middlePos().offset(offset, 0, 0),
                        segment.positions().stream().map(pos -> pos.offset(offset, 0, 0)).toList(),
                        segment.steepGrade(), segment.openTunnelSide()));
            }
            for (var span : source.spans()) spans.add(new net.shiroha233.roadweaver.core.model.RoadSpan(
                    span.start().offset(offset, 0, 0), span.end().offset(offset, 0, 0), span.type()));
            heights.addAll(source.targetY());
        }
        var road = new RoadData(source.width(), source.roadType(), source.materials(), source.slabMaterials(),
                segments, spans, heights, source.ownerA2dKey(), source.ownerB2dKey());
        var result = RoadProfileRecovery.retainFootprintGaps(road);
        assertNotNull(result);
        assertEquals(road.targetY(), result.targetY());
        assertEquals(road.roadSegmentList(), result.roadSegmentList());
        assertNull(RoadDataValidator.findFootprintClash(result, List.of(), i -> false));
    }

    @Test
    void threeShortGradeExceptionsShareTheRoadLimitAndStillKeepWalkableSteps() {
        ProfileCandidateScope.inRoadCandidate(() -> {
            for (int trial = 0; trial < 3; trial++) {
                int[] profile = shortGrade(trial, false);
                for (int i = 1; i < profile.length; i++) assertTrue(Math.abs(profile[i] - profile[i - 1]) <= 1);
            }
            assertThrows(ProfileConflict.Rejected.class, () -> shortGrade(3, false));
            return null;
        });
        ProfileCandidateScope.inRoadCandidate(() -> {
            assertThrows(ProfileConflict.Rejected.class, () -> shortGrade(4, true),
                    "软坡例外不能放行相邻两格的实体断阶");
            assertArrayEquals(new int[]{64, 64, 65, 65, 66, 66, 66, 66, 66}, shortGrade(5, false),
                    "失败试算不消费成功例外，下一条道路也有独立额度");
            return null;
        });
    }

    private static int[] shortGrade(int trial, boolean hardStep) {
        int[] terrain = hardStep ? new int[]{64, 64, 66, 66, 66, 66, 66, 66, 66}
                : new int[]{64, 64, 65, 65, 66, 66, 66, 66, 66};
        return shortGrade(terrain, trial);
    }

    private static int[] shortGrade(int[] terrain, int trial) {
        var centers = java.util.stream.IntStream.range(0, terrain.length)
                .mapToObj(i -> new BlockPos(20 * trial + i, terrain[i], 0)).toList();
        var limits = new ProfileDpSource.Constraints(new int[terrain.length], null, 8, null,
                new boolean[terrain.length], ProfileGradeWindow.from(centers, null, null, GradeCap.Mode.LOOSE));
        var options = new TargetProfileRepair.Options(null, null, true, null, null, null,
                ignored -> new boolean[terrain.length], centers, terrain);
        return TargetProfileRepair.solveForRoad(terrain, null, 0, 0, 1, 1, limits, options).orElseThrow();
    }
}
