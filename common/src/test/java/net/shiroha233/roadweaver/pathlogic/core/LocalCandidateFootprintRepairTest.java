package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 新几何定高成功后仍走真实平台、普通坡限和完整路幅验收，恢复额度沿整条路共享。 */
final class LocalCandidateFootprintRepairTest {
    @Test
    void aFormallySolvedLocalCandidateCanRepairItsRemainingFullWidthConflict() {
        var profiles = new Profiles(fixture());
        var result = RoadProfileRecovery.solve(profiles.source, 5, profiles, (line, station, conflict, accept) -> {
            profiles.beginCandidate();
            assertTrue(accept.test(detour(profiles.source, 1)), "定高后的宽路幅冲突应先交同走廊平台修复");
        });
        assertEquals(1, profiles.rawCandidates);
        assertFalse(profiles.localTrials.isEmpty(), "局部正式候选还必须进入平台正式DP");
        assertEquals(profiles.before.heights().getFirst(), result.heights().getFirst());
        assertEquals(profiles.before.heights().getLast(), result.heights().getLast());
        for (int i = 0; i < 8; i++) assertEquals(profiles.before.heights().get(i), result.heights().get(i));
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
        assertTrue(profiles.initialTrials.size() + profiles.localTrials.size() <= 48);
        assertFalse(constraints(result.segments(), false).pinnedStations()[33], "试案结束应释放临时平台约束");
    }

