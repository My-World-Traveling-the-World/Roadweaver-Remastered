/* 文件职责：验证桥隧终验共列复用、异常重试和单路结束后的释放。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSession;
import java.util.HashMap;
import java.util.List;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class OriginalColumnReadScopeTest {
    @Test void aConstructionSliceReusesTheNoiseColumnButChecksEachDeckHeightAgain() {
        var original = BuiltInRegistries.FLUID.getTags().collect(java.util.stream.Collectors.toMap(
                pair -> pair.getFirst(), pair -> pair.getSecond().stream().toList()));
        original.putIfAbsent(FluidTags.WATER, List.of());
        var tags = new HashMap<>(original);
        tags.put(FluidTags.WATER, List.of(BuiltInRegistries.FLUID.wrapAsHolder(Fluids.WATER),
                BuiltInRegistries.FLUID.wrapAsHolder(Fluids.FLOWING_WATER)));
        BuiltInRegistries.FLUID.bindTags(tags);
        var reads = new AtomicInteger();
        var states = new BlockState[6064];
        java.util.Arrays.fill(states, Blocks.AIR.defaultBlockState());
        states[70] = Blocks.WATER.defaultBlockState();
        states[6063] = Blocks.STONE.defaultBlockState();
        try (var scope = new OriginalColumnReadScope(null, (x, z) -> {
            reads.incrementAndGet();
            return new NoiseColumn(0, states);
        }, null, 6064)) {
            var water = BridgeConstructionWater.originalTerrain(null);
            assertTrue(water.covers(new net.minecraft.core.BlockPos(3, 0, -5), 70));
            assertFalse(water.covers(new net.minecraft.core.BlockPos(3, 0, -5), 80));
            assertTrue(water.covers(new net.minecraft.core.BlockPos(3, 0, -5), 70));
            assertEquals(1, scope.requests(), "切片内部反复查桥侧壳不能重新请求原始列");
            assertEquals(1, reads.get());
            assertFalse(water.covers(new net.minecraft.core.BlockPos(4, 0, -5), 80));
            assertEquals(2, reads.get(), "相邻列必须独立计算");

            var deck = new net.minecraft.core.BlockPos(-17, 0, 3);
            var key = net.shiroha233.roadweaver.core.model.CoordKeys.blockXz(deck);
            var planned = BridgeConstructionWater.originalTerrain(null, column -> column == key ? 71 : Integer.MAX_VALUE);
            assertFalse(planned.covers(deck, 71), "天然水面上方第一层就是可排除边界");
            assertEquals(2, scope.requests(), "整个查水带均高于地表时无须生成原始列");
            assertTrue(planned.covers(deck, 70), "同列降低桥面后要重新判水");
            assertTrue(planned.covers(deck, 70 - ScenicBridgeShell.SIDE_REACH), "最高一层仍进入判水");
            assertFalse(planned.covers(deck, 69 - ScenicBridgeShell.SIDE_REACH), "高处有水不能推断下方每层均有水");
            assertTrue(planned.covers(deck.east(), 70), "曲桥缺少精采证据时回源");
            assertEquals(4, scope.requests());
            assertEquals(4, reads.get());

            for (int x = 0; x < 4096; x++) {
                assertTrue(water.covers(new net.minecraft.core.BlockPos(x, 0, 9), 70));
            }
            int cold = reads.get();
            var old = new net.minecraft.core.BlockPos(2500, 0, 9);
            assertTrue(water.covers(old, 70));
            assertFalse(water.covers(old, 80));
            assertEquals(cold + 1, reads.get(), "桥侧旧列已淘汰，补读后仍要按本次桥面高度判水");
        } finally {
            BuiltInRegistries.FLUID.bindTags(original);
        }
    }

    @Test void compactedColumnsMatchEveryHeightFromNegativeBedrockThroughFloatingWater() {
        int minY = -64;
        int height = 6064;
        var cache = new OriginalColumnCache(minY, height);
        var states = new BlockState[height];
        java.util.Arrays.fill(states, Blocks.AIR.defaultBlockState());
        assertEquals(0, cache.compact(new NoiseColumn(minY, states)).slots());
        states[0] = Blocks.BEDROCK.defaultBlockState();
        states[110] = Blocks.DEEPSLATE.defaultBlockState();
        states[355] = Blocks.WATER.defaultBlockState();
        states[512] = Blocks.CAVE_AIR.defaultBlockState();
        var original = new NoiseColumn(minY, states);
        var compact = cache.compact(original);
        assertEquals(513, compact.slots());
        for (int y = minY - 1; y <= minY + height; y++) {
            assertSame(original.getBlock(y), compact.column().getBlock(y));
        }
        states[height - 1] = Blocks.WATER.defaultBlockState();
        assertSame(original, cache.compact(original).column(), "悬湖到达世界顶部时保留完整列");
    }

    @Test void tallWorldWithOrdinaryTerrainFitsBothPassesAndReusesSharedEntries() {
        int length = 16384;
        var states = new BlockState[6064];
        java.util.Arrays.fill(states, Blocks.AIR.defaultBlockState());
        states[255] = Blocks.WATER.defaultBlockState();
        var calls = new AtomicInteger();
        BridgeConstructionWater.OriginalColumns source = (x, z) -> {
            calls.incrementAndGet();
            return new NoiseColumn(0, states);
        };
        var batch = new OriginalColumnReadScope.Batch(6064);
        try (var scope = new OriginalColumnReadScope(null, source, batch, 6064)) {
            var reader = BridgeConstructionWater.originalColumns(null);
            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < length; i++) {
                    var column = reader.get(i, -i);
                    assertTrue(column.getBlock(255).is(Blocks.WATER));
                    assertTrue(column.getBlock(256).isAir());
                }
            }
            assertEquals(length, calls.get(), "裁去列顶空气后仍有空间，复验不应重算后半路");
            assertEquals(0, scope.evictions());
        }
        try (var merge = new OriginalColumnReadScope(null, source, batch, 6064)) {
            var reader = BridgeConstructionWater.originalColumns(null);
            for (int i = 0; i < length; i++) {
                assertTrue(reader.get(i, -i).getBlock(255).is(Blocks.WATER));
            }
            assertEquals(8192, merge.batchHits(), "按压缩后的列占用计量，并保留批内条目上限");
            assertEquals(length * 2 - 8192, calls.get());
        }
    }

    @Test void simultaneousColdReadsShareOnlyTheSameColumnAndRetryAFailedOwner() throws Exception {
        for (boolean failFirst : new boolean[]{false, true}) {
            var batch = new OriginalColumnReadScope.Batch(384);
            var column = new NoiseColumn(0, new BlockState[]{Blocks.STONE.defaultBlockState()});
            var calls = new AtomicInteger();
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            BridgeConstructionWater.OriginalColumns source = (x, z) -> {
                if (x == 1 && calls.incrementAndGet() == 1) {
                    started.countDown();
                    try {
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    if (failFirst) throw new IllegalStateException("读取中断");
                }
                return column;
            };
            try (var executor = Executors.newFixedThreadPool(2)) {
                var owner = executor.submit(() -> {
                    try (var scope = new OriginalColumnReadScope(null, source, batch)) {
                        return BridgeConstructionWater.originalColumns(null).get(1, -8);
                    }
                });
                var waiter = new AtomicReference<Thread>();
                assertTrue(started.await(3, TimeUnit.SECONDS));
                var other = executor.submit(() -> {
                    try (var scope = new OriginalColumnReadScope(null, source, batch)) {
                        var columns = BridgeConstructionWater.originalColumns(null);
                        assertSame(column, columns.get(2, -8), "其他列独立回源");
                        waiter.set(Thread.currentThread());
                        return columns.get(1, -8);
                    }
                });
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (!other.isDone() && System.nanoTime() < deadline
                            && (waiter.get() == null || waiter.get().getState() != Thread.State.WAITING)) {
                        Thread.yield();
                    }
                    assertNotNull(waiter.get());
                    assertFalse(other.isDone());
                    assertEquals(Thread.State.WAITING, waiter.get().getState());
                } finally {
                    release.countDown();
                }
                if (failFirst) {
                    var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                            () -> owner.get(3, TimeUnit.SECONDS));
                    assertInstanceOf(IllegalStateException.class, failure.getCause());
                } else {
                    assertSame(column, owner.get(3, TimeUnit.SECONDS));
                }
                assertSame(column, other.get(3, TimeUnit.SECONDS));
                try (var later = new OriginalColumnReadScope(null, source, batch)) {
                    assertSame(column, BridgeConstructionWater.originalColumns(null).get(1, -8));
                    assertEquals(1, later.batchHits(), "首次失败后，补回的有效列可供本批其他路复用");
                }
                assertEquals(failFirst ? 2 : 1, calls.get());
            }
        }
    }

    @Test void nestedScopesSharingABatchCanReadThroughTheirParent() {
        var batch = new OriginalColumnReadScope.Batch(384);
        var column = new NoiseColumn(0, new BlockState[]{Blocks.STONE.defaultBlockState()});
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () -> {
            try (var parent = new OriginalColumnReadScope(null, (x, z) -> column, batch);
                 var nested = OriginalColumnReadScope.open(null, batch)) {
                assertSame(column, BridgeConstructionWater.originalColumns(null).get(-3, 7));
                assertEquals(1, parent.uniqueColumns());
                assertEquals(1, nested.uniqueColumns());
            }
        });
    }

    @Test void emptyColumnsStillHaveABoundedIndex() {
        var cache = new OriginalColumnCache(-64, 6064);
        var empty = cache.compact(new NoiseColumn(-64, new BlockState[0]));
        for (int i = 0; i < 40000; i++) cache.remember(i, empty);
        assertEquals(0, cache.peakSlots());
        assertEquals(32768, cache.retainedColumns());
        assertEquals(40000, cache.uniqueColumns());
        assertSame(empty.column(), cache.get(0));
        assertSame(empty.column(), cache.get(39999));
        assertNull(cache.get(33000));
    }

    @Test void longRoutesKeepTheirPrefixAndRecomputeOnlyEvictedColumns() {
        for (int height : new int[]{384, 2112, 6064}) {
            var calls = new AtomicInteger();
            var scope = new OriginalColumnReadScope(null, (x, z) -> {
                calls.incrementAndGet();
                var block = x < 0 ? Blocks.STONE : Blocks.WATER;
                return new NoiseColumn(height - 1, new BlockState[]{block.defaultBlockState()});
            }, null, height);
            try (scope) {
                var columns = BridgeConstructionWater.originalColumns(null);
                for (int x = -3000; x < 1096; x++) columns.get(x, -x);
                assertEquals(4096, calls.get());
                assertEquals(4096, scope.uniqueColumns());
                assertTrue((long) scope.retainedColumns() * height <= 12 * 1024 * 1024);
                assertEquals(4096 - scope.retainedColumns(), scope.evictions());
                assertTrue(columns.get(-3000, 3000).getBlock(height - 1).is(Blocks.STONE));
                assertTrue(columns.get(1095, -1095).getBlock(height - 1).is(Blocks.WATER));
                assertEquals(4096, calls.get(), "两端分别命中固定段和最近访问列");
                for (int x = -3000; x < 1096; x++) columns.get(x, -x);
                assertEquals(4096, scope.uniqueColumns(), "淘汰重读仍是同一个坐标");
                if (height == 6064) {
                    assertTrue(calls.get() > 4096 && calls.get() < 6500, "同序复验要保住先查的路段");
                } else {
                    assertEquals(4096, calls.get());
                }
            }
            assertEquals(0, scope.retainedColumns());
            assertEquals(0, scope.uniqueColumns());
        }
    }

    @Test void aFailedReloadDoesNotConsumeAColumnOrEvictTheNextOne() {
        var calls = new AtomicInteger();
        var column = new NoiseColumn(6 * 1024 * 1024 - 1, new BlockState[]{Blocks.STONE.defaultBlockState()});
        try (var scope = new OriginalColumnReadScope(null, (x, z) -> {
            if (calls.incrementAndGet() == 4) throw new IllegalStateException("回源失败");
            return column;
        }, null, 6 * 1024 * 1024)) {
            var columns = BridgeConstructionWater.originalColumns(null);
            for (int x = 0; x < 3; x++) columns.get(x, x);
            assertThrows(IllegalStateException.class, () -> columns.get(0, 0));
            assertSame(column, columns.get(1, 1));
            assertSame(column, columns.get(0, 0));
            assertEquals(5, calls.get());
            assertEquals(2, scope.evictions());
            assertEquals(3, scope.uniqueColumns());
        }
    }

    @Test void parallelRoadsCannotInheritAnotherThreadsColumns() throws Exception {
        var reads = new AtomicInteger();
        var column = new NoiseColumn(0, new BlockState[]{Blocks.STONE.defaultBlockState()});
        try (var outer = OriginalColumnReadScope.open(null, (x, z) -> {
                 reads.incrementAndGet();
                 return column;
             });
             var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            BridgeConstructionWater.originalColumns(null).get(1, 2);
            executor.submit(() -> {
                assertNull(OriginalColumnReadScope.current(null));
                try (var child = OriginalColumnReadScope.open(null, (x, z) -> {
                    reads.incrementAndGet();
                    return column;
                })) {
                    BridgeConstructionWater.originalColumns(null).get(1, 2);
                }
                assertNull(OriginalColumnReadScope.current(null));
            }).get(3, java.util.concurrent.TimeUnit.SECONDS);
            BridgeConstructionWater.originalColumns(null).get(1, 2);
        }
        assertEquals(2, reads.get());
    }

    @Test void bridgeAndTunnelProvidersShareColumnsAcrossValidationRoundsAndReleaseThem() {
        var reads = new AtomicInteger();
        BridgeConstructionWater.OriginalColumns source = (x, z) -> {
            reads.incrementAndGet();
            return new NoiseColumn(0, new BlockState[]{Blocks.STONE.defaultBlockState()});
        };
        BridgeConstructionWater.OriginalColumns late;
        try (var scope = OriginalColumnReadScope.open(null, source)) {
            late = BridgeConstructionWater.originalColumns(null);
            for (int round = 0; round < 3; round++) {
                var bridge = BridgeConstructionWater.originalColumns(null);
                var tunnel = BridgeConstructionWater.originalColumns(null);
                for (int x = 0; x < 100; x++) assertSame(bridge.get(x, -x), tunnel.get(x, -x));
            }
            assertEquals(100, reads.get());
            assertEquals(600, scope.requests());
            assertEquals(100, scope.uniqueColumns());
        }
        assertNull(OriginalColumnReadScope.current(null));
        assertThrows(IllegalStateException.class, () -> late.get(0, 0));
        try (var next = OriginalColumnReadScope.open(null, source)) {
            BridgeConstructionWater.originalColumns(null).get(0, 0);
        }
        assertEquals(101, reads.get(), "下一条道路不能继承上一条道路的列");
    }

    @Test void mergeAndPublicationReuseTheFinePassButRereadTheChangedShoulder() throws Exception {
        var session = new TerrainSamplingSession(null);
        var otherWorld = new TerrainSamplingSession(null);
        var reads = new AtomicInteger();
        BridgeConstructionWater.OriginalColumns source = (x, z) -> {
            reads.incrementAndGet();
            return new NoiseColumn(0, new BlockState[]{Blocks.STONE.defaultBlockState()});
        };
        try (var batch = session.beginColumnBatch(2048);
             var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            assertNull(otherWorld.columnBatch());
            try (var fine = new OriginalColumnReadScope(null, source, session.columnBatch())) {
                var columns = BridgeConstructionWater.originalColumns(null);
                for (int x = 0; x < 2291; x++) columns.get(x, -x);
                assertEquals(0, fine.batchHits());
            }
            var reused = executor.submit(() -> {
                try (var merge = new OriginalColumnReadScope(null, source, session.columnBatch())) {
                    var columns = BridgeConstructionWater.originalColumns(null);
                    for (int x = 99; x < 2291; x++) columns.get(x, -x);
                    columns.get(100, -99);
                    columns.get(100, -99);
                    return merge.batchHits();
                }
            });
            assertEquals(2192L, reused.get());
            assertEquals(2292, reads.get(), "重合的原始列只读一次，接边新增列必须重新计算");
            try (var publication = new OriginalColumnReadScope(null, source, session.columnBatch())) {
                var columns = BridgeConstructionWater.originalColumns(null);
                for (int x = 99; x < 2291; x++) columns.get(x, -x);
                columns.get(100, -99);
                assertEquals(2193, publication.batchHits(), "定稿同时复用精修和合路新采列");
                assertEquals(2292, reads.get());
            }
        }
        assertNull(session.columnBatch());
        try (var next = session.beginColumnBatch(2048);
             var road = new OriginalColumnReadScope(null, source, session.columnBatch())) {
            BridgeConstructionWater.originalColumns(null).get(100, -100);
            assertEquals(2293, reads.get());
        }
    }

    @Test void aFullBatchStillComputesMissingColumnsAndFailedReadsStayRetryable() {
        var batch = new OriginalColumnReadScope.Batch(4 * 1024 * 1024);
        var reads = new AtomicInteger();
        BridgeConstructionWater.OriginalColumns source = (x, z) -> {
            if (reads.incrementAndGet() == 1) throw new IllegalStateException("首次原始列读取失败");
            return new NoiseColumn(0, new BlockState[]{Blocks.STONE.defaultBlockState()});
        };
        try (var first = new OriginalColumnReadScope(null, source, batch)) {
            assertThrows(IllegalStateException.class, () -> BridgeConstructionWater.originalColumns(null).get(0, 0));
        }
        for (int pass = 0; pass < 2; pass++) {
            try (var scope = new OriginalColumnReadScope(null, source, batch)) {
                var columns = BridgeConstructionWater.originalColumns(null);
                for (int x = 0; x < 3; x++) assertNotNull(columns.get(x, 0));
                assertEquals(2 * pass, scope.batchHits());
            }
        }
        assertEquals(5, reads.get());
    }

    @Test void failureIsRetriedAndNestedScopeRestoresItsParent() {
        var calls = new AtomicInteger();
        var column = new NoiseColumn(0, new BlockState[]{Blocks.STONE.defaultBlockState()});
        try (var outer = OriginalColumnReadScope.open(null, (x, z) -> column)) {
            var parent = BridgeConstructionWater.originalColumns(null);
            assertSame(column, parent.get(1, 2));
            try (var inner = OriginalColumnReadScope.open(null, (x, z) -> {
                if (calls.incrementAndGet() == 1) throw new IllegalStateException("缺列");
                return column;
            })) {
                var child = BridgeConstructionWater.originalColumns(null);
                assertThrows(IllegalStateException.class, () -> child.get(1, 2));
                assertSame(column, child.get(1, 2));
                assertEquals(1, inner.uniqueColumns());
            }
            assertSame(column, BridgeConstructionWater.originalColumns(null).get(1, 2));
            assertEquals(1, outer.uniqueColumns());
        }
        assertEquals(2, calls.get());
    }
}
