/* 文件职责：确认待生成路径的读盘故障保留原路径，解析损坏才执行隔离。 */
package net.shiroha233.roadweaver.planning.path;

import net.shiroha233.roadweaver.core.model.PlannedPathKey;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FilePlannedPathIoTest {
    @Test
    void readFailureKeepsThePathAndCanRecover(@TempDir Path root) throws Exception {
        var store = new FilePlannedPathStore(root);
        var path = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 64, 0));
        var key = PlannedPathKey.of(path.getFirst(), path.getLast());
        store.save(key, "fp", path);
        Path file;
        try (var files = Files.list(root)) { file = files.findFirst().orElseThrow(); }
        var bytes = Files.readAllBytes(file);
        Files.delete(file);
        Files.createDirectory(file);
        assertThrows(IOException.class, () -> store.load(key, "fp"));
        assertTrue(Files.isDirectory(file));
        Files.delete(file);
        Files.write(file, bytes);
        assertEquals(path, store.load(key, "fp").orElseThrow());
    }
}
