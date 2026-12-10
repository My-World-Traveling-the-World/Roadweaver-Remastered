/* 文件职责：验证结构扫描认领边界、历史窗口键及结构状态JSON往返。 */
package net.shiroha233.roadweaver.persistence.files;

import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class StructureStateCompatibilityTest {
    @ParameterizedTest
    @CsvSource(value = {
            "null,1000,true", "0,1000,true", "1000,1000000,false",
            "-1000,1599,false", "-1000,1600,true", "-1000,999,false"
    }, nullValues = "null")
    void scanClaimsPreserveCompletedAndTenMinuteTimeoutStates(Long storedAt, long now, boolean accepted) {
        var scans = new HashMap<Long, Long>();
        long key = StructureScanWindowTracker.windowKey(-128, -256, -1, -129);
        if (storedAt != null) scans.put(key, storedAt);
        assertEquals(accepted, StructureScanWindowTracker.claim(scans, key, now));
        assertEquals(accepted ? Long.valueOf(-now) : storedAt, scans.get(key));
    }

    @ParameterizedTest
    @CsvSource({
            "0,0,127,127,5472022529416094059",
            "-128,-256,-1,-129,-3434294605362349461",
            "-2147483648,2147483647,2147483647,-2147483648,-630233834608971913"
    })
    void scanWindowKeysKeepTheExistingDiskRepresentation(int minX, int minZ, int maxX, int maxZ, long storedKey) {
        assertEquals(storedKey, StructureScanWindowTracker.windowKey(minX, minZ, maxX, maxZ));
    }

    @Test
    void legacyCoordinatesConnectionStatusAndScanClaimsSurviveActualFileRoundTrip(@TempDir Path root) throws Exception {
        Path source = root.resolve("state.json");
        Files.writeString(source, """
                {
                  "structureLocations": {
                    "structureLocations": [{"x":-16,"y":71,"z":32}],
                    "structureInfos": []
                  },
                  "connections": [{
                    "from":{"x":-16,"y":71,"z":32},
                    "to":{"x":48,"y":83,"z":-64},
                    "status":"GENERATING"
                  }],
                  "failedFallbackAttempts":null,
                  "suppressedConnections":null,
                  "scanTiles":{"5472022529416094059":-1700000000},
                  "meta":{"sentinel":"旧档结构"}
                }
                """);
        var loaded = StructureFileStorage.readFileState(source, false);
        assertFalse(loaded.readFailed);
        assertTrue(loaded.failedFallbackAttempts.isEmpty());
        assertTrue(loaded.suppressedConnections.isEmpty());
        var position = new BlockPos(-16, 71, 32);
        assertEquals(List.of(position), loaded.structureLocations.structureLocations());
        assertEquals(position, loaded.structureLocations.structureInfos().getFirst().pos());
        assertEquals(ConnectionStatus.GENERATING, loaded.connections.getFirst().status());
        assertEquals(new BlockPos(48, 83, -64), loaded.connections.getFirst().to());
        assertEquals(-1700000000L, loaded.scanTiles.get(5472022529416094059L));
        StructureFileStorage.writeFileState(source, loaded);
        var json = JsonParser.parseString(Files.readString(source)).getAsJsonObject();
        assertFalse(json.has("readFailed"));
        assertFalse(json.has("structureBuckets"));
        assertEquals("旧档结构", json.getAsJsonObject("meta").get("sentinel").getAsString());
        var encodedPosition = json.getAsJsonObject("structureLocations")
                .getAsJsonArray("structureLocations").get(0).getAsJsonObject();
        assertEquals(3, encodedPosition.size());
        assertEquals(-16, encodedPosition.get("x").getAsInt());
        assertEquals(71, encodedPosition.get("y").getAsInt());
        assertEquals(32, encodedPosition.get("z").getAsInt());
        var reopened = StructureFileStorage.readFileState(source, false);
        assertEquals(loaded.connections, reopened.connections);
        assertEquals(loaded.scanTiles, reopened.scanTiles);
    }
    @Test
    void corruptUtf8StateIsQuarantinedBeforeParsing(@TempDir Path root) throws Exception {
        Path source = root.resolve("state.json");
        byte[] broken = {(byte) 0xc3, 0x28};
        Files.write(source, broken);
        var loaded = StructureFileStorage.readFileState(source, false);
        assertFalse(loaded.readFailed);
        assertFalse(Files.exists(source));
        try (var files = Files.list(root)) {
            var quarantined = files.filter(path -> path.getFileName().toString().startsWith("state.json.corrupt."))
                    .findFirst().orElseThrow();
            assertArrayEquals(broken, Files.readAllBytes(quarantined));
        }
        StructureFileStorage.writeFileState(source, loaded);
        assertFalse(StructureFileStorage.readFileState(source, false).readFailed);
    }

}
