package net.shiroha233.roadweaver.planning.terrain;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.compat.StreamsSamplingFixture;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.PathResult;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseRegionBounds;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainRegion;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTile;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.solverbridge.InitialBandSolveReuse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

import static net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort.InitialSolvePass.*;
import static org.junit.jupiter.api.Assertions.*;

final class InitialBandHandoffTest {
    private static final ResourceLocation DIMENSION = ResourceLocation.withDefaultNamespace("overworld");
    private static final BlockPos START = new BlockPos(8, 64, 0);
    private static final BlockPos END = new BlockPos(24, 96, 0);
    private static final StructureConnection EDGE = new StructureConnection(START, END);
    private static final PlanningSnapshot PROTECTION = new PlanningSnapshot(
            Set.of(), Map.of(), Set.of(), Set.of(), Set.of(), LongSet.of(1), 3);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void retainsSolvesAcrossEveryReplayUntilTheLevelStartupEnds() {
        var session = new TerrainSamplingSession(TerrainSamplingMode.COARSE_CORRIDOR);
        assertNull(session.initialBand(REPLAY), "断点续跑、尚未求过解时不能复用");
        var captured = session.initialBand(CAPTURE);
        assertNotNull(captured);
        assertSame(captured, session.initialBand(CAPTURE), "开局可能自适应扩窗多轮");
        assertNull(session.initialBand(NONE), "游玩期不能读开局未交付的解");
        assertNull(new TerrainSamplingSession(TerrainSamplingMode.COARSE_CORRIDOR).initialBand(REPLAY));
        assertSame(captured, session.initialBand(REPLAY));
        assertSame(captured, session.initialBand(REPLAY), "后续波次仍须核对并复用同轮输入");
        assertSame(captured, session.initialBand(CAPTURE));
        session.clearInitialBand();
        assertNull(session.initialBand(REPLAY), "中止和空任务需要丢弃本轮结果");
        assertNotSame(captured, session.initialBand(CAPTURE));
    }

    @Test
    void skippingAWholeBatchRequiresThisPassAndVerifiedWaterAndProtection() {
        var session = new TerrainSamplingSession(TerrainSamplingMode.COARSE_CORRIDOR);
        var tile = tile(0);
        var region = new CoarseTerrainRegion(CoarseRegionBounds.aligned(DIMENSION, -64, -64, 96, 96, 4),
                63, Map.of(tile.key(), tile));
        var terrain = region.solveTerrain();
        var water = StreamsSamplingFixture.open((x, z) -> StreamsSamplingFixture.NO_RIVER,
                (x, z) -> StreamsSamplingFixture.NO_LAKE);
        water.sample(8, 0);
        var memo = session.initialBand(CAPTURE);
        assertTrue(session.needsReview(EDGE, PROTECTION, 9L, water, terrain));
        memo.inPass(false, region, terrain, "step4", () -> InitialBandSolveReuse.wholeDraft(
                START, END, PROTECTION, 9L, () -> List.of(START, END), () -> () -> {},
                new InitialBandSolveReuse.DraftWater<>(water::planningEvidence,
                        StreamsReflowingCompat.SamplingSession.PlanningEvidence.class, saved -> saved.matches(water)),
                () -> true));
        assertFalse(session.needsReview(EDGE, PROTECTION, 9L, water, terrain));
        var changed = StreamsSamplingFixture.open((x, z) -> new dev.streamsreflowing.api.RiverPlanApi.Column(
                true, true, 67, 60, 3, 2), (x, z) -> StreamsSamplingFixture.NO_LAKE);
        assertTrue(session.needsReview(EDGE, PROTECTION, 9L, changed, terrain));
        assertTrue(session.needsReview(EDGE, PROTECTION, 9L, StreamsSamplingFixture.failedSession(), terrain));
        assertTrue(session.needsReview(EDGE, PROTECTION, 9L, water, region.solveTerrain()));
        assertTrue(session.needsReview(EDGE, PlanningSnapshot.EMPTY, 9L, water, terrain));
        assertTrue(session.needsReview(EDGE, PROTECTION, 10L, water, terrain));
        session.requireReview(EDGE);
        assertTrue(session.needsReview(EDGE, PROTECTION, 9L, water, terrain));
        session.clearInitialBand();
        assertTrue(session.needsReview(EDGE, PROTECTION, 9L, water, terrain));
    }

