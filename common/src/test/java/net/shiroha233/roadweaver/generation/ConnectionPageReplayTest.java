/* 文件职责：从世界存储入口验证连接分页、只读队列、旧格式迁移和中断重试。 */
package net.shiroha233.roadweaver.generation;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.persistence.files.FileStoragePathResolver;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static net.shiroha233.roadweaver.generation.RoadCommitReplayTest.inTemporaryWorld;
import static org.junit.jupiter.api.Assertions.*;

class ConnectionPageReplayTest {
    private static final List<StructureConnection> EDGES = IntStream.range(0, 1550)
            .mapToObj(i -> edge(i, ConnectionStatus.COMPLETED)).toList();

    @Test
    void concurrentPageChangesSurviveReopenAndRetireRemovedSlots(@TempDir Path root) throws Exception {
        var expected = new ArrayList<>(EDGES);
        var changes = List.of(1, 510, 700, 1025, 1549);
        for (int index : changes) expected.set(index, edge(index, ConnectionStatus.PLANNED));
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, EDGES);
            var former = page(level, 3);
            var start = new java.util.concurrent.CyclicBarrier(changes.size());
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(changes.size())) {
                var writes = changes.stream().map(index -> pool.submit(() -> {
                    start.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    return StructureFileStorage.updateStructureConnection(level, EDGES.get(index),
                            expected.get(index), ConnectionStatus.COMPLETED);
                })).toList();
                for (int i = 0; i < writes.size(); i++) {
                    assertEquals(expected.get(changes.get(i)), writes.get(i).get(15, java.util.concurrent.TimeUnit.SECONDS));
                }
            }
            var active = page(level, 3);
            assertNotEquals(former, active);
            assertEquals(expected, StructureFileStorage.getStructureConnections(level));
            StructureFileStorage.setStructureConnections(level, expected.subList(0, 1536));
            assertTrue(Files.notExists(former));
            assertTrue(Files.notExists(active));
        });
        inTemporaryWorld(root, level -> assertEquals(expected.subList(0, 1536),
                StructureFileStorage.getStructureConnections(level)));
    }

    @Test
    void activeOrderTracksSingleAndBatchUpdatesWithoutChangingOldViews(@TempDir Path root) throws Exception {
        var first = edge(1, ConnectionStatus.PLANNED);
        var last = edge(1549, ConnectionStatus.GENERATING);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, EDGES);
            assertSame(last, StructureFileStorage.updateStructureConnection(level, last, last));
            assertSame(first, StructureFileStorage.updateStructureConnection(level, first, first));
            var snapshot = StructureFileStorage.connectionSnapshot(level);
            assertEquals(List.of(first, last), snapshot.active());
            var batch = StructureFileStorage.getStructureConnections(level);
            batch.set(1, EDGES.get(1));
            batch.set(700, edge(700, ConnectionStatus.PLANNED));
            StructureFileStorage.setStructureConnections(level, batch);
            assertSame(EDGES.getLast(), StructureFileStorage.updateStructureConnection(level, last, EDGES.getLast()));
            assertEquals(List.of(batch.get(700)), StructureFileStorage.connectionSnapshot(level).active());
            assertEquals(List.of(first, last), snapshot.active());
        });
        inTemporaryWorld(root, level -> assertEquals(List.of(edge(700, ConnectionStatus.PLANNED)),
                StructureFileStorage.connectionSnapshot(level).active()));
    }

    @Test
    void statusUpdateChecksBothHeightsAndFindsTheRightPageAfterRemoval(@TempDir Path root) throws Exception {
        var work = new ArrayList<>(EDGES);
        var original = work.get(512);
        var reverse = new StructureConnection(original.to(), original.from());
        var generating = edge(512, ConnectionStatus.GENERATING);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, work);
            var unchanged = StructureFileStorage.connectionSnapshot(level);
            long version = StructureFileStorage.snapshotVersion(level);
            assertNull(StructureFileStorage.updateStructureConnection(level, reverse, generating, ConnectionStatus.PLANNED));
            assertNull(StructureFileStorage.updateStructureConnection(level,
                    new StructureConnection(original.from(), original.to().above()), generating));
            assertSame(unchanged, StructureFileStorage.connectionSnapshot(level));
            assertEquals(version, StructureFileStorage.snapshotVersion(level));
            work.removeFirst();
            StructureFileStorage.setStructureConnections(level, work);
            var pages = pages(level);
            assertSame(generating, StructureFileStorage.updateStructureConnection(level, reverse, generating, ConnectionStatus.COMPLETED));
            work.set(511, generating);
            assertOnlySecondChanged(pages, pages(level));
            assertSame(generating, StructureFileStorage.connectionSnapshot(level).active().getFirst());
            assertTrue(unchanged.active().isEmpty());
            assertEquals(original, unchanged.all().get(512));
        });
        inTemporaryWorld(root, level -> assertEquals(work, StructureFileStorage.getStructureConnections(level)));
    }

    @Test
    void scanAndPreloadKeepBothConnectionViewsAndTopologyVersion(@TempDir Path root) throws Exception {
        var route = UUID.randomUUID();
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, EDGES);
            var snapshot = StructureFileStorage.connectionSnapshot(level);
            var original = pages(level);
            long version = StructureFileStorage.snapshotVersion(level);
            assertTrue(StructureFileStorage.claimScanWindow(level, 0, 0, 127, 127));
            StructureFileStorage.addStructuresAndMarkScanWindowDone(level, List.of(),
                    StructureFileStorage.SOURCE_PREDICTED, 0, 0, 127, 127);
            StructureFileStorage.setPlayerPreload(level, route, true);
            StructureFileStorage.recordFailedFallbackAttempt(level, EDGES.getFirst(), EDGES.getLast());
            assertSame(snapshot, StructureFileStorage.connectionSnapshot(level));
            assertEquals(version, StructureFileStorage.snapshotVersion(level));
            assertEquals(original, pages(level));
            var edge = EDGES.getFirst();
            StructureFileStorage.suppressConnection(level, edge.from(), edge.to());
            assertNotEquals(version, StructureFileStorage.snapshotVersion(level));
            assertNull(StructureFileStorage.updateStructureConnection(level, edge, edge));
        });
        inTemporaryWorld(root, level -> {
            assertFalse(StructureFileStorage.claimScanWindow(level, 0, 0, 127, 127));
            assertTrue(StructureFileStorage.hasPlayerPreload(level, route));
            assertTrue(StructureFileStorage.hasFailedFallbackAttempt(level, EDGES.getFirst(), EDGES.getLast()));
            assertEquals(EDGES.subList(1, EDGES.size()), StructureFileStorage.getStructureConnections(level));
        });
    }

    @Test
    void cancelledOrReplacedManualEdgeCannotRegainItsOwner(@TempDir Path root) throws Exception {
        var route = UUID.randomUUID();
        var manual = edge(2000, ConnectionStatus.PLANNED);
        var generating = edge(2000, ConnectionStatus.GENERATING);
        var attached = edge(3000, ConnectionStatus.COMPLETED);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, EDGES);
            StructureFileStorage.addPlayerConnections(level, route, List.of(manual), "手绘");
            assertSame(generating, StructureFileStorage.updateStructureConnection(level, manual, generating));
            assertTrue(StructureFileStorage.submittedPlayerEdgeFilter(level).test(generating));
            assertSame(attached, StructureFileStorage.updateStructureConnection(level, manual, attached, ConnectionStatus.GENERATING));
            assertTrue(StructureFileStorage.playerRouteSubmissions(level, route).isEmpty());
            assertNull(StructureFileStorage.updateStructureConnection(level, manual, generating));
            StructureFileStorage.mergeStructureConnections(level, List.of(manual));
        });
        inTemporaryWorld(root, level -> {
            assertFalse(StructureFileStorage.submittedPlayerEdgeFilter(level).test(manual));
            assertEquals(List.of(manual), StructureFileStorage.connectionSnapshot(level).active());
            assertTrue(StructureFileStorage.getStructureConnections(level).contains(attached));
        });
    }

    @Test
    void replacementPublishesTheStoredWinnerOnEitherSideOfAPageBoundary(@TempDir Path root) throws Exception {
        var first = edge(1, ConnectionStatus.GENERATING);
        var last = edge(1549, ConnectionStatus.GENERATING);
        var existing = EDGES.get(700);
        var reversed = new StructureConnection(existing.to(), existing.from(), ConnectionStatus.PROTECTED_GAP);
        var work = new ArrayList<>(EDGES);
        work.set(1, first);
        work.set(1549, last);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, work);
            assertSame(existing, StructureFileStorage.updateStructureConnection(level, first, reversed, ConnectionStatus.GENERATING));
            assertSame(existing, StructureFileStorage.updateStructureConnection(level, last, reversed, ConnectionStatus.GENERATING));
            work.removeLast();
            work.remove(700);
            work.set(1, existing);
            assertEquals(work, StructureFileStorage.connectionSnapshot(level).all());
            assertTrue(StructureFileStorage.connectionSnapshot(level).active().isEmpty());
        });
        inTemporaryWorld(root, level -> assertEquals(work, StructureFileStorage.getStructureConnections(level)));
    }

    @Test
    void interruptedFirstMigrationReplacesPartialPagesAndPublishesMarkerOnlyOnSuccess(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var path = state(level);
            Files.createDirectories(path.getParent());
            var legacy = "{\"connections\":" + new Gson().toJson(EDGES) + ",\"meta\":{\"sentinel\":\"旧档\"}}";
            Files.writeString(path, legacy);
            var blocked = Files.createDirectory(path.resolveSibling("state.json.connections-1-0.json"));
            var blocker = Files.writeString(blocked.resolve("block"), "阻止首次分表");
            assertThrows(IllegalStateException.class, () -> StructureFileStorage.migrateLegacyConnections(level,
                    () -> fail("旧档内联表优先")));
            assertEquals(legacy, Files.readString(path));
            assertEquals(EDGES, StructureFileStorage.getStructureConnections(level));
            var partial = path.resolveSibling("state.json.connections-0-0.json");
            assertTrue(Files.isRegularFile(partial));
            Files.writeString(partial, "[{");
            Files.delete(blocker);
            Files.delete(blocked);
            StructureFileStorage.migrateLegacyConnections(level, () -> fail("重试需要保留内联表"));
            var meta = JsonParser.parseString(Files.readString(path)).getAsJsonObject().getAsJsonObject("meta");
            assertEquals("1", meta.get("legacy_connections_migrated").getAsString());
            assertEquals("旧档", meta.get("sentinel").getAsString());
        });
        inTemporaryWorld(root, level -> assertEquals(EDGES, StructureFileStorage.getStructureConnections(level)));
    }

    @Test
    void onlyChangedPageIsRewrittenOnUpdateOrRemoval(@TempDir Path root) throws Exception {
        var work = new ArrayList<>(EDGES);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, work);
            var original = pages(level);
            assertEquals(4, original.size());
            var last = page(level, 3);
            Files.setLastModifiedTime(last, FileTime.fromMillis(1000));
            var stamp = Files.getLastModifiedTime(last);
            work.set(700, edge(700, ConnectionStatus.GENERATING));
            StructureFileStorage.setStructureConnections(level, work);
            assertOnlySecondChanged(original, pages(level));
            var updated = pages(level);
            work.remove(730);
            StructureFileStorage.setStructureConnections(level, work);
            assertOnlySecondChanged(updated, pages(level));
            assertEquals(stamp, Files.getLastModifiedTime(last));
        });
        inTemporaryWorld(root, level -> {
            assertEquals(work, StructureFileStorage.getStructureConnections(level));
            for (int i = 0; i < 5; i++) {
                work.add(edge(2000 + i, ConnectionStatus.PLANNED));
                StructureFileStorage.setStructureConnections(level, work);
            }
            assertEquals(4, pages(level).size());
        });
        inTemporaryWorld(root, level -> assertEquals(work, StructureFileStorage.getStructureConnections(level)));
    }

    @Test
    void repeatedMiddleInsertionsShareTheOverflowPage(@TempDir Path root) throws Exception {
        var work = new ArrayList<>(EDGES.subList(0, 1536));
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, work);
            assertEquals(3, pages(level).size());
            for (int i = 0; i < 8; i++) {
                work.add(1, edge(2000 + i, ConnectionStatus.PLANNED));
                StructureFileStorage.setStructureConnections(level, work);
            }
            assertEquals(4, pages(level).size());
        });
        inTemporaryWorld(root, level -> assertEquals(work, StructureFileStorage.getStructureConnections(level)));
    }

    @Test
    void oldCancelledOwnerIsPrunedBeforeAnAutomaticLineReusesTheEdge(@TempDir Path root) throws Exception {
        var route = UUID.randomUUID();
        var cancelled = edge(0, ConnectionStatus.PLANNED);
        var retained = edge(1, ConnectionStatus.PLANNED);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addPlayerConnections(level, route, List.of(cancelled, retained), "旧手绘");
            var header = JsonParser.parseString(Files.readString(state(level))).getAsJsonObject();
            header.getAsJsonArray("connections").remove(0);
            Files.writeString(state(level), header.toString());
        });
        inTemporaryWorld(root, level -> {
            var original = Files.readAllBytes(state(level));
            assertFalse(StructureFileStorage.submittedPlayerEdgeFilter(level).test(cancelled));
            assertArrayEquals(original, Files.readAllBytes(state(level)));
            StructureFileStorage.mergeStructureConnections(level, List.of(cancelled));
        });
        inTemporaryWorld(root, level -> {
            assertEquals(List.of(retained, cancelled), StructureFileStorage.connectionSnapshot(level).all());
            var owned = StructureFileStorage.submittedPlayerEdgeFilter(level);
            assertTrue(owned.test(retained));
            assertFalse(owned.test(cancelled));
        });
    }

    @Test
    void automaticReplacementAfterInterruptedRemovalCannotInheritPlayerIntent(@TempDir Path root) throws Exception {
        var route = UUID.randomUUID();
        var manual = edge(3000, ConnectionStatus.PLANNED);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, EDGES);
            StructureFileStorage.addPlayerConnections(level, route, List.of(manual), "手绘");
            StructureFileStorage.suppressConnection(level, manual.to(), manual.from());
        });
        inTemporaryWorld(root, level -> {
            assertTrue(StructureFileStorage.playerRouteSubmissions(level, route).isEmpty());
            StructureFileStorage.allowConnection(level, manual.from(), manual.to());
            StructureFileStorage.mergeStructureConnections(level, List.of(manual));
        });
        inTemporaryWorld(root, level -> {
            assertEquals(List.of(manual), StructureFileStorage.connectionSnapshot(level).active());
            assertFalse(StructureFileStorage.submittedPlayerEdgeFilter(level).test(manual));
        });
    }

    @Test
    void ownedEdgesAndBothTablesPublishTogether(@TempDir Path root) throws Exception {
        var route = UUID.randomUUID();
        var manual = edge(3000, ConnectionStatus.PLANNED);
        var villages = EDGES.stream().map(e -> new StructureInfo(e.from(), "minecraft:village_plains")).toList();
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addStructures(level, villages, StructureFileStorage.SOURCE_PREDICTED);
            var buildings = StructureFileStorage.getStructureSnapshot(level);
            StructureFileStorage.setStructureConnections(level, EDGES);
            StructureFileStorage.addPlayerConnections(level, route, List.of(manual), "手绘");
            var snapshot = StructureFileStorage.connectionSnapshot(level);
            assertSame(snapshot, StructureFileStorage.connectionSnapshot(level));
            assertEquals(List.of(manual), snapshot.active());
            assertThrows(UnsupportedOperationException.class, () -> snapshot.all().clear());
            assertThrows(UnsupportedOperationException.class, () -> snapshot.active().clear());
            var current = StructureFileStorage.getStructureConnections(level);
            var replacement = edge(3000, ConnectionStatus.PLANNED);
            current.set(current.size() - 1, replacement);
            StructureFileStorage.setStructureConnections(level, current);
            assertSame(replacement, StructureFileStorage.connectionSnapshot(level).active().getFirst());
            assertSame(manual, snapshot.active().getFirst());
            current.set(700, edge(700, ConnectionStatus.GENERATING));
            StructureFileStorage.setStructureConnections(level, current);
            assertSame(buildings, StructureFileStorage.getStructureSnapshot(level));
            assertEquals(List.of(current.get(700), manual), StructureFileStorage.connectionSnapshot(level).active());
        });
        inTemporaryWorld(root, level -> {
            assertEquals(villages, StructureFileStorage.getStructureLocations(level).structureInfos());
            assertEquals("手绘", StructureFileStorage.playerRouteSubmissions(level, route).getFirst().snapshot());
            StructureFileStorage.setStructureConnections(level, List.of());
        });
        inTemporaryWorld(root, level -> {
            assertTrue(StructureFileStorage.connectionSnapshot(level).all().isEmpty());
            assertTrue(StructureFileStorage.playerRouteSubmissions(level, route).isEmpty());
        });
    }

    @Test
    void failedHeaderLeavesPreviousPagesReadableAndRetryable(@TempDir Path root) throws Exception {
        var changed = new ArrayList<>(EDGES);
        changed.set(700, edge(700, ConnectionStatus.GENERATING));
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, EDGES);
            // 两个槽位都有数据时，提交失败仍只能看到当前主文件引用的页。
            var running = edge(700, ConnectionStatus.PLANNED);
            assertSame(running, StructureFileStorage.updateStructureConnection(level, EDGES.get(700), running));
            var previous = StructureFileStorage.connectionSnapshot(level);
            var path = state(level);
            var saved = Files.move(path, path.resolveSibling("before.json"));
            var blocker = Files.writeString(Files.createDirectory(path).resolve("keep"), "阻止提交");
            assertThrows(IllegalStateException.class, () -> StructureFileStorage.updateStructureConnection(
                    level, running, changed.get(700), ConnectionStatus.PLANNED));
            Files.delete(blocker);
            Files.delete(path);
            Files.move(saved, path);
            assertEquals(previous, StructureFileStorage.connectionSnapshot(level));
            StructureFileStorage.setStructureConnections(level, changed);
        });
        inTemporaryWorld(root, level -> assertEquals(changed, StructureFileStorage.getStructureConnections(level)));
    }

    @Test
    void damagedPageCannotBeReplacedByEmptyOrStaleData(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, EDGES);
            var path = page(level, 1);
            var saved = Files.readAllBytes(path);
            var original = Files.readAllBytes(state(level));
            Files.writeString(path, "[]");
            StructureFileStorage.clearForLevel(level);
            assertThrows(IllegalStateException.class, () -> StructureFileStorage.requireReadableConnections(level));
            assertThrows(IllegalStateException.class, () -> StructureFileStorage.setStructureConnections(level, List.of()));
            assertArrayEquals(original, Files.readAllBytes(state(level)));
            Files.write(path, saved);
        });
        inTemporaryWorld(root, level -> assertEquals(EDGES, StructureFileStorage.getStructureConnections(level)));
    }

    private static StructureConnection edge(int index, ConnectionStatus status) {
        var start = new BlockPos(2 * index, 64, 0);
        return new StructureConnection(start, start.east(), status);
    }

    private static void assertOnlySecondChanged(JsonArray before, JsonArray after) {
        assertEquals(before.size(), after.size());
        assertNotEquals(before.get(1), after.get(1));
        for (int i : List.of(0, 2, 3)) assertEquals(before.get(i), after.get(i));
    }

    private static Path state(ServerLevel level) {
        return FileStoragePathResolver.categoryRoot(level, "structures").resolve("state.json");
    }

    private static JsonArray pages(ServerLevel level) throws IOException {
        return JsonParser.parseString(Files.readString(state(level))).getAsJsonObject().getAsJsonArray("connectionPages");
    }

    private static Path page(ServerLevel level, int index) throws IOException {
        var entry = pages(level).get(index).getAsJsonObject();
        int slot = entry.get("alternate").getAsBoolean() ? 1 : 0;
        return state(level).resolveSibling("state.json.connections-" + entry.get("id").getAsInt() + "-" + slot + ".json");
    }
}
