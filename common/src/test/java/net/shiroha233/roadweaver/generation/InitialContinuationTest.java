/* 文件职责：核对续建批次退避、玩家窗口隔离以及手绘接管后的自动归属。 */
package net.shiroha233.roadweaver.generation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static net.shiroha233.roadweaver.generation.RoadCommitReplayTest.inTemporaryWorld;
import static org.junit.jupiter.api.Assertions.*;

class InitialContinuationTest {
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