    @Test
    void aMissingEndpointOnRecaptureWithdrawsTheDraftBeforeLandingSelection() {
        var tile = tile(0);
        var bounds = CoarseRegionBounds.aligned(DIMENSION, -64, -64, 96, 96, 4);
        var terrain = new CoarseTerrainRegion(bounds, 63, Map.of(tile.key(), tile));
        var north = tile(-1);
        var partial = new CoarseTerrainRegion(bounds, 63, Map.of(north.key(), north));
        var memo = new InitialBandSolveReuse();
        assertNotNull(pass(memo, false, terrain, () -> List.of(START, END)));
        assertNotNull(memo.capturedTerrain(List.of(EDGE), "step4"));
        var trace = new InitialBandSolveReuse.Trace();
        var grid = new PathfindingCostConfig().withPathGridStep(4);
        var missing = partial.new MissingTiles(6);
        var failed = RawPathSearch.measure(() -> memo.inPass(false, partial, partial.solveTerrain(), "step4", trace,
                () -> RawPathSearch.find(null, EDGE, grid, null, partial)), missing);
        assertNull(failed.path());
        assertEquals(InitialBandSolveReuse.Decision.NO_ENDPOINT, trace.decision());
        assertEquals(1, missing.size());
        assertNull(pass(memo, true, terrain, () -> null));
    }

