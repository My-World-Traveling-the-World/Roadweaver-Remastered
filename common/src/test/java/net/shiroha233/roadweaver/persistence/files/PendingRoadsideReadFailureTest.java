/* 文件职责：区分路边待办的暂时IO失败与已确认的JSON损坏。 */
package net.shiroha233.roadweaver.persistence.files;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.UncheckedIOException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PendingRoadsideReadFailureTest {
    @Test
    void unreadablePathRemainsForRetryAndDoesNotBecomeAnEmptySuccessfulRead(@TempDir Path root) throws Exception {
        var path = Files.createDirectory(root.resolve("pending.json"));
        assertThrows(UncheckedIOException.class, () -> PendingRoadsideContentFileStorage.read(path, String[].class));
        assertTrue(Files.isDirectory(path));
        try (var files = Files.list(root)) { assertEquals(1, files.count()); }
        Files.delete(path);
        Files.writeString(path, "[\"retained\"]");
        assertArrayEquals(new String[]{"retained"}, PendingRoadsideContentFileStorage.read(path, String[].class));
    }

    @Test
    void malformedBytesAreQuarantinedAfterASuccessfulRead(@TempDir Path root) throws Exception {
        var path = root.resolve("pending.json");
        Files.writeString(path, "[broken");
        assertNull(PendingRoadsideContentFileStorage.read(path, String[].class));
        assertFalse(Files.exists(path));
        try (var files = Files.list(root)) {
            assertTrue(files.anyMatch(file -> file.getFileName().toString().startsWith("pending.json.corrupt.")));
        }
    }
}
