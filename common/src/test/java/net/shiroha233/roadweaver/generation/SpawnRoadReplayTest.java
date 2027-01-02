/* 文件职责：用主世界真实分片和连接表重放出生点借道、原路回退与玩家编辑。 */
package net.shiroha233.roadweaver.generation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.junction.NetworkJunctionDependencies;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.files.InitialGenerationCheckpointStore;
import net.shiroha233.roadweaver.persistence.files.FileStoragePathResolver;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static net.shiroha233.roadweaver.generation.RoadCommitReplayTest.inTemporaryWorld;
import static org.junit.jupiter.api.Assertions.*;

class SpawnRoadReplayTest {
    private static final BlockPos SPAWN = new BlockPos(-32, 68, -208);
    private static final BlockPos JOIN = SPAWN.north(36);
    private static final BlockPos VILLAGE = JOIN.east(80);
    private static final BlockPos WEST = JOIN.west(64);
    private static final BlockPos NORTH = JOIN.north(40);
    private static final StructureConnection ORIGINAL = new StructureConnection(VILLAGE, SPAWN);

    @Test void failedStartupLeavesLoadedAndUnloadedBackfillForReentry(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var thread = net.minecraft.server.MinecraftServer.class.getDeclaredField("serverThread");
            thread.setAccessible(true);
            thread.set(level.getServer(), Thread.currentThread());
            assertTrue(level.getServer().isSameThread());
            var queue = DeferredInitialRoadConstructionService.queue(level);
            for (long key = 0; key < 2053; key++) queue.add(key);
            InitialGenManager.reserveStartup(level, false);
            try {
                InitialGenManager.failStartup(level);
                DeferredInitialRoadConstructionService.onChunkLoaded(level, 2052L);
                for (int tick = 0; tick < 4200; tick++) {
                    assertEquals(0, DeferredInitialRoadConstructionService.tick(level));
                }
                assertTrue(queue.takeLoadSignal(), "前置失败时保留唤醒提示，禁止逐刻消费待办");
                assertEquals(2053, queue.size());
                assertFalse(InitialGenManager.releaseStartup(level));
            } finally {
                InitialGenManager.resetForServerStop();
            }
        });
    }

    @Test void reentryWaitsForPrerequisitesWithoutRestartingTheCompletedNetwork(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            InitialGenerationCheckpointStore.markCompleted(level);
            InitialGenManager.reserveStartup(level, false);
            try {
                assertFalse(InitialGenManager.waitingForInitialGeneration());
                assertFalse(RoadGenerationService.runtimeGenerationEnabled(level));
                InitialGenManager.failStartup(level);
                assertFalse(RoadGenerationService.runtimeGenerationEnabled(level));
                assertTrue(InitialGenerationCheckpointStore.hasCompleted(level));
            } finally {
                InitialGenManager.resetForServerStop();
            }
        });
    }

    @Test void disablingRoadsRetainsQueuedWorkAndTheCurrentCheckpoint(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var config = net.shiroha233.roadweaver.config.ConfigService.get().roadAppearance();
            boolean enabled = config.roadsEnabled();
            InitialGenerationCheckpointStore.begin(level);
            StructureFileStorage.setStructureConnections(level, List.of(ORIGINAL));
            try {
                config.setRoadsEnabled(false);
                assertFalse(InitialGenManager.shouldRunInitialGeneration(level));
                RoadTaskExecutor.tick(level);
                assertEquals(List.of(ORIGINAL), StructureFileStorage.getStructureConnections(level));
                config.setRoadsEnabled(true);
                assertTrue(InitialGenManager.shouldRunInitialGeneration(level));
                assertTrue(RoadGenerationService.runtimeGenerationEnabled(level));
            } finally {
                config.setRoadsEnabled(enabled);
            }
        });
    }

    @Test void failedPrerequisiteRetainsCheckpointWithoutAffectingTheNextSession(@TempDir Path root) throws Exception {
        var old = new java.util.concurrent.atomic.AtomicReference<net.minecraft.server.level.ServerLevel>();
        inTemporaryWorld(root, level -> {
            old.set(level);
            InitialGenManager.reserveStartup(level);
            try {
                InitialGenManager.failStartup(level);
                assertFalse(InitialGenManager.waitingForStartup());
                assertTrue(InitialGenManager.startupFailed(level));
                assertFalse(InitialGenManager.releaseStartup(level));
                assertTrue(InitialGenManager.shouldRunInitialGeneration(level));
            } finally {
                InitialGenManager.resetForServerStop();
            }
        });
        inTemporaryWorld(root, level -> {
            InitialGenManager.reserveStartup(level);
            try {
                InitialGenManager.failStartup(old.get());
                assertFalse(InitialGenManager.startupFailed(level));
                assertTrue(InitialGenManager.releaseStartup(level));
            } finally {
                InitialGenManager.resetForServerStop();
            }
        });
    }

    @Test void waitingForStartupRetainsTheCheckpointWhenAPlayerAddsAConnection(@TempDir Path root) throws Exception {
        var previous = new java.util.concurrent.atomic.AtomicReference<net.minecraft.server.level.ServerLevel>();
        inTemporaryWorld(root, level -> {
            previous.set(level);
            InitialGenManager.reserveStartup(level);
            try {
                StructureFileStorage.setStructureConnections(level, List.of(ORIGINAL));
                assertTrue(InitialGenManager.waitingForStartup());
                assertTrue(InitialGenManager.shouldRunInitialGeneration(level));
            } finally {
                InitialGenManager.releaseStartup(level);
            }
        });
        inTemporaryWorld(root, level -> {
            InitialGenManager.reserveStartup(level);
            try {
                assertFalse(InitialGenManager.releaseStartup(previous.get()));
                assertTrue(InitialGenManager.waitingForStartup());
                assertTrue(InitialGenManager.shouldRunInitialGeneration(level));
            } finally {
                InitialGenManager.releaseStartup(level);
            }
        });
    }

    @Test void runtimeRestartRequeuesInterruptedEdgesAndKeepsFinishedOnes(@TempDir Path root) throws Exception {
        var generating = new StructureConnection(VILLAGE, SPAWN, ConnectionStatus.GENERATING);
        var completed = new StructureConnection(WEST, JOIN, ConnectionStatus.COMPLETED);
        inTemporaryWorld(root, level -> StructureFileStorage.setStructureConnections(level, List.of(generating, completed)));
        inTemporaryWorld(root, level -> {
            assertEquals(1, InitialGenManager.downgradeStaleGenerating(level, StructureFileStorage.connectionSnapshot(level).all()));
            assertEquals(0, InitialGenManager.downgradeStaleGenerating(level, StructureFileStorage.connectionSnapshot(level).all()));
            assertEquals(List.of(ORIGINAL, completed), StructureFileStorage.getStructureConnections(level));
        });
    }

    @Test void oldWorldCannotReadOrPublishAfterReopeningTheSameDirectory(@TempDir Path root) throws Exception {
        var previous = new java.util.concurrent.atomic.AtomicReference<net.minecraft.server.level.ServerLevel>();
        var original = road(WEST, JOIN);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoad(level, original);
            previous.set(level);
        });
        inTemporaryWorld(root, level -> {
            assertTrue(RoadShardStorage.loadAll(previous.get()).isEmpty());
            RoadShardStorage.addRoad(previous.get(), road(SPAWN, JOIN));
            assertNull(RoadShardStorage.constructionSnapshot(previous.get()));
            assertEquals(List.of(original), RoadShardStorage.loadAll(level));
            RoadShardStorage.deleteRoad(previous.get(), original);
        });
        inTemporaryWorld(root, level -> assertEquals(List.of(original), RoadShardStorage.loadAll(level)));
    }

    @Test void borrowedRouteRequiresTheValidatedDonorProfileAtCommit(@TempDir Path root) throws Exception {
        var donor = road(WEST, JOIN);
        var branch = road(SPAWN, JOIN);
        var fingerprint = RoadShardStorage.computeFingerprint(donor);
        var raised = new RoadData(donor.width(), donor.roadType(), donor.materials(), donor.slabMaterials(),
                donor.roadSegmentList(), donor.spans(), Collections.nCopies(donor.targetY().size(), 75),
                donor.ownerA2dKey(), donor.ownerB2dKey());
        assertEquals(fingerprint, RoadShardStorage.computeFingerprint(raised));
        inTemporaryWorld(root, level -> {
            var expected = Map.of(fingerprint, donor);
            var batch = List.of(branch);
            RoadShardStorage.addRoad(level, donor);
            RoadShardStorage.deleteRoad(level, donor);
            assertTrue(RoadShardStorage.addRoadsDetailed(level, batch, expected).delivered().isEmpty());
            RoadShardStorage.addRoad(level, raised);
            assertEquals(raised, RoadShardStorage.loadByFingerprint(level, fingerprint));
            assertTrue(RoadShardStorage.addRoadsDetailed(level, batch, expected).delivered().isEmpty());
            assertEquals(List.of(raised), RoadShardStorage.loadAll(level));
            RoadShardStorage.addRoad(level, donor);
            assertFalse(RoadShardStorage.addRoadsDetailed(level, batch, expected).delivered().isEmpty());
        });
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void donorChangeAfterStagingKeepsTheIndependentRoadAndRestagesTheDirectRoute(
            boolean deleted, @TempDir Path root) throws Exception {
        var donor = road(WEST, VILLAGE);
        var raised = new RoadData(donor.width(), donor.roadType(), donor.materials(), donor.slabMaterials(),
                donor.roadSegmentList(), donor.spans(), Collections.nCopies(donor.targetY().size(), 75),
                donor.ownerA2dKey(), donor.ownerB2dKey());
        var option = option(donor);
        var saved = new InitialNetworkAttachment.Candidate(ORIGINAL, option.branch(), option.donor(),
                RoadShardStorage.computeFingerprint(donor), JOIN, 0, 80, donor);
        var direct = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        var branch = road(SPAWN, JOIN);
        var independent = road(NORTH, NORTH.east(80));
        var key = PlannedPathKey.of(ORIGINAL);
        var result = new InitialGenManager.GenResult(key, saved.branch(),
                RoadGenerationService.InitialTaskResult.COMPLETED, branch);
        var receipt = new InitialRoadReceipt(List.of(ORIGINAL), List.of(), Map.of(key, result));
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(ORIGINAL));
            RoadShardStorage.addRoad(level, donor);
            var batch = new InitialRoadBatchPublisher(level, Set.of(), List.of(saved));
            var staged = new ArrayList<List<RoadData>>();
            var input = new ArrayList<>(List.of(direct, branch, independent));
            var published = batch.commitAlternatives(input, List.of(), selected -> {
                receipt.stage(level, selected);
                staged.add(List.copyOf(selected));
                if (staged.size() == 1) {
                    if (deleted) RoadShardStorage.deleteRoad(level, donor);
                    else RoadShardStorage.addRoad(level, raised);
                }
            });
            assertEquals(List.of(List.of(branch, independent), List.of(direct, independent)), staged);
            assertEquals(List.of(direct, independent), published.roads());
            assertTrue(InitialNetworkAttachment.publishedJunctions(List.of(saved), published).isEmpty());
        });
        inTemporaryWorld(root, level -> {
            InitialRoadReceipt.recover(level);
            var savedRoads = RoadShardStorage.loadAll(level);
            assertEquals(deleted ? Set.of(direct, independent) : Set.of(direct, independent, raised),
                    Set.copyOf(savedRoads));
            var connection = StructureFileStorage.getStructureConnections(level).getFirst();
            assertEquals(key, PlannedPathKey.of(connection));
            assertEquals(ConnectionStatus.COMPLETED, connection.status());
        });
    }

    @Test void receiptSkipsBrokenItemsAndRetriesReadFailures(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var road = route(List.of(SPAWN, JOIN, VILLAGE), SPAWN, VILLAGE);
            StructureFileStorage.setStructureConnections(level, List.of(ORIGINAL));
            new InitialRoadReceipt(List.of(ORIGINAL), List.of(), Map.of()).stage(level, List.of(road));
            RoadShardStorage.addRoad(level, road);
            var receipt = FileStoragePathResolver.categoryRoot(level, "initial-generation").resolve("pending-roads.json");
            var contents = Files.readString(receipt);
            Files.delete(receipt);
            Files.createDirectory(receipt);
            assertThrows(java.io.UncheckedIOException.class, () -> InitialRoadReceipt.recover(level));
            assertTrue(Files.isDirectory(receipt));
            Files.delete(receipt);
            Files.writeString(receipt, "[null, {\"from\":\"bad\"}," + contents.substring(1));
            InitialRoadReceipt.recover(level);
            InitialRoadReceipt.recover(level);
            assertFalse(Files.exists(receipt));
            assertEquals(ConnectionStatus.COMPLETED, StructureFileStorage.getStructureConnections(level).getFirst().status());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"noShard", "published", "deleted", "player", "mismatch"})
    void interruptedPublicationRecoversOnlyMatchingUnclaimedRoad(String interruption, @TempDir Path root) throws Exception {
        var remote = new StructureConnection(WEST, JOIN);
        var direct = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        var key = PlannedPathKey.of(ORIGINAL);
        var result = new InitialGenManager.GenResult(key, ORIGINAL, RoadGenerationService.InitialTaskResult.COMPLETED, direct);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(ORIGINAL, remote));
            new InitialRoadReceipt(List.of(ORIGINAL), List.of(), Map.of(key, result)).stage(level, List.of(direct));
            if (interruption.equals("mismatch")) RoadShardStorage.addRoad(level, route(List.of(SPAWN, JOIN, VILLAGE), SPAWN, VILLAGE));
            else if (!interruption.equals("noShard")) RoadShardStorage.addRoad(level, direct);
            if (interruption.equals("deleted")) StructureFileStorage.suppressConnection(level, SPAWN, VILLAGE);
            if (interruption.equals("player")) {
                StructureFileStorage.setStructureConnections(level, List.of(remote));
                StructureFileStorage.addPlayerConnections(level, UUID.randomUUID(), List.of(ORIGINAL), "{}");
            }
        });
        inTemporaryWorld(root, level -> {
            InitialRoadReceipt.recover(level);
            InitialRoadReceipt.recover(level);
            var connections = StructureFileStorage.getStructureConnections(level);
            assertTrue(connections.contains(remote));
            if (interruption.equals("deleted")) assertEquals(List.of(remote), connections);
            else {
                var status = interruption.equals("published") ? ConnectionStatus.COMPLETED : ConnectionStatus.PLANNED;
                assertTrue(connections.contains(new StructureConnection(VILLAGE, SPAWN, status)));
            }
            assertEquals(interruption.equals("noShard") ? 0 : 1, RoadShardStorage.loadAll(level).size());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"提交前反向", "重开前反向", "玩家反向接管", "同列改层", "已重新排程"})
    void receiptMatchesOnlyTheCurrentUndirectedPendingEdge(String change, @TempDir Path root) throws Exception {
        var reversed = new StructureConnection(SPAWN, VILLAGE);
        var current = switch (change) {
            case "同列改层" -> new StructureConnection(SPAWN.above(8), VILLAGE.above(8));
            case "已重新排程" -> new StructureConnection(SPAWN, VILLAGE, ConnectionStatus.GENERATING);
            default -> reversed;
        };
        var road = route(List.of(SPAWN, JOIN, VILLAGE), SPAWN, VILLAGE);
        inTemporaryWorld(root, level -> {
            var before = change.equals("提交前反向") ? reversed : ORIGINAL;
            StructureFileStorage.setStructureConnections(level, List.of(before));
            new InitialRoadReceipt(List.of(ORIGINAL), List.of(), Map.of()).stage(level, List.of(road));
            RoadShardStorage.addRoad(level, road);
            if (change.equals("玩家反向接管")) {
                StructureFileStorage.setStructureConnections(level, List.of());
                StructureFileStorage.addPlayerConnections(level, UUID.randomUUID(), List.of(current), "{}");
            } else StructureFileStorage.setStructureConnections(level, List.of(current));
        });
        inTemporaryWorld(root, level -> {
            InitialRoadReceipt.recover(level);
            InitialRoadReceipt.recover(level);
            var expected = switch (change) {
                case "提交前反向", "重开前反向" -> new StructureConnection(SPAWN, VILLAGE, ConnectionStatus.COMPLETED);
                default -> current;
            };
            assertEquals(List.of(expected), StructureFileStorage.getStructureConnections(level));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptedBranchRestoresItsActualEndpointsAndSupplement(boolean claimed, @TempDir Path root) throws Exception {
        var main = new StructureConnection(WEST, VILLAGE);
        var branch = new StructureConnection(SPAWN, JOIN);
        var roads = List.of(road(WEST, VILLAGE), road(SPAWN, JOIN));
        var key = PlannedPathKey.of(ORIGINAL);
        var result = new InitialGenManager.GenResult(key, branch, RoadGenerationService.InitialTaskResult.COMPLETED, roads.getLast());
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(ORIGINAL));
            new InitialRoadReceipt(List.of(ORIGINAL), List.of(main), Map.of(key, result)).stage(level, roads);
            RoadShardStorage.addRoads(level, roads);
            if (claimed) StructureFileStorage.addPlayerConnections(level, UUID.randomUUID(), List.of(branch), "{}");
        });
        inTemporaryWorld(root, level -> {
            InitialRoadReceipt.recover(level);
            var settledMain = new StructureConnection(WEST, VILLAGE, ConnectionStatus.COMPLETED);
            var settledBranch = new StructureConnection(SPAWN, JOIN, ConnectionStatus.COMPLETED);
            assertEquals(claimed ? List.of(ORIGINAL, branch, settledMain) : List.of(settledBranch, settledMain),
                    StructureFileStorage.getStructureConnections(level));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void supplementPublicationAndRecoveryAgreeOnTheDeliveredLayer(boolean gap, @TempDir Path root) throws Exception {
        var lower = new StructureConnection(VILLAGE, WEST);
        var upper = new StructureConnection(WEST.above(20), VILLAGE.above(20));
        var supplements = List.of(upper, lower);
        var direct = road(WEST, VILLAGE);
        var delivered = gap ? new RoadData(3, 0, List.of(), List.of(), direct.roadSegmentList(),
                List.of(new RoadSpan(WEST.east(18), WEST.east(24), SpanType.PROTECTED_GAP)), direct.targetY(),
                direct.ownerA2dKey(), direct.ownerB2dKey()) : direct;
        var status = gap ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.COMPLETED;
        var expected = List.of(new StructureConnection(VILLAGE, WEST, status));
        inTemporaryWorld(root, level -> {
            var roads = List.of(delivered);
            new InitialRoadReceipt(List.of(), supplements, Map.of()).stage(level, roads);
            var published = InitialRoadBatchPublisher.commit(level, new ArrayList<>(roads));
            var batch = new InitialRoadGenerationCoordinator.PublishedBatch(List.of(), Map.of(), published, supplements, Map.of());
            var current = new ArrayList<StructureConnection>();
            assertEquals(1, InitialPlanLifecycleOps.applyBatch(level, current, batch).size());
            assertEquals(expected, current);
            assertTrue(InitialPlanLifecycleOps.applyBatch(level, current, batch).isEmpty());
        });
        inTemporaryWorld(root, level -> {
            InitialRoadReceipt.recover(level);
            assertEquals(expected, StructureFileStorage.getStructureConnections(level));
        });
    }

    @Test void recoveryPreservesHeightsOutsideThePackedPositionRange(@TempDir Path root) throws Exception {
        var lower = new StructureConnection(WEST, VILLAGE);
        var upper = new StructureConnection(VILLAGE.above(4096), WEST.above(4096));
        var direct = road(WEST, VILLAGE);
        var raised = new RoadData(3, 0, List.of(), List.of(), direct.roadSegmentList(), List.of(),
                Collections.nCopies(direct.targetY().size(), upper.from().getY()), direct.ownerA2dKey(), direct.ownerB2dKey());
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(lower, upper));
            new InitialRoadReceipt(List.of(upper), List.of(), Map.of()).stage(level, List.of(raised));
            RoadShardStorage.addRoad(level, raised);
        });
        inTemporaryWorld(root, level -> {
            InitialRoadReceipt.recover(level);
            var completed = new StructureConnection(upper.from(), upper.to(), ConnectionStatus.COMPLETED);
            assertEquals(List.of(lower, completed), StructureFileStorage.getStructureConnections(level));
        });
    }

    @Test void savedNetworkQueuesBothSpawnAndRemoteChunksOnceAfterReopening(@TempDir Path root) throws Exception {
        var spawnRoad = road(SPAWN, JOIN);
        var remote = road(SPAWN.east(4096), JOIN.east(4096));
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(spawnRoad, remote));
            RoadShardStorage.flushAll(level);
        });
        inTemporaryWorld(root, level -> {
            RoadShardStorage.preload(level);
            var keys = RoadShardStorage.constructionSnapshot(level).constructionChunkKeys();
            assertTrue(keys.contains(new ChunkPos(SPAWN).toLong()));
            assertTrue(keys.contains(new ChunkPos(SPAWN.east(4096)).toLong()));
            assertEquals(keys.size(), DeferredInitialRoadConstructionService.enqueueAllStoredRoadChunks(level));
            assertEquals(keys.size(), DeferredInitialRoadConstructionService.enqueueAllStoredRoadChunks(level));
            var queue = DeferredInitialRoadConstructionService.queue(level);
            assertEquals(keys.size(), queue.size());
            var queued = new HashSet<Long>();
            while (!queue.isEmpty()) {
                var chunks = queue.select(key -> DeferredChunkQueue.Probe.BUILDABLE).build();
                assertFalse(chunks.isEmpty());
                queued.addAll(chunks);
                queue.settle(chunks, Set.copyOf(chunks), key -> true);
            }
            assertEquals(keys, queued);
        });
    }

    @Test void emptyNetworkDoesNotInventAConstructionChunk(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            RoadShardStorage.preload(level);
            assertEquals(0, DeferredInitialRoadConstructionService.enqueueAllStoredRoadChunks(level));
            assertTrue(DeferredInitialRoadConstructionService.queue(level).isEmpty());
        });
    }

    @Test void settledSpawnRouteCannotExcludePlannedRemoteRoadsOnResume() {
        var first = new StructureConnection(SPAWN, VILLAGE, ConnectionStatus.COMPLETED);
        var remote = new StructureConnection(JOIN, WEST);
        var last = new StructureConnection(JOIN, NORTH);
        var failed = new StructureConnection(SPAWN, WEST, ConnectionStatus.FAILED);
        var pending = InitialGenManager.filterPlanned(List.of(first, remote, failed, last));
        var existing = new SpawnFirstRoutes(List.of(), pending, true);
        assertEquals(List.of(remote, last), existing.ordered(pending));
        assertTrue(InitialGenManager.filterPlanned(List.of(first, failed)).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"接通", "主路断开", "高架跨越", "保护缺口", "未提交", "已删除"})
    void reloadRechecksTheActualPavementFromSpawnToTheVillageBoundary(String variant, @TempDir Path root)
            throws Exception {
        var branch = road(SPAWN, JOIN);
        var donor = road(WEST, VILLAGE.west(16), WEST, VILLAGE);
        var spans = switch (variant) {
            case "主路断开" -> List.of(new RoadSpan(JOIN.east(10), JOIN.east(25), SpanType.NETWORK_REUSE));
            case "保护缺口" -> List.of(new RoadSpan(JOIN.west(18), JOIN.west(12), SpanType.PROTECTED_GAP));
            default -> List.<RoadSpan>of();
        };
        var heights = variant.equals("高架跨越") ? Collections.nCopies(donor.roadSegmentList().size(), 99) : donor.targetY();
        var actual = new RoadData(3, 0, List.of(), List.of(), donor.roadSegmentList(), spans,
                heights, donor.ownerA2dKey(), donor.ownerB2dKey());
        var pending = new StructureConnection(NORTH, WEST);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addStructures(level, List.of(new StructureInfo(VILLAGE, "minecraft:village_plains")),
                    StructureFileStorage.SOURCE_PREDICTED);
            RoadShardStorage.addRoads(level, List.of(branch, actual));
            StructureFileStorage.setStructureConnections(level, List.of(pending,
                    new StructureConnection(SPAWN.atY(0), JOIN.atY(0), ConnectionStatus.COMPLETED),
                    new StructureConnection(WEST, VILLAGE, variant.equals("未提交") ? ConnectionStatus.FAILED : ConnectionStatus.COMPLETED)));
            if (variant.equals("已删除")) StructureFileStorage.suppressConnection(level, WEST, VILLAGE);
        });
        inTemporaryWorld(root, level -> {
            var saved = StructureFileStorage.getStructureConnections(level);
            // 一条边有保护缺口时，只要分支仍能从缺口外的铺面接到村庄，整网仍然连通。
            boolean connected = variant.equals("接通") || variant.equals("保护缺口");
            assertEquals(connected, SpawnFirstRoutes.connected(level, saved, List.of()));
            var selected = SpawnFirstRoutes.select(level, List.of(pending), saved);
            assertEquals(connected, selected.connected());
            assertEquals(connected ? List.of(pending) : List.of(), selected.remaining());
            assertEquals(connected, SpawnFirstRoutes.preselect(level, List.of(pending), saved).connected());
        });
    }

    @Test void reloadAlsoRecognizesTheVillageBranchWhenSpawnOwnsTheDonor(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addStructures(level, List.of(new StructureInfo(VILLAGE, "minecraft:village_plains")),
                    StructureFileStorage.SOURCE_PREDICTED);
            RoadShardStorage.addRoads(level, List.of(road(NORTH, SPAWN), road(VILLAGE, JOIN)));
            StructureFileStorage.setStructureConnections(level, List.of(
                    new StructureConnection(NORTH, SPAWN, ConnectionStatus.COMPLETED),
                    new StructureConnection(VILLAGE, JOIN, ConnectionStatus.COMPLETED)));
        });
        inTemporaryWorld(root, level -> assertTrue(SpawnFirstRoutes.connected(level,
                StructureFileStorage.getStructureConnections(level), List.of())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"正常", "村界收口", "缺少起点", "悬空", "借道缺主路", "上下两层", "同层两段"})
    void spawnReleaseRequiresContinuousStoredPavement(String variant, @TempDir Path root) throws Exception {
        var middle = SPAWN.east(48);
        var village = SPAWN.east(96);
        var two = variant.endsWith("两层") || variant.endsWith("两段");
        var start = variant.equals("缺少起点") ? SPAWN.east(24) : SPAWN;
        var end = variant.equals("村界收口") ? village.west(16) : village;
        var last = road(two ? middle : start, end, two ? middle : SPAWN, village);
        var heights = variant.equals("悬空") || variant.equals("上下两层")
                ? Collections.nCopies(last.roadSegmentList().size(), 91) : last.targetY();
        var spans = variant.equals("借道缺主路")
                ? List.of(new RoadSpan(SPAWN.east(30), SPAWN.east(50), SpanType.NETWORK_REUSE)) : List.<RoadSpan>of();
        var approach = new RoadData(3, 0, List.of(), List.of(), last.roadSegmentList(), spans,
                heights, last.ownerA2dKey(), last.ownerB2dKey());
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addStructures(level, List.of(new StructureInfo(village, "minecraft:village_plains")),
                    StructureFileStorage.SOURCE_PREDICTED);
            RoadShardStorage.addRoads(level, two ? List.of(road(SPAWN, middle), approach) : List.of(approach));
            var exit = new StructureConnection((two ? middle : SPAWN).atY(0), village.atY(0), ConnectionStatus.COMPLETED);
            var entry = new StructureConnection(SPAWN.atY(0), middle.atY(0), ConnectionStatus.COMPLETED);
            StructureFileStorage.setStructureConnections(level, two ? List.of(entry, exit) : List.of(exit));
        });
        inTemporaryWorld(root, level -> {
            var connections = StructureFileStorage.getStructureConnections(level);
            boolean accessible = Set.of("正常", "村界收口", "同层两段").contains(variant);
            var pending = List.of(new StructureConnection(SPAWN.south(1500), village.south(1500)));
            assertEquals(accessible, SpawnFirstRoutes.connected(level, connections, List.of()));
            assertEquals(accessible, SpawnFirstRoutes.preselect(level, pending, connections).connected());
            assertEquals(accessible, SpawnFirstRoutes.select(level, pending, connections).connected());
            var published = new PublishedPavement(level, connections);
            assertEquals(accessible, published.connects(village.atY(0), SPAWN.atY(0)));
            assertFalse(published.connects(SPAWN.atY(0), village.atY(98)));
            assertFalse(published.connects(village.atY(98), SPAWN.atY(0)));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void branchesUseTwoDifferentInteriorStationsOfTheSameMainRoad(boolean includeMain, @TempDir Path root)
            throws Exception {
        var other = JOIN.east(32);
        var goal = other.north(64);
        var roads = new ArrayList<>(List.of(road(SPAWN, JOIN), road(goal, other)));
        if (includeMain) roads.add(road(WEST, VILLAGE));
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addStructures(level, List.of(new StructureInfo(goal, "minecraft:village_plains")),
                    StructureFileStorage.SOURCE_PREDICTED);
            RoadShardStorage.addRoads(level, roads);
            StructureFileStorage.setStructureConnections(level, roads.stream().map(r -> new StructureConnection(
                    PlanningUtils.posFrom2dKey(r.ownerA2dKey()), PlanningUtils.posFrom2dKey(r.ownerB2dKey()),
                    ConnectionStatus.COMPLETED)).toList());
        });
        inTemporaryWorld(root, level -> {
            var saved = StructureFileStorage.getStructureConnections(level);
            assertEquals(includeMain, walkFromSpawn(RoadShardStorage.loadAll(level)).contains(goal));
            assertEquals(includeMain, SpawnFirstRoutes.connected(level, saved, List.of()));
            var pending = List.of(new StructureConnection(SPAWN.south(1500), goal.south(1500)));
            var split = SpawnFirstRoutes.preselect(level, pending, saved);
            assertEquals(includeMain, split.connected());
            assertEquals(includeMain ? pending : List.of(), split.remaining());
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void threeApproachesStillReachSpawnWhenAnOtherwiseValidDonorLosesItsFarEnd(
            boolean clipped, @TempDir Path root) throws Exception {
        var donor = road(WEST, VILLAGE);
        var actual = clipped ? road(WEST, VILLAGE.west(16), WEST, VILLAGE) : donor;
        var direct = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        var option = option(donor);
        var branch = road(SPAWN, JOIN);
        var northern = route(List.of(NORTH, NORTH.east(80), VILLAGE), NORTH, VILLAGE);
        var result = new InitialGenManager.GenResult(PlannedPathKey.of(ORIGINAL), option.branch(),
                RoadGenerationService.InitialTaskResult.COMPLETED, branch);
        inTemporaryWorld(root, level -> {
            assertEquals(SPAWN, level.getSharedSpawnPos());
            var batch = new InitialRoadBatchPublisher(level, Set.of(), List.of(option));
            var input = new ArrayList<>(List.of(actual, direct, branch, northern));
            var published = batch.commitAlternatives(input);
            assertEquals(3, published.roads().size());
            assertTrue(published.roads().contains(clipped ? direct : branch));
            var connection = InitialPlanLifecycleOps.settledConnection(ORIGINAL, result, option, published);
            assertEquals(ConnectionStatus.COMPLETED, connection.status());
            assertTrue(PlanningUtils.sameEdge(clipped ? ORIGINAL : option.branch(), connection));
            StructureFileStorage.setStructureConnections(level, List.of(connection,
                    new StructureConnection(WEST, VILLAGE, ConnectionStatus.COMPLETED),
                    new StructureConnection(NORTH, VILLAGE, ConnectionStatus.COMPLETED)));
        });
        inTemporaryWorld(root, level -> {
            var roads = RoadShardStorage.loadAll(level);
            assertEquals(3, roads.size());
            assertTrue(roads.contains(clipped ? direct : branch));
            assertFalse(roads.contains(clipped ? branch : direct));
            var reloaded = StructureFileStorage.getStructureConnections(level);
            assertEquals(3, reloaded.size());
            assertTrue(reloaded.stream().anyMatch(edge -> edge.status() == ConnectionStatus.COMPLETED
                    && PlanningUtils.sameEdge(edge, clipped ? ORIGINAL : option.branch())));
            var reached = walkFromSpawn(roads);
            assertTrue(reached.contains(VILLAGE));
            assertTrue(reached.contains(NORTH));
            if (!clipped) assertTrue(reached.contains(WEST));
        });
    }

    @Test void nearSeamAloneCannotReplaceAStoredSpawnRoad(@TempDir Path root) throws Exception {
        var donor = road(WEST, VILLAGE.west(16), WEST, VILLAGE);
        var original = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        var clipped = road(SPAWN, JOIN, SPAWN, VILLAGE);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(donor, original));
            assertFalse(RoadShardStorage.commitJunction(level, donor, original, donor, clipped));
        });
        inTemporaryWorld(root, level -> {
            var roads = RoadShardStorage.loadAll(level);
            assertTrue(roads.contains(original));
            assertFalse(roads.contains(clipped));
            assertTrue(walkFromSpawn(roads).contains(VILLAGE));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingSpawnApproachKeepsTheProtectedOriginalOrReportsFailure(boolean keepOriginal, @TempDir Path root)
            throws Exception {
        var donor = road(WEST, VILLAGE);
        var option = option(donor);
        var branch = road(SPAWN.north(12), JOIN, SPAWN, JOIN);
        var direct = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        var gap = new RoadSpan(SPAWN.east(18), SPAWN.east(36), SpanType.PROTECTED_GAP);
        var interrupted = new RoadData(3, 0, List.of(), List.of(), direct.roadSegmentList(), List.of(gap),
                direct.targetY(), direct.ownerA2dKey(), direct.ownerB2dKey());
        var result = new InitialGenManager.GenResult(PlannedPathKey.of(ORIGINAL), option.branch(),
                RoadGenerationService.InitialTaskResult.COMPLETED, branch);
        inTemporaryWorld(root, level -> {
            var batch = new InitialRoadBatchPublisher(level, Set.of(), List.of(option));
            var input = new ArrayList<>(List.of(donor, branch));
            if (keepOriginal) input.add(interrupted);
            var published = batch.commitAlternatives(input);
            assertFalse(published.roads().contains(branch));
            assertTrue(InitialNetworkAttachment.publishedJunctions(List.of(option), published).isEmpty());
            var connection = InitialPlanLifecycleOps.settledConnection(ORIGINAL, result, option, published);
            assertEquals(ORIGINAL.from(), connection.from());
            assertEquals(ORIGINAL.to(), connection.to());
            assertEquals(keepOriginal ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.FAILED, connection.status());
            StructureFileStorage.setStructureConnections(level, List.of(connection));
        });
        inTemporaryWorld(root, level -> {
            assertEquals(keepOriginal ? List.of(donor, interrupted) : List.of(donor), RoadShardStorage.loadAll(level));
            var saved = StructureFileStorage.getStructureConnections(level).getFirst();
            assertEquals(keepOriginal ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.FAILED, saved.status());
            assertEquals(PlannedPathKey.of(ORIGINAL), PlannedPathKey.of(saved));
        });
    }

    @Test void deletedSavedDonorCannotSupportAShortcutAtPublication(@TempDir Path root) throws Exception {
        var donor = road(WEST, VILLAGE);
        var option = option(donor);
        var saved = new InitialNetworkAttachment.Candidate(ORIGINAL, option.branch(), option.donor(),
                RoadShardStorage.computeFingerprint(donor), JOIN, 0, 80, donor);
        var direct = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoad(level, donor);
            StructureFileStorage.suppressConnection(level, WEST, VILLAGE);
            var batch = new InitialRoadBatchPublisher(level, Set.of(), List.of(saved));
            var published = batch.commitAlternatives(new ArrayList<>(List.of(direct, road(SPAWN, JOIN))));
            assertEquals(List.of(direct), published.roads());
        });
        inTemporaryWorld(root, level -> assertTrue(RoadShardStorage.loadAll(level).contains(direct)));
    }

    @Test void aStoredSecondaryCannotLeaveAnotherBorrowerWithoutPavement(@TempDir Path root) throws Exception {
        var donor = road(WEST, VILLAGE);
        var original = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        var shorter = road(SPAWN, JOIN, SPAWN, VILLAGE);
        var shared = road(SPAWN, SPAWN.east(64));
        var base = road(SPAWN.east(20), SPAWN.east(56));
        var reuse = new RoadSpan(SPAWN.east(26), SPAWN.east(48), SpanType.NETWORK_REUSE);
        var dependent = new RoadData(3, 0, List.of(), List.of(), base.roadSegmentList(), List.of(reuse),
                base.targetY(), base.ownerA2dKey(), base.ownerB2dKey());
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(donor, original, dependent));
            assertFalse(RoadShardStorage.commitJunction(level, donor, original, donor, shorter));
        });
        inTemporaryWorld(root, level -> {
            var roads = RoadShardStorage.loadAll(level);
            assertTrue(roads.contains(original));
            assertTrue(walkFromSpawn(roads).contains(SPAWN.east(36)));
            // 另一条同高道路接替原路的铺面后，允许相同的改线。
            RoadShardStorage.addRoad(level, shared);
            assertTrue(RoadShardStorage.commitJunction(level, donor, original, donor, shorter));
        });
        inTemporaryWorld(root, level -> {
            var roads = RoadShardStorage.loadAll(level);
            assertTrue(roads.contains(shorter));
            assertTrue(roads.contains(shared));
            assertTrue(roads.contains(dependent));
            assertTrue(walkFromSpawn(roads).contains(VILLAGE));
        });
    }

    @Test void automaticAttachmentNeedsTheOtherEndpointAndAllowsALongDetour(@TempDir Path root) throws Exception {
        var candidate = road(SPAWN, JOIN);
        var detour = route(List.of(JOIN, JOIN.north(112), VILLAGE.north(112), VILLAGE), JOIN, VILLAGE);
        inTemporaryWorld(root, level -> {
            assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, candidate));
            var high = new RoadData(3, 0, List.of(), List.of(), detour.roadSegmentList(), List.of(),
                    Collections.nCopies(detour.roadSegmentList().size(), 124), detour.ownerA2dKey(), detour.ownerB2dKey());
            RoadShardStorage.addRoad(level, high);
            assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, candidate));
            var elevated = new RoadData(3, 0, List.of(), List.of(), candidate.roadSegmentList(), List.of(),
                    Collections.nCopies(candidate.roadSegmentList().size(), 124), candidate.ownerA2dKey(), candidate.ownerB2dKey());
            assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level,
                    new StructureConnection(SPAWN.atY(0), VILLAGE.atY(0)), elevated));
            for (var type : List.of(SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE)) {
                var gap = new RoadSpan(JOIN.north(16), JOIN.north(24), type);
                var interrupted = new RoadData(3, 0, List.of(), List.of(), detour.roadSegmentList(), List.of(gap),
                        detour.targetY(), detour.ownerA2dKey(), detour.ownerB2dKey());
                RoadShardStorage.addRoad(level, interrupted);
                assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, candidate));
            }
            RoadShardStorage.addRoad(level, detour);
            assertTrue(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, candidate));
        });
    }

    @Test void villageEntranceRequiresRegisteredVillageAndAnActualRouteToItsBoundary(@TempDir Path root)
            throws Exception {
        var access = road(SPAWN, JOIN);
        var approach = road(WEST, VILLAGE.west(16), WEST, VILLAGE);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoad(level, approach);
            assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, access));
            StructureFileStorage.addStructures(level, List.of(new StructureInfo(VILLAGE, "minecraft:village_plains")),
                    StructureFileStorage.SOURCE_PREDICTED);
            assertTrue(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, access));
            assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, road(SPAWN, JOIN.south(6))));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reloadHonorsSuppressionAndPlayerOwnershipBeforeRegistryRecovery(boolean player, @TempDir Path root)
            throws Exception {
        var donor = road(WEST, VILLAGE);
        var option = option(donor);
        var direct = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        inTemporaryWorld(root, level -> {
            if (player) StructureFileStorage.addPlayerConnections(level, UUID.randomUUID(), List.of(ORIGINAL), "{}");
            else StructureFileStorage.suppressConnection(level, SPAWN, VILLAGE);
        });
        inTemporaryWorld(root, level -> {
            assertFalse(InitialNetworkAttachment.allowsAutomaticReplacement(level, ORIGINAL));
            var batch = new InitialRoadBatchPublisher(level, Set.of(), List.of(option));
            var input = new ArrayList<>(List.of(donor, direct, road(SPAWN, JOIN)));
            batch.commitAlternatives(input);
        });
        inTemporaryWorld(root, level -> {
            assertEquals(player ? List.of(donor, direct) : List.of(donor), RoadShardStorage.loadAll(level));
            assertEquals(player ? List.of(ORIGINAL) : List.of(), StructureFileStorage.getStructureConnections(level));
        });
    }

    private static InitialNetworkAttachment.Candidate option(RoadData donor) {
        var branch = new StructureConnection(SPAWN.atY(0), JOIN.atY(0));
        return new InitialNetworkAttachment.Candidate(ORIGINAL, branch, InitialPlanLifecycleOps.ownerKey(donor),
                0, JOIN, 0, 80, donor);
    }

    static RoadData road(BlockPos from, BlockPos to) {
        return road(from, to, from, to);
    }

    private static RoadData road(BlockPos from, BlockPos to, BlockPos ownerA, BlockPos ownerB) {
        return route(List.of(from, to), ownerA, ownerB);
    }

    private static RoadData route(List<BlockPos> turns, BlockPos ownerA, BlockPos ownerB) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 1; i < turns.size(); i++) {
            var start = turns.get(i - 1);
            var end = turns.get(i);
            int dx = Integer.compare(end.getX(), start.getX());
            int dz = Integer.compare(end.getZ(), start.getZ());
            for (var point = start; ; point = point.offset(dx, 0, dz)) {
                if (i == 1 || !point.equals(start)) {
                    stations.add(new RoadSegmentPlacement(point, List.of(point.offset(-dz, 0, dx), point,
                            point.offset(dz, 0, -dx))));
                }
                if (point.equals(end)) break;
            }
        }
        return new RoadData(3, 0, List.of(), List.of(), stations, List.of(), Collections.nCopies(stations.size(), 68),
                PlanningUtils.pos2dKey(ownerA), PlanningUtils.pos2dKey(ownerB));
    }

    /** 独立于生产并查集，从重读的三格宽平地铺面作四邻域逐格搜索，拒绝借道站自证接通。 */
    private static Set<BlockPos> walkFromSpawn(List<RoadData> roads) {
        var surface = new HashSet<BlockPos>();
        for (var road : roads) {
            var mask = ConstructionSpanMasks.of(road, 0);
            for (int i = 0; i < mask.size(); i++) {
                if (mask.protectedGapAt(i) || mask.networkReuseAt(i)) continue;
                for (var cell : road.roadSegmentList().get(i).positions()) surface.add(cell.atY(road.targetY().get(i)));
            }
        }
        assertTrue(surface.contains(SPAWN));
        var reached = new HashSet<BlockPos>();
        var pending = new ArrayDeque<BlockPos>();
        pending.add(SPAWN);
        while (!pending.isEmpty()) {
            var here = pending.removeFirst();
            if (!reached.add(here)) continue;
            for (var next : List.of(here.north(), here.south(), here.east(), here.west())) {
                if (surface.contains(next)) pending.add(next);
            }
        }
        return reached;
    }
}
