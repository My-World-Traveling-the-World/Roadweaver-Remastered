package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFeasibility;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 真实E18横断面与正式可行性/拒绝见证；前核心保持138，142的平台必须改试141才可接回。 */
final class ProfileFootprintGuidedHeightTest {
    @Test
    void aRealLockedHeightWitnessAdds141WithoutReleasingThePreviousCore() throws Exception {
        var fixture = guidedFixture();
        var solver = new FormalSolver(fixture.before(), fixture.previousFirst(), fixture.previousLast());
        var result = run(fixture, solver, new ProfileFootprintHeightRepair.Budget(4));
        assertNotNull(result);
        assertEquals(4, solver.helperCalls);
        assertEquals(Set.of(142, 141), solver.triedHeights);
        for (int i = fixture.previousFirst(); i <= fixture.previousLast(); i++) assertEquals(138, result.heights().get(i));
        assertNull(RoadProfileRecovery.clashAtNewFootprint(List.of(), result, 5));
        assertEquals(141, result.heights().get(fixture.first() - 3));
        assertEquals(141, result.heights().get(fixture.last()));
    }

    @Test
    void theGuidedHeightAndItsNextExpansionStillConsumeTheSameBudget() throws Exception {
        var fixture = guidedFixture();
        var solver = new FormalSolver(fixture.before(), fixture.previousFirst(), fixture.previousLast());
        var budget = new ProfileFootprintHeightRepair.Budget(3);
        assertNull(run(fixture, solver, budget));
        assertEquals(3, solver.helperCalls);
        assertTrue(solver.triedHeights.contains(141));
        assertFalse(budget.take(), "见证引导高度不能免费增加一次正式求解或扩核心");
    }

