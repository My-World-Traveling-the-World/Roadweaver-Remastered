/* 文件职责：保卫开局补边的分量约束、长度预算与手绘保护。 */
package net.shiroha233.roadweaver.planning;

import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialNetworkConnectivity;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class InitialConnectivityCandidateTest {
    @Test
    void projectedUpperLoopCannotHideAnAvailableGroundLevelReplacement() {
        var anchor = new BlockPos(0, 68, 0);
        var loose = anchor.east(100);
        var upper = new BlockPos(50, 90, -50);
        var ground = new BlockPos(40, 68, 30);
        var failed = new StructureConnection(anchor, loose, ConnectionStatus.PROTECTED_GAP);
        var existing = List.of(failed,
                new StructureConnection(anchor.atY(90), upper, ConnectionStatus.COMPLETED),
                new StructureConnection(upper, loose.atY(90), ConnectionStatus.COMPLETED),
                new StructureConnection(anchor, ground, ConnectionStatus.COMPLETED));
        for (var order : List.of(existing, existing.reversed())) {
            var choices = ConnectionFallbackService.rankCandidates(failed, List.of(ground.atY(0), upper),
                    Set.of(), order, List.of(), true, 200);
            assertEquals(List.of(new StructureConnection(loose, ground)), choices);
            var topology = InitialNetworkConnectivity.from(order);
            assertFalse(topology.connectedAtLayer(choices.getFirst().from(), choices.getFirst().to()));
            topology.join(choices.getFirst());
            assertTrue(topology.connectedAtLayer(anchor, loose));
        }
    }

    @Test
    void upperPendingEndpointDoesNotReserveTheGroundReplacement() {
        var anchor = new BlockPos(0, 68, 0);
        var loose = anchor.east(100);
        var ground = anchor.east(40).south(30);
        var failed = new StructureConnection(anchor, loose, ConnectionStatus.FAILED);
        var existing = List.of(new StructureConnection(anchor, ground, ConnectionStatus.COMPLETED),
                new StructureConnection(ground.atY(90), ground.east(20).atY(90), ConnectionStatus.GENERATING));
        assertEquals(List.of(new StructureConnection(loose, ground)), ConnectionFallbackService.rankCandidates(
                failed, List.of(), Set.of(), existing, List.of(), true, 200));
    }

    @Test
    void startupCanReconnectFromTheOtherEndpointToTheConfirmedComponent() {
        var west = BlockPos.ZERO;
        var east = west.east(80);
        var failed = new StructureConnection(west, east, ConnectionStatus.FAILED);
        var accessible = east.south(32);
        var existing = List.of(new StructureConnection(east, accessible, ConnectionStatus.COMPLETED));
        var choices = ConnectionFallbackService.rankCandidates(failed, List.of(), Set.of(), existing, List.of(), true, 100);
        assertEquals(List.of(new StructureConnection(west, accessible)), choices);
        var graph = InitialNetworkConnectivity.from(existing);
        graph.join(choices.getFirst());
        assertTrue(graph.connected(west, east));
        assertTrue(ConnectionFallbackService.rankCandidates(failed, List.of(), Set.of(), existing, List.of(),
                true, 100, edge -> false).isEmpty());
    }

    @Test
    void aSideOrRearDetourCanReconnectTheFirstVillageToTheConfirmedSpawnComponent() {
        var spawn = BlockPos.ZERO;
        var village = spawn.east(1500);
        var failed = new StructureConnection(spawn, village, ConnectionStatus.FAILED);
        for (var bypass : List.of(village.south(1040), village.east(30).south(1040))) {
            var existing = List.of(failed, new StructureConnection(spawn, bypass, ConnectionStatus.COMPLETED));
            var choice = ConnectionFallbackService.rankCandidates(failed, List.of(), Set.of(),
                    existing, List.of(), true, 1300);
            assertEquals(List.of(new StructureConnection(village, bypass)), choice);
            var graph = InitialNetworkConnectivity.from(existing);
            assertFalse(graph.connected(spawn, village));
            graph.join(choice.getFirst());
            assertTrue(graph.connected(spawn, village));
            assertTrue(ConnectionFallbackService.rankCandidates(failed, List.of(), Set.of(),
                    existing, List.of(), true, 1024).isEmpty());
            assertTrue(ConnectionFallbackService.rankCandidates(failed, List.of(), Set.of(),
                    existing, List.of(), false, 1300).isEmpty());
        }
    }

    @Test
    void theOriginalDirectionWinsBeforeTheShorterRearDetour() {
        var spawn = BlockPos.ZERO;
        var village = spawn.east(256);
        var failed = new StructureConnection(spawn, village, ConnectionStatus.FAILED);
        var forward = village.west(128);
        var rear = village.east(32);
        var existing = List.of(new StructureConnection(spawn, rear, ConnectionStatus.COMPLETED),
                new StructureConnection(spawn, forward, ConnectionStatus.COMPLETED));
        var choices = ConnectionFallbackService.rankCandidates(
                failed, List.of(), Set.of(), existing, List.of(), true, 256);
        assertEquals(new StructureConnection(village, forward), choices.getFirst());
        assertTrue(choices.stream().anyMatch(edge -> edge.to().getX() == rear.getX()
                && edge.to().getZ() == rear.getZ()), "开局候补没有保留后方替代方向");
    }

    @Test void excludedFirstCandidateLeavesOneEligibleReplacement() {
        var anchor = BlockPos.ZERO;
        var loose = anchor.east(300);
        var failed = new StructureConnection(anchor, loose, ConnectionStatus.FAILED);
        var candidates = List.of(anchor.east(200), anchor.east(160));
        var edges = candidates.stream().map(p -> new StructureConnection(anchor, p, ConnectionStatus.COMPLETED)).toList();
        // 两条路本来都能接通；排掉更近的一条，仍应接上另一条。
        for (var order : List.of(candidates, candidates.reversed())) {
            assertEquals(List.of(candidates.getLast()), ConnectionFallbackService.rankCandidates(failed, order,
                    Set.of(), edges, List.of(), true, 200, c -> !c.to().equals(candidates.getFirst()))
                    .stream().map(StructureConnection::to).toList());
        }
    }

    @Test
    void aStoredOwnerCannotRestoreARejectedJunctionInThePlanningView() {
        var anchor = BlockPos.ZERO;
        var loose = anchor.east(300);
        var useful = anchor.east(160);
        var other = anchor.north(20);
        var failed = new StructureConnection(anchor, loose, ConnectionStatus.FAILED);
        var existing = List.of(new StructureConnection(anchor, useful, ConnectionStatus.COMPLETED),
                new StructureConnection(anchor, other, ConnectionStatus.PROTECTED_GAP),
                new StructureConnection(other, loose, ConnectionStatus.COMPLETED));
        var stored = new StructureConnection(other, anchor, ConnectionStatus.COMPLETED);
        assertEquals(List.of(new StructureConnection(loose, useful)), ConnectionFallbackService.rankCandidates(
                failed, List.of(useful), Set.of(), existing, List.of(stored), true, 160));
    }

    @Test
    void onlyTheOppositeConfirmedComponentCanReceiveABoundedStartupRepair() {
        BlockPos anchor = BlockPos.ZERO, loose = anchor.east(300), useful = new BlockPos(160, 0, 32);
        BlockPos gap = anchor.east(240), pending = anchor.east(260), unconnected = anchor.east(280);
        var failed = new StructureConnection(anchor, loose, ConnectionStatus.FAILED);
        var existing = List.of(new StructureConnection(anchor, useful, ConnectionStatus.COMPLETED),
                new StructureConnection(anchor, gap, ConnectionStatus.PROTECTED_GAP),
                new StructureConnection(anchor, pending, ConnectionStatus.PLANNED));
        var positions = List.of(useful, gap, pending, unconnected);
        // 缺口和未连点更近；能返回更远的对侧分量成员才证明用了已验收拓扑。
        var choice = ConnectionFallbackService.rankCandidates(failed, positions, Set.of(),
                existing, List.of(), true, 160).getFirst();
        assertEquals(loose, choice.from());
        assertEquals(useful, choice.to());
        assertTrue(ConnectionFallbackService.rankCandidates(failed, positions, Set.of(),
                existing, List.of(), true, 128).isEmpty());
        assertTrue(ConnectionFallbackService.rankCandidates(failed, positions,
                Set.of(PlanningUtils.pos2dKey(loose)), existing, List.of(), true, 160).isEmpty());
        var alreadyConnected = new StructureConnection(useful, loose, ConnectionStatus.COMPLETED);
        assertTrue(ConnectionFallbackService.rankCandidates(failed, positions, Set.of(),
                existing, List.of(alreadyConnected), true, 160).isEmpty());
    }
}