    @Test
    void aLocalCandidateAfterAnInitialProfileFailureStillGetsFullWidthRecovery() {
        var profiles = new Profiles(fixture());
        var result = RoadProfileRecovery.solve(profiles.source, 5, line -> {
            if (line == profiles.source) {
                throw new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.CUT_BUDGET,
                        30, 30, 88, 80));
            }
            return profiles.apply(line);
        }, (line, station, conflict, accept) -> {
            profiles.beginCandidate();
            assertTrue(accept.test(detour(profiles.source, 1)),
                    "首稿未取得纵断面时，新几何正式定高后仍应修复并验收全路幅");
        });
        assertEquals(1, profiles.rawCandidates);
        assertTrue(profiles.initialTrials.isEmpty());
        assertFalse(profiles.localTrials.isEmpty());
        assertEquals(profiles.before.heights().getFirst(), result.heights().getFirst());
        assertEquals(profiles.before.heights().getLast(), result.heights().getLast());
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
    }

    @Test
    void anUnrepairableCandidateDoesNotPreventTryingTheNextGeometry() {
        var profiles = new Profiles(fixture());
        var result = RoadProfileRecovery.solve(profiles.source, 5, profiles, (line, station, conflict, accept) -> {
            profiles.blockLocal = true;
            profiles.beginCandidate();
            assertFalse(accept.test(detour(profiles.source, 1)));
            profiles.blockLocal = false;
            profiles.beginCandidate();
            assertTrue(accept.test(detour(profiles.source, -1)));
        });
        assertEquals(2, profiles.rawCandidates);
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
    }

    @Test
    void aLocallyRepairedPlatformStillRejectsAnotherChangedFootprint() {
        var points = new ArrayList<>(fixture().stream().map(RoadSegmentPlacement::middlePos).toList());
        points.addAll(fixture().stream().map(station -> station.middlePos().offset(80, 7, -90)).toList());
        var source = net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.rasterizeLocalRepair(points, 5, 1);
        var profiles = new Profiles(source);
        var candidate = new ArrayList<>(source.stream().map(RoadSegmentPlacement::middlePos).toList());
        int changed = candidate.size() - 36;
        candidate.set(changed, candidate.get(changed).south());
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(source, 5, profiles,
                (line, station, conflict, accept) -> {
                    profiles.beginCandidate();
                    assertFalse(accept.test(candidate), "第一处平台通过，仍不得接受远处新几何引入的完整路幅冲突");
                }));
        assertTrue(profiles.additionalChangedClashes > 0,
                "夹具必须真的先通过候选自身平台附近检查，再被原稿对照的新增列检查拒绝");
    }

    @Test
    void nativeHeightAnchorsRemainHardAndTheSearchMayTryAnotherCandidate() {
        var profiles = new Profiles(fixture());
        profiles.nativeAnchors = true;
        var offered = new AtomicInteger();
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(profiles.source, 5,
                profiles, (line, station, conflict, accept) -> {
                    for (int offset : new int[]{1, -1}) {
                        profiles.beginCandidate();
                        offered.incrementAndGet();
                        assertFalse(accept.test(detour(profiles.source, offset)), "平台不得改动正式硬锚来制造可行剖面");
                    }
                }));
        assertEquals(2, offered.get());
        assertEquals(2, profiles.rawCandidates);
        assertFalse(profiles.localTrials.isEmpty());
        assertEquals(83, profiles.before.heights().get(33));
        assertEquals(85, profiles.before.heights().get(38));
        assertFalse(constraints(profiles.source, false).pinnedStations()[33]);
    }

    @Test
    void localCandidatesConsumeTheOriginalRoadsSinglePlatformBudget() {
        var profiles = new Profiles(fixture());
        profiles.blockLocal = true;
        assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(profiles.source, 5,
                profiles, (line, station, conflict, accept) -> {
                    // 人工搜索回调多交几条线，只用来钉住共享额度，生产搜索仍沿用自己的候选上限。
                    for (int offset = 1; offset <= 18; offset++) {
                        profiles.beginCandidate();
                        assertFalse(accept.test(detour(profiles.source, offset)));
                    }
                }));
        assertEquals(3, profiles.initialTrials.size());
        assertTrue(profiles.lateralTrials > 0, "自动侧移也须经过正式入口并使用共享额度");
        assertEquals(48, profiles.initialTrials.size() + profiles.lateralTrials + profiles.localTrials.size(),
                "原线、自动侧移与后续全部平台正式试案合计仍只能消耗48次");
        assertEquals(18, profiles.rawCandidates);
    }

    @Test
    void cancellationDuringALocalPlatformIsPropagated() {
        var profiles = new Profiles(fixture());
        profiles.cancelLocal = true;
        var failure = assertThrows(CancellationException.class, () -> RoadProfileRecovery.solve(profiles.source,
                5, profiles, (line, station, conflict, accept) -> {
                    profiles.beginCandidate();
                    accept.test(detour(profiles.source, 1));
                }));
        assertEquals("cancel-local-platform", failure.getMessage());
        assertFalse(constraints(profiles.source, false).pinnedStations()[33]);
    }

    @Test
    void anUnexpectedLocalSolverFailureIsNotConvertedIntoARejectedCandidate() {
        var profiles = new Profiles(fixture());
        var unexpected = new IllegalStateException("unexpected-local-solver");
        profiles.rawFailure = unexpected;
        var failure = assertThrows(IllegalStateException.class, () -> RoadProfileRecovery.solve(profiles.source,
                5, profiles, (line, station, conflict, accept) -> {
                    profiles.beginCandidate();
                    accept.test(detour(profiles.source, 1));
                }));
        assertSame(unexpected, failure);
    }

    private static final class Profiles implements Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> {
        final List<RoadSegmentPlacement> source;
        final RoadProfileRecovery.Profile before;
        final Set<List<RoadSegmentPlacement>> initialTrials = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<List<RoadSegmentPlacement>> localTrials = Collections.newSetFromMap(new IdentityHashMap<>());
        List<RoadSegmentPlacement> raw;
        RoadProfileRecovery.Profile rawProfile;
        int rawCandidates;
        int lateralTrials;
        int additionalChangedClashes;
        boolean candidateOffered;
        boolean blockLocal;
        boolean cancelLocal;
        boolean nativeAnchors;
        RuntimeException rawFailure;

        Profiles(List<RoadSegmentPlacement> source) {
            this.source = source;
            before = formalProfile(source, false);
            assertNotNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5));
        }

        void beginCandidate() {
            raw = null;
            rawProfile = null;
            candidateOffered = true;
        }

        @Override
        public RoadProfileRecovery.Profile apply(List<RoadSegmentPlacement> line) {
            if (line == source) return before;
            if (line.stream().map(RoadSegmentPlacement::middlePos).toList()
                    .equals(source.stream().map(RoadSegmentPlacement::middlePos).toList())) {
                initialTrials.add(line);
                // 原走廊另有障碍，必须保留改线入口；本测试只比较新候选之后的正式恢复交接。
                throw coverFailure();
            }
            if (raw == null) {
                // 本夹具只定义搜索回调交入的几何；自动侧移的地形尚未提供，不能默认放行。
                if (!candidateOffered) {
                    lateralTrials++;
                    throw coverFailure();
                }
                raw = line;
                candidateOffered = false;
                rawCandidates++;
            }
            if (line == raw) {
                if (rawFailure != null) throw rawFailure;
                rawProfile = formalProfile(line, nativeAnchors);
                return rawProfile;
            }
            localTrials.add(line);
            if (cancelLocal) throw new CancellationException("cancel-local-platform");
            if (blockLocal) throw coverFailure();
            var result = formalProfile(line, nativeAnchors);
            var original = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5);
            if (rawProfile != null
                    && RoadProfileRecovery.localFootprintClash(rawProfile, result, 5, original.column()) == null
                    && RoadProfileRecovery.localFootprintClash(before, result, 5, original.column()) != null) {
                additionalChangedClashes++;
            }
            return result;
        }
    }

    private static ProfileConflict.Rejected coverFailure() {
        return new ProfileConflict.Rejected(new ProfileConflict(ProfileConflict.Reason.COVER, 30, 30, 88, 80));
    }

    private static List<BlockPos> detour(List<RoadSegmentPlacement> source, int offset) {
        var candidate = new ArrayList<>(source.stream().map(RoadSegmentPlacement::middlePos).toList());
        candidate.set(12, candidate.get(12).south(offset));
        return candidate;
    }

    private static List<RoadSegmentPlacement> fixture() {
        int[][] turn = {{0,0,0},{1,1,0},{2,1,0},{3,2,0},{4,2,0},{5,3,0},{6,3,0},
                {7,4,1},{8,4,1},{7,5,0},{6,5,-1},{5,6,-2},{4,6,-3},{4,7,-4}};
        var points = new ArrayList<BlockPos>();
        for (int i = 28; i > 0; i--) points.add(new BlockPos(-i, 80, 0));
        for (int[] point : turn) points.add(new BlockPos(point[0], 80 + point[1], point[2]));
        var last = points.getLast();
        for (int i = 1; i <= 28; i++) points.add(last.north(i));
        return PathPostProcessor.rasterizeStations(points, 5);
    }

    private static ProfileDpSource.Constraints constraints(List<RoadSegmentPlacement> line, boolean nativeAnchors) {
        int n = line.size();
        int[] pins = new int[n];
        boolean[] fixed = new boolean[n], covered = new boolean[n];
        Arrays.fill(covered, true);
        fixed[0] = fixed[n - 1] = true;
        pins[0] = line.getFirst().middlePos().getY();
        pins[n - 1] = line.getLast().middlePos().getY();
        if (nativeAnchors) {
            fixed[33] = fixed[38] = true;
            pins[33] = 83;
            pins[38] = 85;
        }
        return RoadProfileRecovery.retainHeightConstraints(line.stream().map(RoadSegmentPlacement::middlePos).toList(),
                new ProfileDpSource.Constraints(pins, covered, 8, null, fixed));
    }

    private static RoadProfileRecovery.Profile formalProfile(List<RoadSegmentPlacement> line, boolean nativeAnchors) {
        int[] terrain = new int[line.size()];
        Arrays.fill(terrain, 120);
        var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
        var constraints = constraints(line, nativeAnchors);
        int[] heights = TargetProfileRepair.solveForRoad(terrain, null, 8, 8, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, null, null, null, ignored -> constraints.mustBeCovered(), centers)).orElseThrow();
        return new RoadProfileRecovery.Profile(line,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)),
                Arrays.stream(heights).boxed().toList());
    }
}
