package net.shiroha233.roadweaver.solverbridge;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseRegionBounds;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTile;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservationTest;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.pathlogic.structures.OwnedStructureBox;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.structures.StructureOwnerKey;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class InitialBandSolveReuseTest {
    private static final ResourceLocation DIMENSION = ResourceLocation.withDefaultNamespace("overworld");
    private static final BlockPos START = new BlockPos(32, 64, 64);
    private static final BlockPos END = new BlockPos(160, 64, 64);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void fullDraftCacheStillReturnsTheRouteWithoutCapturingDiscardedEvidence() {
        var terrain = region(tile(), 64);
        var memo = new InitialBandSolveReuse();
        var protection = snapshot(Set.of(), LongSet.of(1));
        var water = new InitialBandSolveReuse.DraftWater<>(() -> 1, Integer.class, saved -> saved == 1);
        for (int index = 0; index < 2048; index++) {
            var from = START.offset(0, 0, index);
            var to = END.offset(0, 0, index);
            var path = List.of(from, to);
            memo.inPass(false, terrain, terrain.solveTerrain(), "step8", () ->
                    InitialBandSolveReuse.wholeDraft(from, to, protection, 1, () -> path,
                            () -> () -> {}, water, () -> true));
        }
        var trace = new InitialBandSolveReuse.Trace();
        var extraFrom = START.offset(0, 0, 2048);
        var extraTo = END.offset(0, 0, 2048);
        var extra = List.of(extraFrom, extraTo);
        var discardedWater = new InitialBandSolveReuse.DraftWater<Integer>(
                () -> fail("容量已满时不应复制随即丢弃的水文证据"), Integer.class, saved -> true);
        assertEquals(extra, memo.inPass(false, terrain, terrain.solveTerrain(), "step8", trace, () ->
                InitialBandSolveReuse.wholeDraft(extraFrom, extraTo, protection, 1, () -> extra,
                        () -> fail("容量已满时不应复制随即丢弃的纵坡快照"), discardedWater, () -> true)));
        assertEquals(InitialBandSolveReuse.Decision.CAPACITY, trace.decision());
        assertEquals(new InitialBandSolveReuse.CacheStats(2048, 2048, 0, 1, 0), memo.cacheStats());
        assertEquals(List.of(START, END),
                memo.inPass(true, terrain, terrain.solveTerrain(), "step8", () ->
                        InitialBandSolveReuse.wholeDraft(START, END, protection, 1,
                                () -> fail("满额不应挤掉已经保存的首路"), () -> () -> {}, water, () -> true)));
    }

    @Test
    void fullBandCacheCountsRefusalsAndStillReturnsUncachedSolves() {
        var terrain = region(tile(), 64);
        var memo = new InitialBandSolveReuse();
        var structures = snapshot(Set.of(), LongSet.of(1));
        var trees = HugeTreeReservationTest.mask(0, 0, 256, 256, 0);
        var parameters = new InitialBandSolveReuse.Parameters(5, 5, 8, 64, 64, 1, 1, 1, 1, 1);
        for (int index = 0; index <= 2048; index++) {
            var from = START.offset(0, 0, index);
            var to = END.offset(0, 0, index);
            var path = List.of(from, to);
            var key = new InitialBandSolveReuse.Key(from, to,
                    net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.BuildingObstacleMode.HARD_BUILDINGS);
            var result = memo.inPass(false, terrain, terrain.solveTerrain(), () ->
                    InitialBandSolveReuse.current().solve(key, parameters, structures, trees,
                            () -> PathResult.raw(path)));
            assertEquals(path, result.rawPath(), "缓存拒绝不得改变正常求解的交付");
        }
        assertEquals(new InitialBandSolveReuse.CacheStats(2048, 0, 2048, 0, 1), memo.cacheStats());
        var first = new InitialBandSolveReuse.Key(START, END,
                net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.BuildingObstacleMode.HARD_BUILDINGS);
        var reused = memo.inPass(true, terrain, terrain.solveTerrain(), () ->
                InitialBandSolveReuse.current().solve(first, parameters, structures, trees,
                        () -> fail("满额之后仍应命中已有的平面解")));
        assertEquals(List.of(START, END), reused.rawPath());
        var extraFrom = START.offset(0, 0, 2048);
        var extraTo = END.offset(0, 0, 2048);
        var extraKey = new InitialBandSolveReuse.Key(extraFrom, extraTo, first.mode());
        var replayed = memo.inPass(true, terrain, terrain.solveTerrain(), () ->
                InitialBandSolveReuse.current().solve(extraKey, parameters, structures, trees,
                        () -> PathResult.raw(List.of(extraFrom, extraTo))));
        assertEquals(List.of(extraFrom, extraTo), replayed.rawPath());
        assertEquals(new InitialBandSolveReuse.CacheStats(2048, 0, 2048, 0, 2), memo.cacheStats(),
                "复核新解同样受容量限制，拒绝时仍交付当前路线");
    }

    @Test
    void aSplitRouteCanUseItsOriginalBatchButCannotMixDraftsOrSkipObstacleReview() {
        var terrain = region(tile(), 64);
        var identity = terrain.solveTerrain();
        var memo = new InitialBandSolveReuse();
        var protection = snapshot(Set.of(), LongSet.of(1));
        var water = new InitialBandSolveReuse.DraftWater<>(() -> 1, Integer.class, saved -> saved == 1);
        var first = new StructureConnection(START, END);
        var next = new StructureConnection(END, END.east(64));
        var both = List.of(first, next);
        for (var edge : both) {
            memo.inPass(false, terrain, identity, "step8", () -> InitialBandSolveReuse.wholeDraft(
                    edge.from(), edge.to(), protection, 1, () -> List.of(edge.from(), edge.to()),
                    () -> () -> {}, water, () -> true));
        }
        assertSame(identity, memo.capturedTerrain(List.of(first), "step8"));
        assertSame(identity, memo.capturedTerrain(both, "step8"));
        assertNull(memo.capturedTerrain(List.of(first), "step4"));
        assertNull(memo.capturedTerrain(List.of(new StructureConnection(END, START)), "step8"));
        var replay = new InitialBandSolveReuse.Trace();
        var detour = List.of(START, START.south(16), END);
        assertEquals(detour, memo.inPass(true, terrain, terrain.solveTerrain(), "step8", replay,
                () -> InitialBandSolveReuse.wholeDraft(START, END, protection, 2, () -> detour,
                        () -> () -> {}, water, () -> true)));
        assertEquals(InitialBandSolveReuse.Decision.SAVED, replay.decision());
        assertEquals(InitialBandSolveReuse.Decision.TREES_CHANGED, replay.replayMiss());
        assertNull(memo.capturedTerrain(both, "step8"), "后续批次刚重搜的路线不能混入首轮视图");
    }

    @Test
    void aCompletedVillageCandidateStillChecksItsAccurateHeightInTheNextBatch() {
        var terrain = region(tile(), 64);
        var memo = new InitialBandSolveReuse();
        var protection = snapshot(Set.of(), LongSet.of(1));
        var height = new java.util.concurrent.atomic.AtomicInteger(64);
        var searches = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Function<Boolean, List<BlockPos>> find = replay -> memo.inPass(
                replay, terrain, terrain.solveTerrain(), "step8", () ->
                        InitialBandSolveReuse.wholeDraft(START, END, protection, 1, () -> {
                            var entry = START.atY(height.get());
                            return InitialBandSolveReuse.landing(
                                    new InitialBandSolveReuse.Landing(entry, END, false, false), () -> {
                                        searches.incrementAndGet();
                                        return List.of(entry, END);
                                    }, () -> () -> {});
                        }, () -> () -> {}, new InitialBandSolveReuse.DraftWater<>(
                                () -> 1, Integer.class, saved -> saved == 1), () -> true));
        assertEquals(START, find.apply(false).getFirst());
        height.set(68);
        assertEquals(START.atY(68), find.apply(true).getFirst(),
                "未记录村口精采身份的整稿必须先重新确认入口");
        assertEquals(2, searches.get());
    }

    @Test
    void completedPlanarSolveSurvivesAHeightSearchTimeoutAcrossSeveralWaves() {
        var terrain = region(tile(), 64);
        var memo = new InitialBandSolveReuse();
        var protection = snapshot(Set.of(), LongSet.of(1));
        var searches = new java.util.concurrent.atomic.AtomicInteger();
        var restored = new java.util.concurrent.atomic.AtomicInteger();
        var landing = new InitialBandSolveReuse.Landing(START, END, false, false);
        var path = List.of(START, END);
        class Run {
            void find(boolean replay, int water, int entryHeight) {
                memo.inPass(replay, terrain, terrain.solveTerrain(), "step8", () ->
                        InitialBandSolveReuse.wholeDraft(START, END, protection, 1L, () -> {
                            var key = new InitialBandSolveReuse.Landing(START.atY(entryHeight), END, false, false);
                            var planar = InitialBandSolveReuse.planar(key, () -> {
                                searches.incrementAndGet();
                                return PathResult.raw(path);
                            }, () -> restored::incrementAndGet);
                            assertEquals(path, planar.rawPath());
                            InitialBandSolveReuse.skipDraftCapture();
                            return path;
                        }, () -> () -> {}, new InitialBandSolveReuse.DraftWater<>(
                                () -> water, Integer.class, saved -> saved == water), () -> true));
            }
        }
        var run = new Run();
        run.find(false, 1, landing.entry().getY());
        run.find(true, 1, 64);
        run.find(false, 1, 64);
        run.find(true, 1, 64);
        assertEquals(1, searches.get(), "三维求坡未完成时仍可复用已经完成的平面搜索");
        assertEquals(3, restored.get(), "再次采集和复核都要恢复缺片证据");
        run.find(true, 2, 64);
        run.find(true, 1, 65);
        assertEquals(3, searches.get(), "水文或入口标高变化必须重算");
    }

    @Test
    void planarResultsWithoutFrontierEvidenceAreNotReused() {
        var terrain = region(tile(), 64);
        var memo = new InitialBandSolveReuse();
        var protection = snapshot(Set.of(), LongSet.of(1));
        var searches = new java.util.concurrent.atomic.AtomicInteger();
        for (boolean replay : new boolean[] {false, true, true}) {
            memo.inPass(replay, terrain, terrain.solveTerrain(), "step8", () ->
                    InitialBandSolveReuse.wholeDraft(START, END, protection, 1L, () -> {
                        var result = InitialBandSolveReuse.planar(
                                new InitialBandSolveReuse.Landing(START, END, false, false),
                                () -> {
                                    searches.incrementAndGet();
                                    return PathResult.raw(List.of(START, END));
                                }, () -> null);
                        InitialBandSolveReuse.skipDraftCapture();
                        return result.rawPath();
                    }, () -> () -> {}, new InitialBandSolveReuse.DraftWater<>(
                            () -> 1, Integer.class, saved -> saved == 1), () -> true));
        }
        assertEquals(3, searches.get());
        assertEquals(0, memo.hits());
    }

    @Test
    void actualBandReusesOnlyUnchangedRoutes() {
        var firstTile = tile();
        var first = region(firstTile, 64);
        // 第二次视图是新对象，瓦片却仍是相同的进程内缓存内容。
        var second = region(firstTile, 64);
        var routes = new InitialBandSolveReuse();
        var structures = new AtomicReference<>(snapshot(Set.of(), LongSet.of(1)));
        var tree = new AtomicReference<BlockPos>();
        var solver = new BandPathfinder((level, a, b, c, d, radius) -> tree.get() == null
                ? HugeTreeReservationTest.mask(a, b, c, d, radius)
                : HugeTreeReservationTest.mask(a, b, c, d, radius, tree.get()), structures::get);
        var config = new PathfindingCostConfig();
        BlockPos farStart = START.offset(0, 0, 176), farEnd = END.offset(0, 0, 176);
        var open = run(routes, false, first, solver, START, END, config);
        var other = run(routes, false, first, solver, farStart, farEnd, config);
        assertTrue(open.success() && other.success());
        assertEquals(START, open.rawPath().getFirst());
        assertEquals(END, open.rawPath().getLast());

        // 第二遍只是补齐原路线的结构扫描覆盖，不应该把已经求好的路线作废。
        structures.set(snapshot(Set.of(), LongSet.of(1, 2)));
        tree.set(new BlockPos(96, 64, 64));
        var reused = run(routes, true, second, solver, farStart, farEnd, config);
        var detour = run(routes, true, second, solver, START, END, config);
        assertEquals(other.rawPath(), reused.rawPath());
        assertTrue(detour.success());
        assertNotEquals(open.rawPath(), detour.rawPath(), "新增巨树必须改变实际走线");
        assertEquals(1, routes.hits());
        assertEquals(1, routes.misses());
    }

    @Test
    void draftIgnoresDistantPiecesButTracksRejectedApproachAndGroupChanges() {
        var terrain = region(tile(), 64);
        var memo = new InitialBandSolveReuse();
        var owner = new StructureOwnerKey(42L, "test:group");
        var far = new OwnedStructureBox(owner, new BoundingBox(800, 60, 90, 810, 78, 100), null);
        var across = new OwnedStructureBox(owner, new BoundingBox(-500, 60, 90, -490, 78, 100), null);
        var shoulder = new OwnedStructureBox(owner, new BoundingBox(80, 60, 99, 81, 70, 100), null);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var line = List.of(START, END);
        class Run {
            void use(Set<OwnedStructureBox> pieces) {
                var plan = snapshot(pieces, LongSet.of(1));
                memo.inPass(calls.get() > 0, terrain, terrain.solveTerrain(), "rough", () ->
                        InitialBandSolveReuse.wholeDraft(START, END, plan, 1L, () -> {
                            calls.incrementAndGet();
                            // 两个端点之外，未入选的村口也影响比较结果。第一次这里是空桶。
                            StructureAvoidanceService.shouldAvoidPlanning(START, 3);
                            StructureAvoidanceService.shouldAvoidPlanning(END, 3);
                            StructureAvoidanceService.shouldAvoidPlanning(new BlockPos(80, 64, 96), 3);
                            return line;
                        }, () -> () -> {}, new InitialBandSolveReuse.DraftWater<>(() -> 1, Integer.class, w -> true),
                                () -> true));
            }
        }
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            var run = new Run();
            run.use(Set.of());
            run.use(Set.of(far));
            assertEquals(1, calls.get());
            run.use(Set.of(far, across));
            assertEquals(2, calls.get(), "建筑片分列两侧，整组包围盒横穿窗口");
            run.use(Set.of());
            assertEquals(3, calls.get(), "删掉横穿窗口的群盒也会改动绕行");
            run.use(Set.of(shoulder));
            assertEquals(4, calls.get(), "落选村口的路肩新增建筑时重新比较");
        }
    }

    @Test
    void changedPlanningProtectionGridOrTerrainNeverUsesOldSolve() {
        var firstTile = tile();
        var first = region(firstTile, 64);
        var memo = new InitialBandSolveReuse();
        var structures = new AtomicReference<>(snapshot(Set.of(), LongSet.of(1)));
        var solver = new BandPathfinder((level, a, b, c, d, radius) ->
                HugeTreeReservationTest.mask(a, b, c, d, radius), structures::get);
        var config = new PathfindingCostConfig();
        assertTrue(run(memo, false, first, solver, START, END, config).success());
        assertTrue(run(memo, true, first, solver, START, END, config).success());
        // 扫描范围相同。远端新增建筑不会改变本窗口的路径，走廊内新增建筑必须重搜。
        structures.set(snapshot(Set.of(new OwnedStructureBox(null,
                new BoundingBox(8_000, 60, 60, 8_010, 70, 68), null)), LongSet.of(1)));
        assertTrue(run(memo, true, first, solver, START, END, config).success());
        assertEquals(2, memo.hits());
        structures.set(snapshot(Set.of(new OwnedStructureBox(null,
                new BoundingBox(80, 60, 60, 112, 70, 68), null)), LongSet.of(1)));
        assertTrue(run(memo, true, first, solver, START, END, config).success());
        structures.set(snapshot(Set.of(), LongSet.of(1)));
        assertTrue(run(memo, true, first, solver, START, END, config.withPathGridStep(2)).success());
        assertTrue(run(memo, true, region(tile(), 64), solver, START, END, config).success());
        assertTrue(run(memo, true, region(firstTile, 80), solver, START, END, config).success());
        assertEquals(2, memo.hits());
        assertEquals(4, memo.misses());
    }

    @Test
    void aRecomputedBandSolveIsReusableOnTheNextMatchingReplay() {
        for (int change = 0; change < 4; change++) {
            var firstTile = tile();
            var terrain = region(firstTile, 64);
            var memo = new InitialBandSolveReuse();
            var structures = new AtomicReference<>(snapshot(Set.of(), LongSet.of(1)));
            var tree = new AtomicReference<BlockPos>();
            var solver = new BandPathfinder((level, a, b, c, d, radius) -> tree.get() == null
                    ? HugeTreeReservationTest.mask(a, b, c, d, radius)
                    : HugeTreeReservationTest.mask(a, b, c, d, radius, tree.get()), structures::get);
            var config = new PathfindingCostConfig();
            assertTrue(run(memo, false, terrain, solver, START, END, config).success());
            switch (change) {
                case 0 -> terrain = region(tile(), 64);
                case 1 -> structures.set(snapshot(Set.of(new OwnedStructureBox(null,
                        new BoundingBox(80, 60, 60, 112, 70, 68), null)), LongSet.of(1)));
                case 2 -> config.setFinslerGradeWeight(config.finslerGradeWeight() + 1);
                case 3 -> tree.set(new BlockPos(96, 64, 64));
                default -> throw new AssertionError(change);
            }
            var recomputed = run(memo, true, terrain, solver, START, END, config);
            assertTrue(recomputed.success());
            var fresh = solver.findPath(START, END, 1, null, null, terrain, config);
            assertEquals(fresh.rawPath(), recomputed.rawPath(), "变化后的复核必须与独立求解一致");
            var reused = run(memo, true, terrain, solver, START, END, config);
            assertEquals(recomputed.rawPath(), reused.rawPath(),
                    "新地形、保护、成本或巨树身份的成功解应交给下一波复用，种类 " + change);
            assertEquals(1, memo.hits());
            assertEquals(1, memo.misses());
        }
    }

    @Test
    void replayCanPopulateAnEmptyBandCacheButFailuresAndInterruptionsCannot() {
        var terrain = region(tile(), 64);
        var memo = new InitialBandSolveReuse();
        var structures = snapshot(Set.of(), LongSet.of(1));
        var trees = HugeTreeReservationTest.mask(0, 0, 256, 256, 0);
        var parameters = new InitialBandSolveReuse.Parameters(5, 5, 8, 64, 64, 1, 1, 1, 1, 1);
        var key = new InitialBandSolveReuse.Key(START, END,
                net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService.BuildingObstacleMode.HARD_BUILDINGS);
        var searches = new java.util.concurrent.atomic.AtomicInteger();
        var failure = memo.inPass(true, terrain, terrain.solveTerrain(), () ->
                InitialBandSolveReuse.current().solve(key, parameters, structures, trees, () -> {
                    searches.incrementAndGet();
                    return PathResult.failure();
                }));
        assertFalse(failure.success());
        assertEquals(0, memo.cacheStats().solves());
        try {
            memo.inPass(true, terrain, terrain.solveTerrain(), () ->
                    InitialBandSolveReuse.current().solve(key, parameters, structures, trees, () -> {
                        searches.incrementAndGet();
                        Thread.currentThread().interrupt();
                        return PathResult.raw(List.of(START, END));
                    }));
            assertEquals(0, memo.cacheStats().solves());
        } finally {
            Thread.interrupted();
        }
        var completed = memo.inPass(true, terrain, terrain.solveTerrain(), () ->
                InitialBandSolveReuse.current().solve(key, parameters, structures, trees, () -> {
                    searches.incrementAndGet();
                    return PathResult.raw(List.of(START, END));
                }));
        var reused = memo.inPass(true, terrain, terrain.solveTerrain(), () ->
                InitialBandSolveReuse.current().solve(key, parameters, structures, trees,
                        () -> fail("成功复核后下一波应直接恢复平面解")));
        assertEquals(completed.rawPath(), reused.rawPath());
        assertEquals(3, searches.get());
        assertEquals(1, memo.cacheStats().solves());
        assertEquals(1, memo.hits());
        assertEquals(3, memo.misses());
    }

    @Test
    void recaptureChecksEveryInputAndWithdrawsThePreviousDraftBeforeFailedSearch() {
        var terrain = region(tile(), 64);
        var protection = snapshot(Set.of(), LongSet.of(1));
        var blocked = snapshot(Set.of(new OwnedStructureBox(null,
                new BoundingBox(80, 60, 60, 112, 70, 68), null)), LongSet.of(1));
        var path = List.of(START, END);
        var edge = new StructureConnection(START, END);
        class Run {
            final InitialBandSolveReuse memo = new InitialBandSolveReuse();
            int searches, restored;
            int water = 1;
            long trees = 1;
            String config = "step8";
            PlanningSnapshot structures = protection;
            CoarseTerrainRegion current = terrain;
            InitialBandSolveReuse.Trace trace;

            List<BlockPos> find(boolean replay, boolean success) {
                trace = new InitialBandSolveReuse.Trace();
                var view = current.solveTerrain();
                var result = memo.inPass(replay, current, view, config, trace, () ->
                        InitialBandSolveReuse.wholeDraft(START, END, structures, trees, () -> {
                            searches++;
                            return success ? path : null;
                        }, () -> () -> restored++, new InitialBandSolveReuse.DraftWater<>(
                                () -> water, Integer.class, saved -> saved == water), () -> true));
                if (!replay && result != null) {
                    assertTrue(trace.completeDraft());
                    assertSame(view, memo.capturedTerrain(List.of(edge), config));
                }
                return result;
            }
        }
        for (int change = 0; change < 6; change++) {
            var run = new Run();
            assertEquals(path, run.find(false, true));
            assertEquals(path, run.find(true, true));
            assertEquals(path, run.find(false, true));
            assertEquals(InitialBandSolveReuse.Decision.REUSED, run.trace.decision());
            assertEquals(path, run.find(true, true));
            assertEquals(1, run.searches);
            assertEquals(3, run.restored);
            switch (change) {
                case 0 -> run.water++;
                case 1 -> run.structures = blocked;
                case 2 -> run.current = region(tile(), 64);
                case 3 -> run.trees++;
                case 4 -> run.config = "step4";
                case 5 -> run.structures = PlanningSnapshot.EMPTY;
                default -> throw new AssertionError(change);
            }
            assertNull(run.find(false, false), "输入变化后应实际重搜 " + change);
            assertEquals(2, run.searches);
            run.water = 1;
            run.structures = protection;
            run.current = terrain;
            run.trees = 1;
            run.config = "step8";
            assertNull(run.find(true, false), "恢复旧输入也不能取回已撤回的路径");
            assertEquals(InitialBandSolveReuse.Decision.NO_DRAFT, run.trace.decision());
            assertEquals(3, run.searches);
        }
    }

    @Test
    void wholeDraftRestoresProfileButNeverReusesChangedWaterOrProtection() {
        var terrain = region(tile(), 64);
        var memo = new InitialBandSolveReuse();
        var plan = snapshot(Set.of(), LongSet.of(1));
        var protectedPlan = snapshot(Set.of(new OwnedStructureBox(null,
                new BoundingBox(80, 60, 60, 112, 70, 68), null)), LongSet.of(1));
        var searches = new java.util.concurrent.atomic.AtomicInteger();
        var profile = new java.util.concurrent.atomic.AtomicInteger();
        var captures = new java.util.concurrent.atomic.AtomicInteger();
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        List<BlockPos> route = List.of(START, START.offset(32, 3, 0), END);
        // 同样的路线要跳过整个 search，并逐项验证水文、保护范围和配置变更都使复用失效。
        class Run {
            List<BlockPos> find(boolean replay, PlanningSnapshot snapshot, int water, long trees, String config) {
                return memo.inPass(replay, terrain, terrain.solveTerrain(), config, () ->
                        InitialBandSolveReuse.wholeDraft(START, END, snapshot, trees, () -> {
                            profile.set(searches.incrementAndGet());
                            return route;
                        }, () -> {
                            int saved = profile.get();
                            return () -> profile.set(saved);
                        }, new InitialBandSolveReuse.DraftWater<>(() -> {
                            captures.incrementAndGet();
                            return water;
                        }, Integer.class, saved -> {
                            checks.incrementAndGet();
                            return saved == water;
                        }), () -> true));
            }
        }
        var run = new Run();
        assertEquals(route, run.find(false, plan, 4, 9, "step8"));
        profile.set(0);
        assertEquals(route, run.find(true, plan, 4, 9, "step8"));
        assertEquals(1, profile.get());
        assertEquals(1, searches.get());
        run.find(true, plan, 5, 9, "step8");
        run.find(true, protectedPlan, 4, 9, "step8");
        run.find(true, plan, 4, 10, "step8");
        run.find(true, plan, 4, 9, "step4");
        assertEquals(5, searches.get());
        assertEquals(1, memo.draftHits());
        assertEquals(5, captures.get(), "每轮变化输入重算成功后采集对应的新水文证据");
        assertEquals(2, checks.get(), "只有首轮输入相符和单独改变水文的复核需要查询水文");
    }

    private static PathResult run(InitialBandSolveReuse memo, boolean replay, CoarseTerrainRegion terrain,
                                  BandPathfinder solver, BlockPos start, BlockPos end, PathfindingCostConfig config) {
        return memo.inPass(replay, terrain, terrain.solveTerrain(),
                () -> solver.findPath(start, end, 1, null, null, terrain, config));
    }

    private static PlanningSnapshot snapshot(Set<OwnedStructureBox> boxes, LongSet covered) {
        return new PlanningSnapshot(boxes, Map.of(), Set.of(), Set.of(), Set.of(), covered, 3);
    }

    private static CoarseTerrainTile tile() {
        var key = CoarseTerrainTileKey.forBlock(DIMENSION, 0, 0, 8, 32);
        int n = key.sampleWidth() * key.sampleHeight();
        short[] heights = new short[n];
        Arrays.fill(heights, (short) 64);
        return new CoarseTerrainTile(key, 63, key.sampleWidth(), key.sampleHeight(),
                heights, heights.clone(), new byte[n]);
    }

    private static CoarseTerrainRegion region(CoarseTerrainTile tile, int left) {
        // 保留两条路径在直廊内可解；变化后的边界仍覆盖两端。
        return new CoarseTerrainRegion(CoarseRegionBounds.aligned(DIMENSION, left - 64, 0, 248, 248, 8),
                63, Map.of(tile.key(), tile));
    }
}
