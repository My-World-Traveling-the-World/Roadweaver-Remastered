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
    void filteredConnectionDoesNotProveThatTwoComponentsAreConnected() {
        var a = BlockPos.ZERO;
        var b = a.east(128);
        assertEquals(1, ComponentConnector.connectComponents(List.of(a, b),
                List.of(new StructureConnection(a, b, ConnectionStatus.FILTERED)), 256, 0, 3).size());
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
}
