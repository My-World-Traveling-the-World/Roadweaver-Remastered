/* 文件职责：验证剖面恢复和失败回传经正常入口保留取消结果。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class ProfileRecoveryCancellationTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelledFailurePublicationKeepsTheCancellation(boolean wrapped) {
        var road = conflictingRoad();
        var cancelled = new CancellationException("失败回传取消");
        RuntimeException failure = wrapped ? new CompletionException(cancelled) : cancelled;
        var actual = assertThrows(CancellationException.class, () -> RoadProfileRecovery.requireFinalFootprint(
                road, (profile, conflict) -> { throw failure; }));
        assertSame(cancelled, actual);
    }

    @Test
    void completedShortProfileStillChecksCancellationBeforeReturning() {
        var line = PathPostProcessor.rasterizeStations(List.of(BlockPos.ZERO, new BlockPos(8, 0, 0)), 3);
        try {
            assertThrows(CancellationException.class, () -> RoadProfileRecovery.solve(line, 3, segments -> {
                Thread.currentThread().interrupt();
                return new RoadProfileRecovery.Profile(segments, List.of(), segments.stream()
                        .map(segment -> segment.middlePos().getY()).toList());
            }, (path, station, conflict, accept) -> fail("取消后无需搜索其它候选")));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void ordinaryFailurePublicationKeepsTheActualFootprintRejection() {
        var road = conflictingRoad();
        var rejected = assertThrows(ProfileConflict.Rejected.class, () -> RoadProfileRecovery.requireFinalFootprint(
                road, (profile, conflict) -> { throw new IllegalStateException("快照写入失败"); }));
        assertEquals(ProfileConflict.Reason.SLOPE_WINDOW, rejected.conflict().reason());
    }

    private static RoadData conflictingRoad() {
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(12, 64, 0),
                new BlockPos(12, 64, 2), new BlockPos(0, 68, 2), new BlockPos(0, 68, 18));
        var stations = PathMetricsOps.rasterizeLocalRepair(path, 5);
        return new RoadData(5, 0, List.of(), List.of(), stations, List.of(),
                stations.stream().map(segment -> segment.middlePos().getY()).toList(), 12, 34);
    }
}
