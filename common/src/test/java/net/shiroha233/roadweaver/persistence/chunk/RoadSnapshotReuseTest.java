/* 文件职责：存储复用冻结分站时仍隔离调用方工作数据，并保留非法空列表的旧归一规则。 */
package net.shiroha233.roadweaver.persistence.chunk;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class RoadSnapshotReuseTest {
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
