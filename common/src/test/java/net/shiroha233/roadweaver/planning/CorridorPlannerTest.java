/* 文件职责：回放走廊分段、跨区补河、孤村接入和长城隔离。 */
package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

class CorridorPlannerTest {
    @Test
    void candidatePrewarmPrioritizesSharedVillageEntrancesAndSkipsTheEmptyRectangle() {
        var a = new BlockPos(-127, 80, -32);
        var b = new BlockPos(129, 67, -32);
        var c = new BlockPos(129, 85, -160);
        var samples = CorridorSurvey.connectionSamples(List.of(new StructureConnection(a, b),
                new StructureConnection(b, c), new StructureConnection(b.atY(72), a),
                new StructureConnection(c, c.above())));
        assertEquals(List.of(a.atY(0), b.atY(0), c.atY(0),
                new BlockPos(-63, 0, -32), new BlockPos(1, 0, -32),
                new BlockPos(65, 0, -32), new BlockPos(129, 0, -96)), samples);
    }

    @Test
    void allActualChunksHaveTheirFortyEightBlockNeighborhoodEvenWithoutRoads() {
        var chunks = LongStream.range(-90, 91).flatMap(x -> LongStream.range(-10, 11)
                .map(z -> ChunkPos.asLong((int) x, (int) (x + z)))).toArray();
        var samples = CorridorSurvey.riverSamples(chunks);
        assertTrue(samples.size() < chunks.length / 3);
        var unique = Set.copyOf(samples);
        assertEquals(samples.size(), unique.size());
        for (long chunk : chunks) {
            int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
            var center = new BlockPos(x * 16 + 8, 0, z * 16 + 8);
            var probe = new BlockPos(Math.floorDiv(x, 2) * 32 + 16, 0, Math.floorDiv(z, 2) * 32 + 16);
            assertTrue(unique.contains(probe));
            assertTrue(Math.sqrt(center.distSqr(probe)) + 48 <= 64);
        }
        assertFalse(unique.contains(new BlockPos(-80 * 16 + 16, 0, 80 * 16 + 16)));
    }

    @Test
    void curvedWallUsesItsLocalDirectionAndKeepsBothBanks() {
        var chunks = LongStream.concat(LongStream.rangeClosed(-256, 0).map(x -> ChunkPos.asLong((int) x, 0)),
                LongStream.rangeClosed(1, 256).map(z -> ChunkPos.asLong(0, (int) z))).toArray();
        var sections = CorridorSurvey.sections(chunks);
        assertEquals(17, sections.size());
        var west = sections.getFirst();
        var south = sections.getLast();
        assertEquals(1, Math.abs(west.dx()), 1e-6);
        assertEquals(1, Math.abs(south.dz()), 1e-6);
        var a = new BlockPos(west.x(), 0, 200);
        var b = new BlockPos(west.x(), 0, -90);
        assertTrue(west.covers(a.south(10)));
        assertTrue(west.covers(a));
        assertTrue(west.covers(b));
        assertFalse(west.covers(a.east(600)));
        assertFalse(west.covers(b.north(1000)));
        assertFalse(south.covers(a));
    }

    @Test
    void prioritizesRealConnectionsAndNeverUsesBlockedOrOppositeWallLinks() {
        var section = List.of(new CorridorSurvey.Section(0, 0, 1, 0));
        var isolated = new BlockPos(0, 0, 128);
        var neighbor = isolated.east(80);
        var connected = isolated.east(210);
        var opposite = isolated.north(140);
        var sites = List.of(isolated, neighbor, connected, opposite);
        var network = List.of(new StructureConnection(connected, connected.east(120), ConnectionStatus.COMPLETED),
                new StructureConnection(opposite, opposite.north(120), ConnectionStatus.PLANNED));
        var attached = CorridorPlanner.connectedEndpoints(network);
        assertEquals(connected, CorridorPlanner.chooseLink(section, isolated, sites, network, attached, true,
                edge -> true).to());
        assertEquals(opposite, CorridorPlanner.chooseLink(section, isolated, sites, network, attached, false,
                edge -> true).to());
        assertEquals(neighbor, CorridorPlanner.chooseLink(section, isolated, sites, network, attached, true,
                edge -> !edge.to().equals(connected)).to());
        assertNull(CorridorPlanner.chooseLink(section, isolated, sites, network, attached, true, edge -> false));
        assertNull(CorridorPlanner.chooseLink(section, isolated, List.of(isolated, opposite), network, attached,
                true, edge -> true));
    }

    @Test
    void failedAndFilteredEdgesCannotStandInForAConnectionOrBeReissued() {
        var a = BlockPos.ZERO;
        var b = a.east(96);
        var section = List.of(new CorridorSurvey.Section(0, 0, 1, 0));
        for (var status : List.of(ConnectionStatus.FAILED, ConnectionStatus.FILTERED)) {
            var edges = List.of(new StructureConnection(a, b, status));
            var attached = CorridorPlanner.connectedEndpoints(edges);
            assertTrue(attached.isEmpty());
            assertNull(CorridorPlanner.chooseLink(section, a, List.of(a, b), edges, attached, false, edge -> true));
        }
    }

    @Test
    void overlappingWindowsCanFindSameSideAlternativeBeforeRetryingAGap() {
        var horizontal = new CorridorSurvey.Section(0, 0, 1, 0);
        var vertical = new CorridorSurvey.Section(0, 0, 0, 1);
        var village = new BlockPos(144, 0, 160);
        var neighbor = village.east(96);
        var alternative = village.north(320);
        var gap = new StructureConnection(neighbor.atY(75), village.atY(65), ConnectionStatus.PROTECTED_GAP);
        var edges = List.of(gap);
        var attached = CorridorPlanner.connectedEndpoints(edges);
        assertTrue(attached.isEmpty());
        var sites = List.of(village, neighbor, alternative);
        var repair = CorridorPlanner.chooseLink(List.of(horizontal), village, sites, edges, attached, true, edge -> true);
        assertSame(gap, repair);
        var windows = List.of(horizontal, vertical);
        var candidate = CorridorPlanner.chooseLink(windows, village, sites, edges, attached, true, edge -> true);
        assertEquals(new StructureConnection(village, alternative), candidate);
        assertNull(CorridorPlanner.chooseLink(windows, village, sites, edges, attached, true, edge -> false));
    }
}
