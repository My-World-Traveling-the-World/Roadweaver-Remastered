/* 文件职责：钉住「一条道路文件瞬时读不到，不许把索引永久改写」这条存储契约。 */
package net.shiroha233.roadweaver.persistence.chunk;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 暂时缺失或被锁住的聚合文件应触发只读降级，故障期间保留原索引。
 * 文件恢复后分别验证同实例重试与重新打开，两条路都应重新可见。
 * 独占读锁使用Windows文件共享选项，临时移走文件的用例不依赖该选项。
 */
class RoadChunkStoreReadFaultTest {

    /** 沿 X 轴的 2 格站距直路（满足 {@code MAX_CENTER_STEP=2}，可通过 isValidFinalRoad）。 */
    private static RoadData road(int z, long owner) {
        List<RoadSegmentPlacement> segments = new ArrayList<>();
        List<Integer> heights = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            BlockPos center = new BlockPos(i * 2, 64, z);
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
            heights.add(64);
        }
        return new RoadData(4, 1, List.of(), List.of(), segments, List.of(), heights, owner, owner + 1);
    }

    @Test
    void unrelatedCommitRepairsShardsLeftByFailedIndexReplacement(@TempDir Path root) throws Exception {
        var original = road(0, 1);
        var replacement = road(40, 3);
        var unrelated = road(80, 5);
        var verifier = new RoadShardVerifier(root);
        try (var store = new RoadChunkStore(root)) {
            store.addRoad(original);
            blockReplacement(root.resolve("index.json"), () -> assertThrows(IllegalStateException.class,
                    () -> store.replaceRoad(RoadFingerprint.compute(original), replacement)));
            assertEquals(List.of(original), store.loadAll());
            var partial = verifier.verify(store.peekSnapshot());
            assertFalse(partial.unexpected().isEmpty(), "故障发生前已写出替换稿的分片");
            assertFalse(partial.rebuild().isEmpty(), "故障发生前已移除旧稿的分片");
            store.addRoad(unrelated);
            assertEquals(List.of(original, unrelated), store.loadAll());
            assertTrue(verifier.verify(store.peekSnapshot()).matches(), "下一次提交即应恢复磁盘分片");
        }
    }

    @Test
    void repairRetryRewritesUncommittedRoadWithTheSameFileName(@TempDir Path root) throws Exception {
        var original = road(0, 1);
        var draft = road(40, 3);
        var revised = new RoadData(draft.width(), draft.roadType(), draft.materials(), draft.slabMaterials(),
                draft.roadSegmentList(), draft.spans(), Collections.nCopies(draft.targetY().size(), 65),
                draft.ownerA2dKey(), draft.ownerB2dKey());
        assertEquals(RoadFingerprint.compute(draft), RoadFingerprint.compute(revised));
        try (var store = new RoadChunkStore(root)) {
            store.addRoad(original);
            blockReplacement(root.resolve("index.json"), () -> assertThrows(IllegalStateException.class,
                    () -> store.addRoad(draft)));
        }
        try (var store = new RoadChunkStore(root)) {
            blockReplacement(root.resolve("schema.json"), () -> assertEquals(List.of(original), store.loadAll()));
            store.addRoad(revised);
            assertEquals(List.of(original, revised), store.loadAll());
        }
        try (var reopened = new RoadChunkStore(root)) {
            assertEquals(revised.targetY(), reopened.loadByFingerprint(RoadFingerprint.compute(revised)).targetY(),
                    "重开必须读取实际发布的标高，不能复用失败事务的同名 NBT");
        }
    }

    private static void blockReplacement(Path file, Runnable operation) throws IOException {
        Path saved = Files.move(file, file.resolveSibling(file.getFileName() + ".saved"));
        Files.createDirectory(file);
        Path marker = Files.writeString(file.resolve("occupied"), "阻止原子替换");
        try {
            operation.run();
        } finally {
            Files.delete(marker);
            Files.delete(file);
            Files.move(saved, file);
        }
    }

    @org.junit.jupiter.api.Tag("windows-file-lock")
    @Test void unlockedStoreRecoversBothRoadsWithoutReopening(@TempDir Path root) throws Exception {
        try (RoadChunkStore init = new RoadChunkStore(root)) { init.addRoads(List.of(road(0, 1), road(40, 3))); }
        Path target;
        try (var files = Files.list(root.resolve("roads"))) { target = files.findFirst().orElseThrow(); }
        var before = Files.readAllBytes(root.resolve("index.json"));
        try (var store = new RoadChunkStore(root)) {
            long future;
            try (var lock = FileChannel.open(target, StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ)) {
                assertEquals(1, store.loadAll().size());
                future = System.nanoTime() + 6_000_000_000L;
                assertFalse(store.readyForRecovery(future));
            }
            // 同一恢复窗口不重扫磁盘，过期后在原实例上重新取得两条道路。
            assertFalse(store.readyForRecovery(future + 1));
            assertTrue(store.readyForRecovery(future + 6_000_000_000L));
            assertEquals(2, store.loadAll().size());
            org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(root.resolve("index.json")));
        }
    }

    @Test void indexedRoadCanReturnAfterTemporarilyDisappearing(@TempDir Path root) throws Exception {
        try (var writer = new RoadChunkStore(root)) {
            writer.addRoads(List.of(road(0, 1), road(40, 3)));
        }
        Path target;
        try (var files = Files.list(root.resolve("roads"))) { target = files.findFirst().orElseThrow(); }
        Path index = root.resolve("index.json");
        byte[] before = Files.readAllBytes(index);
        Path parked = Files.move(target, root.resolve("parked.nbt"));
        try (var reader = new RoadChunkStore(root)) {
            assertEquals(1, reader.loadAll().size());
            assertFalse(reader.readyForRecovery(System.nanoTime()));
            assertFalse(reader.reloadedAfterReadFailure(), "部分视图尚未恢复");
            org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(index));
            // 在同一世界会话恢复文件后，原有索引应当能再次找到这条路。
            Files.move(parked, target);
            assertTrue(reader.readyForRecovery(System.nanoTime() + 6_000_000_000L));
            assertTrue(reader.reloadedAfterReadFailure(), "恢复后须作废曾从部分视图编译的计划");
            assertEquals(2, reader.loadAll().size());
            org.junit.jupiter.api.Assertions.assertArrayEquals(before, Files.readAllBytes(index));
        }
    }

    @Test
    @org.junit.jupiter.api.Tag("windows-file-lock")
    void 单条道路读失败时索引必须原样不动_解锁后必须重新看到两条(@TempDir Path root) throws Exception {
        RoadData first = road(0, 1L);
        RoadData second = road(40, 3L);
        assertTrue(RoadDataValidator.isValidFinalRoad(first), "夹具必须合法，否则测的是别的东西");
        assertTrue(RoadDataValidator.isValidFinalRoad(second), "夹具必须合法");

        // ① 建库：写两条
        try (RoadChunkStore store = new RoadChunkStore(root)) {
            store.addRoads(List.of(first, second));
            assertEquals(2, store.loadAll().size(), "建库后必须能看到两条");
        }

        Path index = root.resolve("index.json");
        Path roadDir = root.resolve("roads");
        String indexBefore = Files.readString(index);

        Path target;
        try (Stream<Path> files = Files.list(roadDir)) {
            target = files.filter(Files::isRegularFile).findFirst().orElseThrow();
        }
        long targetSize = Files.size(target);

        // ② 故障注入：独占读锁住其中一份 NBT
        try (FileChannel lock = FileChannel.open(target,
                StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ)) {
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> Files.readAllBytes(target));

            // ③ 故障期间打开：允许只看到一条（只读降级不是读挂）
            try (RoadChunkStore during = new RoadChunkStore(root)) {
                assertEquals(1, during.loadAll().size(),
                        "故障期间读视图允许少一条（这是只读降级，不是读失败）");
                // ★★ 核心断言：索引一个字节都不许改
                assertEquals(indexBefore, Files.readString(index), "单条道路读失败时必须保留原索引");
            }
        }

        assertEquals(targetSize, Files.readAllBytes(target).length, "解锁后原 NBT 必须仍可读且长度不变");

        // ④ 解锁后重新打开：必须重新看到两条
        try (RoadChunkStore after = new RoadChunkStore(root)) {
            assertEquals(2, after.loadAll().size(),
                    "★ P0-1 复活：解锁后仍只见一条 ⇒ 那条道路已被永久剔除（不可恢复）");
        }
        assertEquals(indexBefore, Files.readString(index), "全程结束后索引必须与初始逐字相同");
    }
}