    @Test
    void replayTransfersTheSameFirstSixMissingTilesAsARerunOnAnotherWorker() {
        var tile = tile(0);
        var bounds = CoarseRegionBounds.aligned(DIMENSION, -64, -64, 96, 96, 4);
        var region = new CoarseTerrainRegion(bounds, 63, Map.of(tile.key(), tile));
        var replayView = new CoarseTerrainRegion(bounds, 63, Map.of(tile.key(), tile));
        var grid = new PathfindingCostConfig().withPathGridStep(4).forCoarseDetourDisk();
        var memo = new InitialBandSolveReuse();
        var first = region.new MissingTiles(6);
        var second = replayView.new MissingTiles(6);
        var control = replayView.new MissingTiles(6);
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures()) {
            Supplier<List<BlockPos>> solve = () -> {
                var climb = CoarseHeightAwarePlanner.findCoarseClimb(
                        null, START, END, replayView, grid, 5000, 24, path -> true);
                assertNull(climb.path());
                assertTrue(climb.missingEdges() > 6);
                RouteProfileTendency.set(EDGE, RouteProfileTendency.Tendency.TUNNEL_FIRST);
                // 无解后保留首稿供扩廊。高差缺口超过 12 时，定向补片是粗规划最后的改线机会。
                return RawPathSearch.publishDraft(new RawPathSearch.Draft(List.of(START, START.offset(8, 0, 0), END), 24));
            };
            var initial = RouteProfileTendency.evaluate(EDGE, () -> RawPathSearch.measure(
                    () -> pass(memo, false, region, solve), first));
            region.dispose();
            var hit = CompletableFuture.supplyAsync(() -> RouteProfileTendency.evaluate(EDGE,
                    RouteProfileTendency.Tendency.BRIDGE_FIRST, () -> RawPathSearch.measure(
                            () -> pass(memo, true, replayView, () -> fail("相同输入应跳过整条接坡搜索")), second))).join();
            var fresh = RouteProfileTendency.evaluate(EDGE, () -> RawPathSearch.measure(solve, control::note));
            assertEquals(fresh, initial);
            assertEquals(fresh, hit);
            assertEquals(24, hit.result().deficit());
            assertTrue(hit.result().needsWiderSearch());
            assertEquals(6, control.size());
            assertEquals(control.keys(), first.keys());
            assertEquals(control.keys(), second.keys());
            var north = tile(-1);
            assertTrue(second.keys().contains(north.key()));
            var extended = new CoarseTerrainRegion(bounds, 63, Map.of(tile.key(), tile, north.key(), north));
            var remaining = extended.new MissingTiles(6);
            var rebuilt = RawPathSearch.measure(() -> pass(memo, true, extended, () ->
                    CoarseHeightAwarePlanner.findCoarseClimb(null, START, END, extended, grid, 5000, 24,
                            path -> true).path()), remaining);
            assertNotNull(rebuilt.path());
            assertEquals(START, rebuilt.path().getFirst());
            assertEquals(END, rebuilt.path().getLast());
            assertTrue(rebuilt.path().stream().anyMatch(p -> p.getZ() < 0));
            assertEquals(1, second.resolvedIn(extended));
            assertFalse(remaining.keys().contains(north.key()));
            assertEquals(1, memo.draftHits());
            assertNull(RawPathSearch.missingTerrainProbe());
        }
    }

    @Test
    void onlyOptionalExpansionMayStopBetweenPreviewsAndKeepItsImprovedDraft() throws Exception {
        var constructor = ConnectionRecoveryBudget.Ledger.class
                .getDeclaredConstructor(long.class, java.util.function.LongSupplier.class);
        constructor.setAccessible(true);
        var clock = new java.util.concurrent.atomic.AtomicLong(100);
        var ledger = constructor.newInstance(10L, (java.util.function.LongSupplier) clock::get);
        var first = tile(0);
        var north = tile(-1);
        var terrain = new CoarseTerrainRegion(CoarseRegionBounds.aligned(DIMENSION, -64, -64, 96, 96, 4), 63,
                Map.of(first.key(), first, north.key(), north));
        var village = new BoundingBox(5, 50, -3, 11, 100, 3);
        var settings = ConfigService.get().snapshot();
        settings.planning().setCoarseHeightAwareEnabled(false);
        var memo = new InitialBandSolveReuse();
        var selected = new ArrayList<BlockPos>();
        var checkpoint = new CoarseCorridorPlanningAdapter.DraftCheckpoint();
        Supplier<List<BlockPos>> compare = () -> new VillageLandingSearch(null, EDGE,
                settings.pathfindingCost().withPathGridStep(4), null, terrain, 4, (a, b, width, level, cache, field, config) -> {
                    selected.add(a);
                    clock.addAndGet(15);
                    return PathResult.raw(List.of(a, new BlockPos(16, 64, a.getZ()), new BlockPos(20, 64, 0), b));
                }, StreamsReflowingCompat.openSession(null)).find(START, END, village, null,
                point -> CoarseSurfacePreferenceTest.dry(64), checkpoint, false);
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures(); var scope = ConfigService.useRouteSettings(settings);
             var budget = ledger.openCoarse(EDGE)) {
            ConnectionRecoveryBudget.deadlineNanos();
            var initial = RawPathSearch.measure(() -> memo.inPass(false, terrain, terrain.solveTerrain(), "step4",
                    checkpoint.trace, () -> InitialBandSolveReuse.wholeDraft(START, END, PROTECTION, 1, compare,
                    () -> RawPathSearch.captureDraftProfile(EDGE), new InitialBandSolveReuse.DraftChecks(
                            new InitialBandSolveReuse.DraftWater<>(() -> 1, Integer.class, saved -> true),
                            new InitialBandSolveReuse.VillageInputs() {
                                public Map<BlockPos, InitialBandSolveReuse.VillageColumn> capture() { return Map.of(); }
                                public boolean unchanged(Map<BlockPos, InitialBandSolveReuse.VillageColumn> saved) { return true; }
                            }, () -> true))), terrain.new MissingTiles(6));
            assertTrue(selected.size() >= 4, "首轮即使没有恢复额度仍须遍历各村界方向");
            assertTrue(checkpoint.trace.comparedClearLandings());
            assertTrue(initial.deficit() > 0);
            checkpoint.beginExpansion(initial, 1);
            assertFalse(checkpoint.expansionExpired(), "缺片补搜不能按可选扩廊截断");
            checkpoint.beginExpansion(new RawPathSearch.Draft(null, 0), 0);
            assertFalse(checkpoint.expansionExpired(), "没有粗稿时必须保留重搜");
            checkpoint.beginExpansion(new RawPathSearch.Draft(initial.path(), Double.POSITIVE_INFINITY), 0);
            assertFalse(checkpoint.expansionExpired(), "未知高程仍须重搜");
            var base = new PlannedRoute(List.of(START, START.south(16), END),
                    java.util.Collections.nCopies(3, PlannedRoute.Mode.ROAD))
                    .withAlternatives(List.of((PlannedRoute) initial.path()));
            checkpoint.beginExpansion(new RawPathSearch.Draft(base, initial.deficit() + 40), 0);
            assertTrue(checkpoint.expansionExpired());
            selected.clear();
            var improved = RawPathSearch.measure(compare);
            assertEquals(1, selected.size(), "已完成入口的结果可留下，额度用尽后不再重复下一入口");
            assertNotNull(improved.path());
            assertEquals(selected.getFirst(), improved.path().getFirst());
            assertTrue(improved.deficit() < initial.deficit() + 40);
            assertTrue(PlannedRoute.alternativesOf(improved.path()).contains(base), "扩廊改善不能丢失首轮入口");
            assertTrue(improved.path().equals(initial.path()) || PlannedRoute.alternativesOf(improved.path()).contains(initial.path()));
            var handoff = new InitialBandSolveReuse.Trace();
            memo.inPass(true, terrain, terrain.solveTerrain(), "step4", handoff, () ->
                    InitialBandSolveReuse.wholeDraft(START, END, PROTECTION, 1, () -> fail("复用整稿应跳过首轮"),
                            () -> null, new InitialBandSolveReuse.DraftWater<>(() -> 1, Integer.class, saved -> true), () -> true));
            assertTrue(handoff.comparedClearLandings(), "整稿复核后仍应保留已比完各入口的证据");
        } finally {
            RouteProfileTendency.clear(EDGE);
        }
    }

    @Test
    void aTimedOutGateRerunsWhileTheOtherGateRestoresItsOwnFrontier() {
        var first = tile(0);
        var north = tile(-1);
        var terrain = new CoarseTerrainRegion(CoarseRegionBounds.aligned(DIMENSION, -64, -64, 96, 96, 4), 63,
                Map.of(first.key(), first, north.key(), north));
        var settings = ConfigService.get().snapshot();
        settings.planning().setCoarseHeightAwareEnabled(false);
        var grid = settings.pathfindingCost().withPathGridStep(4);
        var village = new BoundingBox(5, 50, -3, 11, 100, 3);
        var gate = new BlockPos(12, 64, 0);
        var otherGate = new BlockPos(11, 64, -4);
        var memo = new InitialBandSolveReuse();
        class Attempt {
            final List<BlockPos> searched = new ArrayList<>();
            final InitialBandSolveReuse.Trace trace = new InitialBandSolveReuse.Trace();
            final CoarseTerrainRegion.MissingTiles missing = terrain.new MissingTiles(6);
            RouteProfileTendency.Tendency tendency;
            int water = 1;

            RawPathSearch.Draft run(boolean replay, boolean timeout, int northHeight) {
                var search = new VillageLandingSearch(null, EDGE, grid, null, terrain, 4,
                        (a, b, width, level, cache, field, config) -> {
                            searched.add(a);
                            assertTrue(config.corridorBan().intersectsSegment(8, 0, 12, 0));
                            if (a.equals(gate) && timeout) RawPathSearch.markIncompleteSearch();
                            // 首轮首选村口耗尽六片名额，重算时只需要一片，随后应能补进另一村口的缺片。
                            for (int i = 0; i < (a.equals(gate) && !timeout ? 1 : 6); i++) {
                                RawPathSearch.missingTerrainProbe().note((a.equals(gate) ? -1 : 1) * (i + 1) * 32, 0);
                            }
                            return PathResult.raw(List.of(a, new BlockPos(16, 64, a.getZ()),
                                    new BlockPos(20, 64, 0), b));
                        }, StreamsReflowingCompat.openSession(null));
                var selected = RouteProfileTendency.evaluate(EDGE, RouteProfileTendency.Tendency.BRIDGE_FIRST,
                        () -> RawPathSearch.measure(() -> memo.inPass(
                        replay, terrain, terrain.solveTerrain(), "step4", trace, () -> InitialBandSolveReuse.wholeDraft(
                                START, END, PROTECTION, 9, () -> search.find(START, END, village, null, point -> {
                                    if (point.equals(gate.atY(0))) return CoarseSurfacePreferenceTest.dry(64);
                                    if (point.equals(otherGate.atY(0))) return CoarseSurfacePreferenceTest.dry(northHeight);
                                    return null;
                                }, null, false), () -> RawPathSearch.captureDraftProfile(EDGE),
                                new InitialBandSolveReuse.DraftWater<>(() -> water, Integer.class, saved -> saved == water),
                                () -> true)), missing));
                tendency = selected.tendency();
                return selected.result();
            }
        }
        try (var ignored = BenchmarkPlanningScope.openWithoutStructures(); var scope = ConfigService.useRouteSettings(settings)) {
            var capture = new Attempt();
            assertTrue(capture.run(false, true, 64).deficit() > 0);
            assertEquals(List.of(gate, otherGate), capture.searched);
            assertEquals(InitialBandSolveReuse.Decision.SAVED_LANDINGS, capture.trace.decision());
            var replay = new Attempt();
            var result = replay.run(true, false, 64);
            assertEquals(InitialBandSolveReuse.Decision.RECHECK_LANDINGS, replay.trace.decision());
            assertEquals(1, replay.trace.reusedLandings());
            assertEquals(List.of(gate), replay.searched);
            var recapture = new Attempt();
            assertEquals(result, recapture.run(false, false, 64));
            assertEquals(0, recapture.trace.searches());
            assertEquals(2, recapture.trace.reusedLandings());
            assertEquals(replay.missing.keys(), recapture.missing.keys());
            var anotherWave = new Attempt();
            assertEquals(result, anotherWave.run(true, false, 64));
            assertTrue(anotherWave.searched.isEmpty(), "复核中已经完成的村口也应交给后续波次");
            assertEquals(2, anotherWave.trace.reusedLandings());
            var changed = new Attempt();
            changed.run(true, false, 65);
            assertEquals(List.of(otherGate.atY(65)), changed.searched);
            var wet = new Attempt();
            wet.water = 2;
            wet.run(true, false, 64);
            assertEquals(List.of(gate, otherGate), wet.searched);
            assertEquals(InitialBandSolveReuse.Decision.WATER_CHANGED, wet.trace.decision());
            assertEquals(0, wet.trace.reusedLandings());
            var fresh = new Attempt();
            assertEquals(fresh.run(false, false, 64), result);
            assertEquals(fresh.tendency, replay.tendency);
            assertEquals(fresh.missing.keys(), replay.missing.keys());
            assertEquals(6, replay.missing.size());
            assertEquals(5, replay.missing.keys().getLast().tileX());
            assertEquals(0, memo.draftHits());
        }
    }

    @Test
    void aMissingCollectorOrInterruptedCaptureCannotPublishAnIncompleteDraft() {
        var tile = tile(0);
        var terrain = new CoarseTerrainRegion(CoarseRegionBounds.aligned(DIMENSION, -64, -64, 96, 96, 4), 63,
                Map.of(tile.key(), tile));
        var memo = new InitialBandSolveReuse();
        var path = List.of(START, END);
        Supplier<List<BlockPos>> search = () -> RawPathSearch.publishDraft(new RawPathSearch.Draft(path, 24));
        RawPathSearch.measure(() -> pass(memo, false, terrain, search));
        assertNull(pass(memo, true, terrain, () -> null));
        try {
            assertThrows(CancellationException.class, () -> RawPathSearch.measure(() -> pass(memo, false, terrain, () -> {
                Thread.currentThread().interrupt();
                return search.get();
            }), terrain.new MissingTiles(6)));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertNull(pass(memo, true, terrain, () -> null));
        assertNull(RawPathSearch.missingTerrainProbe());
        assertEquals(0, memo.draftHits());
    }

    private static List<BlockPos> pass(InitialBandSolveReuse memo, boolean replay, CoarseTerrainRegion terrain,
            Supplier<List<BlockPos>> search) {
        return memo.inPass(replay, terrain, terrain.solveTerrain(), "step4", () ->
                InitialBandSolveReuse.wholeDraft(START, END, PROTECTION, 9, search,
                        () -> RawPathSearch.captureDraftProfile(EDGE),
                        new InitialBandSolveReuse.DraftWater<>(() -> 1, Integer.class, saved -> saved == 1), () -> true));
    }

    /** 首片只在终点陡升 32 格，北侧高台和首片共用一行边界样本。 */
    private static CoarseTerrainTile tile(int z) {
        var key = CoarseTerrainTileKey.forBlock(DIMENSION, 0, z, 4, 2);
        int count = key.sampleWidth() * key.sampleHeight();
        short[] heights = new short[count];
        Arrays.fill(heights, (short) 64);
        int boundary = z < 0 ? count - key.sampleWidth() : 0;
        Arrays.fill(heights, 0, boundary, (short) 96);
        heights[boundary + 6] = 96;
        return new CoarseTerrainTile(key, 63, key.sampleWidth(), key.sampleHeight(),
                heights, heights.clone(), new byte[count]);
    }
}
