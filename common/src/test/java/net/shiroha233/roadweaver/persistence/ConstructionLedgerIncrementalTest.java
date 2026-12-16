package net.shiroha233.roadweaver.persistence;

import java.nio.file.*;
import java.util.*;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 独立按旧比较口径拼完整文件，防止增量合并漏掉负键、同区块多指纹或失败项。 */
class ConstructionLedgerIncrementalTest {
    @TempDir Path root;
    record Pair(long chunk,long fingerprint){}

    @Test
    void 刻末从旧档追加负键和同块指纹并在保存时恢复有序快照() throws Exception {
        Path file = root.resolve("constructed-chunks-v3.txt");
        String old = "schema=3\nentry=3,4,11\n";
        Files.writeString(file, old);
        ChunkPos a = new ChunkPos(3, 4), b = new ChunkPos(-2, -7);
        var world = RoadConstructionLedger.openWorld(root);
        world.completed().markComplete(a, -4);
        world.completed().markComplete(b, 88);
        assertTrue(world.flushBackfill());
        String batch = Files.readString(file);
        assertTrue(batch.startsWith(old + "\n"));
        world.completed().markComplete(a, -4);
        assertTrue(world.flushBackfill());
        assertEquals(batch, Files.readString(file));

        var resumed = RoadConstructionLedger.openWorld(root);
        assertTrue(resumed.isSettled(a, 11));
        assertTrue(resumed.isSettled(a, -4));
        assertTrue(resumed.isSettled(b, 88));
        resumed.completed().markComplete(b, Long.MIN_VALUE);
        assertTrue(resumed.flushBackfill());
        assertTrue(Files.readString(file).startsWith(batch));
        assertTrue(RoadConstructionLedger.openWorld(root).isSettled(b, Long.MIN_VALUE));
        assertTrue(resumed.flush());
        assertEquals("# RoadWeaver constructed road chunks\nschema=3\nentry=-2,-7," + Long.MIN_VALUE
                + "\nentry=-2,-7,88\nentry=3,4,-4\nentry=3,4,11\n", Files.readString(file));
    }

    @Test
    void 追加中断只丢弃尾批并可继续写入() throws Exception {
        Path file = root.resolve("constructed-chunks-v3.txt");
        ChunkPos a = new ChunkPos(3, 4);
        var world = RoadConstructionLedger.openWorld(root);
        world.completed().markComplete(a, 10);
        assertTrue(world.flushBackfill());
        world.completed().markComplete(a, 20);
        assertTrue(world.flushBackfill());
        String prefix = Files.readString(file);
        world.completed().markComplete(a, 30);
        world.completed().markComplete(a, 40);
        assertTrue(world.flushBackfill());
        String all = Files.readString(file);
        for (int end = prefix.length(); end < all.length(); end++) {
            Files.writeString(file, all.substring(0, end));
            var recovered = RoadConstructionLedger.openWorld(root);
            assertTrue(recovered.isSettled(a, 10));
            assertTrue(recovered.isSettled(a, 20));
            assertFalse(recovered.isSettled(a, 30));
            assertFalse(recovered.isSettled(a, 40));
            recovered.completed().markComplete(a, 99);
            assertTrue(recovered.flushBackfill());
            var reopened = RoadConstructionLedger.openWorld(root);
            assertTrue(reopened.isSettled(a, 20), "截断位置 " + end);
            assertTrue(reopened.isSettled(a, 99));
            assertFalse(reopened.isSettled(a, 30));
        }
    }

    @Test
    void 追加后换路撤销同时保留其他未刷盘项() {
        ChunkPos a = new ChunkPos(3, 4);
        var world = RoadConstructionLedger.openWorld(root);
        world.completed().markComplete(a, 10);
        world.abandoned().markComplete(a, 20);
        assertTrue(world.flushBackfill());
        world.completed().markComplete(a, 30);
        world.abandoned().markComplete(a, 40);
        assertTrue(world.flushBackfill());
        world.completed().markComplete(a, 50);
        world.abandoned().markComplete(a, 60);
        var reopened = new HashSet<Long>();
        assertTrue(world.revokeForReplacement(Map.of(a.toLong(), Set.of(10L, 40L)), reopened));
        assertEquals(Set.of(a.toLong()), reopened);
        var after = RoadConstructionLedger.openWorld(root);
        assertFalse(after.isSettled(a, 10));
        assertTrue(after.abandoned().isComplete(a, 20));
        assertTrue(after.completed().isComplete(a, 30));
        assertFalse(after.isSettled(a, 40));
        assertTrue(after.completed().isComplete(a, 50));
        assertTrue(after.abandoned().isComplete(a, 60));
    }

    @Test
    void 增量写入失败后重试覆盖残尾并隔离校验错误() throws Exception {
        Path file = root.resolve("constructed-chunks-v3.txt");
        ChunkPos a = new ChunkPos(3, 4);
        var world = RoadConstructionLedger.openWorld(root);
        world.completed().markComplete(a, 10);
        assertTrue(world.flushBackfill());
        Files.writeString(file, "#残留", StandardOpenOption.APPEND);
        world.completed().markComplete(a, 20);
        assertFalse(world.flushBackfill());
        world.completed().markComplete(a, 30);
        assertTrue(world.flushBackfill());
        var reopened = RoadConstructionLedger.openWorld(root);
        assertTrue(reopened.isSettled(a, 10));
        assertTrue(reopened.isSettled(a, 20));
        assertTrue(reopened.isSettled(a, 30));
        reopened.completed().markComplete(a, 40);
        assertTrue(reopened.flushBackfill());
        Files.writeString(file, Files.readString(file).replace("entry=3,4,40", "entry=3,4,41"));
        var corrupt = RoadConstructionLedger.openWorld(root);
        assertFalse(corrupt.isSettled(a, 41));
        assertFalse(Files.exists(file));
    }

