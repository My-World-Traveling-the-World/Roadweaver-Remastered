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
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class HeightDetourGeometryTest {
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

    @Test void localTunnelCandidateAlreadyHasEnoughStationsForTheOrdinaryGrade() throws ReflectiveOperationException {
        for (int step : new int[]{2, 4}) {
            var path = List.of(new BlockPos(0, 68, 0), new BlockPos(0, 70, 10), new BlockPos(8, 72, 0));
            var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 80),
                    new PathfindingCostConfig(), 12, (from, to) -> false, step, true, 0, null, 64,
                    null, false, 3, 1, candidate -> true);
            assertNotNull(route, "已留绕行空间的普通洞内接坡应有实际候选，step=" + step);
            var dense = net.shiroha233.roadweaver.postprocess.PathPostProcessor.densifyStationGaps(route, 1);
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
            var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 84),
                    new PathfindingCostConfig(), 12, (from, to) -> from.getZ() != 0 || to.getZ() != 0,
                    step, true, 0, null, 64,
                    null, false, 3, 1, candidate -> AccurateGradeRepairPlanner.routeLength(candidate) <= 16.001D);
            assertNotNull(route, "水平16格升8格已有半格铺面能力，粗网格不应要求额外折返，step=" + step);
            assertEquals(path.getFirst(), route.getFirst());
            assertEquals(path.getLast(), route.getLast());
            var dense = net.shiroha233.roadweaver.postprocess.PathPostProcessor.densifyStationGaps(route, 1);
            assertEquals(17, dense.size());
            for (int i = 1; i < dense.size(); i++) {
                assertEquals(1, dense.get(i).getX() - dense.get(i - 1).getX());
                assertTrue(Math.abs(dense.get(i).getY() - dense.get(i - 1).getY()) <= 1);
                if (i >= 2) assertTrue(Math.abs(dense.get(i).getY() - dense.get(i - 2).getY()) <= 1,
                        "实际两格距离的普通接坡不能连升两格 " + dense);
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
                        : x == origin + 6 ? penultimateHeight : 68 + Math.clamp(x - origin, 0, 6)),
                new PathfindingCostConfig(), 4, (from, to) -> from.getZ() != 0 || to.getZ() != 0
                        || to.getX() <= from.getX() || to.getX() == origin + 6 && to.getY() != penultimateHeight,
                2, tunnel, 0, null, 60, null, false, false, 5);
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
        var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 100),
                new PathfindingCostConfig(), 6, (from, to) -> false, 2, true, 0, null, 60, null, false, 5,
                candidate -> { seen.add(List.copyOf(candidate)); return seen.size() == 2; });
        assertNotNull(route, "首条完整剖面未通过时，应继续原队列比较下一条候选");
        assertEquals(2, seen.size());
        assertNotEquals(seen.getFirst(), seen.getLast(), "不得重复交付同一条完整路线");
        assertEquals(seen.getLast(), route);
        assertEquals(path.getFirst(), route.getFirst());
        assertEquals(path.getLast(), route.getLast());
        assertTrue(SearchBudgetPolicy.consumeLocalSearchDiag().contains("stop=found"));
    }

    @Test void rejectedLocalProfileCandidatesHaveTheirOwnStopReason() throws ReflectiveOperationException {
        Boolean previousExhausted = AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get();
        try {
            var path = List.of(new BlockPos(0, 68, 0), new BlockPos(16, 68, 0));
            var seen = new java.util.ArrayList<List<BlockPos>>();
            var route = LocalRouteSearch.findLocalRoute(path, sampledTunnelTerrain((x, z) -> 100),
                    new PathfindingCostConfig(), 6, (from, to) -> false, 2, true, 0, null, 60, null, false, 5,
                    candidate -> { seen.add(List.copyOf(candidate)); return false; });
            String diagnostic = SearchBudgetPolicy.consumeLocalSearchDiag();
            assertNull(route);
            assertEquals(3, seen.size(), diagnostic);
            assertEquals(3, new java.util.HashSet<>(seen).size());
            assertTrue(diagnostic.contains("stop=candidate_limit"), diagnostic);
            assertEquals(Boolean.TRUE, AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get(),
                    "候选验收用尽额度仍未证明整个陆地搜索无解，不能因此放开水域");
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
            var route = LocalRouteSearch.searchLocalRoute(path, sampledTunnelTerrain((x, z) -> 100),
                    new PathfindingCostConfig(), 8, (from, to) -> false, 2, true, 0, null, 60, null, false, false, 5);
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
            var route = LocalRouteSearch.searchLocalRoute(path, sampledTunnelTerrain(), new PathfindingCostConfig(), 4,
                    (from, to) -> to.getX() == 8 && to.getZ() == 0,
                    2, true, 0, null, 60, null, false, false, 0);
            assertNull(route);
            String diagnostic = SearchBudgetPolicy.consumeLocalSearchDiag();
            assertTrue(diagnostic.contains("expanded=20000 limit=20000"), diagnostic);
            assertEquals(Boolean.TRUE, AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get(),
                    "还留有搜索状态时耗尽额度不能被当作确实无路，进而错误放开陆路闸门");
            assertTrue(diagnostic.contains("stop=state_limit"), diagnostic);

            LocalRouteSearch.searchLocalRoute(path, sampledTunnelTerrain(), new PathfindingCostConfig(), 4,
                    (from, to) -> true, 2, true, 0, null, 60, null, false, false, 0);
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
        return LocalRouteSearch.searchLocalRoute(path, sampledTunnelTerrain(), new PathfindingCostConfig(), 4,
                (from, to) -> from.getZ() != 0 || to.getZ() != 0 || to.getX() <= from.getX()
                        || to.getX() != 8 && to.getY() != 68,
                2, true, 0, null, 60, null, false, false, 5);
    }

    private static AccurateHeightSampler sampledTunnelTerrain() throws ReflectiveOperationException {
        return sampledTunnelTerrain((x, z) -> x == 8 ? 64 : 100);
    }

    private static AccurateHeightSampler sampledTunnelTerrain(java.util.function.ToIntBiFunction<Integer, Integer> height)
            throws ReflectiveOperationException {
        var backend = new AccurateHeightBackend() {
            @Override public java.util.Map<Long, AccurateHeightChunk> sampleChunks(java.util.Collection<Long> keys) {
                throw new AssertionError("该局部窗口应按请求列采样");
            }
            @Override public java.util.Map<Long, AccurateHeightSample> samplePositions(java.util.Collection<BlockPos> positions) {
                var result = new java.util.HashMap<Long, AccurateHeightSample>();
                for (var pos : positions) {
                    int terrainY = height.applyAsInt(pos.getX(), pos.getZ());
                    result.put(AccurateHeightSample.key(pos.getX(), pos.getZ()),
                            new AccurateHeightSample(terrainY, terrainY, terrainY));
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
        assertTrue(LocalRouteSearch.foldConflicts(tight, 4,67,2,5,false), "整幅路尚未留足折返间距，不能只检查中心是否重合");
        var ordinary = nodePath(new int[][]{{0,64,0},{2,64,0},{4,65,2}});
        assertFalse(LocalRouteSearch.foldConflicts(ordinary, 6,65,4,5,false), "同一接坡的正常共列继续放行");
        var wide = nodePath(new int[][]{{0,64,0},{8,64,0},{8,65,10},{6,66,10}});
        assertFalse(LocalRouteSearch.foldConflicts(wide, 4,67,10,5,false), "有完整横向空间的折返不应被禁止");
        var upper = nodePath(new int[][]{{0,64,0},{20,64,0},{20,82,10},{4,84,2}});
        assertFalse(LocalRouteSearch.foldConflicts(upper, 2,84,2,5,true), "洞身之间已有足够净空时允许立体经过");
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
