package net.shiroha233.roadweaver.persistence;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.persistence.chunk.RoadChunkStore;
import net.shiroha233.roadweaver.persistence.chunk.RoadFingerprint;
import net.shiroha233.roadweaver.persistence.chunk.RoadFingerprint.ConstructionChange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class RoadConstructionLedgerTest {
    @TempDir Path directory;

    @Test
    void 桥弯入的邻块可查到未完工道路并从索引重开() throws Exception {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int z = 0; z <= 128; z++) {
            var center = new BlockPos(21, 64, z);
            stations.add(new RoadSegmentPlacement(center, List.of(center.west(), center, center.east())));
        }
        var bridge = new RoadSpan(stations.getFirst().middlePos(), stations.getLast().middlePos(), SpanType.BRIDGE);
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(bridge),
                java.util.Collections.nCopies(stations.size(), 64), 1L, 2L);
        assertTrue(RoadDataValidator.isValidFinalRoad(road));
        var target = new ChunkPos(0, 4);
        long fingerprint = RoadFingerprint.compute(road);
        var index = directory.resolve("curve-index");
        try (var store = new RoadChunkStore(index)) {
            // 原路面最西是 X=20。真实弯后进 X=15 的块要参与交付，空台账不能直接判已完成。
            assertTrue(store.addRoads(List.of(road)).delivered().contains(target.toLong()));
            assertFalse(store.allRoadFingerprintsMatch(target, id -> id != fingerprint));
        }
        try (var reopened = new RoadChunkStore(index)) {
            assertEquals(List.of(road), reopened.queryChunk(target));
            assertTrue(reopened.allRoadFingerprintsMatch(target, id -> id == fingerprint));
        }
    }

    @Test
    void 索引覆盖将来可合并的桥段和弯曲邻块() throws Exception {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int z = 0; z <= 128; z++) {
            var center = new BlockPos(21, 64, z);
            stations.add(new RoadSegmentPlacement(center, List.of(center.west(), center, center.east())));
        }
        var spans = List.of(new RoadSpan(stations.getFirst().middlePos(), stations.get(48).middlePos(), SpanType.BRIDGE),
                new RoadSpan(stations.get(80).middlePos(), stations.getLast().middlePos(), SpanType.BRIDGE));
        var road = new RoadData(3, 0, List.of(), List.of(), stations, spans,
                java.util.Collections.nCopies(stations.size(), 64), 1L, 2L);
        var target = new ChunkPos(0, 4);
        // 单段都不足一百格，只有把间隔上限调到 32 后才会弯进这个块。
        // 索引在游戏运行中会持续使用，因此在写入时就应覆盖这个未来的落点。
        try (var store = new RoadChunkStore(directory.resolve("merge-index"))) {
            assertTrue(store.addRoads(List.of(road)).delivered().contains(target.toLong()));
            assertEquals(List.of(road), store.queryChunk(target));
        }
    }

    @Test
    void 完工写入必须能通过新台账读回() throws Exception {
        Path file = directory.resolve("constructed-chunks-v3.txt");
        ChunkPos chunk = new ChunkPos(-3, 7);
        long fingerprint = 123_456_789L;
        var running = RoadConstructionLedger.load(file);
        assertFalse(running.isComplete(chunk, fingerprint));
        running.markComplete(chunk, fingerprint);
        assertTrue(running.isComplete(chunk, fingerprint));
        RoadConstructionLedger.flush(running, () -> file);

        // 重读文件构造独立状态，不能用仍在内存里的对象冒充持久化。
        assertTrue(Files.isRegularFile(file), "M4：新增完工条目应触发写盘");
        String contents = Files.readString(file);
        assertTrue(contents.lines().anyMatch("schema=3"::equals));
        assertTrue(contents.lines().anyMatch("entry=-3,7,123456789"::equals));
        var reopened = RoadConstructionLedger.load(file);
        assertTrue(reopened.isComplete(chunk, fingerprint));
        assertFalse(reopened.isComplete(new ChunkPos(3, 7), fingerprint));
        assertFalse(reopened.isComplete(chunk, fingerprint + 1));
    }

    @Test
    void 拒建终态重开后停止补建且不写进完工文件() throws Exception {
        var chunk = new ChunkPos(-3, 7);
        var world = RoadConstructionLedger.openWorld(directory);
        world.completed().markComplete(chunk, 100);
        world.flush();
        var completedPath = directory.resolve("constructed-chunks-v3.txt");
        var completedContents = Files.readString(completedPath);
        world.abandoned().markComplete(chunk, 200);
        world.flush();

        // 用文件重开区分调度已结案与实体施工完成。
        var reopened = RoadConstructionLedger.openWorld(directory);
        assertTrue(reopened.isAvailable(System.nanoTime()));
        assertTrue(reopened.isSettled(chunk, 100));
        assertTrue(reopened.isSettled(chunk, 200));
        assertFalse(reopened.completed().isComplete(chunk, 200));
        assertFalse(reopened.isSettled(chunk, 201));
        assertEquals(completedContents, Files.readString(completedPath));
    }

    @Test
    void 替换道路只撤销命中的区块及道路并且重开仍生效() {
        var completeChunk = new ChunkPos(-3, 7);
        var abandonedChunk = new ChunkPos(4, -1);
        var unmatchedChunk = new ChunkPos(9, 2);
        var world = RoadConstructionLedger.openWorld(directory);
        world.completed().markComplete(completeChunk, 100);
        world.completed().markComplete(completeChunk, 200);
        world.completed().markComplete(unmatchedChunk, 100);
        world.abandoned().markComplete(abandonedChunk, 100);
        world.abandoned().markComplete(abandonedChunk, 300);
        world.flush();
        // 待刷盘的其他施工结果也要随这次提交保留。
        world.completed().markComplete(completeChunk, 400);
        var reopenedChunks = new HashSet<Long>();
        assertTrue(world.revokeForReplacement(Map.of(
                completeChunk.toLong(), Set.of(100L),
                abandonedChunk.toLong(), Set.of(100L),
                unmatchedChunk.toLong(), Set.of(999L)), reopenedChunks));
        assertEquals(Set.of(completeChunk.toLong(), abandonedChunk.toLong()), reopenedChunks);
        assertFalse(world.isSettled(completeChunk, 100));
        assertFalse(world.isSettled(abandonedChunk, 100));

        // 撤销后的常规刷盘不能从排序快照复活旧道路。
        world.abandoned().markComplete(abandonedChunk, 500);
        world.flush();
        var reopened = RoadConstructionLedger.openWorld(directory);
        assertFalse(reopened.isSettled(completeChunk, 100));
        assertFalse(reopened.isSettled(abandonedChunk, 100));
        assertTrue(reopened.completed().isComplete(completeChunk, 200));
        assertTrue(reopened.completed().isComplete(completeChunk, 400));
        assertTrue(reopened.abandoned().isComplete(abandonedChunk, 300));
        assertTrue(reopened.abandoned().isComplete(abandonedChunk, 500));
        assertTrue(reopened.completed().isComplete(unmatchedChunk, 100));
    }

    @Test
    void 第二份台账写失败会拒绝替换且可以完整重试() throws Exception {
        var completeChunk = new ChunkPos(-3, 7);
        var abandonedChunk = new ChunkPos(4, -1);
        var world = RoadConstructionLedger.openWorld(directory);
        world.completed().markComplete(completeChunk, 100);
        world.abandoned().markComplete(abandonedChunk, 100);
        world.flush();
        Path abandonedFile = directory.resolve("abandoned-chunks-v3.txt");
        Path backup = Files.move(abandonedFile, directory.resolve("abandoned-backup.txt"));
        // 非空目录不能被临时文件替换，制造跨平台的实际落盘失败。
        Path blockingFile = Files.writeString(Files.createDirectory(abandonedFile).resolve("blocked"), "occupied");
        var roadIds = Map.of(completeChunk.toLong(), Set.of(100L), abandonedChunk.toLong(), Set.of(100L));
        var reopenedChunks = new HashSet<Long>();

        assertFalse(world.revokeForReplacement(roadIds, reopenedChunks));
        assertEquals(Set.of(completeChunk.toLong()), reopenedChunks);
        assertFalse(RoadConstructionLedger.openWorld(directory).completed().isComplete(completeChunk, 100));
        assertTrue(world.isSettled(abandonedChunk, 100), "失败时必须保留待撤销的旧项");

        Files.delete(blockingFile);
        Files.delete(abandonedFile);
        Files.move(backup, abandonedFile);
        assertTrue(RoadConstructionLedger.openWorld(directory).isSettled(abandonedChunk, 100));
        assertTrue(world.revokeForReplacement(roadIds, reopenedChunks));
        assertEquals(Set.of(completeChunk.toLong(), abandonedChunk.toLong()), reopenedChunks);
        assertFalse(RoadConstructionLedger.openWorld(directory).isSettled(abandonedChunk, 100));
    }

    @Test
    void 任一台账读取失败时两份台账都不可撤销() throws Exception {
        var chunk = new ChunkPos(-3, 7);
        var world = RoadConstructionLedger.openWorld(directory);
        world.completed().markComplete(chunk, 100);
        world.flush();
        Path completedFile = directory.resolve("constructed-chunks-v3.txt");
        Path abandonedFile = directory.resolve("abandoned-chunks-v3.txt");
        byte[] before = Files.readAllBytes(completedFile);
        // 即使完工台账可读，也不能让未知的拒建记录掩盖替换后的道路。
        Files.writeString(abandonedFile, "schema=3\nentry=bad,7,100\n");
        var degraded = RoadConstructionLedger.openWorld(directory);
        var reopenedChunks = new HashSet<Long>();
        assertFalse(degraded.revokeForReplacement(Map.of(chunk.toLong(), Set.of(100L)), reopenedChunks));
        assertTrue(reopenedChunks.isEmpty());
        assertTrue(degraded.completed().isComplete(chunk, 100));
        assertArrayEquals(before, Files.readAllBytes(completedFile));
    }

    @Test
    void 重复标记不需要再次解析路径() {
        Path file = directory.resolve("ledger.txt");
        ChunkPos chunk = new ChunkPos(4, -7);
        var state = RoadConstructionLedger.load(file);
        state.markComplete(chunk, 456L);
        RoadConstructionLedger.flush(state, () -> file);
        assertTrue(RoadConstructionLedger.load(file).isComplete(chunk, 456L));
        state.markComplete(chunk, 456L);
        RoadConstructionLedger.flush(state, () -> fail("重复标记不能触发写盘"));
    }

    @Test
    void failedWriteRemainsDirtyAndCanBeRetriedAndReopened() throws Exception {
        // 用普通文件堵住目录，确保原子写真实失败；只检查内存标记抓不到落盘退化。
        Path closedParent = Files.writeString(directory.resolve("not-a-directory"), "occupied");
        Path valid = directory.resolve("recovered.txt");
        var state = RoadConstructionLedger.load(valid);
        var first = new ChunkPos(-3, 1);
        var second = new ChunkPos(2, -4);
        state.markComplete(first, 51L);
        state.markComplete(second, -79L);
        var attempts = new ArrayList<RoadConstructionLedger.FlushTiming>();
        RoadConstructionLedger.flush(state, () -> closedParent.resolve("ledger.txt"), attempts::add);
        RoadConstructionLedger.flush(state, () -> valid, attempts::add);
        RoadConstructionLedger.flush(state, () -> fail("成功重试后无变化不落盘"), attempts::add);

        assertEquals(List.of(false, true), attempts.stream().map(RoadConstructionLedger.FlushTiming::written).toList());
        assertEquals(List.of(2, 2), attempts.stream().map(RoadConstructionLedger.FlushTiming::entries).toList());
        assertEquals(Files.size(valid), attempts.get(1).bytes());
        var reopened = RoadConstructionLedger.load(valid);
        assertTrue(reopened.isComplete(first, 51L));
        assertTrue(reopened.isComplete(second, -79L));
    }

    @Test
    void 重开后同一身份的剖面跨度和占地变化仍可识别且旧台账不变() throws Exception {
        Path index = directory.resolve("roads");
        Path ledger = directory.resolve("constructed-chunks-v3.txt");
        ChunkPos originalChunk = new ChunkPos(0, 0), newFootprintChunk = new ChunkPos(0, 1);
        var original = road(64, false, false);
        var profileOnly = road(65, false, false);
        var spansOnly = road(64, true, false);
        var columnsOnly = road(64, false, true);
        var replacement = road(65, true, true);
        long fingerprint = RoadFingerprint.compute(original);
        assertNotEquals(0, fingerprint);
        assertEquals(fingerprint, RoadFingerprint.compute(replacement));
        assertTrue(RoadDataValidator.isValidFinalRoad(original));
        assertTrue(RoadDataValidator.isValidFinalRoad(replacement));
        try (var store = new RoadChunkStore(index)) {
            store.addRoad(original);
            assertEquals(1, store.queryChunk(originalChunk).size());
            assertTrue(store.queryChunk(newFootprintChunk).isEmpty());
        }
        var running = RoadConstructionLedger.load(ledger);
        running.markComplete(originalChunk, fingerprint);
        RoadConstructionLedger.flush(running, () -> ledger);
        String ledgerBytes = Files.readString(ledger);

        try (var reopened = new RoadChunkStore(index)) {
            // 和从 NBT 读回的旧内容对比，不能拿新对象和自己做对照。
            RoadData persisted = reopened.loadByFingerprint(fingerprint);
            assertEquals(original, persisted);
            assertEquals(Set.of(), RoadFingerprint.constructionChanges(persisted, road(64, false, false)));
            assertAll(
                    () -> assertEquals(Set.of(ConstructionChange.PROFILE),
                            RoadFingerprint.constructionChanges(persisted, profileOnly)),
                    () -> assertEquals(Set.of(ConstructionChange.SPANS),
                            RoadFingerprint.constructionChanges(persisted, spansOnly)),
                    () -> assertEquals(Set.of(ConstructionChange.STATIONS_AND_COLUMNS),
                            RoadFingerprint.constructionChanges(persisted, columnsOnly)));
            reopened.replaceRoad(fingerprint, replacement);
        }
        try (var reopened = new RoadChunkStore(index)) {
            assertEquals(replacement, reopened.loadByFingerprint(fingerprint));
            assertEquals(List.of(replacement), reopened.queryChunk(newFootprintChunk));
        }

        // 捕获兼容性边界：旧记录确实只识别道路键，影子不清空台账，也不把新邻区报完工。
        var oldLedger = RoadConstructionLedger.load(ledger);
        assertTrue(oldLedger.isComplete(originalChunk, RoadFingerprint.compute(replacement)));
        assertFalse(oldLedger.isComplete(newFootprintChunk, fingerprint));
        assertEquals(ledgerBytes, Files.readString(ledger));
    }

    private static RoadData road(int target, boolean bridge, boolean spill) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        var targets = new ArrayList<Integer>();
        for (int i = 0; i < 8; i++) {
            // 四格路的索引还自动加两格圆盘；把原中心放在 z=13，只有新增的 z=16 会跨区块。
            var center = new BlockPos(i * 2, 64, 13);
            stations.add(new RoadSegmentPlacement(center, spill
                    ? List.of(center, center.south(), center.south(2), center.south(3)) : List.of(center)));
            targets.add(target);
        }
        var spans = bridge ? List.of(new RoadSpan(stations.get(2).middlePos(), stations.get(5).middlePos(),
                SpanType.BRIDGE)) : List.<RoadSpan>of();
        return new RoadData(4, 1, List.of(), List.of(), stations, spans, targets, 1, 2);
    }
}
