/* 文件职责：核对续建批次退避、玩家窗口隔离以及手绘接管后的自动归属。 */
package net.shiroha233.roadweaver.generation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureLocationData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.persistence.files.FileStoragePathResolver;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static net.shiroha233.roadweaver.generation.RoadCommitReplayTest.inTemporaryWorld;
import static org.junit.jupiter.api.Assertions.*;

class InitialContinuationTest {
    @Test void finalMissingInputPublicationReactivatesTheSameBatchAndItsContinuation(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(NEAR, FAR));
            publishFailures(level, Map.of(NEAR, RouteFailureScope.Reason.MISSING_INPUT,
                    FAR, RouteFailureScope.Reason.NO_FEASIBLE));
            assertTrue(StructureFileStorage.connectionSnapshot(level).active().isEmpty());
            var owned = Set.of(PlannedPathKey.of(NEAR), PlannedPathKey.of(FAR));
            assertTrue(StructureFileStorage.hasPendingInputFailures(level, owned),
                    "续建必须保留已结案但仍有恢复额度的原边");
            assertTrue(StructureFileStorage.reactivateMissingInputFailures(level, 0).isEmpty(), "未到期时保留退避");
            assertEquals(List.of(NEAR), StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE));
            assertEquals(List.of(NEAR), InitialRoadContinuation.remaining(owned,
                    StructureFileStorage.connectionSnapshot(level).active(), InitialNetworkAttachment.automaticEdges(level)));
            assertEquals(ConnectionStatus.FAILED, StructureFileStorage.getStructureConnections(level).getLast().status());
            assertFalse(StructureFileStorage.hasPendingInputFailures(level, owned));
        });
    }

    @Test void reopeningPreservesCooldownAndAllThreeAutomaticRecoveryAttempts(@TempDir Path root) throws Exception {
        for (int attempt = 0; attempt < 4; attempt++) {
            int current = attempt;
            inTemporaryWorld(root, level -> {
                if (current == 0) StructureFileStorage.setStructureConnections(level, List.of(NEAR));
                publishFailures(level, Map.of(NEAR, RouteFailureScope.Reason.MISSING_INPUT));
            });
            inTemporaryWorld(root, level -> {
                assertEquals(ConnectionStatus.FAILED, StructureFileStorage.getStructureConnections(level).getFirst().status());
                assertTrue(StructureFileStorage.reactivateMissingInputFailures(level, 0).isEmpty());
                var recovered = StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE);
                assertEquals(current < 3 ? List.of(NEAR) : List.of(), recovered,
                        "恢复额度必须随连接落盘，重进不能无限重置次数");
                assertEquals(current < 3, StructureFileStorage.connectionSnapshot(level).active().contains(NEAR));
            });
        }
    }

    @Test void provenBuildingGeometryBudgetsAndUnknownFailuresDoNotBecomeInputRetries(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            for (var reason : RouteFailureScope.Reason.values()) {
                if (reason == RouteFailureScope.Reason.MISSING_INPUT) continue;
                StructureFileStorage.setStructureConnections(level, List.of(NEAR));
                publishFailures(level, Map.of(NEAR, reason));
                assertTrue(StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE).isEmpty(), reason.name());
                assertEquals(ConnectionStatus.FAILED, StructureFileStorage.getStructureConnections(level).getFirst().status());
            }
        });
    }

    @Test void newPermanentFailureClearsAnEarlierTemporaryRecovery(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(NEAR));
            publishFailures(level, Map.of(NEAR, RouteFailureScope.Reason.MISSING_INPUT));
            assertEquals(List.of(NEAR), StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE));
            publishFailures(level, Map.of(NEAR, RouteFailureScope.Reason.NO_FEASIBLE));
            assertTrue(StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE).isEmpty());
            assertFalse(StructureFileStorage.hasPendingInputFailures(level, Set.of(PlannedPathKey.of(NEAR))));
        });
    }

    @Test void inputRetriesUseFullThreeDimensionalUndirectedEdges(@TempDir Path root) throws Exception {
        var upper = new StructureConnection(NEAR.to().above(20), NEAR.from().above(20));
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(NEAR, upper));
            publishFailures(level, Map.of(NEAR, RouteFailureScope.Reason.NO_FEASIBLE,
                    upper, RouteFailureScope.Reason.MISSING_INPUT));
            var reversed = new StructureConnection(upper.to(), upper.from());
            assertTrue(StructureFileStorage.hasPendingInputFailures(level, Set.of(PlannedPathKey.of(reversed))));
            assertFalse(StructureFileStorage.hasPendingInputFailures(level, Set.of(PlannedPathKey.of(NEAR))));
            assertEquals(List.of(upper), StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE));
        });
    }

    @Test void highWorldRecoveryKeysAndBudgetsStayIndependentAcrossReentryAndReversal(@TempDir Path root) throws Exception {
        var low = new StructureConnection(NEAR.from().atY(2048), NEAR.to().atY(2048));
        var high = new StructureConnection(NEAR.to().atY(4096), NEAR.from().atY(4096));
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(low, high));
            publishFailures(level, Map.of(low, RouteFailureScope.Reason.MISSING_INPUT,
                    high, RouteFailureScope.Reason.MISSING_INPUT));
        });
        for (int attempt = 0; attempt < 4; attempt++) {
            int current = attempt;
            inTemporaryWorld(root, level -> {
                var recovered = StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE);
                assertEquals(current < 3 ? Set.of(PlannedPathKey.of(low), PlannedPathKey.of(high)) : Set.of(PlannedPathKey.of(high)),
                        recovered.stream().map(PlannedPathKey::of).collect(java.util.stream.Collectors.toSet()));
                if (current < 3) {
                    var reversedLow = new StructureConnection(low.to(), low.from());
                    var failed = new StructureConnection(reversedLow.from(), reversedLow.to(), ConnectionStatus.FAILED);
                    assertEquals(failed, StructureFileStorage.updateStructureConnectionResult(level, low, failed, true,
                            ConnectionStatus.PLANNED));
                }
                if (current == 1) {
                    StructureFileStorage.updateStructureConnection(level, high,
                            new StructureConnection(high.from(), high.to(), ConnectionStatus.FAILED), ConnectionStatus.PLANNED);
                    StructureFileStorage.updateStructureConnection(level, high, high, ConnectionStatus.FAILED);
                }
                StructureFileStorage.updateStructureConnectionResult(level, high,
                        new StructureConnection(high.from(), high.to(), ConnectionStatus.FAILED), true, ConnectionStatus.PLANNED);
            });
        }
    }

    @Test void deletedAndResubmittedPlayerEdgesDoNotInheritAnAutomaticRetry(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(NEAR));
            publishFailures(level, Map.of(NEAR, RouteFailureScope.Reason.MISSING_INPUT));
            StructureFileStorage.suppressConnection(level, NEAR.from(), NEAR.to());
            assertTrue(StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE).isEmpty());
            StructureFileStorage.allowConnection(level, NEAR.from(), NEAR.to());
            assertEquals(List.of(NEAR), StructureFileStorage.addPlayerConnections(level, UUID.randomUUID(), List.of(NEAR), "{}"));
            var failed = new StructureConnection(NEAR.from(), NEAR.to(), ConnectionStatus.FAILED);
            assertEquals(failed, StructureFileStorage.updateStructureConnection(level, NEAR, failed, ConnectionStatus.PLANNED));
            assertTrue(StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE).isEmpty());
            assertTrue(InitialRoadContinuation.remaining(Set.of(PlannedPathKey.of(NEAR)),
                    List.of(NEAR), InitialNetworkAttachment.automaticEdges(level)).isEmpty(),
                    "玩家接管后的连接不得被原自动批次重新认领");
        });
    }

    @Test void explicitReplanGetsANewRecoveryBudgetAndRuntimeSettlementUsesTheSameState(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(NEAR));
            for (int attempt = 0; attempt < 4; attempt++) {
                var generating = new StructureConnection(NEAR.from(), NEAR.to(), ConnectionStatus.GENERATING);
                assertEquals(generating, StructureFileStorage.updateStructureConnection(level, NEAR, generating, ConnectionStatus.PLANNED));
                var failed = new StructureConnection(NEAR.from(), NEAR.to(), ConnectionStatus.FAILED);
                assertEquals(failed, StructureFileStorage.updateStructureConnectionResult(level, generating, failed, true,
                        ConnectionStatus.GENERATING));
                assertEquals(attempt < 3 ? List.of(NEAR) : List.of(),
                        StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE));
            }
            StructureFileStorage.setStructureConnections(level, List.of(NEAR));
            publishFailures(level, Map.of(NEAR, RouteFailureScope.Reason.MISSING_INPUT));
            assertEquals(List.of(NEAR), StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE));
        });
    }

    @Test void oldStateWithoutInputRetryFieldsKeepsPermanentFailuresSettled(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> StructureFileStorage.setStructureConnections(level,
                List.of(new StructureConnection(NEAR.from(), NEAR.to(), ConnectionStatus.FAILED))));
        Path path;
        try (var files = java.nio.file.Files.walk(root)) {
            path = files.filter(file -> file.getFileName().toString().equals("state.json")).findFirst().orElseThrow();
        }
        var json = com.google.gson.JsonParser.parseString(java.nio.file.Files.readString(path)).getAsJsonObject();
        json.remove("inputRetries");
        java.nio.file.Files.writeString(path, json.toString());
        inTemporaryWorld(root, level -> {
            assertTrue(StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE).isEmpty());
            assertEquals(ConnectionStatus.FAILED, StructureFileStorage.getStructureConnections(level).getFirst().status());
        });
    }

    @Test void finalValidationMissingInputReactivatesACalculatedRouteButOrdinaryRejectionStaysFailed(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(NEAR, FAR));
            var players = ServerLevel.class.getDeclaredField("players");
            players.setAccessible(true);
            players.set(level, List.of());
            var results = new java.util.HashMap<PlannedPathKey, InitialGenManager.GenResult>();
            for (var edge : List.of(NEAR, FAR)) {
                var key = PlannedPathKey.of(edge);
                results.put(key, new InitialGenManager.GenResult(key, edge, RoadGenerationService.InitialTaskResult.COMPLETED, null));
            }
            InitialPlanLifecycleOps.batchUpdateConnectionStatus(new FileProvider(), level,
                    new InitialRoadGenerationCoordinator.PublishedBatch(List.of(), results,
                            new InitialGenManager.PersistedBatch(Set.of(), Set.of(), Set.of(), List.of(),
                                    Set.of(InitialNetworkAttachment.flatKey(NEAR))), List.of(), Map.of()));
            assertEquals(List.of(NEAR), StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE));
            assertEquals(ConnectionStatus.FAILED, StructureFileStorage.getStructureConnections(level).getLast().status());
        });
    }

    @Test void failedPublicationAndFailedReactivationKeepThePreviousAtomicState(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(NEAR));
            var path = FileStoragePathResolver.categoryRoot(level, "structures").resolve("state.json");
            var saved = java.nio.file.Files.move(path, path.resolveSibling("before.json"));
            var blocker = java.nio.file.Files.writeString(java.nio.file.Files.createDirectory(path).resolve("keep"), "阻止提交");
            assertThrows(IllegalStateException.class, () -> publishFailures(level, Map.of(NEAR, RouteFailureScope.Reason.MISSING_INPUT)));
            java.nio.file.Files.delete(blocker);
            java.nio.file.Files.delete(path);
            java.nio.file.Files.move(saved, path);
            StructureFileStorage.clearForLevel(level);
            assertEquals(List.of(NEAR), StructureFileStorage.getStructureConnections(level));
            assertTrue(StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE).isEmpty());

            publishFailures(level, Map.of(NEAR, RouteFailureScope.Reason.MISSING_INPUT));
            saved = java.nio.file.Files.move(path, path.resolveSibling("before.json"));
            blocker = java.nio.file.Files.writeString(java.nio.file.Files.createDirectory(path).resolve("keep"), "阻止恢复");
            assertThrows(IllegalStateException.class, () -> StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE));
            java.nio.file.Files.delete(blocker);
            java.nio.file.Files.delete(path);
            java.nio.file.Files.move(saved, path);
            StructureFileStorage.clearForLevel(level);
            assertEquals(ConnectionStatus.FAILED, StructureFileStorage.getStructureConnections(level).getFirst().status());
            assertEquals(List.of(NEAR), StructureFileStorage.reactivateMissingInputFailures(level, Long.MAX_VALUE),
                    "恢复提交失败不得提前消耗次数或留下内存中的待建状态");
        });
    }

    /** 走真实批次发布口和真实状态文件，空玩家表只省略地图网络发送。 */
    private static void publishFailures(ServerLevel level, Map<StructureConnection, RouteFailureScope.Reason> reasons) throws Exception {
        var players = ServerLevel.class.getDeclaredField("players");
        players.setAccessible(true);
        players.set(level, List.of());
        var results = new java.util.HashMap<PlannedPathKey, InitialGenManager.GenResult>();
        for (var entry : reasons.entrySet()) {
            var edge = entry.getKey();
            var key = PlannedPathKey.of(edge);
            results.put(key, new InitialGenManager.GenResult(key, edge, RoadGenerationService.InitialTaskResult.FAILED,
                    null, null, entry.getValue()));
        }
        InitialPlanLifecycleOps.batchUpdateConnectionStatus(new FileProvider(), level,
                new InitialRoadGenerationCoordinator.PublishedBatch(List.of(), results,
                        new InitialGenManager.PersistedBatch(Set.of(), Set.of(), Set.of()), List.of(), Map.of()));
    }

    private static final class FileProvider extends WorldDataProvider {
        @Override public StructureLocationData getStructureLocations(ServerLevel level) {
            return StructureFileStorage.getStructureLocations(level);
        }
        @Override public void setStructureLocations(ServerLevel level, StructureLocationData data) {
            StructureFileStorage.setStructureLocations(level, data);
        }
        @Override public List<StructureConnection> getStructureConnections(ServerLevel level) {
            return StructureFileStorage.getStructureConnections(level);
        }
        @Override public void setStructureConnections(ServerLevel level, List<StructureConnection> connections) {
            StructureFileStorage.setStructureConnections(level, connections);
        }
        @Override public StructureConnection updateStructureConnection(ServerLevel level, StructureConnection original,
                StructureConnection updated, ConnectionStatus... allowedFrom) {
            return StructureFileStorage.updateStructureConnection(level, original, updated, allowedFrom);
        }
        @Override public Set<Long> getPlannedTileKeys(ServerLevel level) {
            return StructureFileStorage.getPlannedTileKeys(level);
        }
        @Override public void setPlannedTileKeys(ServerLevel level, Set<Long> keys) {
            StructureFileStorage.setPlannedTileKeys(level, keys);
        }
        @Override public Map<Long, Long> getPlannedTileCenters(ServerLevel level) {
            return StructureFileStorage.getPlannedTileCenters(level);
        }
        @Override public void setPlannedTileCenters(ServerLevel level, Map<Long, Long> centers) {
            StructureFileStorage.setPlannedTileCenters(level, centers);
        }
    }

    @Test void repeatedCalculationFailuresStopAfterThreeAttemptsWithoutAffectingOtherEdges() {
        var retry = new InitialRoadContinuation.BatchRetries();
        var reversed = new StructureConnection(NEAR.to(), NEAR.from());
        for (int i = 0; i < 3; i++) {
            assertTrue(retry.defer(List.of(i == 1 ? reversed : NEAR), new ExecutionException(new IllegalStateException())));
            for (int tick = 0; tick < 100; tick++) retry.advanceTick();
        }
        assertEquals(List.of(NEAR), retry.exhausted(List.of(NEAR, FAR)));
        assertEquals(List.of(FAR), retry.ready(List.of(NEAR, FAR)));
        assertTrue(retry.defer(List.of(FAR), new IllegalStateException()));
        assertEquals(List.of(NEAR), retry.exhausted(List.of(NEAR, FAR)));
    }

    private static final BlockPos SPAWN = new BlockPos(-32, 68, -208);
    private static final StructureConnection NEAR = new StructureConnection(SPAWN, SPAWN.east(180));
    private static final StructureConnection BRIDGE = new StructureConnection(SPAWN.north(32), SPAWN.north(32).east(200));
    private static final StructureConnection FAR = new StructureConnection(SPAWN.south(2800), SPAWN.south(3200));

    @Test void failedBatchLeavesIndependentRouteReadyUntilJointRetry() {
        var pending = List.of(NEAR, FAR, BRIDGE);
        var retry = new InitialRoadContinuation.BatchRetries();
        var selected = SpawnFirstRoutes.nextBatch(SPAWN, pending, 1, Set.copyOf(pending), 3, 32, edge -> List.of());
        assertEquals(List.of(NEAR, BRIDGE), selected);
        assertTrue(retry.defer(selected, new ExecutionException(new IllegalArgumentException())));
        assertEquals(List.of(FAR), retry.ready(pending));
        var reversed = new StructureConnection(NEAR.to(), NEAR.from());
        var remaining = List.of(reversed, BRIDGE);
        for (int i = 0; i < 99; i++) retry.advanceTick();
        assertTrue(retry.ready(remaining).isEmpty());
        assertEquals(0, retry.waitTicks());
        retry.advanceTick();
        assertEquals(remaining, retry.ready(remaining));
    }

    @Test void sharedFailuresDoNotClaimAnIndividualRoad() {
        var retry = new InitialRoadContinuation.BatchRetries();
        var pending = List.of(NEAR, FAR);
        for (var cause : List.of(new IllegalStateException(new UncheckedIOException(new IOException())),
                new CancellationException(), new InterruptedException(), new RejectedExecutionException())) {
            assertFalse(retry.defer(List.of(NEAR), new ExecutionException(cause)));
        }
        assertFalse(retry.defer(List.of(), new IllegalArgumentException()));
        assertSame(pending, retry.ready(pending));
    }

    @Test void planningMarginCoversBothNegativeAndPositiveBoundaryChunks() {
        var pending = List.of(NEAR, BRIDGE);
        assertTrue(InitialRoadContinuation.touches(pending, new RadialRegionOrder.Region(-2, -2)));
        assertTrue(InitialRoadContinuation.touches(pending, new RadialRegionOrder.Region(1, 0)));
        assertFalse(InitialRoadContinuation.touches(pending, new RadialRegionOrder.Region(2, 0)));
        assertFalse(InitialRoadContinuation.touches(pending, new RadialRegionOrder.Region(-1, 5)));
    }

    @Test void ownershipIsReadOncePerSelectionAndRecheckedBeforePublish(@TempDir Path root) throws Exception {
        var owned = Set.of(PlannedPathKey.of(NEAR), PlannedPathKey.of(BRIDGE), PlannedPathKey.of(FAR));
        var candidates = List.of(NEAR, BRIDGE, FAR);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addPlayerConnections(level, UUID.randomUUID(), List.of(NEAR), "{}");
            var automatic = InitialNetworkAttachment.automaticEdges(level);
            assertEquals(List.of(BRIDGE, FAR), InitialRoadContinuation.remaining(owned, candidates, automatic));
            StructureFileStorage.suppressConnection(level, BRIDGE.from(), BRIDGE.to());
            assertFalse(automatic.test(BRIDGE));
            StructureFileStorage.addPlayerConnections(level, UUID.randomUUID(), List.of(FAR), "{}");
            assertTrue(automatic.test(FAR));
            assertFalse(InitialNetworkAttachment.allowsAutomaticReplacement(level, FAR));
            assertTrue(InitialRoadContinuation.remaining(owned, candidates, InitialNetworkAttachment.automaticEdges(level)).isEmpty());
        });
    }
}
