/* 文件职责：验证拓扑按二维端点识别既有连接，并区分过滤边和有效连通边。 */
package net.shiroha233.roadweaver.planning;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ComponentConnectorTest {
    @Test
    void actualHeightEndpointsMatchTheSameFlatTopologyPoints() {
        var a = new BlockPos(0, 0, 0);
        var b = new BlockPos(128, 0, 0);
        assertTrue(ComponentConnector.connectComponents(List.of(a, b),
                List.of(new StructureConnection(a.atY(64), b.atY(72), ConnectionStatus.COMPLETED)),
                256, 0, 3).isEmpty());
    }

    @Test
    void rejectedPairCannotDisplaceAPublishableDetour() {
        var a = BlockPos.ZERO;
        var b = a.east(16);
        var c = a.north(48);
        for (var status : List.of(ConnectionStatus.FILTERED, ConnectionStatus.FAILED)) {
            var base = List.of(new StructureConnection(b.atY(75), a.atY(72), status),
                    new StructureConnection(a, c, ConnectionStatus.COMPLETED));
            var additions = ComponentConnector.connectComponents(List.of(a, b, c), base, 64, 0, 3);
            // 只检查候选数会漏掉发布去重时被丢弃的原边。
            assertEquals(List.of(new StructureConnection(b, c)),
                    ConnectionTopologyReconciler.reconcile(base, additions).added(), status.name());
        }
    }

    @Test
    void occupiedGapLeavesSpaceForTheLongerDetour() {
        var a = BlockPos.ZERO;
        var b = a.east(16);
        var c = a.north(48);
        var added = ComponentConnector.connectComponents(List.of(a, b, c), List.of(
                new StructureConnection(a, b, ConnectionStatus.PROTECTED_GAP),
                new StructureConnection(a, c, ConnectionStatus.COMPLETED)), 64, 0, 3);
        assertEquals(List.of(new StructureConnection(b, c)), added);
    }

    @Test
    void aSuppressedPairConsumesNeitherDegreeNorConnectivity() {
        var spawn = BlockPos.ZERO;
        var blocked = spawn.east(32);
        var village = spawn.south(48);
        var base = List.of(new StructureConnection(blocked, village, ConnectionStatus.COMPLETED));
        var added = ComponentConnector.connectComponents(List.of(spawn, blocked, village), base, 64, 0, 2,
                edge -> edge.from().equals(spawn), edge -> !edge.to().equals(blocked));
        assertEquals(List.of(new StructureConnection(spawn, village)), added);
    }

    @Test
    void aPeripheralPairThatCrossesTheCoreIsEligibleForAJoin() {
        var left = new BlockPos(-64, 0, 32);
        var right = new BlockPos(128, 0, 32);
        var additions = ComponentConnector.connectComponents(List.of(left, right), List.of(), 256, 0, 2,
                edge -> PlanningBoundsOps.edgeTouchesRect(edge, 0, 0, 64, 64), edge -> true);
        assertEquals(List.of(new StructureConnection(left, right)), additions);
    }
}
