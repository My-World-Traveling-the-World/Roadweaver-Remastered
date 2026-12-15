/* 文件职责：从世界存储入口验证连接分页、只读队列、旧格式迁移和中断重试。 */
package net.shiroha233.roadweaver.generation;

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
            var path = state(level);
            var saved = Files.move(path, path.resolveSibling("before.json"));
            var blocker = Files.writeString(Files.createDirectory(path).resolve("keep"), "阻止提交");
            assertThrows(IllegalStateException.class, () -> StructureFileStorage.setStructureConnections(level, changed));
            Files.delete(blocker);
            Files.delete(path);
            Files.move(saved, path);
            assertEquals(EDGES, StructureFileStorage.connectionSnapshot(level).all());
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
