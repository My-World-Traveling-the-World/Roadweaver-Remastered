/* 文件职责：验证自动补边使用水平身份，同时保留存档中手绘分层连接。 */
package net.shiroha233.roadweaver.planning;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConnectionTopologyReconcilerTest {
    @Test
    void pendingPlayerRouteIsNotRemovedByAnAutomaticRoadBelowIt() {
        var low = edge(64, ConnectionStatus.COMPLETED);
        var high = edge(90, ConnectionStatus.PLANNED);
        var result = ConnectionTopologyReconciler.reconcile(List.of(low, high), List.of(), high::equals);
        assertEquals(List.of(low, high), result.connections());
        assertTrue(result.removed().isEmpty());
    }

    @Test
    void automaticIncomingDoesNotDuplicateAReversedPendingEdgeAtAnotherHeight() {
        var stored = edge(64, ConnectionStatus.PLANNED);
        var flat = edge(0, ConnectionStatus.PLANNED);
        var incoming = new StructureConnection(flat.to(), flat.from());
        var result = ConnectionTopologyReconciler.reconcile(List.of(stored), List.of(incoming));
        assertEquals(List.of(stored), result.connections());
        assertTrue(result.added().isEmpty());
        assertFalse(result.changed());
    }

    @Test
    void existingLayeredRoutesRemainDistinctWhenAutomaticPlanningRuns() {
        var low = edge(64, ConnectionStatus.COMPLETED);
        var high = edge(90, ConnectionStatus.COMPLETED);
        var result = ConnectionTopologyReconciler.reconcile(List.of(low, high), List.of(edge(0, ConnectionStatus.PLANNED)));
        assertEquals(List.of(low, high), result.connections());
        assertTrue(result.added().isEmpty());
        assertFalse(result.changed());
    }

    @Test
    void newDisconnectedEdgeIsStillAdded() {
        var result = ConnectionTopologyReconciler.reconcile(List.of(), List.of(edge(0, ConnectionStatus.PLANNED)));
        assertEquals(List.of(edge(0, ConnectionStatus.PLANNED)), result.added());
        assertTrue(result.changed());
    }

    private static StructureConnection edge(int height, ConnectionStatus status) {
        return new StructureConnection(new BlockPos(-128, height, 64), new BlockPos(96, height, -32), status);
    }
}
