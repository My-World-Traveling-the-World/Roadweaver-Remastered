package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 真实E18路幅片段配足长合成引道，验证不同高平台的整路交接，原服地形另验。 */
final class IndependentPlatformContinuationTest {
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
