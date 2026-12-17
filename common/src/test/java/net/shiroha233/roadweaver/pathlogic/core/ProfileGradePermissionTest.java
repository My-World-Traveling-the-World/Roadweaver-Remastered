/* 文件职责：验证已求解的高山长坡许可随旧路腿进入局修和后处理，新路腿仍受实际硬约束限制。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ProfileGradePermissionTest {
    @Test
    void productionProfileRebuildKeepsOrderedOldLegApprovalAfterReplacingTerrainYWithTargetY() throws Exception {
        var centers = mountain();
        var rebuild = net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator.class.getDeclaredMethod(
                "rebuildRoadDataFromProfileInternal", RoadData.class, List.class, int.class);
        rebuild.setAccessible(true);
        ProfileCandidateScope.inRoadCandidate(() -> {
            int[] approved = solve(centers, true, constraints(centers));
            for (int i = 8; i <= 112; i++) approved[i]--;
            var target = IntStream.range(0, centers.size()).mapToObj(i -> centers.get(i).atY(approved[i])).toList();
            var road = new RoadData(1, 0, List.of(), List.of(), stations(centers), List.of(),
                    Arrays.stream(approved).boxed().toList(), 1, 2);
            try {
                var rebuilt = (RoadData) rebuild.invoke(null, road, target, -1);
                assertNotNull(rebuilt);
                var nextCenters = rebuilt.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
                assertEquals(target, nextCenters, "实际生产重建会把所有中心Y改为定稿路面Y");
                assertNotEquals(centers.get(40), nextCenters.get(40));
                assertTrue(rebuilt.roadSegmentList().stream().noneMatch(RoadSegmentPlacement::steepGrade));
                assertNotNull(RoadProfileRecovery.retainedWholeStepPairs(nextCenters),
                        "明确原站序的正常施工重建仍须交接高山许可");
                assertArrayEquals(approved, solve(nextCenters, false, constraints(nextCenters)));

                var detour = new ArrayList<>(target);
                for (int i = 40; i <= 80; i++) detour.set(i, target.get(i).offset(0, 0, 4));
                var rerouted = (RoadData) rebuild.invoke(null, road, detour, -1);
                assertNotNull(rerouted);
                var detourCenters = rerouted.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
                var pairs = RoadProfileRecovery.retainedWholeStepPairs(detourCenters);
                assertNotNull(pairs, "全线重栅格也应保留首尾真实旧路腿");
                assertTrue(pairs[0]);
                assertTrue(pairs[pairs.length - 1]);
                for (int i = 0; i < pairs.length; i++) {
                    if (detourCenters.get(i).getZ() == 4) assertFalse(pairs[i], "新增旁路必须自行取得许可");
                }
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("调用实际生产重建入口失败", failure);
            }
            return null;
        });
    }

    @Test
    void gentleMountainApprovalSurvivesNormalReprofileAndLaterRecoveryScopes() {
        var centers = mountain();
        assertThrows(ProfileConflict.Rejected.class, () -> solve(centers, false, constraints(centers)));
        ProfileCandidateScope.inRoadCandidate(() -> {
            int[] approved = ProfileCandidateScope.inRoute(() -> solve(centers, true, constraints(centers)));
            var stations = stations(centers);
            var marked = ProfileCandidateGeometry.markSteepStations(stations, Arrays.stream(approved).boxed().toList());
            assertTrue(marked.stream().noneMatch(RoadSegmentPlacement::steepGrade),
                    "每四站升一格的长坡没有连续整格台阶，不能依赖施工陡坡标记存放长坡资格");
            assertNotNull(RoadProfileRecovery.retainedWholeStepPairs(centers));
            var before = new RoadProfileRecovery.Profile(stations, List.of(), Arrays.stream(approved).boxed().toList());
            var platform = RoadProfileRecovery.solveRetainingPlatform(before, 40, 48, 111, 12, line -> {
                var nextCenters = line.stream().map(RoadSegmentPlacement::middlePos).toList();
                int[] heights = solve(nextCenters, false, constraints(nextCenters));
                return new RoadProfileRecovery.Profile(line, List.of(), Arrays.stream(heights).boxed().toList());
            });
            for (int i = 40; i <= 48; i++) assertEquals(111, platform.heights().get(i));
            assertEquals(approved[0], platform.heights().getFirst());
            assertEquals(approved[approved.length - 1], platform.heights().getLast());
            assertDoesNotThrow(() -> RoadProfileRecovery.checkedProfile(platform, 1),
                    "局部调坡仍须通过实际铺面与净空检查");
            assertArrayEquals(approved, ProfileCandidateScope.inRoute(() -> solve(centers, false, constraints(centers))));
            assertArrayEquals(approved, solve(centers, false, constraints(centers)),
                    "后处理已退出首次恢复额度作用域，仍须沿用同一旧路腿的正式许可");
            return null;
        });
        assertNull(RoadProfileRecovery.retainedWholeStepPairs(centers));
        assertThrows(ProfileConflict.Rejected.class, () -> solve(centers, false, constraints(centers)));
    }

    @Test
    void rejectedMountainSolveDoesNotGrantPermission() {
        var centers = mountain();
        ProfileCandidateScope.inRoadCandidate(() -> {
            var original = constraints(centers);
            int[] ceiling = new int[centers.size()];
            Arrays.fill(ceiling, Integer.MAX_VALUE);
            ceiling[ceiling.length - 1] = centers.getLast().getY() - 1;
            var blocked = new ProfileDpSource.Constraints(original.pin(), original.mustBeCovered(), 0,
                    null, original.pinnedStations(), original.gradeWindow(), ceiling);
            assertThrows(ProfileConflict.Rejected.class, () -> solve(centers, true, blocked));
            assertNull(RoadProfileRecovery.retainedWholeStepPairs(centers));
            assertThrows(ProfileConflict.Rejected.class, () -> solve(centers, false, original));
            return null;
        });
    }

    @Test
    void changedMiddleLegKeepsOldEndsAndCannotBorrowTheirGradeApproval() {
        var centers = mountain();
        ProfileCandidateScope.inRoadCandidate(() -> {
            solve(centers, true, constraints(centers));
            var detour = new ArrayList<>(centers);
            for (int i = 40; i <= 80; i++) detour.set(i, centers.get(i).offset(0, 0, 4));
            var pairs = RoadProfileRecovery.retainedWholeStepPairs(detour);
            assertNotNull(pairs);
            assertTrue(pairs[0]);
            assertTrue(pairs[pairs.length - 1]);
            for (int i = 38; i <= 80; i++) assertFalse(pairs[i], "新三站组合没有取得旧路腿资格");
            var nativeConstraints = constraints(detour);
            nativeConstraints.pinnedStations()[40] = nativeConstraints.pinnedStations()[80] = true;
            nativeConstraints.pin()[40] = detour.get(40).getY();
            nativeConstraints.pin()[80] = detour.get(80).getY();
            assertThrows(ProfileConflict.Rejected.class, () -> solve(detour, false, nativeConstraints),
                    "新路腿两个真实锁高相差十格，四十格新坡长须按普通七格窗重新复核");
            return null;
        });
    }

    @Test
    void bridgeDeckAndNativeHeightLocksStillConstrainAnApprovedRoad() {
        var centers = mountain();
        ProfileCandidateScope.inRoadCandidate(() -> {
            solve(centers, true, constraints(centers));
            var original = constraints(centers);
            int[] pin = original.pin().clone();
            boolean[] fixed = original.pinnedStations().clone();
            int[] deck = new int[centers.size()];
            Arrays.fill(deck, Integer.MIN_VALUE);
            fixed[20] = fixed[22] = true;
            pin[20] = centers.get(20).getY();
            pin[22] = pin[20] + 2;
            Arrays.fill(deck, 20, 23, pin[20]);
            var bridge = new ProfileDpSource.Constraints(pin, original.mustBeCovered(), 0,
                    deck, fixed, ProfileGradeWindow.from(centers, null, deck, GradeCap.Mode.LOOSE));
            assertThrows(ProfileConflict.Rejected.class, () -> solve(centers, false, bridge),
                    "桥涵不能利用旧高山范围跳过隔站坡限及真实路口锁高");
            return null;
        });
    }

    @Test
    void orderedThreeDimensionalOldLegsDoNotGrantPermissionToOtherLayersOrInsertedCopies() {
        var centers = mountain();
        ProfileCandidateScope.inRoadCandidate(() -> {
            solve(centers, true, constraints(centers));
            assertNull(RoadProfileRecovery.retainedWholeStepPairs(centers.stream().map(p -> p.above(50)).toList()));
            assertNull(RoadProfileRecovery.retainedWholeStepPairs(centers.reversed()));
            var inserted = new ArrayList<>(centers.subList(0, 40));
            inserted.addAll(centers.subList(10, 20));
            inserted.addAll(centers.subList(40, centers.size()));
            var pairs = RoadProfileRecovery.retainedWholeStepPairs(inserted);
            assertNotNull(pairs);
            for (int i = 38; i <= 49; i++) assertFalse(pairs[i],
                    "内部复制的相同XYZ三站属于新站序，不能凭坐标借用别处许可");
            return null;
        });
    }

    @Test
    void explicitLayerCanonicalizationPreservesTheSameOrderedStationPermissions() {
        var centers = List.of(new BlockPos(0, 100, 0), new BlockPos(1, 100, 0),
                new BlockPos(0, 100, 0), new BlockPos(-1, 100, 0));
        ProfileCandidateScope.inRoadCandidate(() -> {
            ProfileCandidateScope.rememberGradePermissions(centers, new boolean[]{true, false});
            var profile = new RoadProfileRecovery.Profile(stations(centers), List.of(), List.of(100, 100, 105, 105));
            var canonical = RoadUnitStations.canonicalize(profile);
            assertEquals(new BlockPos(0, 105, 0), canonical.segments().get(2).middlePos());
            assertArrayEquals(new boolean[]{true, false}, RoadProfileRecovery.retainedWholeStepPairs(
                    canonical.segments().stream().map(RoadSegmentPlacement::middlePos).toList()));
            return null;
        });
    }

    @Test
    void nestedRoadCancellationRestoresTheOuterRoadAndClearsTheInnerPermissions() {
        var centers = mountain();
        ProfileCandidateScope.inRoadCandidate(() -> {
            solve(centers, true, constraints(centers));
            var approved = RoadProfileRecovery.retainedWholeStepPairs(centers);
            assertThrows(CancellationException.class, () -> ProfileCandidateScope.inRoadCandidate(() -> {
                assertNull(RoadProfileRecovery.retainedWholeStepPairs(centers));
                throw new CancellationException("模拟本次道路取消");
            }));
            assertArrayEquals(approved, RoadProfileRecovery.retainedWholeStepPairs(centers));
            return null;
        });
        assertNull(RoadProfileRecovery.retainedWholeStepPairs(centers));
    }

    private static List<BlockPos> mountain() {
        return IntStream.rangeClosed(0, 120).mapToObj(i -> new BlockPos(i, 100 + i / 4, 0)).toList();
    }

    private static List<RoadSegmentPlacement> stations(List<BlockPos> centers) {
        return centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
    }

    private static ProfileDpSource.Constraints constraints(List<BlockPos> centers) {
        int[] pin = new int[centers.size()];
        boolean[] fixed = new boolean[centers.size()];
        fixed[0] = fixed[fixed.length - 1] = true;
        pin[0] = centers.getFirst().getY();
        pin[pin.length - 1] = centers.getLast().getY();
        return new ProfileDpSource.Constraints(pin, new boolean[centers.size()], 0, null, fixed,
                ProfileGradeWindow.from(centers, null, null, GradeCap.Mode.LOOSE));
    }

    private static int[] solve(List<BlockPos> centers, boolean allowSteep, ProfileDpSource.Constraints constraints) {
        int[] terrain = centers.stream().mapToInt(BlockPos::getY).toArray();
        constraints = RoadProfileRecovery.retainHeightConstraints(centers, constraints, 1, 1);
        return TargetProfileRepair.solveForRoad(terrain, null, 10, 4, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, allowSteep, null, null, null,
                        preview -> new boolean[centers.size()], centers, terrain)).orElseThrow();
    }
}
