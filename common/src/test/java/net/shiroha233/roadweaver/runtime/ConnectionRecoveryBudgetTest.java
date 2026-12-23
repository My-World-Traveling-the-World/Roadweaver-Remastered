/* 文件职责：核对连接恢复余额跨粗稿、精度、异常和工作线程的交接。 */
package net.shiroha233.roadweaver.runtime;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.util.RouteFailureScope;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConnectionRecoveryBudgetTest {
    private static final StructureConnection EDGE = new StructureConnection(BlockPos.ZERO, new BlockPos(80, 10, 0));

    @Test void retryUsesTheBalanceAndQueueWaitDoesNotConsumeIt() {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        try (var first = ledger.open(EDGE)) {
            now.addAndGet(5_000);
            assertEquals(6_100, ConnectionRecoveryBudget.deadlineNanos());
            now.addAndGet(30);
            assertNull(ConnectionRecoveryBudget.begin(), "嵌套生成不能新领预算");
            assertEquals(6_100, ConnectionRecoveryBudget.deadlineNanos());
        }
        now.addAndGet(10_000);
        var reversed = new StructureConnection(EDGE.to(), EDGE.from());
        try (var second = ledger.open(reversed)) {
            assertEquals(now.get() + 70, ConnectionRecoveryBudget.deadlineNanos());
            now.addAndGet(70);
            assertFalse(ConnectionRecoveryBudget.hasTime());
        }
        assertTrue(ledger.exhausted(EDGE));
        assertEquals(Long.MAX_VALUE, ConnectionRecoveryBudget.deadlineNanos());
    }

    @Test void cancellationSettlesTimeAndAnotherConnectionKeepsItsOwnBudget() {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        assertThrows(CancellationException.class, () -> {
            try (var first = ledger.open(EDGE)) {
                ConnectionRecoveryBudget.deadlineNanos();
                now.addAndGet(40);
                throw new CancellationException();
            }
        });
        assertEquals(Long.MAX_VALUE, ConnectionRecoveryBudget.deadlineNanos());
        var other = new StructureConnection(BlockPos.ZERO, new BlockPos(0, 10, 80));
        try (var second = ledger.open(other)) {
            assertEquals(now.get() + 100, ConnectionRecoveryBudget.deadlineNanos());
        }
        try (var original = ledger.open(EDGE)) {
            assertEquals(now.get() + 60, ConnectionRecoveryBudget.deadlineNanos());
        }
        try (var newSession = new ConnectionRecoveryBudget.Ledger(100, now::get).open(EDGE)) {
            assertEquals(now.get() + 100, ConnectionRecoveryBudget.deadlineNanos());
        }
    }

    @Test void remainingTimeIsSharedByLongSearchAndSnapshotWaits() {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        assertEquals(Long.MAX_VALUE, ConnectionRecoveryBudget.remainingNanos());
        try (var recovery = ledger.open(EDGE)) {
            assertEquals(100, ConnectionRecoveryBudget.remainingNanos());
            now.addAndGet(37);
            assertEquals(63, ConnectionRecoveryBudget.remainingNanos());
            now.addAndGet(63);
            assertEquals(0, ConnectionRecoveryBudget.remainingNanos());
        }
    }

    @Test void aLaterWorkerReceivesTheSameRemainingBalance() throws Exception {
        var now = new AtomicLong(1_000);
        var ledger = new ConnectionRecoveryBudget.Ledger(100, now::get);
        try (var original = ledger.open(EDGE)) {
            ConnectionRecoveryBudget.deadlineNanos();
            now.addAndGet(25);
        }
        var deadline = new AtomicLong();
        var worker = Thread.ofVirtual().start(() -> {
            try (var retry = ledger.open(EDGE)) { deadline.set(ConnectionRecoveryBudget.deadlineNanos()); }
        });
        worker.join();
        assertEquals(now.get() + 75, deadline.get());
        assertEquals(Long.MAX_VALUE, ConnectionRecoveryBudget.deadlineNanos());
    }

    @Test void incompleteSearchKeepsItsReasonAndCannotLeakIntoTheNextAttempt() {
        var conflict = new net.shiroha233.roadweaver.core.model.ProfileConflict(
                net.shiroha233.roadweaver.core.model.ProfileConflict.Reason.COVER, 4, 3, 70, 62);
        try (var scope = RouteFailureScope.open()) {
            RouteFailureScope.note(RouteFailureScope.Reason.TRIAL_LIMIT);
            assertEquals(RouteFailureScope.Reason.TRIAL_LIMIT, RouteFailureScope.reason(conflict));
            RouteFailureScope.note(RouteFailureScope.Reason.MISSING_INPUT);
            RouteFailureScope.note(RouteFailureScope.Reason.NO_FEASIBLE);
            assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.reason(conflict));
            try (var nested = RouteFailureScope.open()) {
                assertEquals(RouteFailureScope.Reason.NO_FEASIBLE, RouteFailureScope.reason(conflict));
                RouteFailureScope.note(RouteFailureScope.Reason.DEADLINE);
                assertEquals(RouteFailureScope.Reason.DEADLINE, RouteFailureScope.reason(conflict));
            }
            assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.reason(conflict));
        }
        assertEquals(RouteFailureScope.Reason.NO_FEASIBLE, RouteFailureScope.reason(conflict));
        assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.classify(
                new java.util.concurrent.CompletionException(new java.io.IOException("模拟缺输入"))));
        assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.classify(
                new net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException("快照待补齐")));
        assertEquals(RouteFailureScope.Reason.MISSING_INPUT, RouteFailureScope.classify(
                new net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan.Deferred()));
        assertEquals(RouteFailureScope.Reason.DEADLINE, RouteFailureScope.classify(new java.util.concurrent.TimeoutException()));
        assertEquals(RouteFailureScope.Reason.ERROR, RouteFailureScope.classify(new IllegalStateException()));
        assertThrows(CancellationException.class, () -> RouteFailureScope.classify(new CancellationException()));
    }
}
