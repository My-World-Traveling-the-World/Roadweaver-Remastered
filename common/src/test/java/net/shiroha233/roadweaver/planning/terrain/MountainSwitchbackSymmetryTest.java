package net.shiroha233.roadweaver.planning.terrain;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.pathfinding.impl.PathfindingHelper;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 坡度预算和盘山搜索的同输入正反向回归。 */
final class MountainSwitchbackSymmetryTest {
    @Test
    void highDifferenceBudgetExceedsTwiceTheChord() {
        double budget = CoarseHeightAwarePlanner.surfaceLengthBudget(40.0D, 1.0D, 60.0D, 1.0D / 7.0D);

        assertEquals(670.0D, budget, 1.0E-9D);
        assertTrue(budget > 80.0D, "60 格高差按 1:7 需要允许超过两倍直线的盘山行程");
    }

    @Test
    void shortEdgesCheckBothEndsAndEveryIntermediateColumn() {
        var from = new BlockPos(0, 64, 0);
        var to = new BlockPos(2, 65, 0);
        var middle = new BlockPos(1, 65, 0);
        for (var obstacle : List.of(from, middle, to)) {
            assertTrue(PathfindingHelper.edgeIntersectsPlanningObstacle(from, to, obstacle::equals));
            assertTrue(PathfindingHelper.edgeIntersectsPlanningObstacle(to, from, obstacle::equals));
        }
        assertFalse(PathfindingHelper.edgeIntersectsPlanningObstacle(from, to, middle.north()::equals));
    }

    @Test
    void adjacentShortEdgesAndDifferentTunnelDepthsShareOnlyTheSameEndpoint() {
        var start = new BlockPos(0, 64, 0);
        var calls = new AtomicInteger();
        Predicate<BlockPos> clear = pos -> {
            calls.incrementAndGet();
            return false;
        };
        for (int i = 0; i < 512; i++) {
            assertFalse(PathfindingHelper.edgeIntersectsPlanningObstacle(start.east(i), start.east(i + 1), clear));
        }
        assertEquals(1024, calls.getAndSet(0));
        var line = new PathfindingHelper.PlanningEdges(clear);
        for (int i = 0; i < 512; i++) assertFalse(line.intersects(start.east(i), start.east(i + 1)));
        assertEquals(513, calls.getAndSet(0));

        var fan = new PathfindingHelper.PlanningEdges(clear);
        for (int depth = 0; depth < 8; depth++) assertFalse(fan.intersects(start, start.east().below(depth)));
        assertEquals(9, calls.get(), "八个高程各自查终点，前站只查一次");
    }

    @Test
    void interiorHitDoesNotClearTheUncheckedEndOrAnotherLayer() {
        var a = new BlockPos(0, 64, 0);
        var b = a.east(2);
        var c = b.east();
        var path = List.of(a, b, c, c.above(6), b.above(6), a.above(6), a, a);
        for (var obstacle : List.of(a, a.east(), b, c, a.above(6), b.above(6), c.above(6))) {
            var edges = new PathfindingHelper.PlanningEdges(obstacle::equals);
            for (int i = 1; i < path.size(); i++) {
                var from = path.get(i - 1);
                var to = path.get(i);
                assertEquals(PathfindingHelper.edgeIntersectsPlanningObstacle(from, to, obstacle::equals),
                        edges.intersects(from, to), () -> from + " -> " + to + " 障碍 " + obstacle);
            }
        }
        var edges = new PathfindingHelper.PlanningEdges(pos -> pos.equals(a.east()) || pos.equals(b));
        assertTrue(edges.intersects(a, b));
        assertTrue(edges.intersects(b, c), "上条边在中间列被挡，仍要核对下一条边的起点");
        assertFalse(edges.intersects(b.above(6), c.above(6)));
    }

    @Test
    void contourEndpointsKeepBothTheWiderSnapshotAndTheWiderEdge() {
        var start = new BlockPos(0, 64, 0);
        try (var scope = ConfigService.useRouteWidth(3)) {
            var near = FootprintStructureFixture.snapshot(start.north());
            var far = FootprintStructureFixture.snapshot(start.north(5));
            assertTrue(FootprintStructureFixture.withSnapshot(near,
                    () -> StructureAvoidanceService.shouldAvoidPlanningEndpoint(start, 0)));
            assertFalse(FootprintStructureFixture.withSnapshot(far,
                    () -> StructureAvoidanceService.shouldAvoidPlanningEndpoint(start, 0)));
            assertTrue(FootprintStructureFixture.withSnapshot(far,
                    () -> StructureAvoidanceService.shouldAvoidPlanningEndpoint(start, 5)));
        }
    }

