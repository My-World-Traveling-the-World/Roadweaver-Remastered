/* 文件职责：核对定高候选交给后续验收时的失败边界与线程作用域释放。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RetainedProfileContinuationTest {
    @Test
    void downstreamRejectionDoesNotResubmitTheAlreadySolvedCandidate() {
        var failure = new ProfileConflict.Rejected(new ProfileConflict(
                ProfileConflict.Reason.LOCKED_HEIGHT, 1, 2, 64, 66));
        assertFailureBoundary(failure);
    }

    @Test
    void downstreamCancellationReleasesTheRetainedHeightScope() {
        assertFailureBoundary(new CancellationException("后续验收取消"));
    }

    private static void assertFailureBoundary(RuntimeException failure) {
        var stations = IntStream.rangeClosed(0, 6).mapToObj(x -> {
            var position = new BlockPos(x, 64, 0);
            return new RoadSegmentPlacement(position, List.of(position));
        }).toList();
        var before = new RoadProfileRecovery.Profile(stations, List.of(),
                stations.stream().map(station -> 64).toList());
        var candidate = new ArrayList<>(stations);
        var moved = new BlockPos(3, 64, 1);
        candidate.set(3, new RoadSegmentPlacement(moved, List.of(moved)));
        var calls = new AtomicInteger();
        assertSame(failure, assertThrows(failure.getClass(), () -> RoadProfileRecovery.solveRetainingExterior(
                stations, before, candidate, line -> {
                    calls.incrementAndGet();
                    return new RoadProfileRecovery.Profile(line, List.of(), before.heights());
                }, result -> {
                    assertTrue(constraints(candidate).pinnedStations()[1], "后续验收仍须在候选的锁高作用域中执行");
                    throw failure;
                })));
        assertEquals(1, calls.get(), "后续验收失败不能回到本次求解的草稿解锁重试");
        for (boolean pinned : constraints(candidate).pinnedStations()) {
            assertFalse(pinned, "失败退出后须清理本次线程锁高");
        }
    }

    private static ProfileDpSource.Constraints constraints(List<RoadSegmentPlacement> stations) {
        var centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        return RoadProfileRecovery.retainHeightConstraints(centers,
                new ProfileDpSource.Constraints(new int[stations.size()], null, 8, null, new boolean[stations.size()]));
    }
}
