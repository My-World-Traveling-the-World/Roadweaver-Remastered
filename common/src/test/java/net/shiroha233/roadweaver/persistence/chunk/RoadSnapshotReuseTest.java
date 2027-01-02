/* 文件职责：存储复用冻结分站时仍隔离调用方工作数据，并保留非法空列表的旧归一规则。 */
package net.shiroha233.roadweaver.persistence.chunk;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class RoadSnapshotReuseTest {
    @Test void sparseAndExtremeRectanglesKeepExactReadOnlyFootprints() {
        var road = road(new BlockPos(-1_000_000, 70, -1_000_000), new BlockPos(1_000_000, 70, 1_000_000));
        var footprint = RoadFootprint.from(road);
        var start = RoadChunkKey.pack(-62_500, -62_500);
        var end = RoadChunkKey.pack(62_500, 62_500);
        assertEquals(List.of(start, end), List.copyOf(footprint.chunkKeys()));
        assertThrows(UnsupportedOperationException.class, () -> footprint.chunkKeys().remove(start));
        assertThrows(UnsupportedOperationException.class, () -> footprint.chunks().clear());
        footprint.mask(start).words()[0] = 0;
        assertTrue(footprint.mask(start).containsLocal(0, 0));
        assertFalse(footprint.intersectsRect(-999_999, -999_999, 999_999, 999_999));
        assertTrue(footprint.intersectsRect(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE));
    }

    @Test void localAndGlobalQueriesPreserveFirstSeenOrderEvenWithALegacyZeroKey() {
        var east = road(new BlockPos(25, 64, 9), new BlockPos(26, 64, 9));
        var west = road(new BlockPos(-2, 64, 9), new BlockPos(3, 64, 9));
        var ordered = new LinkedHashMap<Long, RoadData>();
        ordered.put(8L, east);
        ordered.put(0L, west);
        var snapshot = RoadSnapshot.fromEntries(ordered);
        assertEquals(0, RoadSnapshot.empty().estimatedHeapBytes());
        assertTrue(snapshot.estimatedHeapBytes() > RoadSnapshot.from(List.of(east)).estimatedHeapBytes());
        assertEquals(List.of(west), snapshot.queryRect(-16, 0, 15, 15));
        assertEquals(List.of(east, west), snapshot.queryRect(-32, 0, 47, 15));
        assertEquals(List.of(east, west), snapshot.queryRect(Integer.MIN_VALUE, 0, Integer.MAX_VALUE, 15));
        assertTrue(snapshot.queryRect(-32, 16, 47, 31).isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.chunkReferences().clear());
    }

    @Test void sparseRectanglesKeepFrozenOrderAndTheWholeSharedChunk() {
        var east = road(new BlockPos(18, 70, 1), new BlockPos(19, 70, 1));
        var west = road(new BlockPos(-16, 64, 1), new BlockPos(-15, 64, 1));
        var upper = road(new BlockPos(-16, 90, 7), new BlockPos(-15, 90, 7));
        var snapshot = RoadSnapshot.from(List.of(east, west, upper));
        assertEquals(List.of(west, upper), snapshot.queryRect(-1, 10, -2, 9));
        assertEquals(List.of(east), snapshot.queryRect(31, 7, 0, 10));
        assertEquals(List.of(east, west, upper), snapshot.queryRect(-16, 0, 31, 10));
        assertSame(snapshot.all().getFirst(), snapshot.queryRect(0, 10, 31, 7).getFirst());
        assertThrows(UnsupportedOperationException.class, snapshot.queryRect(-1, 10, -2, 9)::clear);
    }

    @Test void previewNeverOpensAnUnloadedStore(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var path=root.resolve("roads");var store=new RoadChunkStore(path);
        assertNull(store.peekSnapshot());assertFalse(java.nio.file.Files.exists(path));
        store.preload();var snapshot=store.peekSnapshot();assertNotNull(snapshot);assertTrue(snapshot.isEmpty());
        assertSame(snapshot,store.peekSnapshot());store.close();
    }
    @Test void snapshotReusesFrozenStationsWithoutKeepingMutableInputAliases() {
        var cursor=new BlockPos.MutableBlockPos(2,64,3);
        var columns=new ArrayList<BlockPos>(List.of(cursor));
        var station=new RoadSegmentPlacement(cursor,columns);
        var stations=new ArrayList<RoadSegmentPlacement>(List.of(station));
        var source=new RoadData(3,0,List.of(),List.of(),stations,List.of(),List.of(64),1,2);
        var frozen=RoadSnapshot.freezeForStorage(source);
        assertEquals(source,frozen);assertSame(station,frozen.roadSegmentList().getFirst());
        cursor.set(999,0,999);columns.clear();stations.clear();
        assertEquals(List.of(new BlockPos(2,64,3)),frozen.roadSegmentList().getFirst().positions());
        assertThrows(UnsupportedOperationException.class,frozen.roadSegmentList().getFirst().positions()::clear);
        var encoded=RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE,frozen).getOrThrow();
        assertEquals(frozen,RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE,encoded).getOrThrow());
    }
    @Test void invalidNullColumnListIsStillNormalizedAtStorageBoundary() {
        var station=new RoadSegmentPlacement(new BlockPos(0,64,0),null);
        var source=new RoadData(3,0,List.of(),List.of(),List.of(station),List.of(),List.of(64),1,2);
        var frozen=RoadSnapshot.freezeForStorage(source);
        assertNull(station.positions());assertEquals(List.of(),frozen.roadSegmentList().getFirst().positions());
    }

    @Test void constructionChunkKeysCoverAllStoredRoadsAndDeduplicateSharedChunks() {
        var first = road(new BlockPos(24, 64, 8), new BlockPos(40, 64, 8));
        var second = road(new BlockPos(40, 64, 8), new BlockPos(56, 64, 8));
        assertEquals(Set.of(net.minecraft.world.level.ChunkPos.asLong(1, 0),
                        net.minecraft.world.level.ChunkPos.asLong(2, 0),
                        net.minecraft.world.level.ChunkPos.asLong(3, 0)),
                RoadSnapshot.from(List.of(first, second)).constructionChunkKeys());
    }

    private static RoadData road(BlockPos start, BlockPos end) {
        return new RoadData(1, 0, List.of(), List.of(),
                List.of(new RoadSegmentPlacement(start, List.of(start)),
                        new RoadSegmentPlacement(end, List.of(end))),
                List.of(), List.of(start.getY(), end.getY()), 1, 2);
    }

    @Test void dependencyCandidatesExcludeDistantRoadsAndKeepOverlappingLayersAndColumns() {
        var donor = road(new BlockPos(-8, 64, -8), new BlockPos(-7, 64, -8));
        var upper = road(new BlockPos(-8, 90, -8), new BlockPos(-7, 90, -8));
        var farCenter = new BlockPos(1_000, 64, 1_000);
        var footprintAtDonor = new RoadData(1, 0, List.of(), List.of(), List.of(
                new RoadSegmentPlacement(farCenter, List.of(farCenter, donor.roadSegmentList().getFirst().middlePos()))),
                List.of(), List.of(64), 3, 4);
        var roads = new ArrayList<>(List.of(donor, upper, footprintAtDonor));
        for (int i = 0; i < 500; i++) {
            roads.add(road(new BlockPos(2_000 + i * 64, 64, 100), new BlockPos(2_001 + i * 64, 64, 100)));
        }
        var snapshot = RoadSnapshot.from(roads);
        assertEquals(Set.of(RoadFingerprint.compute(donor), RoadFingerprint.compute(upper),
                        RoadFingerprint.compute(footprintAtDonor)), snapshot.overlappingRoadFingerprints(donor),
                "粗筛保留同区块上下层和外伸路幅，逐站高程仍由依赖验证器判断");
        assertTrue(snapshot.overlappingRoadFingerprints(null).isEmpty());
    }

    @Test void replacementIndexMatchesFullRebuildAndSharesUnchangedChunkArrays() {
        var roads = new ArrayList<RoadData>();
        for (int i = 0; i < 20; i++) {
            roads.add(road(new BlockPos(i * 12 - 120, 64, 0), new BlockPos(i * 12 - 116, 64, 0)));
        }
        var previous = RoadSnapshot.from(roads);
        var random = new Random(451_229);
        for (int step = 0; step < 80; step++) {
            var entries = new LinkedHashMap<>(previous.entries());
            var affected = new LinkedHashSet<Long>();
            if (!entries.isEmpty()) {
                var key = new ArrayList<>(entries.keySet()).get(random.nextInt(entries.size()));
                affected.addAll(entries.remove(key).footprint().chunkKeys());
            }
            if (step % 3 != 0) {
                int x = random.nextInt(400) - 200;
                var replacement = road(new BlockPos(x, 64, step), new BlockPos(x + 4, 64, step));
                var created = RoadSnapshot.from(List.of(replacement)).entries().values().iterator().next();
                var superseded = entries.remove(created.fingerprint());
                if (superseded != null) affected.addAll(superseded.footprint().chunkKeys());
                entries.put(created.fingerprint(), created);
                affected.addAll(created.footprint().chunkKeys());
            }
            var incremental = RoadSnapshot.fromEntryChanges(previous, entries, affected);
            var rebuilt = RoadSnapshot.fromEntryMap(entries);
            assertEquals(rebuilt.estimatedHeapBytes(), incremental.estimatedHeapBytes());
            assertEquals(rebuilt.all(), incremental.all());
            assertEquals(rebuilt.chunkReferences().keySet(), incremental.chunkReferences().keySet());
            for (var chunk : rebuilt.chunkReferences().entrySet()) {
                assertArrayEquals(chunk.getValue(), incremental.chunkReferences().get(chunk.getKey()),
                        "替换、删除和新键碰撞后的道路顺序须与完整重建相同");
                if (!affected.contains(chunk.getKey())) {
                    assertSame(previous.chunkReferences().get(chunk.getKey()), incremental.chunkReferences().get(chunk.getKey()));
                }
            }
            previous = incremental;
        }
    }

    @Test void truncatedNbtHeaderIsQuarantinedWithoutAffectingFilesystemReadFailures(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var read = RoadSnapshotFiles.class.getDeclaredMethod("readRoadFile", java.nio.file.Path.class);
        read.setAccessible(true);
        for (byte[] bytes : List.of(new byte[]{10}, new byte[]{10, 0})) {
            var file = root.resolve("road-" + bytes.length + ".nbt");
            java.nio.file.Files.write(file, bytes);
            assertNull(read.invoke(null, file));
            assertFalse(java.nio.file.Files.exists(file));
            try (var files = java.nio.file.Files.list(root)) {
                var quarantined = files.filter(path -> path.getFileName().toString().startsWith(file.getFileName()+".corrupt"))
                        .findFirst().orElseThrow();
                assertArrayEquals(bytes, java.nio.file.Files.readAllBytes(quarantined));
            }
        }
        var unreadable = root.resolve("directory.nbt");
        java.nio.file.Files.createDirectory(unreadable);
        var failure = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> read.invoke(null, unreadable));
        assertInstanceOf(java.io.IOException.class, failure.getCause());
        assertTrue(java.nio.file.Files.isDirectory(unreadable));
    }

    @Test void malformedUtf8IndexIsQuarantinedBeforeLoadingRoads(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var path = root.resolve("index.json");
        byte[] broken = {(byte) 0xc3, 0x28};
        java.nio.file.Files.write(path, broken);
        var loaded = new RoadSnapshotFiles(root).read();
        assertTrue(loaded.snapshot().isEmpty());
        assertFalse(java.nio.file.Files.exists(path));
        try (var files = java.nio.file.Files.list(root)) {
            var quarantined = files.filter(file -> file.getFileName().toString().startsWith("index.json.corrupt."))
                    .findFirst().orElseThrow();
            assertArrayEquals(broken, java.nio.file.Files.readAllBytes(quarantined));
        }
    }

}
