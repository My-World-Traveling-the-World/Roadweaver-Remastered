/* 文件职责：控制台账写入停点，核对正常查询、并发记账与异步保存的收尾顺序。 */
package net.shiroha233.roadweaver.persistence;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

class ConstructionLedgerConcurrencyTest {
    @TempDir Path directory;

    @Test
    void concurrentReplayDefersWhileTheLedgerIsBeingRecovered() throws Exception {
        var state = RoadConstructionLedger.load(directory);
        Path file = Files.writeString(directory.resolve("ledger.txt"), "schema=3\nentry=1,2,101\n");
        var chunk = new ChunkPos(1, 2);
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        long retryAt = System.nanoTime() + 6_000_000_000L;
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var recovery = threads.submit(() -> RoadConstructionLedger.ensureAvailable(state, () -> {
                reading.countDown();
                await(release);
                return file;
            }, retryAt));
            try {
                assertTrue(reading.await(5, TimeUnit.SECONDS));
                var replay = threads.submit(() -> RoadConstructionLedger.ensureAvailable(state,
                        () -> fail("重读期间不能重复访问磁盘"), retryAt + 6_000_000_000L));
                assertFalse(replay.get(2, TimeUnit.SECONDS), "并发施工应让出，不能等待另一个线程读盘");
                assertThrows(IllegalStateException.class, () -> state.markComplete(chunk, 202));
                var closing = new CountDownLatch(1);
                var world = new RoadConstructionLedger.WorldState(directory, state, new RoadConstructionLedger.State());
                var close = threads.submit(() -> {
                    closing.countDown();
                    world.close();
                });
                assertTrue(closing.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> close.get(150, TimeUnit.MILLISECONDS),
                        "关闭世界应等待读盘结束，避免旧任务与重开并发访问同一文件");
                release.countDown();
                close.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertTrue(recovery.get(5, TimeUnit.SECONDS));
        }
        assertTrue(state.isComplete(chunk, 101));
        assertFalse(state.isComplete(chunk, 202));
    }

    @Test
    void blockedDiskWriteKeepsHealthyReadsAndNewCompletionsAvailable() throws Exception {
        Path file = directory.resolve("ledger.txt");
        var state = RoadConstructionLedger.load(file);
        var first = new ChunkPos(1, 2);
        var next = new ChunkPos(-3, 4);
        state.markComplete(first, 101);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var disk = threads.submit(() -> RoadConstructionLedger.flush(state, () -> {
                writing.countDown();
                await(release);
                return file;
            }));
            try {
                assertTrue(writing.await(5, TimeUnit.SECONDS));
                var query = threads.submit(() -> {
                    assertTrue(RoadConstructionLedger.ensureAvailable(state,
                            () -> fail("健康台账不需要重读"), System.nanoTime()));
                    assertTrue(state.isComplete(first, 101));
                    state.markComplete(next, 202);
                    return state.isComplete(next, 202);
                });
                assertTrue(query.get(2, TimeUnit.SECONDS), "磁盘停顿不能阻塞正常查询与记账");
            } finally {
                release.countDown();
            }
            disk.get(5, TimeUnit.SECONDS);
        }
        RoadConstructionLedger.flush(state, () -> file);
        var reopened = RoadConstructionLedger.load(file);
        assertTrue(reopened.isComplete(first, 101));
        assertTrue(reopened.isComplete(next, 202), "写盘期间新增的条目仍须保持待提交状态");
    }

    @Test
    void revocationWritesKeepOtherRoadsAvailableAndRetainConcurrentCompletions() throws Exception {
        Path file = directory.resolve("revoke.txt");
        var state = RoadConstructionLedger.load(file);
        var replaced = new ChunkPos(0, 1);
        var unrelated = new ChunkPos(-2, 4);
        state.markComplete(replaced, 11);
        state.markComplete(unrelated, 22);
        RoadConstructionLedger.flush(state, () -> file);
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var reopenedChunks = new HashSet<Long>();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var disk = threads.submit(() -> RoadConstructionLedger.revoke(state, () -> {
                writing.countDown();
                await(release);
                return file;
            }, Map.of(replaced.toLong(), Set.of(11L)), reopenedChunks));
            try {
                assertTrue(writing.await(5, TimeUnit.SECONDS));
                var healthy = threads.submit(() -> {
                    assertTrue(state.isComplete(unrelated, 22));
                    state.markComplete(unrelated, 33);
                    return state.isComplete(replaced, 11);
                });
                assertTrue(healthy.get(2, TimeUnit.SECONDS), "撤销持久化成功前仍保留旧施工证据");
            } finally {
                release.countDown();
            }
            assertTrue(disk.get(5, TimeUnit.SECONDS));
        }
        assertEquals(Set.of(replaced.toLong()), reopenedChunks);
        assertFalse(state.isComplete(replaced, 11));
        RoadConstructionLedger.flush(state, () -> file);
        var reopened = RoadConstructionLedger.load(file);
        assertFalse(reopened.isComplete(replaced, 11));
        assertTrue(reopened.isComplete(unrelated, 22));
        assertTrue(reopened.isComplete(unrelated, 33));
    }

    @Test
    void tickRequestsCoalesceAndCancelledSubmissionCanBeRetried() {
        var world = RoadConstructionLedger.openWorld(directory);
        var chunk = new ChunkPos(1, -2);
        world.completed().markComplete(chunk, 101);
        List<Runnable> queue = new ArrayList<>();
        for (int i = 0; i < 40; i++) assertFalse(world.requestBackfill(queue::add));
        assertEquals(1, queue.size());
        assertFalse(Files.exists(directory.resolve("constructed-chunks-v3.txt")));
        ((java.util.concurrent.Future<?>) queue.removeFirst()).cancel(false);
        assertFalse(world.requestBackfill(queue::add));
        assertEquals(1, queue.size());
        queue.removeFirst().run();
        assertTrue(world.requestBackfill(queue::add));
        assertTrue(queue.isEmpty());
        assertTrue(RoadConstructionLedger.openWorld(directory).isSettled(chunk, 101));
    }

    @Test
    void rejectedOrFailedBackgroundWritesRemainRetryableAndCloseDrainsQueuedWork() throws Exception {
        var world = RoadConstructionLedger.openWorld(directory);
        var chunk = new ChunkPos(3, 5);
        world.completed().markComplete(chunk, 201);
        assertFalse(world.requestBackfill(task -> {
            throw new java.util.concurrent.RejectedExecutionException("测试队列拒收");
        }));
        Path target = directory.resolve("constructed-chunks-v3.txt");
        Files.createDirectory(target);
        Path blocker = Files.writeString(target.resolve("occupied"), "不能覆盖");
        List<Runnable> queue = new ArrayList<>();
        assertFalse(world.requestBackfill(queue::add));
        queue.removeFirst().run();
        Files.delete(blocker);
        Files.delete(target);
        world.abandoned().markComplete(chunk, 202);
        assertFalse(world.requestBackfill(queue::add));
        world.close();
        String saved = Files.readString(target);
        queue.removeFirst().run();
        assertEquals(saved, Files.readString(target), "关闭后旧排队请求不能再改写文件");
        var reopened = RoadConstructionLedger.openWorld(directory);
        assertTrue(reopened.completed().isComplete(chunk, 201));
        assertTrue(reopened.abandoned().isComplete(chunk, 202));
        assertTrue(world.requestBackfill(task -> fail("关闭后不得排队")));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("测试写入停点未释放");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
