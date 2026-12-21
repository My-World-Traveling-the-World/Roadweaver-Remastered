/* 文件职责：验证整路恢复预算共享，以及局部无解后保留可用路段的交付行为。 */
package net.shiroha233.roadweaver.pathlogic.core;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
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
    void sequentialAndNestedRepairsShareTheFirstDeadlineUntilCandidateExits() {
        long firstDeadline = System.nanoTime() + 1_000_000_000L;
        ProfileCandidateScope.inRoadCandidate(() -> {
            assertEquals(Long.MAX_VALUE, ProfileCandidateScope.recoveryDeadlineNanos());
            ProfileCandidateScope.inRoute(() -> true, firstDeadline, () -> {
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
        ProfileCandidateScope.inRoute(() -> true, System.nanoTime() - 1L, () -> {
            assertFalse(budget.take());
            assertFalse(budget.takeGeometry(candidate));
            return null;
        });
        assertTrue(budget.take(), "超时跳过的试算不能消费计数额度");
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