    @Test void partialWorldFlushRetriesOnlyTheMissingLedgerAndReopensBoth() throws Exception {
        var world = RoadConstructionLedger.openWorld(root);
        var complete = new ChunkPos(-2, 7);
        var abandoned = new ChunkPos(5, 6);
        world.completed().markComplete(complete, 101);
        world.abandoned().markComplete(abandoned, 102);
        Path obstacle = Files.createDirectory(root.resolve("abandoned-chunks-v3.txt"));
        Path blocker = Files.writeString(obstacle.resolve("blocked"), "占位");
        assertFalse(world.flush(), "拒建账本失败必须保留重试请求");
        var completedFile = root.resolve("constructed-chunks-v3.txt");
        assertTrue(RoadConstructionLedger.load(completedFile).isComplete(complete, 101));
        Files.setLastModifiedTime(completedFile, java.nio.file.attribute.FileTime.fromMillis(1000));
        var before = Files.getLastModifiedTime(completedFile);
        Files.delete(blocker);
        Files.delete(obstacle);
        assertTrue(world.flush());
        assertEquals(before, Files.getLastModifiedTime(completedFile), "成功写出的完工账本应跳过重写");
        var reopened = RoadConstructionLedger.openWorld(root);
        assertTrue(reopened.completed().isComplete(complete, 101));
        assertTrue(reopened.abandoned().isComplete(abandoned, 102));
    }

    @Test void failedIncrementalWriteRetriesWithoutAnyNewCompletion() throws Exception {
        Path file=root.resolve("incremental-retry.txt");var state=RoadConstructionLedger.load(file);
        var a=new ChunkPos(1,2);var b=new ChunkPos(-3,4);
        state.markComplete(a,17);RoadConstructionLedger.flush(state,()->file);
        state.markComplete(b,29);
        Path blocked=Files.writeString(root.resolve("file-blocks-directory"),"保留");
        var attempts=new ArrayList<RoadConstructionLedger.FlushTiming>();
        RoadConstructionLedger.flush(state,()->blocked.resolve("ledger"),attempts::add);
        // 不再markComplete，否则新置脏会掩盖上一轮失败丢失重试标记。
        RoadConstructionLedger.flush(state,()->file,attempts::add);
        assertEquals(List.of(false,true),attempts.stream().map(RoadConstructionLedger.FlushTiming::written).toList());
        var reopened=RoadConstructionLedger.load(file);
        assertTrue(reopened.isComplete(a,17));assertTrue(reopened.isComplete(b,29));
    }
    @Test void pathResolutionFailureKeepsTheWholeDirtySnapshotForRetry() throws Exception {
        Path file=root.resolve("retry.txt");var state=RoadConstructionLedger.load(file);
        var c=new ChunkPos(-4,7);state.markComplete(c,31);
        var cause=new IllegalStateException("路径解析失败");
        assertSame(cause,assertThrows(IllegalStateException.class,
                ()->RoadConstructionLedger.flush(state,()->{throw cause;})));
        RoadConstructionLedger.flush(state,()->file);
        assertTrue(Files.isRegularFile(file));assertTrue(RoadConstructionLedger.load(file).isComplete(c,31));
    }
    @Test void randomBatchesDuplicatesFailureRecoveryAndReopenMatchSchema3Bytes() throws Exception {
        Path file=root.resolve("ledger.txt");var state=RoadConstructionLedger.load(file);
        var expected=new HashSet<Pair>();var random=new Random(78143);
        Path obstacle=Files.writeString(root.resolve("blocked"),"原字节");
        for(int round=0;round<40;round++){
            for(int i=0;i<19;i++){
                var chunk=new ChunkPos(random.nextInt(21)-10,random.nextInt(21)-10);
                long fingerprint=i==0?Long.MIN_VALUE:i==1?Long.MAX_VALUE:random.nextInt(11)-5;
                state.markComplete(chunk,fingerprint);state.markComplete(chunk,fingerprint);
                expected.add(new Pair(chunk.toLong(),fingerprint));
            }
            if(round%7==0){
                var events=new ArrayList<RoadConstructionLedger.FlushTiming>();
                RoadConstructionLedger.flush(state,()->obstacle.resolve("ledger"),events::add);
                assertEquals(1,events.size());assertFalse(events.getFirst().written());
                assertEquals("原字节",Files.readString(obstacle));
                // 失败之后再加项，验证旧pending和新pending都在下一次原子提交中。
                var extra=new ChunkPos(round,-round);state.markComplete(extra,73);expected.add(new Pair(extra.toLong(),73));
            }
            RoadConstructionLedger.flush(state,()->file);
            var order=expected.stream().sorted(Comparator.comparingLong(Pair::chunk).thenComparingLong(Pair::fingerprint)).toList();
            var bytes=new StringBuilder("# RoadWeaver constructed road chunks\nschema=3\n");
            for(var e:order)bytes.append("entry=").append(ChunkPos.getX(e.chunk())).append(',')
                    .append(ChunkPos.getZ(e.chunk())).append(',').append(e.fingerprint()).append('\n');
            assertEquals(bytes.toString(),Files.readString(file),"第"+round+"轮完整字节");
            var reopened=RoadConstructionLedger.load(file);
            assertFalse(expected.isEmpty());
            for(var e:expected)assertTrue(reopened.isComplete(new ChunkPos(e.chunk()),e.fingerprint()));
            if(round%5==0)state=reopened;
        }
    }
}