    @Test
    void coarsePathChecksRealBuildingsAtTheEndsAndMiddle() {
        var start = new BlockPos(10, 64, 0);
        var finish = start.east(2);
        for (var building : List.of(start, start.east(), finish)) {
            var snapshot = FootprintStructureFixture.snapshot(building);
            assertTrue(FootprintStructureFixture.withSnapshot(snapshot,
                    () -> RawPathSearch.hasCoarseStructureConflict(List.of(start, finish))));
            assertTrue(FootprintStructureFixture.withSnapshot(snapshot,
                    () -> RawPathSearch.hasCoarseStructureConflict(List.of(finish, start))));
        }
        assertFalse(FootprintStructureFixture.withSnapshot(FootprintStructureFixture.snapshot(start.north(12)),
                () -> RawPathSearch.hasCoarseStructureConflict(List.of(start, finish))));
    }

    @Test
    void blockedContourGoalRejectsBeforeExpansionUsingTheSampledHeightInEitherDirection() {
        var terrain = new CoarseSurfacePreferenceTest.Field((x, z) -> 64, false);
        var config = CoarseSurfacePreferenceTest.config();
        var start = new BlockPos(5, 64, -3);
        var end = new BlockPos(28, 128, 2);
        var ground = FootprintStructureFixture.snapshot(end.atY(64));
        for (var endpoints : List.of(List.of(start, end), List.of(end, start))) {
            var result = FootprintStructureFixture.withSnapshot(ground, () ->
                    MountainSwitchbackPlanner.findContourRoute(endpoints.getFirst(), endpoints.getLast(),
                            terrain, config, 4_000, 10_000_000_000L));
            assertEquals(0, result.expanded());
            assertEquals("blocked endpoint", result.reason());
        }
        var above = FootprintStructureFixture.snapshot(end);
        var clear = FootprintStructureFixture.withSnapshot(above, () ->
                MountainSwitchbackPlanner.findContourRoute(start, end, terrain, config, 4_000, 10_000_000_000L));
        assertNotNull(clear.path());
        assertEquals(end.atY(64), clear.path().getLast());
    }

    @Test
    void shortOffGridApproachCanPassInBothDirections() {
        var terrain = new CoarseSurfacePreferenceTest.Field((x, z) -> 64, false);
        var config = CoarseSurfacePreferenceTest.config();
        var start = new BlockPos(5, 64, -3);
        var end = new BlockPos(28, 64, 2);
        for (var endpoints : java.util.List.of(java.util.List.of(start, end), java.util.List.of(end, start))) {
            var route = MountainSwitchbackPlanner.findContourRoute(endpoints.getFirst(), endpoints.getLast(),
                    terrain, config, 4_000, 10_000_000_000L);
            assertNotNull(route.path(), route.reason());
            assertEquals(endpoints.getFirst(), route.path().getFirst());
            assertEquals(endpoints.getLast(), route.path().getLast());
        }
    }

    @Test
    void sameTerrainWorksInBothDirections() {
        // 同一张山口地形分别从两端搜索，不能因为搜索方向改变而丢掉可行的缓坡通道。
        var terrain = new CoarseSurfacePreferenceTest.Field(
                (x, z) -> x >= 24 && x <= 56 && z < 8 ? 92 : 64, false);
        var start = new BlockPos(0, 64, 0);
        var goal = new BlockPos(80, 64, 0);
        var forward = MountainSwitchbackPlanner.findContourRoute(start, goal, terrain,
                CoarseSurfacePreferenceTest.config(), 4_000, 10_000_000_000L);
        var reverse = MountainSwitchbackPlanner.findContourRoute(goal, start, terrain,
                CoarseSurfacePreferenceTest.config(), 4_000, 10_000_000_000L);

        assertNotNull(forward.path(), forward.reason());
        assertNotNull(reverse.path(), reverse.reason());
        assertEquals(start, forward.path().getFirst());
        assertEquals(goal, forward.path().getLast());
        assertEquals(goal, reverse.path().getFirst());
        assertEquals(start, reverse.path().getLast());
        assertEquals(forward.path().size(), reverse.path().size(),
                "同输入反向搜索不能因为 tie-break 失去同一条山口");
        assertTrue(forward.path().stream().allMatch(p -> p.getY() == 64));
        assertTrue(reverse.path().stream().allMatch(p -> p.getY() == 64));
    }
}
