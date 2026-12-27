/* 文件职责：验证桥隧终验共列复用、异常重试和单路结束后的释放。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import java.util.concurrent.atomic.AtomicInteger;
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
        var states = new BlockState[100];
        java.util.Arrays.fill(states, Blocks.AIR.defaultBlockState());
        states[70] = Blocks.WATER.defaultBlockState();
        try (var scope = OriginalColumnReadScope.open(null, (x, z) -> {
            reads.incrementAndGet();
            return new NoiseColumn(0, states);
        })) {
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
        } finally {
            BuiltInRegistries.FLUID.bindTags(original);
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
