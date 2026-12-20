/* 文件职责：用实机坏站和可施工的对照验证局部绕行合并。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplingStats;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathWidthRasterizer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class HeightDetourGeometryTest {
    @Test void searchConnectsTheSavedPortalBeforeReturningTheSampledSurface() throws ReflectiveOperationException {
        var path = List.of(new BlockPos(0, 60, 0), new BlockPos(28, 64, 0), new BlockPos(56, 64, 0));
        var search = new LocalRouteSearch(path, sampledTunnelTerrain((x, z) -> 64),
                new PathfindingCostConfig(), new LocalRouteSearch.Window(8, 2, null, null));
        var constraints = new LocalRouteSearch.Constraints((from, to) -> to.getZ() != 0,
                false, 0, Integer.MIN_VALUE, false, 0, -1);
        var result = search.findLocalRoute(constraints, null);
        assertNotNull(result);
        assertEquals(path.getFirst(), result.getFirst());
        assertEquals(path.getLast(), result.getLast());
        for (int i = 1; i < result.size(); i++) {
            assertTrue(Math.abs(result.get(i).getY() - result.get(i - 1).getY()) <= 1);
        }
    }

    @Test
    void surfaceAndTunnelReuseOneWetWindowButKeepIndependentValidation() throws ReflectiveOperationException {
        var settings = ConfigService.get().snapshot();
        settings.planning().setLandDetourFactor(1.6D);
        settings.planning().setRiverProximityPenalty(8.0D);
        settings.planning().setRiverProximityRadius(5);
        var path = List.of(new BlockPos(-8, 100, 0), new BlockPos(0, 100, 0), new BlockPos(8, 100, 0));
        var sampler = sampledTunnelTerrain((x, z) -> 100, (x, z) -> x == 0);
        var window = new LocalRouteSearch.Window(12, 2, null, path.get(1));
        var search = new LocalRouteSearch(path, sampler, new PathfindingCostConfig(), window);
        var surface = new LocalRouteSearch.Constraints((from, to) -> false, false, 0, Integer.MIN_VALUE, false, 3, 1, true);
        var tunnel = new LocalRouteSearch.Constraints((from, to) -> to.getZ() != 0, true, 0, 100, false, 3, 1);
        // 后端只收到缓存未命中的列。比较请求总数才能发现整窗在内存命中时仍被重复组装。
        var field = AccurateSamplingStats.class.getDeclaredField("totalRequests");
        field.setAccessible(true);
        var requests = (java.util.concurrent.atomic.AtomicLong) field.get(null);
        var rejected = new java.util.ArrayList<List<BlockPos>>();
        try (var scope = ConfigService.useRouteSettings(settings)) {
            long before = requests.get();
            assertNull(search.findLocalRoute(surface, candidate -> {
                rejected.add(List.copyOf(candidate));
                return false;
            }));
            assertTrue(rejected.size() > 3, "完整验收遭拒后仍应使用本窗口的剩余额度");
            assertFalse(SearchBudgetPolicy.consumeLocalSearchDiag().contains("stop=candidate_limit"));
            assertEquals(113 + path.size(), requests.get() - before, "禁水和过水两趟只采一次半径十二的圆窗");
            var route = search.findLocalRoute(tunnel, candidate -> true);
            assertNotNull(route);
            assertTrue(route.stream().allMatch(p -> p.getZ() == 0), "洞内走法仍须执行自己的障碍检查");
            assertEquals(rejected.getFirst(), route, "地表已拒的路线在新走法中仍能独立验收");
            assertEquals(113 + 2 * path.size(), requests.get() - before, "切换走法只重查原走廊水深");
            settings.planning().setRiverProximityRadius(0);
            assertNotNull(search.findLocalRoute(tunnel, null));
            assertEquals(2 * 113 + 3 * path.size(), requests.get() - before, "水价改变须重新准备距离场和列");
            var wider = new LocalRouteSearch.Constraints(tunnel.obstacle(), true, 0, 100, false, 5, 1);
            assertNotNull(search.findLocalRoute(wider, null));
            assertEquals(3 * 113 + 4 * path.size(), requests.get() - before, "改变路幅后不能沿用上一组施工约束的缓存");
        } finally {
            AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.remove();
            SearchBudgetPolicy.consumeLocalSearchDiag();
            sampler.clear();
        }
    }

    @Test
    void routeRequestsKeepGridOrderAndTheActualEndpointForEachColumn() {
        var bounds = new Bounds(-2, -2, 2, 2);
        var start = new BlockPos(-2, 48, 0);
        var goal = new BlockPos(1, 72, -2);
        var circle = bounds.positionsForRoute(2, BlockPos.ZERO, 2, start, goal, false);
        assertEquals(List.of(start, new BlockPos(0, 0, -2), BlockPos.ZERO, new BlockPos(0, 0, 2),
                new BlockPos(2, 0, 0), goal), List.copyOf(circle));
        var sameColumn = goal.atY(76);
        var pinned = List.copyOf(bounds.positionsForRoute(2, null, 0, goal, sameColumn, true));
        assertEquals(10, pinned.size());
        assertEquals(sameColumn, pinned.getLast());
        assertEquals(9, bounds.positionsForRoute(2, null, 0, start, goal, false).size());
    }

    @Test
    void expiredWindowKeepsItsTimeoutReasonWhenNoStatesRemain() {
        var constraints = new LocalRouteSearch.Constraints((from, to) -> false, true, 0, 48, true, 5, 1);
        // 前一趟已用光额度，下一趟尚未展开就发现窗口超时，应保留实际触发停止的原因。
        SearchBudgetPolicy.recordLocalSearchDiag(constraints, 0, 0, System.nanoTime(), 0,
                SearchBudgetPolicy.Outcome.WALL_TIMEOUT);
        var diagnostic = SearchBudgetPolicy.consumeLocalSearchDiag();
        assertTrue(diagnostic.contains("tunnel localDetour no_path budget=exhausted stop=wall_timeout"), diagnostic);
        assertEquals("diag=none", SearchBudgetPolicy.consumeLocalSearchDiag());
    }

    @Test
    void aFlatWallDetourAllowedByAcceptanceSurvivesSearchPruning() throws ReflectiveOperationException {
        var original = List.of(new BlockPos(0, 64, 0), new BlockPos(20, 64, 0));
        AccurateGradeRepairPlanner.EdgeObstacle wall = (from, to) -> {
            int dx = to.getX() - from.getX();
            if (dx == 0) return from.getX() == 10
                    && Math.min(from.getZ(), to.getZ()) <= 20 && Math.max(from.getZ(), to.getZ()) >= -20;
            double t = (10.0D - from.getX()) / dx;
            double z = from.getZ() + t * (to.getZ() - from.getZ());
            return t >= 0.0D && t <= 1.0D && Math.abs(z) <= 20.0D;
        };
        var route = LocalRouteSearch.searchLocalRoute(original, sampledTunnelTerrain((x, z) -> 64),
                new PathfindingCostConfig(), new LocalRouteSearch.Window(24, 2, null, null),
                new LocalRouteSearch.Constraints(wall, false, 0, Integer.MIN_VALUE, false, 0, -1),
                false, RepairAcceptance::isAccepted);
        assertNotNull(route, "平地绕墙需要超过直连两倍的路程，不能被更窄的搜索长度上限提前排除");
        assertTrue(RepairAcceptance.isAccepted(route));
        assertTrue(AccurateGradeRepairPlanner.routeLength(route) > 40.0D);
        for (int i = 1; i < route.size(); i++) assertFalse(wall.blocked(route.get(i - 1), route.get(i)));
        SearchBudgetPolicy.consumeLocalSearchDiag();
    }

    @Test
    void drySliceExhaustionStillAllowsAWaterCandidateWithinTheWindowBudget() throws ReflectiveOperationException {
        var planning = ConfigService.get().planning();
        int previousStates = planning.gradeRepairWindowStateLimit();
        int previousMillis = planning.gradeRepairWindowBudgetMillis();
        double previousFactor = planning.landDetourFactor();
        try {
            planning.setGradeRepairWindowStateLimit(20_000);
            planning.setGradeRepairWindowBudgetMillis(60_000);
            planning.setLandDetourFactor(1.6D);
            var path = List.of(new BlockPos(0, 100, 0), new BlockPos(10, 100, 0), new BlockPos(20, 100, 0));
            var sampler = sampledTunnelTerrain((x, z) -> 100, (x, z) -> x == 10);
            var window = new LocalRouteSearch.Window(12, 2, null, null);
            var constraints = new LocalRouteSearch.Constraints((from, to) -> false, true, 0, 60, false, 0, -1);
            assertNull(LocalRouteSearch.searchLocalRoute(path, sampler, new PathfindingCostConfig(),
                    window, constraints, true, null));
            assertEquals(Boolean.TRUE, AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get(),
                    "封闭水带让陆路在尚有状态时耗尽自己的四分之一额度");
            var route = LocalRouteSearch.findLocalRoute(path, sampler, new PathfindingCostConfig(), window, constraints, null);
            assertNotNull(route, "陆路比选额度耗尽后，剩余总额度仍应能找到横跨水带的短路线");
            assertTrue(route.stream().anyMatch(p -> p.getX() == 10));
            assertEquals(Boolean.FALSE, AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get());
            String diagnostic = SearchBudgetPolicy.consumeLocalSearchDiag();
            assertTrue(diagnostic.contains("limit=15000"), "含水搜索只使用陆路剩余的状态额度 " + diagnostic);
        } finally {
            planning.setGradeRepairWindowStateLimit(previousStates);
            planning.setGradeRepairWindowBudgetMillis(previousMillis);
            planning.setLandDetourFactor(previousFactor);
            AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.remove();
            SearchBudgetPolicy.consumeLocalSearchDiag();
        }
    }

    @Test void cancelledCandidateAcceptanceCannotReturnASuccessfulShortRoute() throws ReflectiveOperationException {
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0));
        try {
            assertThrows(java.util.concurrent.CancellationException.class, () -> LocalRouteSearch.searchLocalRoute(
                    path, sampledTunnelTerrain((x, z) -> 64), new PathfindingCostConfig(),
                    new LocalRouteSearch.Window(4, 2, null, null),
                    new LocalRouteSearch.Constraints((from, to) -> false, false, 0,
                            Integer.MIN_VALUE, false, 0, -1), false, route -> {
                        Thread.currentThread().interrupt();
                        return true;
                    }));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test void theIncomingGradeIsPartOfTheLocalSearchState() {
        var risingParent = new AccurateGradeRepairPlanner.Node(0, 68, 0, 0, 0, 0, 0, 0, null);
        var flatParent = new AccurateGradeRepairPlanner.Node(0, 69, 0, 0, 0, 0, 0, 0, null);
        var rising = new AccurateGradeRepairPlanner.Node(2, 69, 0, 0, 1, 2, 0, 1, risingParent, 1);
        var flat = new AccurateGradeRepairPlanner.Node(2, 69, 0, 0, 1, 2, 0, 1, flatParent, 0);
        assertNotEquals(rising.key(), flat.key(), "同列同高同向，前一站的坡度不同，下一步可走的高度也不同");
        assertFalse(LocalRouteSearch.profileGradeAllowed(rising, 70, 1, 1));
        assertTrue(LocalRouteSearch.profileGradeAllowed(flat, 70, 1, 1));
        assertFalse(LocalRouteSearch.profileGradeAllowed(flat, 71, 2, 1),
                "两格边逐格落站后仍不能连续升两格");
    }

    @Test void terrainProfileDeferralRequiresTheExplicitSurfaceContract() throws ReflectiveOperationException {
        var path = List.of(new BlockPos(0, 74, 0), new BlockPos(16, 70, 0));
        AccurateGradeRepairPlanner.EdgeObstacle corridor = (from, to) -> from.getZ() != 0 || to.getZ() != 0
                || to.getX() <= from.getX() || to.getY() != (to.getX() < 8 ? 74 : 70);
        var window = new LocalRouteSearch.Window(4, 2, null, null);
        var ordinary = new LocalRouteSearch.Constraints(corridor, false, 0, Integer.MIN_VALUE, false, 3, 1);
        var pending = new LocalRouteSearch.Constraints(corridor, false, 0, Integer.MIN_VALUE, false, 3, 1, true);
        var tunnel = new LocalRouteSearch.Constraints(corridor, true, 0, 60, false, 3, 1, true);
        var sampler = sampledTunnelTerrain((x, z) -> x < 8 ? 74 : 70);
        assertNull(LocalRouteSearch.searchLocalRoute(path, sampler, new PathfindingCostConfig(), window,
                ordinary, false, candidate -> true), "普通回调的存在不能宣告地表提示仍可重排纵坡");
        assertNull(LocalRouteSearch.searchLocalRoute(path, sampler, new PathfindingCostConfig(), window,
                pending, false, null), "没有正式验收回调时必须继续按搜索高程检查坡度");
        assertNull(LocalRouteSearch.searchLocalRoute(path, sampler, new PathfindingCostConfig(), window,
                tunnel, false, candidate -> true), "洞层搜索的候选高度是真实高程，地表标记不能放开洞层硬坡限");
        SearchBudgetPolicy.consumeLocalSearchDiag();
    }

    @Test void localTunnelCandidateAlreadyHasEnoughStationsForTheOrdinaryGrade() throws ReflectiveOperationException {
        for (int step : new int[]{2, 4}) {
            var path = List.of(new BlockPos(0, 68, 0), new BlockPos(0, 70, 10), new BlockPos(8, 72, 0));
            var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 80), new PathfindingCostConfig(),
                    new LocalRouteSearch.Window(12, step, null, null),
                    new LocalRouteSearch.Constraints((from, to) -> false, true, 0, 64, false, 3, 1),
                    candidate -> true);
            assertNotNull(route, "已留绕行空间的普通洞内接坡应有实际候选，step=" + step);
            var dense = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.densifyStationGaps(route, 1);
            for (int i = 1; i < dense.size(); i++) {
                assertTrue(Math.abs(dense.get(i).getY() - dense.get(i - 1).getY()) <= 1);
                if (i >= 2) assertTrue(Math.abs(dense.get(i).getY() - dense.get(i - 2).getY()) <= 1,
                        "交给纵断面之前就应留足普通坡长，不能连续两站升两格 " + dense);
            }
        }
    }

    @Test void ordinaryTunnelClimbUsesTheSamePhysicalGradeAtDifferentSearchSteps() throws ReflectiveOperationException {
        var path = List.of(new BlockPos(0, 68, 0), new BlockPos(16, 76, 0));
        for (int step : new int[]{2, 4}) {
            var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 84), new PathfindingCostConfig(),
                    new LocalRouteSearch.Window(12, step, null, null),
                    new LocalRouteSearch.Constraints((from, to) -> from.getZ() != 0 || to.getZ() != 0, true, 0, 64, false, 3, 1),
                    candidate -> AccurateGradeRepairPlanner.routeLength(candidate) <= 16.001D);
            assertNotNull(route, "水平16格升8格已有半格铺面能力，粗网格不应要求额外折返，step=" + step);
            assertEquals(path.getFirst(), route.getFirst());
            assertEquals(path.getLast(), route.getLast());
            var dense = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.densifyStationGaps(route, 1);
            assertEquals(17, dense.size());
            for (int i = 1; i < dense.size(); i++) {
                assertEquals(1, dense.get(i).getX() - dense.get(i - 1).getX());
                assertTrue(Math.abs(dense.get(i).getY() - dense.get(i - 1).getY()) <= 1);
                if (i >= 2) assertTrue(Math.abs(dense.get(i).getY() - dense.get(i - 2).getY()) <= 1,
                        "实际两格距离的普通接坡不能连升两格 " + dense);
            }
        }
    }

    @Test
    void anOpenClimbingWindowKeepsTheShorterRouteAfterTheCheaperVIsRejected() throws ReflectiveOperationException {
        var path = List.of(new BlockPos(0, 68, 0), new BlockPos(16, 76, 0));
        for (int step : new int[]{2, 4}) {
            var seen = new java.util.ArrayList<List<BlockPos>>();
            var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 84), new PathfindingCostConfig(),
                    new LocalRouteSearch.Window(12, step, null, null),
                    new LocalRouteSearch.Constraints((from, to) -> false, true, 0, 64, false, 3, 1),
                    candidate -> {
                        seen.add(List.copyOf(candidate));
                        return AccurateGradeRepairPlanner.routeLength(candidate) <= 16.001D;
                    });
            assertNotNull(route, "开放窗口的合法直路不能被更便宜的V形占满候选，step=" + step);
            assertEquals(2, seen.size(), "造价候选被拒后，第二个正式验收留给独立长度目标");
            assertTrue(AccurateGradeRepairPlanner.routeLength(seen.getFirst()) > 20);
            assertEquals(16.0D, AccurateGradeRepairPlanner.routeLength(route), 1.0E-9D);
            assertTrue(route.stream().allMatch(p -> p.getZ() == 0));
            assertEquals(path.getFirst(), route.getFirst());
            assertEquals(path.getLast(), route.getLast());
            assertOrdinaryUnitGrade(route);
            assertTrue(SearchBudgetPolicy.consumeLocalSearchDiag().contains("stop=found"));
        }
    }

    @Test
    void rejectingTheLengthCandidateResumesTheOriginalCostQueueForTheThirdValidation() throws ReflectiveOperationException {
        var seen = new java.util.ArrayList<List<BlockPos>>();
        var path = List.of(new BlockPos(0, 68, 0), new BlockPos(16, 76, 0));
        var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 84), new PathfindingCostConfig(),
                new LocalRouteSearch.Window(12, 2, null, null),
                new LocalRouteSearch.Constraints((from, to) -> false, true, 0, 64, false, 3, 1),
                candidate -> {
                    seen.add(List.copyOf(candidate));
                    return seen.size() == 3;
                });
        assertNotNull(route);
        assertEquals(3, seen.size());
        assertEquals(3, new java.util.HashSet<>(seen).size());
        assertEquals(16.0D, AccurateGradeRepairPlanner.routeLength(seen.get(1)), 1.0E-9D);
        assertTrue(AccurateGradeRepairPlanner.routeLength(route) > 20, "长度方案也失败后仍能继续原有造价候选");
        assertEquals(seen.getLast(), route);
        SearchBudgetPolicy.consumeLocalSearchDiag();
    }

    @Test
    void threeRejectedCandidatesDoNotHideAnAcceptableFourthRoute() throws ReflectiveOperationException {
        var path = List.of(new BlockPos(0, 68, 0), new BlockPos(16, 76, 0));
        var seen = new java.util.ArrayList<List<BlockPos>>();
        var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 84), new PathfindingCostConfig(),
                new LocalRouteSearch.Window(12, 2, null, null),
                new LocalRouteSearch.Constraints((from, to) -> false, true, 0, 64, false, 3, 1),
                candidate -> {
                    assertFalse(seen.contains(candidate), "已拒绝的路线不能重复送入整路验收");
                    seen.add(List.copyOf(candidate));
                    return seen.size() == 4;
                });
        assertNotNull(route, "前三条被正式剖面或路幅拒绝后，剩余额度内的第四条仍应参与验收");
        assertEquals(4, seen.size());
        assertEquals(seen.getLast(), route);
        assertEquals(path.getFirst(), route.getFirst());
        assertEquals(path.getLast(), route.getLast());
        assertOrdinaryUnitGrade(route);
        assertTrue(SearchBudgetPolicy.consumeLocalSearchDiag().contains("stop=found"));
    }

    @Test
    void rejectedAcceptanceCannotStartAnotherCandidateAfterTheDeadline() throws ReflectiveOperationException {
        var path = List.of(new BlockPos(0, 68, 0), new BlockPos(16, 76, 0));
        var owner = new LocalRouteSearch(path, sampledTunnelTerrain((x, z) -> 84),
                new PathfindingCostConfig(), new LocalRouteSearch.Window(12, 2, null, null));
        var budgetType = Class.forName(LocalRouteSearch.class.getName() + "$SearchBudget");
        var budgetConstructor = budgetType.getDeclaredConstructor();
        budgetConstructor.setAccessible(true);
        var workerType = Class.forName(LocalRouteSearch.class.getName() + "$Search");
        var deadline = workerType.getDeclaredField("searchDeadlineNanos");
        deadline.setAccessible(true);
        var worker = new Object[1];
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Predicate<List<BlockPos>> reject = candidate -> {
            attempts.incrementAndGet();
            try {
                // 直接推进到预算到期，避免依赖机器速度或让测试等待真实超时。
                deadline.setLong(worker[0], Long.MIN_VALUE);
            } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
            }
            return false;
        };
        var constructor = workerType.getDeclaredConstructor(LocalRouteSearch.class,
                LocalRouteSearch.Constraints.class, boolean.class, java.util.function.Predicate.class, budgetType);
        constructor.setAccessible(true);
        var constraints = new LocalRouteSearch.Constraints((from, to) -> false, true, 0, 64, false, 3, 1);
        worker[0] = constructor.newInstance(owner, constraints, false, reject, budgetConstructor.newInstance());
        var prepare = workerType.getDeclaredMethod("prepareTerrain");
        var run = workerType.getDeclaredMethod("run");
        prepare.setAccessible(true);
        run.setAccessible(true);
        assertEquals(Boolean.TRUE, prepare.invoke(worker[0]));
        assertNull(run.invoke(worker[0]));
        assertEquals(1, attempts.get(), "验收返回时预算已过期，不能再启动后续候选验收");
        assertTrue(SearchBudgetPolicy.consumeLocalSearchDiag().contains("stop=wall_timeout"));
        AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.remove();
    }

    @Test
    void lengthCandidatesUseTheSameProtectedEdgesAndOrdinaryGradeChecks() throws ReflectiveOperationException {
        var path = List.of(new BlockPos(0, 68, 0), new BlockPos(16, 76, 0));
        for (int step : new int[]{2, 4}) {
            AccurateGradeRepairPlanner.EdgeObstacle blocked = (from, to) -> from.getX() == 8 && from.getZ() == 0
                    || to.getX() == 8 && to.getZ() == 0;
            var seen = new java.util.ArrayList<List<BlockPos>>();
            var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 84), new PathfindingCostConfig(),
                    new LocalRouteSearch.Window(12, step, null, null),
                    new LocalRouteSearch.Constraints(blocked, true, 0, 64, false, 3, 1),
                    candidate -> {
                        seen.add(List.copyOf(candidate));
                        for (int i = 1; i < candidate.size(); i++) {
                            assertFalse(blocked.blocked(candidate.get(i - 1), candidate.get(i)));
                        }
                        assertOrdinaryUnitGrade(candidate);
                        return seen.size() == 2;
                    });
            assertNotNull(route);
            assertEquals(2, seen.size());
            assertTrue(AccurateGradeRepairPlanner.routeLength(route) > 16, "直路被保护列挡住后必须按真实边绕开");
            assertTrue(AccurateGradeRepairPlanner.routeLength(route)
                    < AccurateGradeRepairPlanner.routeLength(seen.getFirst()));
            assertEquals(path.getFirst(), route.getFirst());
            assertEquals(path.getLast(), route.getLast());
            SearchBudgetPolicy.consumeLocalSearchDiag();
        }
    }

    @Test
    void nestedCandidateSearchesInheritTheSameDeadlineAndRestoreTheParentScope() throws ReflectiveOperationException {
        var probe = new AcceptanceBudgetProbe();
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0));
        var sampler = sampledTunnelTerrain((x, z) -> 64);
        var window = new LocalRouteSearch.Window(4, 2, null, null);
        var constraints = new LocalRouteSearch.Constraints((from, to) -> false, false, 0,
                Integer.MIN_VALUE, false, 0, -1);
        assertNotNull(LocalRouteSearch.findLocalRoute(path, sampler, new PathfindingCostConfig(), window, constraints, outer -> {
            var parent = probe.current();
            assertNotNull(parent);
            assertNotNull(LocalRouteSearch.findLocalRoute(path, sampler, new PathfindingCostConfig(), window, constraints, inner -> {
                assertNotEquals(parent, probe.current());
                assertEquals(probe.deadline(parent), probe.deadline(probe.current()),
                        "整路验收再开启局搜时沿用外层剩余时间");
                return true;
            }));
            assertSame(parent, probe.current(), "嵌套验收返回后应恢复外层窗口");
            return true;
        }));
        assertNull(probe.current(), "后续独立路线不应继承上一条的截止时间");
        sampler.clear();
    }

    @Test
    void anExpiredAcceptanceStillDeliversItsCompletedCandidateWithoutRestartingNestedSearch() throws ReflectiveOperationException {
        var probe = new AcceptanceBudgetProbe();
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0));
        var sampler = sampledTunnelTerrain((x, z) -> 64);
        var neverSampled = sampledTunnelTerrain((x, z) -> { throw new AssertionError("已到期的嵌套窗口不应重复采样"); });
        var window = new LocalRouteSearch.Window(4, 2, null, null);
        var constraints = new LocalRouteSearch.Constraints((from, to) -> false, false, 0,
                Integer.MIN_VALUE, false, 0, -1);
        assertNotNull(LocalRouteSearch.findLocalRoute(path, sampler, new PathfindingCostConfig(), window, constraints, outer -> {
            probe.expire();
            assertNull(LocalRouteSearch.findLocalRoute(path, neverSampled, new PathfindingCostConfig(), window, constraints,
                    inner -> { throw new AssertionError("到期后不应再验收新的嵌套候选"); }));
            assertTrue(SearchBudgetPolicy.consumeLocalSearchDiag().contains("stop=wall_timeout"));
            return true;
        }), "已经完整通过的候选即使在验收中达到截止时间也应交付");
        assertNull(probe.current());
        assertNotNull(LocalRouteSearch.findLocalRoute(path, sampler, new PathfindingCostConfig(), window, constraints, inner -> true));
        sampler.clear();
        neverSampled.clear();
    }

    @Test
    void acceptanceFailureRestoresTheWindowScopeForTheNextRoad() throws ReflectiveOperationException {
        var probe = new AcceptanceBudgetProbe();
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0));
        var sampler = sampledTunnelTerrain((x, z) -> 64);
        var window = new LocalRouteSearch.Window(4, 2, null, null);
        var constraints = new LocalRouteSearch.Constraints((from, to) -> false, false, 0,
                Integer.MIN_VALUE, false, 0, -1);
        var failure = new IllegalStateException("候选验收失败");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> LocalRouteSearch.findLocalRoute(
                path, sampler, new PathfindingCostConfig(), window, constraints, outer -> {
                    throw failure;
                })));
        assertNull(probe.current());
        assertNotNull(LocalRouteSearch.findLocalRoute(path, sampler, new PathfindingCostConfig(), window, constraints, inner -> true));
        sampler.clear();
    }

    /** 直接推进真实预算对象，避免让测试依赖机器快慢或等待配置超时。 */
    private static final class AcceptanceBudgetProbe {
        private final ThreadLocal<?> scope;
        private final java.lang.reflect.Field deadline;

        AcceptanceBudgetProbe() throws ReflectiveOperationException {
            var type = Class.forName(LocalRouteSearch.class.getName() + "$SearchBudget");
            var field = type.getDeclaredField("ACCEPTANCE");
            field.setAccessible(true);
            scope = (ThreadLocal<?>) field.get(null);
            deadline = type.getDeclaredField("deadline");
            deadline.setAccessible(true);
        }

        Object current() { return scope.get(); }

        long deadline(Object budget) {
            try { return deadline.getLong(budget); }
            catch (IllegalAccessException failure) { throw new AssertionError(failure); }
        }

        void expire() {
            try { deadline.setLong(current(), System.nanoTime() - 1); }
            catch (IllegalAccessException failure) { throw new AssertionError(failure); }
        }
    }

    @Test
    void duplicateRoutesAreNotSubmittedAgainWithinTheSharedBudget() throws ReflectiveOperationException {
        Boolean previous = AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get();
        try {
            var seen = new java.util.ArrayList<List<BlockPos>>();
            var path = List.of(new BlockPos(0, 68, 0), new BlockPos(16, 68, 0));
            var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 84), new PathfindingCostConfig(),
                    new LocalRouteSearch.Window(6, 2, null, null),
                    new LocalRouteSearch.Constraints((from, to) -> false, true, 0, 64, false, 3, 1),
                    candidate -> {
                        assertFalse(seen.contains(candidate), "长度目标再次遇到首条路线时不能重复调用整路终验");
                        seen.add(List.copyOf(candidate));
                        return false;
                    });
            assertNull(route);
            assertTrue(seen.size() > 3);
            assertEquals(seen.size(), new java.util.HashSet<>(seen).size());
            assertFalse(SearchBudgetPolicy.consumeLocalSearchDiag().contains("stop=candidate_limit"));
        } finally {
            SearchBudgetPolicy.consumeLocalSearchDiag();
            if (previous == null) {
                AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.remove();
            } else {
                AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(previous);
            }
        }
    }

    @Test
    void independentLengthStatesKeepShorterParentsAndUseEngineeringCostOnlyForLengthTies() {
        var first = new AccurateGradeRepairPlanner.Node(0, 68, 0, -1, 0, 0, 0, 0, null);
        var costParent = new AccurateGradeRepairPlanner.Node(8, 72, 0, 0, 100, 20, 0, 100, first);
        var frontiers = new LocalCandidateFrontiers(first, 16, 0, true, 100, 1_000L);
        assertEquals(first, frontiers.poll());
        frontiers.offer(costParent);
        assertFalse(frontiers.improves(costParent.key(), 120, 16), "原造价表会丢掉更短但较贵的同状态父链");
        frontiers.rejected(20, 200L);
        assertEquals("horizontal_length", frontiers.objective());
        assertEquals(first, frontiers.poll());
        assertTrue(frontiers.improves(costParent.key(), 120, 16));
        var shorter = new AccurateGradeRepairPlanner.Node(8, 72, 0, 0, 120, 16, 0, 120, first);
        frontiers.offer(shorter);
        assertFalse(frontiers.improves(shorter.key(), 130, 16));
        assertTrue(frontiers.improves(shorter.key(), 110, 16));
        var cheaperTie = new AccurateGradeRepairPlanner.Node(8, 72, 0, 0, 110, 16, 0, 110, first);
        frontiers.offer(cheaperTie);
        assertFalse(frontiers.current(shorter));
        assertTrue(frontiers.current(cheaperTie));
        frontiers.rejected(30, 300L);
        assertEquals("engineering_cost", frontiers.objective());
        assertSame(costParent, frontiers.poll(), "恢复时不能清空或重建原造价父链");
        assertFalse(frontiers.improves(costParent.key(), 120, 16));
    }

    @Test
    void theLengthSliceUsesHalfTheRemainingStatesAndTimeAndCanOnlyStartOnce() {
        var first = new AccurateGradeRepairPlanner.Node(0, 68, 0, -1, 0, 0, 0, 0, null);
        for (String stop : List.of("state", "wall", "queue")) {
            var frontiers = new LocalCandidateFrontiers(first, 16, 0, true, 100, 1_000L);
            assertEquals(first, frontiers.poll());
            var paused = new AccurateGradeRepairPlanner.Node(2, 69, 0, 0, 10, 2, 0, 10, first);
            frontiers.offer(paused);
            frontiers.rejected(20, 200L);
            assertTrue(frontiers.prepare(59, 599L));
            assertEquals("horizontal_length", frontiers.objective());
            if (stop.equals("state")) {
                assertTrue(frontiers.prepare(60, 599L));
            } else if (stop.equals("wall")) {
                assertTrue(frontiers.prepare(21, 600L));
            } else {
                assertEquals(first, frontiers.poll());
                assertTrue(frontiers.prepare(21, 300L));
            }
            assertEquals("engineering_cost", frontiers.objective());
            assertSame(paused, frontiers.poll());
            frontiers.rejected(61, 700L);
            assertEquals("engineering_cost", frontiers.objective(), "正式验收仍共三次，不能为每次拒绝重开长度额度");
        }
        var legacy = new LocalCandidateFrontiers(first, 16, 0, false, 100, 1_000L);
        legacy.rejected(20, 200L);
        assertEquals("engineering_cost", legacy.objective());
    }

    private static void assertOrdinaryUnitGrade(List<BlockPos> route) {
        var dense = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.densifyStationGaps(route, 1);
        for (int i = 1; i < dense.size(); i++) {
            assertTrue(Math.abs(dense.get(i).getY() - dense.get(i - 1).getY()) <= 1);
            if (i >= 2) {
                assertTrue(Math.abs(dense.get(i).getY() - dense.get(i - 2).getY()) <= 1);
            }
        }
    }

    @Test void anOffGridPinnedExitCannotHideAnIllegalLastStep() throws ReflectiveOperationException {
        for (boolean tunnel : new boolean[]{false, true}) for (int origin : new int[]{0, -16}) {
            assertNull(searchShortPinnedExit(origin, 72, tunnel),
                    "距实际出口一格的路面不能连升两格，不能先吸到两格外再改写终点");
        }
    }

    @Test void anOffGridPinnedExitKeepsItsExactColumnAndLegalFinalLink() throws ReflectiveOperationException {
        for (boolean tunnel : new boolean[]{false, true}) for (int origin : new int[]{0, -16}) {
            var route = searchShortPinnedExit(origin, 74, tunnel);
            assertNotNull(route);
            assertEquals(new BlockPos(origin, 68, 0), route.getFirst());
            assertEquals(new BlockPos(origin + 7, 74, 0), route.getLast());
            assertEquals(origin + 6, route.get(route.size() - 2).getX());
            for (int i = 1; i < route.size(); i++) {
                var previous = route.get(i - 1);
                var next = route.get(i);
                double distance = Math.hypot(next.getX() - previous.getX(), next.getZ() - previous.getZ());
                assertTrue(distance <= 2 && Math.abs(next.getY() - previous.getY()) <= Math.floor(distance),
                        "短接边也必须按真实距离验坡 " + previous + "->" + next);
            }
        }
    }

    private static List<BlockPos> searchShortPinnedExit(int origin, int penultimateHeight, boolean tunnel)
            throws ReflectiveOperationException {
        var path = List.of(new BlockPos(origin, 68, 0), new BlockPos(origin + 7, 74, 0));
        return LocalRouteSearch.searchLocalRoute(path, sampledTunnelTerrain((x, z) -> tunnel ? 100
                        : x == origin + 6 ? penultimateHeight : 68 + Math.clamp(x - origin, 0, 6)), new PathfindingCostConfig(),
                new LocalRouteSearch.Window(4, 2, null, null),
                new LocalRouteSearch.Constraints((from, to) -> from.getZ() != 0 || to.getZ() != 0
                        || to.getX() <= from.getX() || to.getX() == origin + 6 && to.getY() != penultimateHeight, tunnel, 0, 60, false, 5, -1),
                false, null);
    }

    @Test void mountainTunnelBudgetHonorsExplicitStatesWithoutUsingTheBuildingCap() {
        var planning = ConfigService.get().planning();
        int previous = planning.gradeRepairWindowStateLimit();
        try {
            planning.setGradeRepairWindowStateLimit(360_000);
            assertEquals(360_000, SearchBudgetPolicy.expandedStateLimit(50_000, true, 2, false));
            assertEquals(360_000, SearchBudgetPolicy.expandedStateLimit(1, true, 1, false));
            assertEquals(24_000, SearchBudgetPolicy.expandedStateLimit(50_000, true, 1, true),
                    "建筑逐格绕行继续使用独立额度");
            planning.setGradeRepairWindowStateLimit(90_000);
            assertEquals(90_000, SearchBudgetPolicy.expandedStateLimit(1, true, 1, false));
            assertEquals(240_000, SearchBudgetPolicy.expandedStateLimit(50_000, true, 2, false),
                    "按地形列数自动推导的额度继续封顶");
            planning.setGradeRepairWindowStateLimit(999_999);
            assertEquals(500_000, SearchBudgetPolicy.expandedStateLimit(1, true, 2, false),
                    "显式预算仍须服从已有配置范围");
        } finally {
            planning.setGradeRepairWindowStateLimit(previous);
        }
    }

    @Test void localProfileSearchContinuesAfterTheFirstCompleteRouteIsRejected() throws ReflectiveOperationException {
        var path = List.of(new BlockPos(0, 68, 0), new BlockPos(16, 68, 0));
        var seen = new java.util.ArrayList<List<BlockPos>>();
        var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 100), new PathfindingCostConfig(),
                new LocalRouteSearch.Window(6, 2, null, null),
                new LocalRouteSearch.Constraints((from, to) -> false, true, 0, 60, false, 5, -1),
                candidate -> { seen.add(List.copyOf(candidate)); return seen.size() == 2; });
        assertNotNull(route, "首条完整剖面未通过时，应继续原队列比较下一条候选");
        assertEquals(2, seen.size());
        assertNotEquals(seen.getFirst(), seen.getLast(), "不得重复交付同一条完整路线");
        assertEquals(seen.getLast(), route);
        assertEquals(path.getFirst(), route.getFirst());
        assertEquals(path.getLast(), route.getLast());
        assertTrue(SearchBudgetPolicy.consumeLocalSearchDiag().contains("stop=found"));
    }

    @Test void rejectedLocalProfileCandidatesRetainTheSearchStopReason() throws ReflectiveOperationException {
        Boolean previousExhausted = AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get();
        try {
            var path = List.of(new BlockPos(0, 68, 0), new BlockPos(16, 68, 0));
            var seen = new java.util.ArrayList<List<BlockPos>>();
            var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 100), new PathfindingCostConfig(),
                    new LocalRouteSearch.Window(6, 2, null, null),
                    new LocalRouteSearch.Constraints((from, to) -> false, true, 0, 60, false, 5, -1),
                    candidate -> { seen.add(List.copyOf(candidate)); return false; });
            String diagnostic = SearchBudgetPolicy.consumeLocalSearchDiag();
            assertNull(route);
            assertTrue(seen.size() > 3, diagnostic);
            assertEquals(seen.size(), new java.util.HashSet<>(seen).size());
            assertTrue(diagnostic.contains("stop=no_path") || diagnostic.contains("stop=state_limit")
                    || diagnostic.contains("stop=wall_timeout"), diagnostic);
            assertEquals(diagnostic.contains("budget=exhausted"),
                    AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get(),
                    "停止原因应反映实际队列或额度，候选次数不再单独中止搜索");
        } finally {
            SearchBudgetPolicy.consumeLocalSearchDiag();
            if (previousExhausted == null) AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.remove();
            else AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(previousExhausted);
        }
    }

    @Test void pinnedTunnelSearchAccountsForTheClimbBeforeExhaustingItsStateBudget() throws ReflectiveOperationException {
        var planning = ConfigService.get().planning();
        int previousStates = planning.gradeRepairWindowStateLimit();
        int previousMillis = planning.gradeRepairWindowBudgetMillis();
        Boolean previousExhausted = AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get();
        try {
            planning.setGradeRepairWindowStateLimit(20_000);
            planning.setGradeRepairWindowBudgetMillis(60_000);
            var path = List.of(new BlockPos(0, 68, 0), new BlockPos(32, 100, 0));
            var route = LocalRouteSearch.searchLocalRoute(path, sampledTunnelTerrain((x, z) -> 100), new PathfindingCostConfig(),
                    new LocalRouteSearch.Window(8, 2, null, null),
                    new LocalRouteSearch.Constraints((from, to) -> false, true, 0, 60, false, 5, -1),
                    false, null);
            String diagnostic = SearchBudgetPolicy.consumeLocalSearchDiag();
            System.out.println("PINNED-TUNNEL-SEARCH " + diagnostic);
            assertNotNull(route, "已有完整地形和可达洞内接坡应在两万状态内交出路线 " + diagnostic);
            assertEquals(path.getFirst(), route.getFirst());
            assertEquals(path.getLast(), route.getLast());
            assertTrue(diagnostic.contains("stop=found"), diagnostic);
            assertTrue(route.stream().anyMatch(p -> p.getY() < 100), "候选须实际穿过深洞层");
        } finally {
            planning.setGradeRepairWindowStateLimit(previousStates);
            planning.setGradeRepairWindowBudgetMillis(previousMillis);
            SearchBudgetPolicy.consumeLocalSearchDiag();
            if (previousExhausted == null) AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.remove();
            else AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(previousExhausted);
        }
    }

    @Test void pinnedTunnelHeuristicNeverExceedsTheCostOfAnySingleLegalStep() {
        for (int step : new int[]{1, 2, 4}) for (boolean diagonal : new boolean[]{false, true}) {
            double horizontal = diagonal ? Math.sqrt(2.0D) * step : step;
            for (int rise = 0; rise <= Math.floor(horizontal); rise++) {
                double actual = horizontal + rise * 8.0D + 90.0D * rise * rise / (horizontal * horizontal);
                assertTrue(LocalRouteSearch.pinnedTunnelHeuristic(horizontal, 64, 64 + rise, step) <= actual + 1.0e-9);
                assertEquals(LocalRouteSearch.pinnedTunnelHeuristic(horizontal, 64, 64 + rise, step),
                        LocalRouteSearch.pinnedTunnelHeuristic(horizontal, 64 + rise, 64, step));
            }
        }
        for (int step : new int[]{1, 2, 4}) for (int rise = 1; rise <= 64; rise++) {
            int edges = rise * 2 - 1;
            double actual = edges * (double) step + rise * (8.0D + 90.0D / (step * step));
            assertTrue(LocalRouteSearch.pinnedTunnelHeuristic(0, 64, 64 + rise, step, 1) <= actual,
                    "按半格爬升估算仍不能高于满足坡限的实际行程代价");
        }
        assertTrue(LocalRouteSearch.pinnedTunnelHeuristic(32, 68, 132, 2, 1)
                > LocalRouteSearch.pinnedTunnelHeuristic(32, 68, 132, 2));
    }

    @Test void pinnedTunnelExitUsesItsDeckHeightBeforeFilteringTerrainLayers() throws ReflectiveOperationException {
        var route = searchPinnedTunnelExit(67);
        assertNotNull(route, "洞口地表较低时仍应接回已定稿的半格引道，不能先被地表层范围淘汰");
        assertEquals(new BlockPos(0, 68, 0), route.getFirst());
        assertEquals(new BlockPos(8, 67, 0), route.getLast());
        assertTrue(route.subList(0, route.size() - 1).stream().allMatch(p -> p.getY() == 68));
    }

    @Test void pinnedTunnelExitStillRejectsAnUnreachableGrade() throws ReflectiveOperationException {
        assertNull(searchPinnedTunnelExit(71), "固定端点也必须通过原有每水平格最多升一格限制");
    }

    @Test void exhaustedStateBudgetDoesNotReportAnImpossibleRoute() throws ReflectiveOperationException {
        var planning = ConfigService.get().planning();
        int previousStates = planning.gradeRepairWindowStateLimit();
        int previousMillis = planning.gradeRepairWindowBudgetMillis();
        Boolean previousExhausted = AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get();
        try {
            planning.setGradeRepairWindowStateLimit(20_000);
            planning.setGradeRepairWindowBudgetMillis(60_000);
            var path = List.of(new BlockPos(0, 100, 0), new BlockPos(0, 100, 40),
                    new BlockPos(8, 64, 40), new BlockPos(8, 64, 0));
            var route = LocalRouteSearch.searchLocalRoute(path, sampledTunnelTerrain(), new PathfindingCostConfig(),
                    new LocalRouteSearch.Window(4, 2, null, null),
                    new LocalRouteSearch.Constraints((from, to) -> to.getX() == 8 && to.getZ() == 0, true, 0, 60, false, 0, -1),
                    false, null);
            assertNull(route);
            String diagnostic = SearchBudgetPolicy.consumeLocalSearchDiag();
            assertTrue(diagnostic.contains("expanded=20000 limit=20000"), diagnostic);
            assertEquals(Boolean.TRUE, AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get(),
                    "还留有搜索状态时耗尽额度不能被当作确实无路，进而错误放开陆路闸门");
            assertTrue(diagnostic.contains("stop=state_limit"), diagnostic);

            LocalRouteSearch.searchLocalRoute(path, sampledTunnelTerrain(), new PathfindingCostConfig(),
                    new LocalRouteSearch.Window(4, 2, null, null),
                    new LocalRouteSearch.Constraints((from, to) -> true, true, 0, 60, false, 0, -1),
                    false, null);
            assertEquals(Boolean.FALSE, AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get());
            assertTrue(SearchBudgetPolicy.consumeLocalSearchDiag().contains("stop=no_path"));
        } finally {
            planning.setGradeRepairWindowStateLimit(previousStates);
            planning.setGradeRepairWindowBudgetMillis(previousMillis);
            SearchBudgetPolicy.consumeLocalSearchDiag();
            if (previousExhausted == null) AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.remove();
            else AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(previousExhausted);
        }
    }

    private static List<BlockPos> searchPinnedTunnelExit(int exitY) throws ReflectiveOperationException {
        var path = List.of(new BlockPos(0, 68, 0), new BlockPos(8, exitY, 0));
        return LocalRouteSearch.searchLocalRoute(path, sampledTunnelTerrain(), new PathfindingCostConfig(),
                new LocalRouteSearch.Window(4, 2, null, null),
                new LocalRouteSearch.Constraints((from, to) -> from.getZ() != 0 || to.getZ() != 0 || to.getX() <= from.getX()
                        || to.getX() != 8 && to.getY() != 68, true, 0, 60, false, 5, -1),
                false, null);
    }

    private static AccurateHeightSampler sampledTunnelTerrain() throws ReflectiveOperationException {
        return sampledTunnelTerrain((x, z) -> x == 8 ? 64 : 100);
    }

    private static AccurateHeightSampler sampledTunnelTerrain(java.util.function.ToIntBiFunction<Integer, Integer> height)
            throws ReflectiveOperationException {
        return sampledTunnelTerrain(height, (x, z) -> false);
    }

    private static AccurateHeightSampler sampledTunnelTerrain(java.util.function.ToIntBiFunction<Integer, Integer> height,
            java.util.function.BiPredicate<Integer, Integer> water) throws ReflectiveOperationException {
        var backend = new AccurateHeightBackend() {
            @Override public java.util.Map<Long, AccurateHeightChunk> sampleChunks(java.util.Collection<Long> keys) {
                throw new AssertionError("该局部窗口应按请求列采样");
            }
            @Override public java.util.Map<Long, AccurateHeightSample> samplePositions(java.util.Collection<BlockPos> positions) {
                var result = new java.util.HashMap<Long, AccurateHeightSample>();
                for (var pos : positions) {
                    int terrainY = height.applyAsInt(pos.getX(), pos.getZ());
                    result.put(AccurateHeightSample.key(pos.getX(), pos.getZ()),
                            new AccurateHeightSample(terrainY + (water.test(pos.getX(), pos.getZ()) ? 4 : 0), terrainY, terrainY));
                }
                return result;
            }
            @Override public String backendName() { return "pinned-tunnel-exit"; }
        };
        // 复用正式采样缓存，只替换地形读口，避免为测试扩大生产构造器的可见范围。
        var constructor = AccurateHeightSampler.class.getDeclaredConstructor(ServerLevel.class, AccurateHeightBackend.class);
        constructor.setAccessible(true);
        return constructor.newInstance(null, backend);
    }

    @Test void deepTunnelOnlyEnumeratesReachableHeightsWithoutChangingTheOriginalLayerOrder() {
        for (int ground : new int[]{-50,64,309}) for (int step : new int[]{1,2,4}) {
            for (int floor : new int[]{Integer.MIN_VALUE,-64,12}) for (int current : new int[]{-60,66,141,300}) {
                int[] expected = java.util.Arrays.stream(SearchBudgetPolicy.tunnelHeights(ground,step,floor))
                        .filter(y -> Math.abs((long) y - current) <= step).toArray();
                int[] actual = SearchBudgetPolicy.reachableTunnelHeights(ground,step,floor,current,step);
                org.junit.jupiter.api.Assertions.assertArrayEquals(expected, actual,
                        "深洞可达层应与原全枚举后筛选一致 ground=" + ground + " current=" + current);
                assertTrue(actual.length <= 2 * step + 1);
            }
        }
    }

    @Test void localExpansionRejectsATightClimbingReturnButKeepsNormalAndSeparatedLegs() {
        var tight = nodePath(new int[][]{{0,64,0},{8,64,0},{8,65,2},{6,66,2}});
        assertFalse(LocalRouteSearch.foldConflicts(tight, 4,67,2,5,false), "最后六个单位站及相邻核心壳尚会被后续落列改变，留给完整候选终验");
        assertTrue(foldAfterStableTail(new int[][]{{0,64,0},{8,64,0},{8,65,2},{6,66,2}},
                4,67,2,5,false), "断面稳定后整幅路仍未留足折返间距，不能只检查中心是否重合");
        var ordinary = nodePath(new int[][]{{0,64,0},{2,64,0},{4,65,2}});
        assertFalse(LocalRouteSearch.foldConflicts(ordinary, 6,65,4,5,false), "同一接坡的正常共列继续放行");
        var wide = nodePath(new int[][]{{0,64,0},{8,64,0},{8,65,10},{6,66,10}});
        assertFalse(LocalRouteSearch.foldConflicts(wide, 4,67,10,5,false), "有完整横向空间的折返不应被禁止");
        var upper = nodePath(new int[][]{{0,64,0},{20,64,0},{20,82,10},{4,84,2}});
        assertFalse(LocalRouteSearch.foldConflicts(upper, 2,84,2,5,true), "洞身之间已有足够净空时允许立体经过");
    }

    @Test void longStraightLocalRouteKeepsTheNoFoldResult() {
        var points = new int[2048][3];
        for (int x = 0; x < points.length; x++) {
            points[x][0] = x;
            points[x][1] = 64;
        }
        assertFalse(LocalRouteSearch.foldConflicts(nodePath(points), 2048, 64, 0, 5, true));
    }

    @Test void aRealMountainReturnChecksShellColumnsAndTheWholeContinuousApproach() {
        // E17 的 270..283 站。旧行程豁免为 7.828 <= 3.606+5，但共享列离中间中心达 5.831。
        int[][] points = {{1338,150,1521},{1338,149,1520},{1338,149,1519},{1338,148,1518},
                {1338,148,1517},{1338,147,1516},{1339,147,1517},{1340,146,1518},
                {1341,146,1517},{1342,145,1516},{1343,145,1517},{1344,144,1518},{1345,144,1519}};
        var chain = nodePath(points);
        assertTrue(LocalRouteSearch.foldConflicts(chain,1346,143,1520,5,false),
                "同一折返还有271至277站的确定铺面冲突，不依赖先猜成封闭洞身");
        assertTrue(LocalRouteSearch.foldConflicts(chain,1346,143,1520,5,true),
                "上下路腿铺面可以不重叠，洞身侧壁共列仍须按正式接坡规则拒绝");
        var raw = new java.util.ArrayList<BlockPos>();
        for (var point : points) raw.add(new BlockPos(point[0],point[1],point[2]));
        raw.add(new BlockPos(1346,143,1520));
        var deep = new boolean[raw.size()];
        java.util.Arrays.fill(deep,true);
        var beforeCoreNeighborStable=java.util.Arrays.copyOf(deep,deep.length-1);
        assertNull(PathMetricsOps.findStableLocalFold(raw.subList(0,raw.size()-1),5,beforeCoreNeighborStable),
                "再留一站给右邻洞壳，不能只因本壳稳定就提前硬拒");
        var clash = PathMetricsOps.findStableLocalFold(raw,5,deep);
        assertNotNull(clash);
        assertTrue(clash.tunnel());
        assertEquals(7,clash.later());
        var samples = new java.util.HashMap<Long,AccurateHeightSample>();
        var heights = new java.util.HashMap<Long,Integer>();
        for (int x=1325;x<=1360;x++) for (int z=1500;z<=1535;z++) {
            long key=AccurateHeightSample.key(x,z);
            samples.put(key,new AccurateHeightSample(300,300,300));
            heights.put(key,300);
        }
        var endpoint=PathMetricsOps.findStableLocalFold(raw,5,deep,samples,heights);
        assertNotNull(endpoint);
        assertTrue(endpoint.deferred(),"搜索窗口端站缺少前一站，不能确认连续三站核心");
        assertEquals("core_endpoint",endpoint.deferredReason());
        // 补入同一实测的264..269站，使相交两站都有真实前后文。
        raw.addAll(0,List.of(new BlockPos(1341,152,1527),new BlockPos(1340,151,1526),
                new BlockPos(1339,151,1525),new BlockPos(1338,151,1524),
                new BlockPos(1338,151,1523),new BlockPos(1338,150,1522)));
        deep=new boolean[raw.size()];
        java.util.Arrays.fill(deep,true);
        var confirmed=PathMetricsOps.findStableLocalFold(raw,5,deep,samples,heights);
        assertNotNull(confirmed);
        assertFalse(confirmed.deferred(),"已采全壳干燥且覆土足够才可把壳冲突硬拒");
        var ownColumns=new java.util.HashSet<BlockPos>();
        for (int station : new int[]{confirmed.earlier(),confirmed.later()}) {
            for (var column : tunnelShell(raw,station)) ownColumns.add(column.atY(0));
        }
        var neighborColumns=new java.util.ArrayList<BlockPos>();
        for (int neighbor : new int[]{confirmed.later()-1,confirmed.later()+1}) {
            neighborColumns.add(tunnelShell(raw,neighbor).stream().filter(p->!ownColumns.contains(p.atY(0)))
                    .findFirst().orElseThrow(()->new AssertionError("反例需要只属于邻站的断面列")));
        }
        for (boolean wetNeighbor : new boolean[]{false,true}) {
            var isolated=new java.util.HashMap<>(samples);
            for (var column : neighborColumns) {
                long neighborKey=AccurateHeightSample.key(column.getX(),column.getZ());
                if (wetNeighbor) isolated.put(neighborKey,new AccurateHeightSample(301,300,300));
                else isolated.remove(neighborKey);
            }
            var isolatedCore=PathMetricsOps.findStableLocalFold(raw,5,deep,isolated,heights);
            assertNotNull(isolatedCore);
            assertTrue(isolatedCore.deferred(),"三站中仅中站完整干燥，邻站缺采或湿列不能成立洞身核心");
            assertEquals(wetNeighbor?"wet_shell":"missing_shell_sample",isolatedCore.deferredReason());
        }
        long key=AccurateHeightSample.key(confirmed.column().getX(),confirmed.column().getZ());
        for (String reason : List.of("missing_shell_sample","wet_shell","shallow_shell")) {
            var changed=new java.util.HashMap<>(samples);
            var changedHeights=new java.util.HashMap<>(heights);
            switch (reason) {
                case "missing_shell_sample" -> changed.remove(key);
                case "wet_shell" -> changed.put(key,new AccurateHeightSample(301,300,300));
                case "shallow_shell" -> {
                    int y=confirmed.column().getY();
                    changed.put(key,new AccurateHeightSample(y,y,y));
                    changedHeights.put(key,y);
                }
            }
            var uncertain=PathMetricsOps.findStableLocalFold(raw,5,deep,changed,changedHeights);
            assertNotNull(uncertain);
            assertTrue(uncertain.deferred(),"同一几何的未确认洞壳只能增加候选代价，原因="+reason);
            assertEquals(reason,uncertain.deferredReason());
        }
        var surface=PathMetricsOps.findStableLocalFold(raw,5,new boolean[raw.size()],java.util.Map.of(),java.util.Map.of());
        assertNotNull(surface);
        assertFalse(surface.deferred(),"明确普通路面的实际铺面冲突不依赖洞身覆土采样");
    }

    private static List<BlockPos> tunnelShell(List<BlockPos> path,int station) {
        var placement=PathWidthRasterizer.rasterizeStation(path,5,station);
        return net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder.plannedSection(
                placement,station,path,path.stream().mapToInt(BlockPos::getY).toArray(),station).shell();
    }

    @Test void tunnelLayersNeedTheSameTenBlocksAsThePublishedConstructionSections() {
        var appearance = ConfigService.get().roadAppearance();
        int oldClear = appearance.tunnelClearHeight();
        try {
            appearance.setTunnelClearHeight(5);
            for (int separation : new int[]{8,9,10}) {
                var raw = List.of(new BlockPos(0,64,0),new BlockPos(30,64,0),new BlockPos(30,64,20),
                        new BlockPos(-10,64+separation,20),new BlockPos(-10,64+separation,0),
                        new BlockPos(10,64+separation,0),new BlockPos(15,64+separation,0));
                var deep = new boolean[raw.size()];
                java.util.Arrays.fill(deep,true);
                var clash = PathMetricsOps.findStableLocalFold(raw,5,deep);
                if (separation == 10) assertNull(clash,"完整洞顶与岩层均留足后允许同列分层");
                else assertNotNull(clash,"八或九格仍会占用正式洞顶与岩层，差值="+separation);
            }
        } finally {
            appearance.setTunnelClearHeight(oldClear);
        }
    }

    @Test void oneStationRasterizationMatchesTheWholeRoadAtBendsAndCrossings() {
        var raw = List.of(new BlockPos(0,64,0),new BlockPos(8,66,0),new BlockPos(12,68,4),
                new BlockPos(8,70,8),new BlockPos(4,72,4),new BlockPos(8,74,0),new BlockPos(16,76,0));
        var dense = PathPostProcessor.densifyStationGaps(raw,1);
        var repeated = new java.util.ArrayList<>(dense);
        repeated.add(4,repeated.get(3));
        repeated.add(4,repeated.get(3).above());
        for (var path : List.of(dense,repeated)) for (int width : new int[]{1,3,5,8}) {
            var whole = PathPostProcessor.rasterizeStations(path,width);
            for (int station = 0; station < path.size(); station++) {
                assertEquals(new java.util.HashSet<>(whole.get(station).positions()),
                        new java.util.HashSet<>(PathWidthRasterizer.rasterizeStation(path,width,station).positions()),
                        "单站必须复用正式落列归属，路宽="+width+" 站="+station);
            }
        }
        var ordinary = List.of(new BlockPos(0,64,0),new BlockPos(2,64,0),new BlockPos(4,65,2),
                new BlockPos(6,65,4),new BlockPos(12,66,10));
        var modes = new boolean[ordinary.size()];
        assertNull(PathMetricsOps.findStableLocalFold(ordinary,5,modes),"正常斜向坡道保持铺面连续");
        modes[2]=modes[3]=modes[4]=true;
        assertNull(PathMetricsOps.findStableLocalFold(ordinary,5,modes),"洞口由铺面过渡到洞身时仍可连续接坡");
    }

    private static boolean foldAfterStableTail(int[][] points, int x, int y, int z, int width, boolean tunnel) {
        var extended = new java.util.ArrayList<int[]>(java.util.Arrays.asList(points));
        int dx = Integer.signum(x-points[points.length-1][0]);
        int dz = Integer.signum(z-points[points.length-1][2]);
        for (int step=0;step<6;step++) extended.add(new int[]{x+step*dx,y,z+step*dz});
        return LocalRouteSearch.foldConflicts(nodePath(extended.toArray(int[][]::new)),x+6*dx,y,z+6*dz,width,tunnel);
    }

    private static AccurateGradeRepairPlanner.Node nodePath(int[][] points) {
        AccurateGradeRepairPlanner.Node last = null;
        double length = 0;
        for (var p : points) {
            if (last != null) length += Math.hypot(p[0] - last.x(), p[2] - last.z());
            last = new AccurateGradeRepairPlanner.Node(p[0],p[1],p[2],0,0,length,0,0,last);
        }
        return last;
    }

    @Test
    void shardedHairpinCannotLoseItsSectionDirection() {
        // 复现固定路线实测的 375..378 站，第二次经过的路面比第一次低两格。
        var path = List.of(new BlockPos(1670, 88, -2678), new BlockPos(1668, 87, -2676),
                new BlockPos(1670, 86, -2678), new BlockPos(1668, 85, -2676));
        assertFalse(AccurateGradeRepairPlanner.hasBuildableHeightDetour(path, 5));
        assertEquals("reversed-section", HeightDetourGeometry.conflict(path, 5).reason());
    }

    @Test
    void newDetourCannotBlockAnExistingRoadLegOutsideTheWindow() {
        var upper = new BlockPos(2, 66, 0);
        var start = new BlockPos(2, 64, 2);
        var end = new BlockPos(1, 64, -1);
        var path = List.of(upper, upper.east(), upper.east().south(2), start,
                new BlockPos(0, 64, 1), end, end.west());
        var lower = List.of(start, new BlockPos(2, 64, 0), end);
        assertTrue(AccurateGradeRepairPlanner.hasBuildableHeightDetour(lower, 5),
                "只看窗内找不到未改上层");
        assertNull(HeightDetourGeometry.splice(path, 3, 5, lower, 5),
                "上层楼板会占用下层净空");
        assertEquals(path, HeightDetourGeometry.splice(path, 3, 5, path.subList(3, 6), 5),
                "分开两条路腿后仍保有原入口与出口");
    }

    @Test
    void crossesAtTheSameGradeOrWithEnoughVerticalRoom() {
        var loop = List.of(new BlockPos(1, 64, 0), new BlockPos(0, 64, 0),
                new BlockPos(-1, 64, 0), new BlockPos(0, 64, 1));
        var atGrade = new java.util.ArrayList<>(loop);
        atGrade.add(new BlockPos(0, 64, 0));
        atGrade.add(new BlockPos(0, 64, -1));
        assertTrue(AccurateGradeRepairPlanner.hasBuildableHeightDetour(atGrade, 5));

        // 环路以一格台阶累积爬升，进入交叉时留六格给下方路面。
        var elevated = List.of(new BlockPos(-1, 64, 0), new BlockPos(0, 64, 0),
                new BlockPos(1, 65, 0), new BlockPos(2, 66, 0), new BlockPos(3, 67, 1),
                new BlockPos(2, 68, 2), new BlockPos(1, 69, 2), new BlockPos(0, 70, 1),
                new BlockPos(0, 70, 0), new BlockPos(0, 70, -1));
        assertTrue(AccurateGradeRepairPlanner.hasBuildableHeightDetour(elevated, 5));
    }
}
