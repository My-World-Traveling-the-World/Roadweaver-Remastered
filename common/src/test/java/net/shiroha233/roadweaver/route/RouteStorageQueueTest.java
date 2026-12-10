/* 文件职责：验证路线保存队列的顺序、真实快照与失败后的重试。 */
package net.shiroha233.roadweaver.route;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RouteStorageQueueTest {
    @TempDir Path directory;

    @Test void laterSnapshotWinsEvenWhenTheOldWorldHasAlreadyLeft() throws Exception {
        Path file = directory.resolve("routes.json");
        var first = PlayerRoute.create("旧草稿");
        var latest = PlayerRoute.create("退出前最新草稿");
        var oldAccess = new RouteStorage.FileAccess();
        var initial = RouteStorage.enqueueSnapshot(file, List.of(first), oldAccess);
        var queued = RouteStorage.enqueueSnapshot(file, List.of(latest), oldAccess);
        assertTrue(initial.get(5, TimeUnit.SECONDS));
        assertTrue(queued.get(5, TimeUnit.SECONDS));
        var loaded = RouteStorage.loadFromFile(file, new RouteStorage.FileAccess());
        assertEquals(List.of(latest), List.copyOf(loaded.values()));
    }

    @Test void failedWriteDoesNotPoisonTheNextSubmission() throws Exception {
        Path file = directory.resolve("routes.json");
        var access = new RouteStorage.FileAccess();
        var route = PlayerRoute.create("重试草稿");
        Files.createDirectory(file);
        assertFalse(RouteStorage.enqueueSnapshot(file, List.of(route), access).get(5, TimeUnit.SECONDS));
        Files.delete(file);
        assertTrue(RouteStorage.enqueueSnapshot(file, List.of(route), access).get(5, TimeUnit.SECONDS));
        assertEquals(route, RouteStorage.loadFromFile(file, access).get(route.id()));
    }
    @Test void leavingWorldFlushesTheLatestQueuedSnapshot() throws Exception {
        Path file = directory.resolve("routes.json");
        var latest = PlayerRoute.create("离开世界前的草稿");
        var queued = RouteStorage.enqueueSnapshot(file, List.of(latest), new RouteStorage.FileAccess());
        RouteStorage.flushQueuedWrites();
        assertTrue(queued.isDone());
        assertTrue(queued.join());
        assertEquals(latest, RouteStorage.loadFromFile(file, new RouteStorage.FileAccess()).get(latest.id()));
    }

    @Test void brokenUtf8IsQuarantinedAndAllowsTheNextSave() throws Exception {
        Path file = directory.resolve("routes.json");
        byte[] broken = {(byte) 0xc3, 0x28};
        Files.write(file, broken);
        var access = new RouteStorage.FileAccess();
        assertTrue(RouteStorage.loadFromFile(file, access).isEmpty());
        assertFalse(Files.exists(file));
        try (var files = Files.list(directory)) {
            var quarantined = files.filter(path -> path.getFileName().toString().startsWith("routes.json.corrupt-"))
                    .findFirst().orElseThrow();
            assertArrayEquals(broken, Files.readAllBytes(quarantined));
        }
        var latest = PlayerRoute.create("恢复后的草稿");
        assertTrue(RouteStorage.enqueueSnapshot(file, List.of(latest), access).get(5, TimeUnit.SECONDS));
    }

}
