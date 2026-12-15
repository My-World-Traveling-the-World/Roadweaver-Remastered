/* 文件职责：核对补稿依赖跨越村口、共桥和宽走廊时的求解范围。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.sub.TerrainSamplingMode;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DeferredRouteBatchTest {
    @Test void unfinishedDraftRequiresReviewUntilSessionCleanup() {
        var session = new TerrainSamplingSession(TerrainSamplingMode.COARSE_CORRIDOR);
        var rivers = StreamsReflowingCompat.openSession(null);
        session.requireReview(edge(0));
        assertTrue(session.needsReview(edge(0), PlanningSnapshot.EMPTY, 1L, rivers));
        assertFalse(session.needsReview(edge(2048), PlanningSnapshot.EMPTY, 1L, rivers));
        session.clearInitialBand();
        assertFalse(session.needsReview(edge(0), PlanningSnapshot.EMPTY, 1L, rivers));
    }

    @Test void followsTransitiveBridgeAndVillageDependenciesInOriginalOrder() {
        var missing = edge(0);
        var village = new StructureConnection(missing.to(), new BlockPos(160, 64, 800));
        var shared = edge(5000);
        var isolated = edge(-5000);
        var tasks = List.of(isolated, shared, village, missing);
        var paths = Map.of(isolated, List.of(isolated.from(), isolated.to()),
                village, List.of(village.from(), village.to()),
                shared, List.of(shared.from(), village.to(), shared.to()));
        assertEquals(List.of(shared, village, missing), DeferredRouteBatch.affected(tasks, paths, 64));
    }

    @Test void diameterDiskReachesFartherThanEndpointPadding() {
        var saved = edge(2600);
        var missing = new StructureConnection(new BlockPos(-3000, 64, 0), new BlockPos(3000, 64, 0));
        var tasks = List.of(missing, saved);
        var paths = Map.of(saved, List.of(saved.from(), saved.to()));
        assertEquals(tasks, DeferredRouteBatch.affected(tasks, paths, 0));
    }

    @Test void savedCorridorsKeepTheirActualGeometryUntilAffected() {
        var missing = edge(0);
        var neighbor = edge(48);
        var isolated = edge(1024);
        var paths = Map.of(neighbor, List.of(neighbor.from(), neighbor.to()),
                isolated, List.of(isolated.from(), isolated.to()));
        assertEquals(List.of(missing, neighbor), DeferredRouteBatch.affected(List.of(missing, neighbor, isolated), paths, 64));
    }

    @Test void honoursCancellationDuringDependencyScan() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> DeferredRouteBatch.affected(List.of(edge(0)), Map.of(), 0));
        } finally {
            Thread.interrupted();
        }
    }

    private static StructureConnection edge(int z) {
        return new StructureConnection(new BlockPos(0, 64, z), new BlockPos(80, 64, z));
    }
}
