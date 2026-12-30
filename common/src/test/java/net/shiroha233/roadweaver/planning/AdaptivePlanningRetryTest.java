/* 文件职责：核对多轮规划对缺稿连接的重试和已完成草稿的保留，以及部分成功路径的走廊准备。 */
package net.shiroha233.roadweaver.planning;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.SpawnFirstRoutes;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.RegionKey;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex.WorldKey;
import net.shiroha233.roadweaver.planning.impl.PipelinePlannerSamplingTest;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AdaptivePlanningRetryTest {
    @Test
    void overlappingInputsRequireBothTheSameTerrainAndSuccessfulStructurePreparation() {
        for (boolean tilesFirst : List.of(true, false)) {
            var structures = new CompletableFuture<Void>();
            var tiles = new CompletableFuture<Object>();
            var terrain = new Object();
            var ready = AdaptivePlanningSession.readyForTerrain(structures, tiles);
            if (tilesFirst) tiles.complete(terrain);
            else structures.complete(null);
            assertFalse(ready.isDone());
            if (tilesFirst) structures.complete(null);
            else tiles.complete(terrain);
            assertSame(terrain, ready.join());
        }
    }

    @Test
    void failedOrCancelledPreparationStopsTheOtherInputWithoutWaitingForServerCallbacks() {
        for (boolean tilesFirst : List.of(true, false)) {
            var structures = new CompletableFuture<Void>();
            var tiles = new CompletableFuture<Object>();
            var ready = AdaptivePlanningSession.readyForTerrain(structures, tiles);
            var cause = new IllegalStateException("input failure");
            (tilesFirst ? tiles : structures).completeExceptionally(cause);
            assertTrue(ready.isCompletedExceptionally());
            assertSame(cause, assertThrows(CompletionException.class, ready::join).getCause());
            assertTrue((tilesFirst ? structures : tiles).isCancelled());
        }
        var structures = new CompletableFuture<Void>();
        var tiles = new CompletableFuture<Object>();
        var ready = AdaptivePlanningSession.readyForTerrain(structures, tiles);
        ready.cancel(true);
        assertTrue(structures.isCancelled());
        assertTrue(tiles.isCancelled());
    }

    @Test
    void mergedChunkyRequestsKeepTheEdgeOfTheOriginalWindow() {
        var world = new WorldKey("minecraft:overworld", 7);
        var left = new RegionKey(world, 0, 0);
        var right = new RegionKey(world, 1, 0);
        var a = new BlockPos(470, 64, 200);
        var b = new BlockPos(-1050, 64, 1000);
        var outside = new BlockPos(-350, 64, 1576);
        var config = ConfigService.get().snapshot();
        config.planning().setPlanMaxEdgeLenBlocks(2048);
        config.planning().setBridgeJoinLenBlocks(1536);
        var planner = PipelinePlannerSamplingTest.flatPlanner();
        var points = List.of(a, b, outside);
        var core = ReadinessPlanningBatch.bounds(List.of(left, right)).toArray();
        var merged = new AdaptivePlanningSession(null, ThreadPoolManager.currentEpoch(), core,
                ThreadPoolManager.TaskRole.COORDINATOR, true, List.of());
        // 整体重建主树会把 A-B 换成 A-C、B-C，随后 B-C 又被核心边界裁掉。
        var baseline = merged.selectTopology(points, List.of(), config, sites -> planner.plan(sites, 2048));
        assertEquals(1, baseline.size());
        assertEquals(PlanningUtils.edgeKey(a, outside), PlanningUtils.edgeKey(baseline.getFirst().from(), baseline.getFirst().to()));
        for (var keys : List.of(List.of(left, right), List.of(right, left))) {
            var session = new AdaptivePlanningSession(null, ThreadPoolManager.currentEpoch(), core,
                    ThreadPoolManager.TaskRole.COORDINATOR, true, List.of(), ReadinessPlanningBatch.topologyCores(keys));
            var selected = session.selectTopology(points, List.of(), config, sites -> planner.plan(sites, 2048));
            assertEquals(1, selected.size());
            var edge = selected.getFirst();
            assertEquals(PlanningUtils.edgeKey(a, b), PlanningUtils.edgeKey(edge.from(), edge.to()));
        }
    }

    @Test
    void identicalMemberInputsSolveTheTreeAndSubmitTheRouteOnce() {
        var world = new WorldKey("minecraft:overworld", 9);
        var batch = List.of(new RegionKey(world, -1, -1), new RegionKey(world, 0, -1),
                new RegionKey(world, 0, 0), new RegionKey(world, -1, 0));
        var session = new AdaptivePlanningSession(null, ThreadPoolManager.currentEpoch(),
                ReadinessPlanningBatch.bounds(batch).toArray(), ThreadPoolManager.TaskRole.COORDINATOR,
                true, List.of(), ReadinessPlanningBatch.topologyCores(batch));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var selected = session.selectTopology(List.of(FIRST.from(), FIRST.to()), List.of(), ConfigService.get(), sites -> {
            calls.incrementAndGet();
            return List.of(FIRST);
        });
        assertEquals(1, calls.get());
        assertEquals(List.of(FIRST), selected);
    }

    @Test
    void windowMergingHonorsZeroAndRetainsUnionBoundsAndGapHints() {
        var first = ConflictWindowOps.windowForConflictCenter(new BlockPos(0, 64, 0), 16);
        var second = new RoadPlanningService.LocalSamplingWindow(new int[]{-6, -16, 26, 16},
                new BlockPos(10, 64, 0), 16, true);
        assertEquals(2, ConflictWindowOps.mergeNearbyWindowsWithRadius(List.of(first, second), 0).size());
        var merged = ConflictWindowOps.mergeNearbyWindowsWithRadius(List.of(first, second), 32).getFirst();
        org.junit.jupiter.api.Assertions.assertArrayEquals(new int[]{-16, -16, 26, 16}, merged.bounds());
        assertTrue(merged.protectedGap());
        assertEquals(21, merged.radius());
    }

    private static final StructureConnection FIRST = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(16));
    private static final StructureConnection SECOND = new StructureConnection(BlockPos.ZERO.north(16), BlockPos.ZERO.north(32));
    private static final List<StructureConnection> CONNECTIONS = List.of(FIRST, SECOND);

    @Test
    void aKnownPendingLinkAcrossTheFirstSearchBoundaryCanRequestItsMissingDraft() {
        var spawn = BlockPos.ZERO;
        var village = spawn.east(1200);
        var pending = new StructureConnection(village, spawn);
        var confirmed = new StructureConnection(village.south(), spawn, ConnectionStatus.COMPLETED);
        var remote = new StructureConnection(village, village.north());
        int[] core = {0, 0, 64, 64};
        var session = new AdaptivePlanningSession(null, ThreadPoolManager.currentEpoch(), core,
                ThreadPoolManager.TaskRole.COORDINATOR, true, List.of(pending, confirmed, remote));
        var first = session.knownEdges(AdaptiveCandidateBounds.boundsWithMargin(core, 512).toArray());
        assertTrue(first.local().isEmpty());
        assertEquals(Set.of(pending), first.pending());
        var region = new AdaptivePlanningSession.PlannedRegionResult(List.copyOf(first.pending()));
        assertEquals(List.of(pending), region.needingDrafts(first.pending(), edge -> List.of()).incoming());
        assertTrue(region.needingDrafts(first.pending(), AdaptivePlanningRetryTest::path).incoming().isEmpty());
        var expanded = session.knownEdges(AdaptiveCandidateBounds.boundsWithMargin(core, 2048).toArray());
        assertEquals(List.of(pending, confirmed, remote), expanded.local());
        assertEquals(first.pending(), expanded.pending());
    }

    @Test
    void aPendingLinkWithBothEndpointsOutsideTheCoreStillRequestsItsDraft() {
        var from = new BlockPos(-128, 0, 32);
        var to = new BlockPos(128, 0, 32);
        var pending = new StructureConnection(from, to);
        int[] core = {0, 0, 64, 64};
        var session = new AdaptivePlanningSession(null, ThreadPoolManager.currentEpoch(), core,
                ThreadPoolManager.TaskRole.COORDINATOR, true, List.of(pending));
        var bounds = AdaptiveCandidateBounds.boundsWithMargin(core, 512).toArray();

        var edges = session.knownEdges(bounds);

        assertEquals(List.of(pending), edges.local());
        assertEquals(Set.of(pending), edges.pending());
    }

    @Test
    void aPendingLinkOutsideTheExpandedBoundsStillRequestsItsMissingDraft() {
        var spawn = BlockPos.ZERO;
        var village = spawn.east(1200);
        var pending = new StructureConnection(village, spawn);
        int[] core = {0, 0, 64, 64};
        var session = new AdaptivePlanningSession(null, ThreadPoolManager.currentEpoch(), core,
                ThreadPoolManager.TaskRole.COORDINATOR, true, List.of(pending));
        var bounds = AdaptiveCandidateBounds.boundsWithMargin(core, 512).toArray();

        var edges = session.knownEdges(bounds);

        assertTrue(edges.local().isEmpty());
        assertEquals(Set.of(pending), edges.pending());
    }

    @Test
    void aPeripheralLinkOnlyTouchesTheCoreWhenItsLineActuallyCrossesIt() {
        var through = new StructureConnection(new BlockPos(-64, 0, 32), new BlockPos(128, 0, 32));
        var around = new StructureConnection(new BlockPos(-2, 0, 1), new BlockPos(1, 0, -2));

        assertTrue(PlanningBoundsOps.edgeTouchesRect(through, 0, 0, 64, 64));
        assertFalse(PlanningBoundsOps.edgeTouchesRect(around, 0, 0, 3, 3));
    }

    @Test
    void aPairBeyondThePrimaryLimitStillUsesTheConfiguredJoinRange() {
        var config = ConfigService.get().snapshot();
        config.planning().setPlanMaxEdgeLenBlocks(128);
        config.planning().setBridgeJoinLenBlocks(192);
        var session = session(ThreadPoolManager.TaskRole.INITIAL, false);
        var spawn = BlockPos.ZERO;
        var village = spawn.east(192);
        // 主树无边时，两个孤立点仍可按独立的跨分量长度上限补连。
        assertEquals(List.of(new StructureConnection(spawn, village)), session.selectNewConnections(
                List.of(spawn, village), List.of(), List.of(), config));
        assertTrue(session.selectNewConnections(List.of(spawn, village.east()), List.of(), List.of(), config).isEmpty());
    }

    @Test
    void aShorterEdgeOutsideTheCoreCannotConsumeTheOnlyPublishableJoin() {
        var config = ConfigService.get().snapshot();
        config.planning().setBridgeJoinLenBlocks(192);
        config.planning().setComponentMinAngleDeg(24);
        var spawn = BlockPos.ZERO;
        var outside = spawn.east(128);
        var village = outside.south(100);
        var completed = List.of(new StructureConnection(spawn, outside, ConnectionStatus.COMPLETED));
        var session = new AdaptivePlanningSession(null, ThreadPoolManager.currentEpoch(), new int[]{0, 0, 64, 64},
                ThreadPoolManager.TaskRole.INITIAL, false, completed);
        var additions = session.selectNewConnections(List.of(spawn, outside, village), completed,
                List.of(new StructureConnection(outside, village)), config);
        assertEquals(List.of(new StructureConnection(spawn, village)),
                ConnectionTopologyReconciler.reconcile(completed, additions).added());
    }

    @Test
    void aPeripheralPairCrossingTheCoreCanBePublishedAsAJoin() {
        var left = new BlockPos(-64, 0, 32);
        var right = new BlockPos(128, 0, 32);
        int[] core = {0, 0, 64, 64};
        var session = new AdaptivePlanningSession(null, ThreadPoolManager.currentEpoch(), core,
                ThreadPoolManager.TaskRole.INITIAL, false, List.of());

        var additions = session.selectNewConnections(List.of(left, right), List.of(), List.of(),
                ConfigService.get().snapshot());

        assertEquals(List.of(new StructureConnection(left, right)), additions);
    }

    @Test
    void wideningRetriesOnlyTheConnectionWhosePathIsMissing() {
        var state = new AdaptivePlanningSession.AdaptivePlanState(2048, 512);
        state.absorb(AdaptivePlanningSession.AdaptiveRound.of(CONNECTIONS, Map.of(FIRST, path(FIRST)), 512));
        assertFalse(state.complete());
        state.expand();
        assertEquals(List.of(SECOND), state.connectionsNeedingPaths(CONNECTIONS));
        state.absorb(AdaptivePlanningSession.AdaptiveRound.of(List.of(SECOND), Map.of(SECOND, path(SECOND)), state.margin()));
        assertTrue(state.complete());
        assertEquals(CONNECTIONS, state.plannedConnections());
        assertTrue(state.connectionsNeedingPaths(CONNECTIONS).isEmpty());
    }

    @Test
    void outOfBoundsPathReturnsToTheNextRoundWhileTheOtherStaysAccepted() {
        var state = new AdaptivePlanningSession.AdaptivePlanState(2048, 512);
        state.absorb(AdaptivePlanningSession.AdaptiveRound.of(CONNECTIONS,
                Map.of(FIRST, path(FIRST), SECOND, path(SECOND)), 512));
        state.rewind(PlannedPathKey.of(FIRST));
        state.expand();
        assertEquals(List.of(FIRST), state.connectionsNeedingPaths(CONNECTIONS));
        assertEquals(List.of(SECOND), state.plannedConnections());
    }

    @Test
    void priorityPreservesBothDirectionsAndRetriesOnlyTheMissingLeg() {
        var state = new AdaptivePlanningSession.AdaptivePlanState(2048, 512);
        var reversed = new StructureConnection(FIRST.to(), FIRST.from());
        var split = new SpawnFirstRoutes(List.of(reversed), List.of(SECOND), false);
        var region = new AdaptivePlanningSession.PlannedRegionResult(CONNECTIONS.reversed()).orderedBy(split);
        assertEquals(CONNECTIONS, region.incoming());
        state.absorb(AdaptivePlanningSession.AdaptiveRound.of(region.incoming(), Map.of(FIRST, path(FIRST)), 512));
        assertEquals(CONNECTIONS, state.plannedConnections());
        assertFalse(state.complete());
        state.expand();
        var incoming = state.connectionsNeedingPaths(CONNECTIONS);
        assertEquals(List.of(SECOND), incoming);
        assertEquals(CONNECTIONS, state.pendingTopology(null, List.of(), incoming));
        assertEquals(incoming, new AdaptivePlanningSession.PlannedRegionResult(incoming).orderedBy(split).incoming());
        state.rewind(PlannedPathKey.of(FIRST));
        var retry = new AdaptivePlanningSession.PlannedRegionResult(state.connectionsNeedingPaths(CONNECTIONS));
        assertEquals(CONNECTIONS, retry.orderedBy(split).incoming());
    }

    @Test
    void spawnOrderReusesAllValidDraftsAndIncludesEveryMissingRoad() {
        var remote = new StructureConnection(SECOND.to(), SECOND.to().north(64));
        var fresh = new StructureConnection(remote.to(), remote.to().east(24));
        var saved = List.of(FIRST, SECOND, remote);
        var all = new AdaptivePlanningSession.PlannedRegionResult(List.of(FIRST, SECOND, remote, fresh));
        var split = new SpawnFirstRoutes(CONNECTIONS, List.of(remote, fresh), false);
        var reads = new java.util.ArrayList<StructureConnection>();
        var selected = all.orderedBy(split).needingDrafts(Set.copyOf(saved), edge -> {
            reads.add(edge);
            return edge == FIRST ? path(edge) : List.of(edge.from());
        });
        assertEquals(saved, reads);
        assertEquals(List.of(SECOND, remote, fresh), selected.incoming());
        var state = new AdaptivePlanningSession.AdaptivePlanState(2048, 512);
        assertEquals(all.incoming(), state.pendingTopology(null, saved, selected.incoming()));
        var full = all.needingDrafts(Set.copyOf(saved), edge -> edge == FIRST ? path(edge) : List.of());
        assertEquals(full.incoming(), selected.incoming());
    }

    @Test
    void cachedLegCanCompleteAChainWithoutDroppingManualEdgesOrReplanningTheLeg() {
        var state = new AdaptivePlanningSession.AdaptivePlanState(2048, 512);
        var manual = new StructureConnection(FIRST.from().above(), FIRST.to().above());
        var done = new StructureConnection(SECOND.to(), SECOND.to().north(), ConnectionStatus.COMPLETED);
        var newLeg = new StructureConnection(FIRST.to(), FIRST.to().east(24));
        var missing = List.of(manual, SECOND, newLeg);
        var pending = state.pendingTopology(null, List.of(FIRST, manual, done), missing);
        assertEquals(List.of(FIRST, manual, SECOND, newLeg), pending);
        var region = new AdaptivePlanningSession.PlannedRegionResult(missing);
        var split = new SpawnFirstRoutes(List.of(FIRST, newLeg), List.of(manual, SECOND), false);
        assertEquals(List.of(newLeg, manual, SECOND), region.orderedBy(split).incoming());
        var connected = new SpawnFirstRoutes(List.of(), pending, true);
        assertEquals(missing, region.orderedBy(connected).incoming());
        var fallback = new SpawnFirstRoutes(pending, List.of(), false);
        assertSame(region, region.orderedBy(fallback));
    }

    @Test
    void onlyOptionalInitialPlanningMayReadSpawnSelectionInputs() {
        var config = ConfigService.get().snapshot();
        var region = new AdaptivePlanningSession.PlannedRegionResult(CONNECTIONS);
        try (var ignored = ConfigService.useRouteSettings(config)) {
            config.performance().setSpawnFirst(true);
            assertSame(region, session(ThreadPoolManager.TaskRole.INITIAL, true).selectTerrainTasks(region));
            assertSame(region, session(ThreadPoolManager.TaskRole.PLANNING, false).selectTerrainTasks(region));
            assertSame(region, session(ThreadPoolManager.TaskRole.COORDINATOR, true).selectTerrainTasks(region));
            config.performance().setSpawnFirst(false);
            assertSame(region, session(ThreadPoolManager.TaskRole.INITIAL, false).selectTerrainTasks(region));
        }
    }

    private static AdaptivePlanningSession session(ThreadPoolManager.TaskRole role, boolean required) {
        return new AdaptivePlanningSession(null, ThreadPoolManager.currentEpoch(), new int[]{0, 0, 64, 64},
                role, required, List.of());
    }

    @Test
    void partialNonStartupPathsStillEnterTheirActualCorridorPreparation() throws Exception {
        var enabled = ConfigService.get().structurePrediction().structureAvoidanceEnabled();
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var level = (CorridorProbeLevel) ((sun.misc.Unsafe) field.get(null)).allocateInstance(CorridorProbeLevel.class);
        level.reached = new CancellationException("已到达走廊快照准备的实际世界入口");
        var terrain = new RoadTerrainPlanningPort.Result(ConfigService.get().planning().terrainSamplingMode(),
                Map.of(FIRST, path(FIRST)));
        var planned = new AdaptivePlanningSession.TerrainPlannedRegionResult(
                new AdaptivePlanningSession.PlannedRegionResult(CONNECTIONS), terrain);
        try {
            ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(true);
            var session = new AdaptivePlanningSession(level, ThreadPoolManager.currentEpoch(),
                    new int[]{0, 0, 16, 16}, ThreadPoolManager.TaskRole.COORDINATOR, true, List.of());
            assertSame(level.reached, assertThrows(CancellationException.class, () -> session.prepareCorridor(planned)));
        } finally {
            ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(enabled);
        }
    }

    private static List<BlockPos> path(StructureConnection connection) {
        return List.of(connection.from(), connection.to());
    }

    /** 到达实际快照入口后停止，避免离线回归启动服务器或生成区块。 */
    private static final class CorridorProbeLevel extends ServerLevel {
        CancellationException reached;

        private CorridorProbeLevel() {
            super(null, null, null, null, null, null, null, false, 0, List.of(), false, null);
        }

        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public MinecraftServer getServer() { throw reached; }
    }
}