    @Test
    void repeatedNativeBoundsDoNotCycleBetweenPreviouslyTriedHeights() throws Exception {
        var fixture = ProfileFootprintPropagationTest.fixture("E17", 24);
        var before = RoadProfileRecovery.Profile.fromRoad(fixture.road());
        var solver = new ProfileFootprintPropagationTest.Projection(before,
                Map.of(fixture.first(), 223, fixture.last(), 219));
        var budget = new ProfileFootprintHeightRepair.Budget(24);
        assertNull(ProfileFootprintHeightRepair.tryCandidates(before, 5,
                new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, fixture.last(), fixture.first(), 219, 223),
                solver, Function.identity(), budget));
        assertEquals(3, solver.calls);
        int left = 0;
        while (budget.take()) left++;
        assertEquals(21, left, "219与223互相冲突后不得来回补试，原中间高度221仍只试一次");
    }

    @Test
    void aDownstreamTrialRejectionCannotGuideTheAlreadyAcceptedPlatformsHeight() throws Exception {
        var fixture = ProfileFootprintPropagationTest.fixture("E17", 24);
        var before = RoadProfileRecovery.Profile.fromRoad(fixture.road());
        var solver = new ProfileFootprintPropagationTest.Projection(before);
        var continuations = new AtomicInteger();
        var original = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5);
        assertNotNull(original);
        var conflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, fixture.last(), fixture.first(),
                219, 223, original.column());
        var result = ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict, solver, candidate -> {
            continuations.incrementAndGet();
            // 下游真实试案覆盖了当前仍有效的TRIAL，RPR须给硬冲突，不能借此回改已验平台高度。
            int otherHeight = candidate.heights().get(fixture.first()) + 1;
            return RoadProfileRecovery.solveRetainingPlatform(candidate, fixture.first(), fixture.last(), otherHeight,
                    0, line -> fail("两层临时硬锚不同高时应在正式求解前拒绝覆盖"));
        }, new ProfileFootprintHeightRepair.Budget(24));
        assertNull(result);
        assertEquals(3, continuations.get());
        assertEquals(6, solver.calls, "只有原低、中、高的各两次真实扩核，不跟随continuation的界新增高度");
    }

    private record Fixture(RoadProfileRecovery.Profile before, int first, int last,
                           int previousFirst, int previousLast) {}

    private static Fixture guidedFixture() throws Exception {
        var source = ProfileFootprintPropagationTest.fixture("E18Next", 24);
        var profile = RoadProfileRecovery.Profile.fromRoad(source.road());
        int first = source.first(), last = source.last();
        int previousFirst = first - 18, previousLast = first - 9;
        var reference = new ArrayList<>(profile.heights());
        // .307的下一轮合法纵断面可把742安排在140。先以真实可行性传播得到整段普通坡，再开始平台试案。
        reference.set(first - 3, 140);
        int[] ground = reference.stream().mapToInt(Integer::intValue).toArray();
        int[] pins = new int[ground.length];
        boolean[] fixed = new boolean[ground.length];
        fixed[0] = fixed[fixed.length - 1] = true;
        pins[0] = ground[0];
        pins[pins.length - 1] = ground[ground.length - 1];
        for (int i = previousFirst; i <= previousLast; i++) {
            pins[i] = 138;
            fixed[i] = true;
        }
        var bounds = ProfileDpSource.prepareBounds(ground, null, 96, 96, 1, 1,
                new ProfileDpSource.Constraints(pins, null, 0, null, fixed));
        int[] heights = ProfileFeasibility.project(ground, bounds.lo(), bounds.hi(), 1, 1).orElseThrow();
        for (int i = 2; i < heights.length; i++) assertTrue(Math.abs(heights[i] - heights[i - 2]) <= 1);
        assertEquals(142, heights[first]);
        assertEquals(144, heights[last]);
        return new Fixture(new RoadProfileRecovery.Profile(profile.segments(), profile.spans(),
                Arrays.stream(heights).boxed().toList(), profile.pavementMode()), first, last, previousFirst, previousLast);
    }

    private static RoadProfileRecovery.Profile run(Fixture fixture, FormalSolver solver,
            ProfileFootprintHeightRepair.Budget budget) {
        return RoadProfileRecovery.solveRetainingPlatform(fixture.before(), fixture.previousFirst(),
                fixture.previousLast(), 138, fixture.previousFirst() - 5, fixture.previousLast() + 5, solver,
                before -> {
                    solver.inHelper = true;
                    var clash = RoadProfileRecovery.clashAtNewFootprint(List.of(), before, 5);
                    assertNotNull(clash);
                    var conflict = new ProfileConflict(ProfileConflict.Reason.SLOPE_WINDOW, fixture.last(), fixture.first(),
                            before.heights().get(fixture.last()), before.heights().get(fixture.first()), clash.column());
                    return ProfileFootprintHeightRepair.tryCandidates(before, 5, conflict, solver,
                            Function.identity(), budget);
                });
    }

    private static final class FormalSolver implements Function<List<RoadSegmentPlacement>, RoadProfileRecovery.Profile> {
        final RoadProfileRecovery.Profile before;
        final int previousFirst;
        final int previousLast;
        final Set<Integer> triedHeights = new LinkedHashSet<>();
        int helperCalls;
        boolean inHelper;

        FormalSolver(RoadProfileRecovery.Profile before, int previousFirst, int previousLast) {
            this.before = before;
            this.previousFirst = previousFirst;
            this.previousLast = previousLast;
        }

        @Override
        public RoadProfileRecovery.Profile apply(List<RoadSegmentPlacement> line) {
            int n = line.size();
            int[] reference = before.heights().stream().mapToInt(Integer::intValue).toArray();
            int[] pins = new int[n];
            boolean[] fixed = new boolean[n];
            pins[0] = reference[0];
            pins[n - 1] = reference[n - 1];
            fixed[0] = fixed[n - 1] = true;
            var centers = line.stream().map(RoadSegmentPlacement::middlePos).toList();
            var constraints = RoadProfileRecovery.retainHeightConstraints(centers,
                    new ProfileDpSource.Constraints(pins, null, 0, null, fixed), 1, 1);
            for (int i = previousFirst; i <= previousLast; i++) {
                assertTrue(constraints.pinnedStations()[i]);
                assertEquals(138, constraints.pin()[i], "候选高度引导不能释放或抬高先前已验核心");
            }
            if (inHelper) {
                helperCalls++;
                triedHeights.add(constraints.pin()[previousLast + 9]);
            }
            var bounds = ProfileDpSource.prepareBounds(reference, null, 96, 96, 1, 1, constraints);
            var projected = ProfileFeasibility.project(reference, bounds.lo(), bounds.hi(), 1, 1);
            // 不可行时由真实恢复入口给LOCKED_HEIGHT见证，测试不手写142/141假拒绝。
            int[] solved = projected.isPresent() ? projected.get()
                    : TargetProfileRepair.solveForRoad(reference, null, 96, 96, 1, 1, constraints,
                new TargetProfileRepair.Options(null, null, false, null, null, null, ignored -> new boolean[n], null)).orElseThrow();
            return new RoadProfileRecovery.Profile(line, before.spans(), Arrays.stream(solved).boxed().toList(),
                    before.pavementMode());
        }
    }
}
