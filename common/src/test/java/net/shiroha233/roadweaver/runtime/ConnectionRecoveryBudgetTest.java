/* 文件职责：核对连接恢复余额跨粗稿、精度、异常和工作线程的交接。 */
package net.shiroha233.roadweaver.runtime;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;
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
}
