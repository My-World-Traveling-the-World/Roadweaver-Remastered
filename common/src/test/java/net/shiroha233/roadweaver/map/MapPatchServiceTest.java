package net.shiroha233.roadweaver.map;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.client.map.data.MapSnapshotStore;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch.RoadPolylinePatch;
import net.shiroha233.roadweaver.map.snapshot.MapRequestRect;
import net.shiroha233.roadweaver.map.snapshot.MapLoadPhase;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.network.MapNetworkPayloads;
import net.shiroha233.roadweaver.persistence.chunk.RoadSnapshot;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapPatchServiceTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test void replacementsKeepOnlyTheFinalStateAndStillClearOldLines() {
        var batch = new MapPatchService.ConnectionBatch();
        var a = BlockPos.ZERO;
        var b = new BlockPos(8, 0, 0);
        var c = new BlockPos(16, 0, 0);
        var original = new StructureConnection(a, b);
        var interim = new StructureConnection(b, c);
        batch.add(new StructureConnection(b.above(), a.above()));
        batch.remove(original);
        batch.add(interim);
        batch.remove(interim);
        batch.add(original);
        batch.add(new StructureConnection(b.above(), a.above(), ConnectionStatus.COMPLETED));

        var patch = batch.patch(null);
        assertEquals(List.of(original, interim), patch.removedConnections());
        assertEquals(List.of(new StructureConnection(b.above(), a.above(), ConnectionStatus.COMPLETED)), patch.connections());
    }

    @Test void reroutedEdgesFollowTheCommittedWinnerAndKeepReusedOrigins() {
        var batch = new MapPatchService.ConnectionBatch();
        var a = BlockPos.ZERO;
        var b = a.east(8);
        var c = b.east(8);
        var original = new StructureConnection(a, b);
        var retained = new StructureConnection(c, a, ConnectionStatus.COMPLETED);
        var reused = new StructureConnection(b, a, ConnectionStatus.COMPLETED);
        batch.remove(original);
        batch.add(new StructureConnection(a, c, ConnectionStatus.PROTECTED_GAP));
        batch.reconcile(List.of(retained, new StructureConnection(b, c), reused));
        var patch = batch.patch(null);
        assertEquals(List.of(original), patch.removedConnections());
        assertEquals(List.of(retained, reused), patch.connections());
    }

    @Test void deletionRemovesAllPartsEvenAfterPartialRefresh() {
        var edge = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(100));
        long key = CoordKeys.edgeKey(edge.from(), edge.to());
        var parts = IntStream.range(0, 24).mapToObj(i -> new RoadPolylinePatch(RoadPolylinePatch.partKey(key, i),
                List.of(BlockPos.ZERO.east(4 * i), BlockPos.ZERO.east(4 * i + 1)))).toList();
        var store = MapSnapshotStore.fromSnapshot(MapSnapshot.withRoadPatches(
                List.of(), List.of(edge), List.of(), parts, Map.of()));
        store.clearRect(MapLoadPhase.ROADS, new MapRequestRect(8, -1, 9, 1));
        assertEquals(23, store.snapshot().roadPatches().size());
        var batch = new MapPatchService.ConnectionBatch();
        batch.remove(edge);
        var patch = batch.patch(null);
        assertTrue(patch.removedRoadKeys().contains(parts.get(1).key()));
        store.apply(patch);
        assertTrue(store.snapshot().roadPatches().isEmpty());
        assertTrue(store.snapshot().connections().isEmpty());
    }

    @Test void deletionAlsoClearsSegmentsReceivedInSeparatePackets() {
        var edge = new StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(100));
        long key = CoordKeys.edgeKey(edge.from(), edge.to());
        var store = new MapSnapshotStore();
        for (int i = 0; i < 24; i++) {
            var start = BlockPos.ZERO.east(4 * i);
            var part = new RoadPolylinePatch(RoadPolylinePatch.partKey(key, i), List.of(start, start.east()));
            store.apply(MapSnapshot.withRoadPatches(List.of(), List.of(), List.of(), List.of(part), Map.of()).asPatch());
        }
        store.clearRect(MapLoadPhase.ROADS, new MapRequestRect(0, -1, 9, 1));
        assertEquals(21, store.snapshot().roadPatches().size());
        var batch = new MapPatchService.ConnectionBatch();
        batch.remove(edge);
        store.apply(batch.patch(null));
        assertTrue(store.snapshot().roadPatches().isEmpty());
    }

    @Test void adjacentChangesFitOneTopologyPacket() {
        var batch = new MapPatchService.ConnectionBatch();
        for (int x = 0; x < 64; x++) {
            var edge = new StructureConnection(new BlockPos(x, 1, 0), new BlockPos(x + 1, 1, 0));
            batch.add(edge);
            batch.add(edge);
        }
        var patch = batch.patch(null);
        assertEquals(64, patch.connections().size());
        assertEquals(1, MapNetworkPayloads.patchPackets(ResourceLocation.parse("minecraft:overworld"), patch, true).size());
    }

    @Test void batchedRoadsPreserveGapsAndClearMissingOwnersOnlyWithCompleteSnapshot() {
        var first = new StructureConnection(new BlockPos(1, 64, 0), new BlockPos(9, 64, 0));
        var second = new StructureConnection(new BlockPos(1, 64, 40), new BlockPos(9, 64, 40));
        var absent = new StructureConnection(new BlockPos(1, 64, 80), new BlockPos(9, 64, 80));
        var edges = List.of(first, second, absent);
        var roads = RoadSnapshot.from(List.of(road(first, true), road(second, false)));
        var patch = MapPatchService.buildRoadPatch(roads, edges);
        assertEquals(3, patch.roads().size());
        assertEquals(CoordKeys.edgeKey(first.from(), first.to()), patch.roads().getFirst().key());
        assertEquals(CoordKeys.edgeKey(second.from(), second.to()), patch.roads().getLast().key());
        assertEquals(3, patch.roads().getFirst().points().getLast().getX());
        assertEquals(6, patch.roads().get(1).points().getFirst().getX());
        assertEquals(17 * edges.size(), patch.removedRoadKeys().size());
        assertTrue(patch.removedRoadKeys().contains(CoordKeys.edgeKey(absent.from(), absent.to())));
        assertTrue(MapPatchService.buildRoadPatch(null, edges).isEmpty());
    }

    private static RoadData road(StructureConnection edge, boolean gap) {
        var segments = IntStream.range(0, 9).mapToObj(edge.from()::east)
                .map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var spans = gap ? List.of(new RoadSpan(edge.from().east(3), edge.from().east(4), SpanType.PROTECTED_GAP))
                : List.<RoadSpan>of();
        return new RoadData(3, 0, List.of(), List.of(), segments, spans, Collections.nCopies(9, 64),
                CoordKeys.blockXz(edge.from()), CoordKeys.blockXz(edge.to()));
    }
}
