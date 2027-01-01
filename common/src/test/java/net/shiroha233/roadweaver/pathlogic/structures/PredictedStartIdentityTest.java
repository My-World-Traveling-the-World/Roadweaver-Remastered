/* 文件职责：验证具有定位偏移的真实放置候选，从走廊筛选到解析键都保留起始区块。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import static org.junit.jupiter.api.Assertions.*;

import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.search.StructurePredictor.AvoidanceStructureCandidate;
import org.junit.jupiter.api.Test;

class PredictedStartIdentityTest {
    private static final long SEED = 544010L;

    @Test void startupEmptyStartsKeepRareResultsAcrossAFullCacheAndExpireTogether() throws Exception {
        var active = InitialGenManager.class.getDeclaredField("active");
        active.setAccessible(true);
        boolean wasActive = active.getBoolean(null);
        var set = holder(placement(0, 0));
        var rare = new PreparedStartKey("test:large", SEED, ChunkPos.asLong(505, -212),
                StructureFileStorage.SOURCE_PREDICTED, set);
        var occupied = new PreparedStartKey(rare.dimension(), SEED, 0, rare.source(), set);
        var boxes = List.copyOf(FootprintStructureFixture.fortEntrance().boxes());
        int count = StructureAvoidanceService.PREPARED_START_CACHE_CAPACITY + 16;
        try {
            active.setBoolean(null, true);
            PreparedStartResolver.resetStartupEmptyStarts();
            PreparedStartResolver.resolveOnce(rare, () -> CompletableFuture.completedFuture(List.of())).join();
            PreparedStartResolver.resolveOnce(occupied, () -> CompletableFuture.completedFuture(boxes)).join();
            for (int i = 1; i <= count; i++) {
                var key = new PreparedStartKey(rare.dimension(), SEED, i, rare.source(), set);
                PreparedStartResolver.storePreparedStart(key, List.of(), false);
            }
            assertTrue(PreparedStartResolver.resolveOnce(rare, () -> fail("扩域不应重新生成已确认空起点")).join().isEmpty());
            assertSame(boxes, PreparedStartResolver.resolveOnce(occupied, () -> fail("空记录挤掉已确认的建筑")).join());
            assertNull(PreparedStartResolver.cachedPreparedStart(new PreparedStartKey(
                    "test:other", SEED, rare.chunkKey(), rare.source(), set)));
            assertNull(PreparedStartResolver.cachedPreparedStart(new PreparedStartKey(
                    rare.dimension(), SEED + 1, rare.chunkKey(), rare.source(), set)));
            assertNull(PreparedStartResolver.cachedPreparedStart(new PreparedStartKey(
                    rare.dimension(), SEED, rare.chunkKey(), StructureFileStorage.SOURCE_MANUAL, set)));
            assertNull(PreparedStartResolver.cachedPreparedStart(new PreparedStartKey(
                    rare.dimension(), SEED, rare.chunkKey(), rare.source(), holder(placement(16, 0)))));
            PreparedStartResolver.compactPreparedStartCacheAfterInitialGeneration();
            assertNull(PreparedStartResolver.cachedPreparedStart(rare));
            PreparedStartResolver.storePreparedStart(rare, List.of(), false);
            assertTrue(StructureAvoidanceCache.PREPARED_START_BOXES.containsKey(rare));
            release(rare);
            assertNull(PreparedStartResolver.cachedPreparedStart(rare));
        } finally {
            PreparedStartResolver.resetStartupEmptyStarts();
            release(rare);
            release(occupied);
            active.setBoolean(null, wasActive);
        }
    }

    @Test void rareStructuresRunBeforeTheTailOfACommonSingleEntrySet() {
        var entries = List.of(new StructureSet.StructureSelectionEntry(null, 1));
        var common = Holder.direct(new StructureSet(entries, placement(0, 0)));
        var rare = Holder.direct(new StructureSet(entries, placement(16, 0)));
        var starts = new java.util.ArrayList<PreparedStartKey>();
        for (int i = 0; i < 1_737; i++) {
            starts.add(new PreparedStartKey("test:overworld", SEED, i, StructureFileStorage.SOURCE_PREDICTED,
                    i < 1_731 ? common : rare));
        }
        var original = List.copyOf(starts);
        PreparedStartResolver.prioritizeLongStarts(starts);
        for (int i = 0; i < 6; i++) {
            assertSame(original.get(i), starts.get(2 * i));
            assertSame(original.get(1_731 + i), starts.get(2 * i + 1));
        }
        assertEquals(original.subList(6, 1_731), starts.subList(12, starts.size()));
    }

    @Test void expensiveStartsMoveAheadWithoutChangingIdentityOrOrderOfTies() {
        var placement = placement(16, 0);
        var light = new PreparedStartKey("test:window", SEED, 0, StructureFileStorage.SOURCE_PREDICTED, null);
        var entry = new StructureSet.StructureSelectionEntry(null, 1);
        var set = Holder.direct(new StructureSet(List.of(entry, entry, entry), placement));
        var a = new PreparedStartKey(light.dimension(), SEED, 1, light.source(), set);
        var b = new PreparedStartKey(light.dimension(), SEED, 2, light.source(), set);
        var starts = new java.util.ArrayList<>(List.of(light, b, a));
        PreparedStartResolver.prioritizeLongStarts(starts);
        assertEquals(List.of(b, a, light), starts);
        assertSame(set, starts.getFirst().structureSet());
    }

    @Test void locateOffsetAcrossNegativeChunkBoundaryDoesNotDropCorridorCandidate() {
        var placement = placement(-16, 16);
        var start = placement.getPotentialStructureChunk(SEED, -64, -96);
        var candidate = new AvoidanceStructureCandidate(start, holder(placement));
        var locateChunk = new ChunkPos(candidate.pos());
        assertEquals(new ChunkPos(start.x - 1, start.z + 1), locateChunk,
                "负坐标夹具必须实际跨区块");
        assertTrue(PathCorridorBuilder.predictedStartInCorridor(candidate, LongSet.of(start.toLong())));
        assertFalse(PathCorridorBuilder.predictedStartInCorridor(candidate, LongSet.of(locateChunk.toLong())),
                "仅定位点进入走廊不能冒充结构起点进入走廊");
    }

    @Test void chordKeepsStartEvenWhenLocatePointLiesOutsideItsBounds() {
        var placement = placement(16, 16);
        var start = placement.getPotentialStructureChunk(SEED, -64, -96);
        var candidate = new AvoidanceStructureCandidate(start, holder(placement));
        var center = start.getMiddleBlockPosition(64);
        var connection = new StructureConnection(center, center.offset(1, 0, 0));
        var scope = new RoutePredictionBounds(connection, start.x, start.x, start.z, start.z,
                0, 0, 0, 0, 4L);
        assertNotEquals(start, new ChunkPos(candidate.pos()));
        assertTrue(PathCorridorBuilder.predictedStartInLineScope(candidate, scope));
        assertFalse(PathCorridorBuilder.predictedStartInLineScope(
                new AvoidanceStructureCandidate(new ChunkPos(start.x + 1, start.z), candidate.structureSet()), scope));
    }

    @Test void diagonalChunksStayDistinctInBothPredictionAndPreparedIndexes() {
        var set = holder(placement(0, 0));
        var predictions = new java.util.HashSet<Integer>();
        var prepared = new java.util.HashSet<Integer>();
        for (int i = -512; i < 512; i++) {
            long chunk = ChunkPos.asLong(i, i);
            predictions.add(new PredictedCandidateKey(chunk, set).hashCode());
            var key = new PreparedStartKey("test:diagonal", SEED, chunk, StructureFileStorage.SOURCE_PREDICTED, set);
            prepared.add(key.hashCode());
            assertEquals(key, new PreparedStartKey(key.dimension(), SEED, chunk, key.source(), set));
        }
        assertTrue(predictions.size() > 1000);
        assertTrue(prepared.size() > 1000);
    }

    @Test void onlyVerifiedVanillaTilePlacementsSkipTheSecondPlacementCheck() {
        var checked = new LinkedHashSet<PreparedStartKey>();
        var vanilla = holder(placement(0, 0));
        var origin = new ChunkPos(8, -10);
        var custom = new RandomSpreadStructurePlacement(32, 8, RandomSpreadType.LINEAR, 181) {};
        PathCorridorBuilder.collectPredictedStarts("minecraft:overworld", SEED, List.of(
                new AvoidanceStructureCandidate(origin, vanilla),
                new AvoidanceStructureCandidate(origin, holder(custom))), checked);
        assertEquals(List.of(true, false), checked.stream().map(PreparedStartResolver::placementCheckedInTile).toList());
        assertFalse(PreparedStartResolver.placementCheckedInTile(new PreparedStartKey("test:manual", SEED,
                origin.toLong(), StructureFileStorage.SOURCE_MANUAL, vanilla)));
        assertFalse(PreparedStartResolver.placementCheckedInTile(new PreparedStartKey("test:unknown", SEED,
                origin.toLong(), StructureFileStorage.SOURCE_PREDICTED, null)));
    }

    @Test void exactLookupUsesTheTrueStartAndKeepsDifferentSetsSeparate() {
        var placement = placement(16, -16);
        var start = placement.getPotentialStructureChunk(SEED, -64, -96);
        var first = new AvoidanceStructureCandidate(start, holder(placement));
        var second = new AvoidanceStructureCandidate(start, holder(placement(16, -16)));
        var last = Set.of(first.structureSet(), second.structureSet());
        assertNotEquals(start, new ChunkPos(first.pos()));
        Set<PreparedStartKey> keys = new LinkedHashSet<>();
        PathCorridorBuilder.collectPredictedStarts("minecraft:overworld", SEED, List.of(first, first, second), keys);
        assertEquals(2, keys.size(), "重复预测去重，不同结构集不能互相覆盖");
        assertEquals(last, keys.stream().map(PreparedStartKey::structureSet).collect(java.util.stream.Collectors.toSet()));
        for (var key : keys) {
            assertEquals(start.toLong(), key.chunkKey());
            assertEquals(SEED, key.seed());
            assertEquals(StructureFileStorage.SOURCE_PREDICTED, key.source());
        }
    }

    @Test void overlappingWindowsReleaseFailuresAndReuseEachCompletedStart() {
        var start = new PreparedStartKey("test:overlap", SEED, ChunkPos.asLong(-2, 3),
                StructureFileStorage.SOURCE_PREDICTED, holder(placement(16, 16)));
        var other = new PreparedStartKey(start.dimension(), SEED, start.chunkKey(), start.source(), holder(placement(16, 0)));
        var first = new CompletableFuture<List<OwnedStructureBox>>();
        var count = new AtomicInteger();
        try {
            var cancelled = PreparedStartResolver.resolveOnce(start, () -> {
                count.incrementAndGet();
                return first;
            });
            var waiting = PreparedStartResolver.resolveOnce(start, () -> fail("同一起点只能发起一次原生计算"));
            assertTrue(cancelled.cancel(true));
            assertFalse(first.isCancelled());
            var failed = PreparedStartResolver.resolveOnce(other,
                    () -> CompletableFuture.failedFuture(new IllegalStateException("另一结构暂时不可用")));
            assertThrows(CompletionException.class, failed::join);
            assertFalse(StructureAvoidanceCache.IN_FLIGHT_STARTS.containsKey(other));
            assertNull(PreparedStartResolver.cachedPreparedStart(other));

            var fixture = FootprintStructureFixture.fortEntrance();
            var boxes = List.copyOf(fixture.boxes());
            first.complete(boxes);
            assertSame(boxes, waiting.join());
            assertThrows(CompletionException.class, () -> CompletableFuture.allOf(waiting, failed).join());
            assertSame(boxes, PreparedStartResolver.resolveOnce(start, () -> fail("另一起点失败不能丢弃已成功的保护盒")).join());
            assertEquals(1, count.get());
            assertTrue(PreparedStartResolver.resolveOnce(other, () -> CompletableFuture.completedFuture(List.of())).join().isEmpty());
            assertTrue(PreparedStartResolver.resolveOnce(other, () -> fail("确定为空的起点也必须复用")).join().isEmpty());
            assertNull(PreparedStartResolver.cachedPreparedStart(new PreparedStartKey(start.dimension(), SEED + 1,
                    start.chunkKey(), start.source(), start.structureSet())));
            assertNull(PreparedStartResolver.cachedPreparedStart(new PreparedStartKey(start.dimension(), SEED,
                    start.chunkKey(), StructureFileStorage.SOURCE_MANUAL, null)));
        } finally {
            release(start);
            release(other);
        }
    }

    @Test void missingAndRetiredResultsNeverReplaceNewerRequests() {
        var key = new PreparedStartKey("test:retired", SEED, 15, StructureFileStorage.SOURCE_PREDICTED,
                holder(placement(0, 0)));
        try {
            assertThrows(CompletionException.class, () -> PreparedStartResolver.resolveOnce(key,
                    () -> CompletableFuture.completedFuture(null)).join());
            assertThrows(CompletionException.class, () -> PreparedStartResolver.resolveOnce(key,
                    () -> { throw new IllegalStateException("提交失败"); }).join());
            assertNull(PreparedStartResolver.cachedPreparedStart(key));
            var old = new CompletableFuture<List<OwnedStructureBox>>();
            var pending = PreparedStartResolver.resolveOnce(key, () -> old);
            StructureAvoidanceCache.IN_FLIGHT_STARTS.remove(key);
            var newer = new CompletableFuture<List<OwnedStructureBox>>();
            var replacement = PreparedStartResolver.resolveOnce(key, () -> newer);
            old.complete(List.of());
            assertTrue(pending.isCompletedExceptionally());
            assertNull(PreparedStartResolver.cachedPreparedStart(key));
            assertTrue(StructureAvoidanceCache.IN_FLIGHT_STARTS.containsKey(key));
            newer.complete(List.of());
            assertTrue(replacement.join().isEmpty());
        } finally {
            release(key);
        }
    }

    @Test void interruptedLaneWaitPreservesInterruption() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, PreparedStartResolver::acquireNativeDirectLane);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test void windowRefillsReleasedSlotAndWaitsForTheFinalPartialBatch() throws Exception {
        int size = StructureAvoidanceService.STRUCTURE_START_BATCH_SIZE;
        var keys = IntStream.rangeClosed(0, size * 2).mapToObj(i -> new PreparedStartKey(
                "test:window", SEED, i, StructureFileStorage.SOURCE_PREDICTED, null)).toList();
        var pending = StructureAvoidanceCache.IN_FLIGHT_STARTS;
        keys.forEach(key -> pending.put(key, new CompletableFuture<>()));
        var results = new ConcurrentHashMap<PreparedStartKey, List<OwnedStructureBox>>();
        try {
            // 共享请求代替世界查询。先结束第二批，让首批保持未完成状态。
            var window = PreparedStartResolver.resolvePreparedStartWindow(null, keys, false, results,
                    ThreadPoolManager.TaskRole.INITIAL, 2, null);
            assertEquals(0, pending.get(keys.getLast()).getNumberOfDependents());
            for (int i = size; i < size * 2; i++) pending.get(keys.get(i)).complete(List.of());
            assertEquals(size, results.size());
            for (int i = 0; i < size; i++) pending.get(keys.get(i)).complete(List.of());
            assertFalse(window.isDone(), "只有一个起点的末批也要完整返回");
            pending.get(keys.getLast()).complete(List.of());
            window.get(5, TimeUnit.SECONDS);
            assertEquals(Set.copyOf(keys), results.keySet());
        } finally {
            keys.forEach(PredictedStartIdentityTest::release);
        }
    }

    @Test void failedWindowKeepsSharedRequestAliveForOtherRoutes() {
        int size = StructureAvoidanceService.STRUCTURE_START_BATCH_SIZE;
        var first = new PreparedStartKey("test:batch", SEED, 1, StructureFileStorage.SOURCE_PREDICTED, null);
        var other = new PreparedStartKey("test:batch", SEED, 2, StructureFileStorage.SOURCE_PREDICTED, null);
        var pending = StructureAvoidanceCache.IN_FLIGHT_STARTS;
        pending.put(first, new CompletableFuture<>());
        pending.put(other, new CompletableFuture<>());
        try {
            var keys = IntStream.rangeClosed(0, size).mapToObj(i -> i == size ? other : first).toList();
            var window = PreparedStartResolver.resolvePreparedStartWindow(null, keys, false,
                    new ConcurrentHashMap<>(), ThreadPoolManager.TaskRole.INITIAL, 2, null);
            var failure = new IllegalStateException("首批解析失败");
            pending.get(first).completeExceptionally(failure);
            assertTrue(window.isCompletedExceptionally());
            assertSame(failure, assertThrows(CompletionException.class, window::join).getCause());
            assertTrue(pending.get(other).complete(List.of()), "窗口失败不能取消其他道路的共享请求");
        } finally {
            release(first);
            release(other);
        }
    }

    @Test void cachedFortPiecesKeepOwnershipAndOffCenterProtectionGaps() {
        var fixture = FootprintStructureFixture.fortEntrance();
        var key = new PreparedStartKey("test:fort", SEED, ChunkPos.asLong(115, 29),
                StructureFileStorage.SOURCE_PREDICTED, holder(placement(0, 0)));
        try {
            var original = List.copyOf(fixture.boxes());
            PreparedStartResolver.resolveOnce(key, () -> CompletableFuture.completedFuture(original)).join();
            var reused = PreparedStartResolver.resolveOnce(key, () -> fail("已完成的城堡村应命中")).join();
            var from = new BlockPos(1859, 171, 370);
            var connection = new StructureConnection(from, from.south(80));
            var owners = fixture.endpointOwners();
            assertFalse(owners.isEmpty());
            var endpoint = PlanningSnapshot.forRoute(connection, reused, Set.of(key), Set.of(), owners);
            assertEquals(owners, endpoint.endpointOwners());
            var before = PlanningSnapshot.forRoute(connection, original, Set.of(key), Set.of(), Set.of());
            var after = PlanningSnapshot.forRoute(connection, reused, Set.of(key), Set.of(), Set.of());
            assertEquals(before, after);
            var gaps = crossingGaps(before, from);
            assertFalse(gaps.isEmpty(), "右侧路肩应命中城墙");
            assertEquals(gaps, crossingGaps(after, from));
        } finally {
            release(key);
        }
    }

    private static List<RoadSpan> crossingGaps(PlanningSnapshot snapshot, BlockPos from) {
        var centers = java.util.stream.IntStream.rangeClosed(0, 80).mapToObj(from::south).toList();
        boolean[] blocked = snapshot.passThroughVillageGapMask(centers);
        for (int i = 0; i < centers.size(); i++) {
            var center = centers.get(i);
            var width = java.util.stream.IntStream.rangeClosed(-3, 3).mapToObj(center::east).toList();
            blocked[i] |= snapshot.blocksSegmentFootprint(new RoadSegmentPlacement(center, width));
        }
        return ProtectedGapEvaluator.protectedGapSpans(centers, blocked);
    }

    private static void release(PreparedStartKey key) {
        StructureAvoidanceCache.PREPARED_START_ORDER.remove(key);
        StructureAvoidanceCache.PREPARED_START_BOXES.remove(key);
        StructureAvoidanceCache.IN_FLIGHT_STARTS.remove(key);
    }

    private static RandomSpreadStructurePlacement placement(int xOffset, int zOffset) {
        return new RandomSpreadStructurePlacement(new Vec3i(xOffset, 0, zOffset),
                StructurePlacement.FrequencyReductionMethod.DEFAULT, 1.0F, 181, Optional.empty(),
                32, 8, RandomSpreadType.LINEAR);
    }

    private static Holder<StructureSet> holder(RandomSpreadStructurePlacement placement) {
        return Holder.direct(new StructureSet(List.of(), placement));
    }
}
