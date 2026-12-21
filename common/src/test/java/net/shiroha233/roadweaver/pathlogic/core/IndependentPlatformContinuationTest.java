package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 真实E18路幅片段配足长合成引道，验证不同高平台的整路交接，原服地形另验。 */
final class IndependentPlatformContinuationTest {
    @Test
    void shortLegacyApproachesTryTheLocalGradeAndPreserveTheConflictIfItStillFails() throws Exception {
        var segments = before().segments();
        var center = segments.get(10).middlePos();
        for (var reason : List.of(ProfileConflict.Reason.LOCKED_HEIGHT, ProfileConflict.Reason.SLOPE_WINDOW)) {
            var rejected = new ProfileConflict.Rejected(new ProfileConflict(reason, 0, 10, 180, 179, center));
            var steepTrials = new AtomicInteger();
            var failure = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(
                    segments, 5, true, line -> { throw rejected; },
                    (line, conflict, accept) -> fail("短接坡不应提前换口"),
                    (line, station, conflict, accept) -> fail("短接坡不应提前扩大采样"),
                    line -> { steepTrials.incrementAndGet(); return null; }, (profile, conflict) -> fail("尚未定高")));
            assertSame(rejected, failure);
            assertEquals(1, steepTrials.get(), "先试原走廊短坡，仍无解时继续交接原冲突");
        }
    }

    @Test
    void aLargeGradeDeficitOnAShortLegacyApproachEntersMountainRecovery() throws Exception {
        var segments = before().segments();
        var center = segments.get(10).middlePos();
        var conflict = new ProfileConflict(ProfileConflict.Reason.LOCKED_HEIGHT, 0, 10, 198, 179, center);
        var landings = new AtomicInteger();
        var searches = new AtomicInteger();
        var steepTrials = new AtomicInteger();
        var failure = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.solve(
                segments, 5, true, line -> { throw new ProfileConflict.Rejected(conflict); },
                (line, witness, accept) -> landings.incrementAndGet(),
                (line, station, witness, accept) -> {
                    assertEquals(10, station);
                    assertEquals(conflict, witness);
                    searches.incrementAndGet();
                }, line -> { steepTrials.incrementAndGet(); return null; },
                (profile, witness) -> fail("尚未定高")));
        assertEquals(1, landings.get());
        assertEquals(1, searches.get());
        assertEquals(1, steepTrials.get());
        assertEquals(conflict, failure.conflict());
    }

    @Test
    void aRerouteAfterAnInitialRejectionCanRepairTwoIndependentPlatforms() throws Exception {
        var draft = before();
        var solver = new ProfileFootprintPropagationTest.Projection(draft);
        var route = draft.segments().stream().map(RoadSegmentPlacement::middlePos).toList();
        var original = List.of(draft.segments().getFirst(), draft.segments().getLast());
        var searches = new AtomicInteger();
        // 初稿尚未定高，唯一一条改线包含两处独立争用。第一个平台通过后仍要继续修第二处。
        var result = RoadProfileRecovery.solve(original, 5, line -> {
            if (line == original) throw new ProfileConflict.Rejected(new ProfileConflict(
                    ProfileConflict.Reason.LOCKED_HEIGHT, 1, 0, 100, 80, route.getFirst()));
            return solver.apply(line);
        }, (line, conflict, accept) -> {}, (line, station, conflict, accept) -> {
            assertEquals(1, searches.incrementAndGet());
            assertTrue(accept.test(route));
        }, null, (profile, conflict) -> {});
        assertEquals(1, searches.get());
        assertNotEquals(draft.heights(), result.heights());
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
        assertScopeCleared(draft);
    }

    @Test
    void theNormalRecoveryEntryCanCombineDifferentHeightPlatforms() throws Exception {
        var before = before();
        var solver = new ProfileFootprintPropagationTest.Projection(before);
        var initial = new AtomicBoolean(true);
        var geometrySearches = new AtomicInteger();
        var result = RoadProfileRecovery.solve(before.segments(), 5,
                line -> initial.getAndSet(false) ? before : solver.apply(line),
                (line, station, conflict, accept) -> geometrySearches.incrementAndGet());
        assertNotNull(result);
        assertEquals(0, geometrySearches.get(), "已能联合定高的不同平台应先完成整路验收");
        assertTrue(solver.calls > 4);
        assertNotEquals(before.heights(), result.heights());
        assertEquals(before.heights().getFirst(), result.heights().getFirst());
        assertEquals(before.heights().getLast(), result.heights().getLast());
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
        assertScopeCleared(before);
    }

    @Test
    void localCheckKeepsEveryPavementLevelOnRepeatedColumns() throws Exception {
        var candidate = before();
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), candidate, 5);
        assertNotNull(clash);
        // 原始中心携带地形高，平台按定稿高程对照。同列上层即使相差 4096 格，也不能代替下层。
        var upper = candidate.heights().stream().map(height -> height + 4096).toList();
        var upperOnly = new RoadProfileRecovery.Profile(candidate.segments(), candidate.spans(), upper);
        assertEquals(clash, RoadProfileRecovery.localFootprintClash(upperOnly, candidate, 5, null));

        var stations = new ArrayList<>(candidate.segments());
        stations.addAll(candidate.segments());
        var heights = new ArrayList<>(candidate.heights());
        heights.addAll(upper);
        var bothLevels = new RoadProfileRecovery.Profile(stations, candidate.spans(), heights);
        assertNull(RoadProfileRecovery.localFootprintClash(bothLevels, candidate, 5, null));
        assertEquals(clash, RoadProfileRecovery.localFootprintClash(bothLevels, candidate, 5, clash.column()),
                "同列高度均已存在，当前冲突邻域仍须检查");
    }

    @Test
    void theExistingLocalEntryStillRejectsUnresolvedChangedColumns() throws Exception {
        var before = before();
        var callbacks = new AtomicInteger();
        var result = ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict(before),
                new ProfileFootprintPropagationTest.Projection(before), candidate -> {
                    callbacks.incrementAndGet();
                    return candidate;
                }, new ProfileFootprintHeightRepair.Budget(24));
        assertNull(result);
        assertEquals(0, callbacks.get(), "原局部入口不得把新列冲突交给不承诺整路恢复的调用者");
        assertScopeCleared(before);
    }

    @Test
    void anExplicitContinuationCannotReturnAnUnfinishedProfileAsSuccess() throws Exception {
        var before = before();
        var callbacks = new AtomicInteger();
        var result = ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict(before),
                new ProfileFootprintPropagationTest.Projection(before), candidate -> {
                    callbacks.incrementAndGet();
                    assertNotNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), candidate, 5));
                    return candidate;
                }, new ProfileFootprintHeightRepair.Budget(24), true);
        assertNull(result, "整路交接返回后仍须通过完整路幅，恒等回调不能授权发布残余冲突");
        assertTrue(callbacks.get() > 0);
        assertScopeCleared(before);
    }

    @Test
    void cancellingAnIndependentContinuationUnwindsThePlatformScope() throws Exception {
        var before = before();
        var cancellation = new CancellationException("independent-platform-continuation");
        var failure = assertThrows(CancellationException.class,
                () -> ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict(before),
                        new ProfileFootprintPropagationTest.Projection(before), candidate -> {
                            throw cancellation;
                        }, new ProfileFootprintHeightRepair.Budget(24), true));
        assertSame(cancellation, failure);
        assertScopeCleared(before);
    }

    private static RoadProfileRecovery.Profile before() throws Exception {
        var fixture = ProfileFootprintPropagationTest.fixture("E18Next", 24);
        return RoadProfileRecovery.Profile.fromRoad(fixture.road());
    }

    private static ProfileConflict conflict(RoadProfileRecovery.Profile profile) {
        var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), profile, 5);
        assertNotNull(clash);
        return new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, clash.later(), clash.earlier(),
                profile.heights().get(clash.later()), profile.heights().get(clash.earlier()), clash.column());
    }

    private static void assertScopeCleared(RoadProfileRecovery.Profile profile) {
        int n = profile.segments().size();
        var nativeConstraints = new ProfileDpSource.Constraints(new int[n], null, 0, null, new boolean[n]);
        assertSame(nativeConstraints, RoadProfileRecovery.retainHeightConstraints(profile.segments().stream()
                .map(station -> station.middlePos()).toList(), nativeConstraints, 1, 1));
    }
}
