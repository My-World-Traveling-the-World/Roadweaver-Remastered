/* 文件职责：用临时世界复测大型结构表与连接主文件分开落盘后的提交、重开与故障恢复。 */
package net.shiroha233.roadweaver.generation;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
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
import static net.shiroha233.roadweaver.persistence.files.StructureFileStorage.SOURCE_MANUAL;
import static net.shiroha233.roadweaver.persistence.files.StructureFileStorage.SOURCE_PREDICTED;
import static org.junit.jupiter.api.Assertions.*;

class StructureTableReplayTest {
    private static final List<StructureInfo> VILLAGES = IntStream.range(0, 256)
            .mapToObj(i -> new StructureInfo(new BlockPos(32 * i, 70, -48), "minecraft:village_plains")).toList();
    private static final StructureConnection EDGE = new StructureConnection(VILLAGES.getFirst().pos(), VILLAGES.getLast().pos());

    @Test
    void connectionAndPlayerChangesLeaveTheSameStructureFileUntouched(@TempDir Path root) throws Exception {
        var route = UUID.randomUUID();
        var completed = new StructureConnection(EDGE.from(), EDGE.to(), ConnectionStatus.COMPLETED);
        var manual = new StructureConnection(EDGE.from(), EDGE.to().above());
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addStructures(level, VILLAGES, SOURCE_PREDICTED);
            var selected = table(level);
            var stamp = Files.setLastModifiedTime(selected, FileTime.fromMillis(1000));
            var before = Files.getLastModifiedTime(stamp);
            StructureFileStorage.migrateLegacyConnections(level, () -> List.of(EDGE));
            StructureFileStorage.setStructureConnections(level, List.of(completed));
            assertEquals(List.of(manual), StructureFileStorage.addPlayerConnections(level, route, List.of(manual), "手绘"));
            assertEquals(selected, table(level));
            assertEquals(before, Files.getLastModifiedTime(selected));
            assertFalse(header(level).has("structureLocations"));
            assertFalse(header(level).has("structureSources"));
        });
        inTemporaryWorld(root, level -> {
            assertEquals(List.of(completed, manual), StructureFileStorage.getStructureConnections(level));
            assertTrue(StructureFileStorage.hasPlayerPreload(level, route));
            assertEquals("手绘", StructureFileStorage.playerRouteSubmissions(level, route).getFirst().snapshot());
            StructureFileStorage.setStructureConnections(level, List.of(completed));
            StructureFileStorage.setPlayerPreload(level, route, false);
            StructureFileStorage.suppressConnection(level, EDGE.to(), EDGE.from());
        });
        inTemporaryWorld(root, level -> {
            StructureFileStorage.migrateLegacyConnections(level, () -> fail("已取消的边不能重新迁移"));
            assertTrue(StructureFileStorage.getStructureConnections(level).isEmpty());
            assertTrue(StructureFileStorage.isConnectionSuppressed(level, EDGE.from(), EDGE.to()));
            assertTrue(StructureFileStorage.playerRouteSubmissions(level, route).isEmpty());
            assertFalse(StructureFileStorage.hasPlayerPreload(level, route));
            assertEquals(VILLAGES, StructureFileStorage.getStructureLocations(level).structureInfos());
        });
    }

    @Test
    void legacyInlineStateMigratesOnFirstWriteAndRetainsSources(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var path = state(level);
            Files.createDirectories(path.getParent());
            String positions = VILLAGES.stream().map(village -> "{\"x\":" + village.pos().getX() + ",\"y\":70,\"z\":-48}")
                    .collect(java.util.stream.Collectors.joining(","));
            var old = "{\"structureLocations\":{\"structureLocations\":[" + positions + "]},\"meta\":{\"legacy\":\"保留\"}}";
            Files.writeString(path, old);
            assertEquals(VILLAGES.size(), StructureFileStorage.getStructureLocations(level).structureInfos().size());
            assertEquals(old, Files.readString(path));
            StructureFileStorage.setStructureConnections(level, List.of(EDGE));
            assertTrue(Files.isRegularFile(table(level)));
            assertEquals("保留", header(level).getAsJsonObject("meta").get("legacy").getAsString());
        });
        inTemporaryWorld(root, level -> {
            assertEquals(SOURCE_PREDICTED, StructureFileStorage.sourceAt(level, EDGE.to()));
            assertEquals(List.of(EDGE), StructureFileStorage.getStructureConnections(level));
            assertEquals(VILLAGES.size(), StructureFileStorage.getStructureLocations(level).structureInfos().size());
        });
    }

    @Test
    void sourceOnlyChangeAndEmptyPolicyResetSurviveReopen(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addStructures(level, VILLAGES, SOURCE_PREDICTED);
            var previous = table(level);
            StructureFileStorage.addStructures(level, List.of(new StructureInfo(EDGE.from(), "unknown")), SOURCE_MANUAL);
            assertNotEquals(previous, table(level));
        });
        inTemporaryWorld(root, level -> {
            assertEquals(SOURCE_MANUAL, StructureFileStorage.sourceAt(level, EDGE.from()));
            StructureFileStorage.ensurePolicy(level, "保留手动");
            assertEquals(List.of(VILLAGES.getFirst()), StructureFileStorage.getStructureLocations(level).structureInfos());
            StructureFileStorage.setStructureLocations(level, null);
            StructureFileStorage.addStructures(level, VILLAGES, SOURCE_PREDICTED);
            StructureFileStorage.ensurePolicy(level, "清空预测");
        });
        inTemporaryWorld(root, level -> assertFalse(StructureFileStorage.hasAnyStructure(level)));
    }

    @Test
    void interruptedScanPublishesNeitherNewPositionsNorWindowUntilRetry(@TempDir Path root) throws Exception {
        var extra = new StructureInfo(EDGE.to().east(16), "minecraft:village_savanna");
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addStructures(level, VILLAGES, SOURCE_PREDICTED);
            var selected = table(level);
            var path = state(level);
            var saved = Files.move(path, path.resolveSibling("before.json"));
            var block = Files.writeString(Files.createDirectory(path).resolve("block"), "阻止主文件提交");
            assertThrows(IllegalStateException.class, () -> StructureFileStorage.addStructuresAndMarkScanWindowDone(
                    level, List.of(extra), SOURCE_PREDICTED, 0, 0, 127, 127));
            Files.delete(block);
            Files.delete(path);
            Files.move(saved, path);
            assertEquals(selected, table(level));
        });
        inTemporaryWorld(root, level -> {
            assertEquals(VILLAGES, StructureFileStorage.getStructureLocations(level).structureInfos());
            assertTrue(StructureFileStorage.claimScanWindow(level, 0, 0, 127, 127));
            StructureFileStorage.addStructuresAndMarkScanWindowDone(level, List.of(extra), SOURCE_PREDICTED, 0, 0, 127, 127);
        });
        inTemporaryWorld(root, level -> {
            assertEquals(extra, StructureFileStorage.getStructureLocations(level).structureInfos().getLast());
            assertFalse(StructureFileStorage.claimScanWindow(level, 0, 0, 127, 127));
        });
    }

    @Test
    void missingOrMismatchedTableNeverRestoresStaleBackup(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addStructures(level, VILLAGES, SOURCE_PREDICTED);
            var older = table(level);
            StructureFileStorage.addStructures(level, List.of(VILLAGES.getFirst()), SOURCE_MANUAL);
            StructureFileStorage.setStructureConnections(level, List.of(EDGE));
            var selected = table(level);
            var original = Files.readAllBytes(state(level));
            var saved = Files.move(selected, selected.resolveSibling("saved.json"));
            for (boolean wrongVersion : List.of(false, true)) {
                if (wrongVersion) Files.copy(older, selected);
                StructureFileStorage.clearForLevel(level);
                assertThrows(IllegalStateException.class, () -> StructureFileStorage.requireReadableConnections(level));
                assertThrows(IllegalStateException.class, () -> StructureFileStorage.setStructureConnections(level, List.of()));
                assertArrayEquals(original, Files.readAllBytes(state(level)));
            }
            Files.move(saved, selected, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        });
        inTemporaryWorld(root, level -> {
            assertEquals(SOURCE_MANUAL, StructureFileStorage.sourceAt(level, EDGE.from()));
            assertEquals(List.of(EDGE), StructureFileStorage.getStructureConnections(level));
        });
    }

    private static Path state(ServerLevel level) {
        return FileStoragePathResolver.categoryRoot(level, "structures").resolve("state.json");
    }

    private static JsonObject header(ServerLevel level) throws IOException {
        return JsonParser.parseString(Files.readString(state(level))).getAsJsonObject();
    }

    private static Path table(ServerLevel level) throws IOException {
        return state(level).resolveSibling(header(level).get("structureTable").getAsString());
    }
}
