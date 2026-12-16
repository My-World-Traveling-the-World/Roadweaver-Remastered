/* 文件职责：复核续建批次对已有粗稿和建筑快照的复用。 */
package net.shiroha233.roadweaver.generation;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.structures.BenchmarkPlanningScope;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.RouteRefinementOps;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.terrain.DeferredRouteBatch;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort.Bounds;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort.InitialSolvePass;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort.Request;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort.Result;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class DeferredRoutePreparationTest {
    @Test void continuationReusesUnchangedSectionsAndFollowsNewDonor(@TempDir Path root) throws Exception {
        RoadCommitReplayTest.inTemporaryWorld(root, level -> {
            var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
            var cost = ConfigService.routeSettings().pathfindingCost();
            var drafts = new SpawnFirstRoutes.SharedDrafts();
            var tasks = java.util.stream.IntStream.range(0, 256).mapToObj(i -> {
                var start = BlockPos.ZERO.east(i * 512);
                return new StructureConnection(start, start.south(127));
            }).toList();
            var paths = new java.util.HashMap<StructureConnection, List<BlockPos>>();
            for (var edge : tasks) paths.put(edge, java.util.stream.IntStream.range(0, 128)
                    .mapToObj(edge.from()::south).toList());
            PlannedPathCache.register(level, mode, cost, paths);
            var reads = new AtomicInteger();
            for (int i = 0; i < tasks.size() - 1; i++) {
                var pending = tasks.subList(i, tasks.size());
                var reader = PlannedPathCache.reader(level, mode, cost);
                drafts.prepare(reader);
                var batch = SpawnFirstRoutes.nextBatch(BlockPos.ZERO, pending, 1, java.util.Set.copyOf(pending),
                        3, 0, edge -> {
                            reads.incrementAndGet();
                            return reader.apply(edge);
                        }, drafts);
                assertEquals(List.of(pending.getFirst()), batch);
            }
            assertEquals(256, reads.get());
            var shared = paths.get(tasks.getFirst()).subList(20, 24).reversed();
            PlannedPathCache.register(level, mode, cost, Map.of(tasks.getLast(), shared));
            var reader = PlannedPathCache.reader(level, mode, cost);
            assertEquals(List.of(tasks.getFirst(), tasks.getLast()), SpawnFirstRoutes.nextBatch(
                    BlockPos.ZERO, tasks, 1, paths.keySet(), 3, 0, reader, drafts));
            PlannedPathCache.discard(level, tasks.getLast());
            assertEquals(List.of(tasks.getFirst()), SpawnFirstRoutes.nextBatch(
                    BlockPos.ZERO, tasks, 1, paths.keySet(), 3, 0, reader, drafts));
        });
    }

    @Test void batchReaderSeesReplacementsAndStopsAtMissingDraft(@TempDir Path root) throws Exception {
        RoadCommitReplayTest.inTemporaryWorld(root, level -> {
            var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
            var cost = ConfigService.routeSettings().pathfindingCost();
            var first = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(80));
            var next = new StructureConnection(first.to(), first.to().south(200));
            var read = PlannedPathCache.batchReader(level, mode, cost);
            assertTrue(read.apply(first).isEmpty());
            PlannedPathCache.register(level, mode, cost, Map.of(first, List.of(first.from(), first.to())));
            assertTrue(SpawnFirstRoutes.hasDrafts(level, List.of(first)));
            assertFalse(SpawnFirstRoutes.hasDrafts(level, List.of(first, next)));
            assertEquals(List.of(first.from(), first.to()), read.apply(first));
            var key = PlannedPathKey.of(first);
            var old = read.apply(first);
            assertNotNull(PlannedPathCache.revision(level, key, old));
            var changed = List.of(first.from(), first.from().south(4), first.to());
            PlannedPathCache.register(level, mode, cost, Map.of(first, changed));
            assertEquals(changed, read.apply(first));
            assertNull(PlannedPathCache.revision(level, key, old));
        });
    }

    @Test void missingEvidenceWidensSearchAndRealContactRestoresNegotiation(@TempDir Path root) throws Exception {
        RoadCommitReplayTest.inTemporaryWorld(root, level -> {
            var settings = ConfigService.routeSettings().snapshot();
            var mode = TerrainSamplingMode.COARSE_CORRIDOR;
            settings.planning().setTerrainSamplingMode(mode);
            settings.structurePrediction().setStructureAvoidanceEnabled(false);
            try (var scope = ConfigService.useRouteSettings(settings)) {
                var cost = settings.pathfindingCost();
                var edge = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(480));
                var near = new StructureConnection(edge.from().south(512), edge.to().south(512));
                var far = new StructureConnection(edge.from().south(4096), edge.to().south(4096));
                var tasks = List.of(edge, near, far);
                var bounds = new Bounds(-1000, -1000, 1500, 5096);
                var capture = new Request(level, bounds, tasks, cost, null, 0, InitialSolvePass.CAPTURE);
                var replay = new Request(level, bounds, tasks, cost, null, 0, InitialSolvePass.REPLAY);
                PlannedPathCache.register(level, mode, cost, Map.of(near, List.of(near.from(), near.to()),
                        far, List.of(far.from(), far.to())));
                assertEquals(List.of(edge), DeferredRouteBatch.select(capture).connections());
                assertEquals(List.of(edge, near), DeferredRouteBatch.select(replay).connections());
                var selected = DeferredRouteBatch.select(capture);
                var rerouted = new Result(mode, Map.of(edge, List.of(edge.from(), far.from(), edge.to())));
                DeferredRouteBatch.published(selected, rerouted);
                assertSame(replay, DeferredRouteBatch.select(replay));
            }
        });
    }

    @Test void missingDraftUsesSameReducedScopeTwiceUnlessSavedPathChanges(@TempDir Path root) throws Exception {
        RoadCommitReplayTest.inTemporaryWorld(root, level -> {
            var settings = ConfigService.routeSettings().snapshot();
            var mode = TerrainSamplingMode.COARSE_CORRIDOR;
            settings.planning().setTerrainSamplingMode(mode);
            settings.structurePrediction().setStructureAvoidanceEnabled(false);
            try (var scope = ConfigService.useRouteSettings(settings)) {
                var cost = settings.pathfindingCost();
                var edge = new StructureConnection(new BlockPos(0, 64, 0), new BlockPos(80, 64, 0));
                var saved = new StructureConnection(new BlockPos(0, 64, 4096), new BlockPos(80, 64, 4096));
                var tasks = List.of(saved, edge);
                var drafts = Map.of(saved, List.of(saved.from(), saved.to()));
                var bounds = new Bounds(-1000, -1000, 1000, 5096);
                var capture = new Request(level, bounds, tasks, cost, null, 0, InitialSolvePass.CAPTURE);
                var replay = new Request(level, bounds, tasks, cost, null, 0, InitialSolvePass.REPLAY);
                PlannedPathCache.register(level, mode, cost, drafts);
                var first = DeferredRouteBatch.select(capture);
                assertEquals(List.of(edge), first.connections());
                assertEquals(drafts, DeferredRouteBatch.includeRetainedForSnapshots(level, null).paths());
                var second = DeferredRouteBatch.select(replay);
                assertEquals(first.connections(), second.connections());
                assertEquals(first.bounds(), second.bounds());
                assertSame(replay, DeferredRouteBatch.select(replay));

                assertEquals(List.of(edge), DeferredRouteBatch.select(capture).connections());
                var changed = new Request(level, bounds, tasks, cost.withPathGridStep(
                        cost.effectivePathGridStep() == 2 ? 1 : 2), null, 0, InitialSolvePass.REPLAY);
                assertSame(changed, DeferredRouteBatch.select(changed));
                assertEquals(List.of(edge), DeferredRouteBatch.select(capture).connections());
                PlannedPathCache.register(level, mode, cost, drafts);
                assertSame(replay, DeferredRouteBatch.select(replay));
                assertEquals(List.of(edge), DeferredRouteBatch.select(capture).connections());
                TerrainSamplingSessions.forLevel(level).clearInitialBand();
                assertSame(replay, DeferredRouteBatch.select(replay));

                var road = new RoadData(3, 1, List.of(), List.of(), List.of(), List.of(), List.of(),
                        PlanningUtils.pos2dKey(saved.from()), PlanningUtils.pos2dKey(saved.to()));
                settings.structurePrediction().setStructureAvoidanceEnabled(true);
                try (var snapshot = BenchmarkPlanningScope.bindWithoutStructures(level, road)) {
                    assertEquals(List.of(edge), DeferredRouteBatch.select(capture).connections());
                }
                // 补查期间保护视图失效，复核须恢复到完整协商范围。
                assertSame(replay, DeferredRouteBatch.select(replay));
            }
        });
    }

    @Test void directSearchSkipsDraftLookupAndReadySnapshotsNeedNoServerWork(@TempDir Path root) throws Exception {
        RoadCommitReplayTest.inTemporaryWorld(root, level -> {
            var edge = new StructureConnection(new BlockPos(0, 64, 0), new BlockPos(80, 64, 0));
            var road = new RoadData(3, 1, List.of(), List.of(), List.of(), List.of(), List.of(),
                    PlanningUtils.pos2dKey(edge.from()), PlanningUtils.pos2dKey(edge.to()));
            var settings = ConfigService.routeSettings().snapshot();
            settings.structurePrediction().setStructureAvoidanceEnabled(true);
            try (var snapshot = BenchmarkPlanningScope.bindWithoutStructures(level, road)) {
                for (var mode : TerrainSamplingMode.values()) {
                    settings.planning().setTerrainSamplingMode(mode);
                    var probes = new AtomicInteger();
                    try (var scope = ConfigService.useRouteSettings(settings)) {
                        var ready = RouteRefinementOps.prepareDeferredRoutes(level, List.of(edge), () -> {
                            probes.incrementAndGet();
                            return true;
                        });
                        assertTrue(ready.isDone());
                        ready.join();
                    }
                    assertEquals(mode == TerrainSamplingMode.LEGACY_DIRECT ? 0 : 1, probes.get(), mode.name());
                }
            }
        });
    }
}
