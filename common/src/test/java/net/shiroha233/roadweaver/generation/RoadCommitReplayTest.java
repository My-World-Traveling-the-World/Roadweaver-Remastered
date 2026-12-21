/* 文件职责：用临时世界目录走真实存储门面，核对换线后施工能否再次选中原来标空的区块。 */
package net.shiroha233.roadweaver.generation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.RoadReplacement;
import net.shiroha233.roadweaver.core.model.ConstructionGapReport;
import net.shiroha233.roadweaver.persistence.chunk.RoadChunkStore;
import net.shiroha233.roadweaver.persistence.files.FileStoragePathResolver;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.route.PlayerRoute;
import net.shiroha233.roadweaver.route.PlayerRouteBuildIntent;
import net.shiroha233.roadweaver.route.RouteBuildRegistry;
import net.shiroha233.roadweaver.route.RouteBuildService;
import net.shiroha233.roadweaver.route.RouteKind;
import net.shiroha233.roadweaver.route.RoutePoint;
import net.shiroha233.roadweaver.route.RouteStatus;
import net.shiroha233.roadweaver.route.RouteStorage;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan;
import net.shiroha233.roadweaver.worldgen.road.RoadWorldgenPlanCache;
import net.shiroha233.roadweaver.structures.precompute.PendingStructureStorage;
import net.shiroha233.roadweaver.structures.precompute.PendingRoadsideVillageStorage;
import net.shiroha233.roadweaver.structures.precompute.PendingRoadsideVillage;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RoadCommitReplayTest {
    @Test void generatingConnectionKeepsItsRequestIdentityWhileMutableInputsAreFrozen(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var active = new StructureConnection(new BlockPos(1, 64, 1), new BlockPos(31, 64, 1),
                    net.shiroha233.roadweaver.core.model.ConnectionStatus.GENERATING);
            var mutable = new BlockPos.MutableBlockPos(12, 67, 23);
            var legacy = new StructureConnection(mutable, new BlockPos(24, 67, 23), null);
            StructureFileStorage.setStructureConnections(level, List.of(active, legacy));
            mutable.set(100, 100, 100);
            var saved = StructureFileStorage.getStructureConnections(level);
            assertSame(active, saved.getFirst(), "同步生成异常时按请求身份回滚，内容相同的下一次请求必须能区分");
            assertEquals(new StructureConnection(new BlockPos(12, 67, 23), legacy.to()), saved.getLast());
            StructureFileStorage.setStructureConnections(level, saved);
            assertSame(active, StructureFileStorage.getStructureConnections(level).getFirst());
        });
    }

    @Test void cancelledResultCannotDeleteANewerProfileWithTheSameFingerprint(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var original = road(false);
            var updated = new RoadData(original.width(), original.roadType(), original.materials(),
                    original.slabMaterials(), original.roadSegmentList(), original.spans(),
                    Collections.nCopies(original.targetY().size(), 65), original.ownerA2dKey(), original.ownerB2dKey());
            long fingerprint = RoadShardStorage.computeFingerprint(original);
            RoadShardStorage.addRoads(level, List.of(original));
            RoadShardStorage.replaceRoad(level, fingerprint, updated);
            RoadShardStorage.deleteRoad(level, original);
            assertEquals(updated, RoadShardStorage.loadByFingerprint(level, fingerprint));
            RoadShardStorage.deleteRoad(level, updated);
            assertNull(RoadShardStorage.loadByFingerprint(level, fingerprint));
        });
    }

    @Test void acceptedPlayerEdgesSurviveAutomaticReconciliationBeforeRegistryRebuild(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var low = new StructureConnection(new BlockPos(1, 64, 1), new BlockPos(31, 64, 1),
                    net.shiroha233.roadweaver.core.model.ConnectionStatus.COMPLETED);
            var high = new StructureConnection(new BlockPos(1, 90, 1), new BlockPos(31, 90, 1));
            StructureFileStorage.setStructureConnections(level, List.of(low));
            StructureFileStorage.addPlayerConnections(level, java.util.UUID.randomUUID(), List.of(high), "{}");
            var result = net.shiroha233.roadweaver.planning.ConnectionTopologyReconciler.reconcile(level,
                    StructureFileStorage.getStructureConnections(level), List.of());
            assertEquals(2, result.connections().size());
            assertTrue(result.connections().stream().anyMatch(connection -> connection.from().getY() == 90));
            assertTrue(result.removed().isEmpty(), "持久接纳的手绘边不能在登记重建前被二维连通裁掉");
        });
    }

    @org.junit.jupiter.api.BeforeAll
    static void installConstructionListener() {
        RoadShardStorage.setChangeListener(DeferredInitialRoadConstructionService::onRoadStorageChanged);
    }

    @Test void reopeningConstructionWithoutChangingFootprintWakesTheChunk(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            long key = new ChunkPos(2, -3).toLong();
            DeferredInitialRoadConstructionService.markNoConstructionRequired(level, List.of(key));
            DeferredInitialRoadConstructionService.onRoadStorageChanged(level, List.of(), List.of(key));
            assertFalse(DeferredInitialRoadConstructionService.isMarkedNoConstructionRequired(level, key));
        });
    }

    @Test void oldRoadsideStructureFileLoadsWithTheWorldChunkKey(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var chunk = new ChunkPos(-2, 3);
            long legacyKey = ((long) chunk.x << 32) | (chunk.z & 0xffffffffL);
            var directory = FileStoragePathResolver.categoryRoot(level, "pending_roadside_content").resolve("structures");
            Files.createDirectories(directory);
            var oldFile = directory.resolve(legacyKey + ".json");
            Files.writeString(oldFile, """
                    [{"structureId":"roadweaver:test_pending","x":-17,"y":64,"z":49,
                      "rotation":"NONE","sizeX":3,"sizeY":4,"sizeZ":3}]
                    """);
            var loaded = PendingStructureStorage.getPendingStructures(level, chunk);
            assertEquals(1, loaded.size(), "旧文件名必须继续可读取");
            assertEquals(chunk.toLong(), loaded.getFirst().chunkKey(), "内存使用原版区块身份");
            PendingStructureStorage.addPendingStructure(level, loaded.getFirst().structureId(),
                    new BlockPos(-18, 64, 50), Rotation.NONE, 3, 4, 3);
            assertTrue(Files.isRegularFile(oldFile), "追加继续写回旧格式文件名");
            assertFalse(Files.exists(directory.resolve(chunk.toLong() + ".json")));
            PendingStructureStorage.clear(level);
            assertEquals(2, PendingStructureStorage.getPendingStructures(level, chunk).size());
            PendingStructureStorage.markAsInjected(level, chunk);
            assertFalse(Files.exists(oldFile));
        });
    }

    @Test void pendingRoadsideContentBelongsToItsWorld(@TempDir Path root) throws Exception {
        inTemporaryWorld(root.resolve("first"), first -> {
            var chunk = new ChunkPos(3, -7);
            var village = pendingVillage(chunk);
            PendingStructureStorage.addPendingStructure(first, village.structureId(),
                    chunk.getMiddleBlockPosition(64), Rotation.NONE, 3, 4, 3);
            assertTrue(PendingRoadsideVillageStorage.addPendingVillage(first, village));
            inTemporaryWorld(root.resolve("second"), second -> {
                assertFalse(PendingStructureStorage.hasPendingStructures(second, chunk));
                assertTrue(PendingRoadsideVillageStorage.getPendingVillages(second, chunk).isEmpty());
                PendingStructureStorage.markAsInjected(second, chunk);
                PendingRoadsideVillageStorage.markAsInjected(second, chunk);
                assertTrue(PendingStructureStorage.hasPendingStructures(first, chunk));
                assertEquals(List.of(village), PendingRoadsideVillageStorage.getPendingVillages(first, chunk));
            });
        });
    }

    @Test void failedPendingVillageWriteDoesNotConsumePlacementAndCanBeRetried(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var chunk = new ChunkPos(3, -7);
            var village = pendingVillage(chunk);
            var directory = FileStoragePathResolver.categoryRoot(level, "pending_roadside_content").resolve("villages");
            Files.createDirectories(directory.getParent());
            Files.writeString(directory, "blocked");
            assertThrows(java.io.UncheckedIOException.class,
                    () -> PendingRoadsideVillageStorage.addPendingVillage(level, village));
            assertTrue(PendingRoadsideVillageStorage.getPendingVillages(level, chunk).isEmpty());
            Files.delete(directory);
            assertTrue(PendingRoadsideVillageStorage.addPendingVillage(level, village));
            assertFalse(PendingRoadsideVillageStorage.addPendingVillage(level, village));
            PendingRoadsideVillageStorage.clear(level);
            assertEquals(List.of(village), PendingRoadsideVillageStorage.getPendingVillages(level, chunk));
        });
    }

    @Test void partialStructureConsumptionSurvivesReopenAndKeepsNewEntries(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var chunk = new ChunkPos(3, -7);
            var id = ResourceLocation.fromNamespaceAndPath("roadweaver", "test_pending");
            PendingStructureStorage.addPendingStructure(level, id, chunk.getMiddleBlockPosition(64), Rotation.NONE, 3, 4, 3);
            var completed = PendingStructureStorage.getPendingStructures(level, chunk);
            PendingStructureStorage.addPendingStructure(level, id, chunk.getMiddleBlockPosition(65), Rotation.NONE, 3, 4, 3);
            PendingStructureStorage.consume(level, chunk, completed);
            PendingStructureStorage.clear(level);
            var remaining = PendingStructureStorage.getPendingStructures(level, chunk);
            assertEquals(1, remaining.size());
            assertEquals(65, remaining.getFirst().anchor().getY());
            PendingStructureStorage.consume(level, chunk, remaining);
            assertFalse(PendingStructureStorage.hasPendingStructures(level, chunk));
        });
    }

    private static PendingRoadsideVillage pendingVillage(ChunkPos chunk) {
        var id = ResourceLocation.fromNamespaceAndPath("roadweaver", "test_pending");
        return new PendingRoadsideVillage(id, id, chunk, 0, 10, id, 1,
                new BoundingBox(48, 60, -112, 56, 70, -104), List.of());
    }

    @Test void removingAndReaddingTheSameRoadRevokesTheOldConstructionLedger(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var road = road(false);
            long fingerprint = RoadShardStorage.computeFingerprint(road);
            var chunks = RoadShardStorage.addRoads(level, List.of(road));
            for (long key : chunks) RoadConstructionLedger.markComplete(level, new ChunkPos(key), fingerprint);
            RoadConstructionLedger.flush(level);
            RoadShardStorage.deleteRoad(level, fingerprint);
            RoadShardStorage.addRoads(level, List.of(road));
            for (long key : chunks) assertFalse(RoadConstructionLedger.isSettled(level, new ChunkPos(key), fingerprint));
        });
    }

    @Test void storedJunctionRejectsAChangedSecondaryWithoutTouchingItsDonor(@TempDir Path root) {
        var donor = road(false, -8);
        var branchBase = road(false, 40);
        var branch = new RoadData(3, 1, List.of(), List.of(), branchBase.roadSegmentList(), List.of(), branchBase.targetY(), 31, 32);
        var lowered = new RoadData(3, 1, List.of(), List.of(), donor.roadSegmentList(), List.of(),
                Collections.nCopies(donor.targetY().size(), 63), 11, 20);
        var newer = new RoadData(3, 1, List.of(), List.of(), branch.roadSegmentList(), List.of(),
                Collections.nCopies(branch.targetY().size(), 65), 31, 32);
        try (var store = new RoadChunkStore(root)) {
            store.addRoads(List.of(donor, branch));
            store.replaceRoads(List.of(new RoadReplacement(RoadShardStorage.computeFingerprint(branch), newer)));
            assertTrue(store.commitJunction(donor, branch, lowered, branch).acceptedRoads().isEmpty());
            assertTrue(store.storedEntries().stream().anyMatch(entry -> entry.road().equals(donor)));
            assertTrue(store.storedEntries().stream().anyMatch(entry -> entry.road().equals(newer)));
            assertFalse(store.storedEntries().stream().anyMatch(entry -> entry.road().equals(lowered)));
        }
    }
    @Test
    void newRoadQueuesEveryAffectedChunkBeyondTheFirstEight(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var stations = java.util.stream.IntStream.range(0, 320).mapToObj(x -> {
                var point = new BlockPos(x, 64, 40);
                return new RoadSegmentPlacement(point, List.of(point));
            }).toList();
            var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(),
                    Collections.nCopies(stations.size(), 64), 31, 32);
            var committed = RoadShardStorage.addRoadsDetailed(level, List.of(road));
            assertTrue(committed.delivered().size() >= 20);
            var queue = DeferredInitialRoadConstructionService.queue(level);
            var visited = new HashSet<Long>();
            while (!queue.isEmpty()) {
                var selected = queue.select(key -> DeferredChunkQueue.Probe.BUILDABLE).build();
                assertTrue(selected.size() <= 8);
                visited.addAll(selected);
                queue.settle(selected, Set.copyOf(selected), key -> true);
            }
            assertEquals(committed.delivered(), visited);
        });
    }
    @Test
    void junctionCommitPublishesBothRoadsAndRejectsAStaleDonor(@TempDir Path root) {
        var donor = road(false);
        var lowered = new RoadData(donor.width(), donor.roadType(), donor.materials(), donor.slabMaterials(),
                donor.roadSegmentList(), donor.spans(), Collections.nCopies(donor.targetY().size(), 63), 11, 20);
        var source = road(false, 40);
        var branch = new RoadData(source.width(), source.roadType(), source.materials(), source.slabMaterials(),
                source.roadSegmentList(), source.spans(), source.targetY(), 31, 32);
        try (var store = new RoadChunkStore(root)) {
            store.addRoad(donor);
            var committed = store.commitJunction(donor, lowered, branch);
            assertEquals(Set.of(RoadShardStorage.computeFingerprint(branch)), committed.acceptedRoads());
            assertTrue(store.storedEntries().stream().anyMatch(entry -> entry.road().equals(lowered)));
            assertTrue(store.storedEntries().stream().anyMatch(entry -> entry.road().equals(branch)));
            var stale = store.commitJunction(donor, donor, branch);
            assertTrue(stale.acceptedRoads().isEmpty());
            assertTrue(store.storedEntries().stream().anyMatch(entry -> entry.road().equals(lowered)));
        }
    }
    // 两条路中心线完全相同且贴区块边；独有的侧列分居两端，能检出遗漏旧占地。
    private static RoadData road(boolean east) {
        return road(east, -8);
    }

    // 给两条独立道路留出横向间距，确保它们共享区块却不会共享指纹。
    private static RoadData road(boolean east, int z) {
        var segments = new ArrayList<RoadSegmentPlacement>();
        for (int x = 2; x <= 13; x++) {
            var p = new BlockPos(x, 64, z);
            var side = east ? (x == 13 ? p.east(3) : p) : (x == 2 ? p.west(3) : p);
            segments.add(new RoadSegmentPlacement(p, List.of(p, side)));
        }
        return new RoadData(3, 1, List.of(), List.of(), segments, List.of(), Collections.nCopies(segments.size(),64), 11, 20);
    }

    @Test void sameFingerprintBatchReturnsOldAndNewCoverageButOnlyDeliversFinalRoad(@TempDir Path root) {
        var old = road(false); var next = road(true);
        long left = ChunkPos.asLong(-1,-1), mid = ChunkPos.asLong(0,-1), right = ChunkPos.asLong(1,-1);
        try (var store = new RoadChunkStore(root)) {
            var initial = store.addRoads(List.of(old));
            assertEquals(Set.of(left,mid), initial.delivered());
            var overwrite = store.addRoads(List.of(old,next));
            assertEquals(Set.of(left,mid,right), overwrite.changed());
            assertEquals(Set.of(mid,right), overwrite.delivered());
            var entry = store.storedEntries().iterator().next();
            var unchanged = store.addRoads(List.of(next));
            assertTrue(unchanged.changed().isEmpty());
            assertEquals(overwrite.delivered(), unchanged.delivered());
            assertSame(entry.footprint(), store.storedEntries().iterator().next().footprint());
        }
    }

    @Test void committedReplacementRequeuesPreviouslyEmptyChunkInSameWorld(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var old = road(false);
            long right = ChunkPos.asLong(1,-1), far = ChunkPos.asLong(-8,20);
            RoadShardStorage.addRoad(level,old);
            DeferredInitialRoadConstructionService.markNoConstructionRequired(level,List.of(right,far));
            assertTrue(DeferredInitialRoadConstructionService.isMarkedNoConstructionRequired(level,right));
            RoadShardStorage.replaceRoads(level,List.of(new RoadReplacement(RoadShardStorage.computeFingerprint(old),road(true))));
            assertEquals(1,RoadShardStorage.queryChunk(level,1,-1).size());
            assertFalse(DeferredInitialRoadConstructionService.isMarkedNoConstructionRequired(level,right));
            assertTrue(DeferredInitialRoadConstructionService.isMarkedNoConstructionRequired(level,far));
            var queue = DeferredInitialRoadConstructionService.queue(level);
            assertTrue(queue.select(key -> DeferredChunkQueue.Probe.BUILDABLE).build().contains(right));
        });
    }

    @Test void replacingSameFingerprintBetweenLedgerReadAndSettlementKeepsPendingChunk(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var old = road(false);
            var next = road(true);
            var chunk = new ChunkPos(0, -1);
            long key = chunk.toLong();
            long fingerprint = RoadShardStorage.computeFingerprint(old);
            assertEquals(fingerprint, RoadShardStorage.computeFingerprint(next));
            RoadShardStorage.addRoad(level, old);
            RoadConstructionLedger.markComplete(level, chunk, fingerprint);
            var queue = DeferredInitialRoadConstructionService.queue(level);
            assertEquals(0, queue.settle(List.of(key), Set.of(key), ignored -> {
                boolean done = DeferredInitialRoadConstructionService.isConstructionComplete(level, chunk);
                assertTrue(done);
                RoadShardStorage.replaceRoads(level, List.of(new RoadReplacement(fingerprint, next)));
                return done;
            }));
            assertFalse(DeferredInitialRoadConstructionService.isConstructionComplete(level, chunk));
            assertTrue(queue.select(k -> DeferredChunkQueue.Probe.BUILDABLE).build().contains(key));
        });
    }

    @Test void chunkCompletionRequiresAllIndexedRoadsAndSurvivesReload(@TempDir Path root) throws Exception {
        var chunk = new ChunkPos(0, -1); // 非对称坐标能识别 X/Z 读反后误命中空区块。
        var roads = List.of(road(false), road(true, -4));
        var fingerprints = roads.stream().map(RoadShardStorage::computeFingerprint).toList();
        assertNotEquals(fingerprints.get(0), fingerprints.get(1));
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, roads);
            assertEquals(fingerprints, RoadShardStorage.queryChunk(level, chunk).stream()
                    .map(RoadShardStorage::computeFingerprint).toList(), "必须实际写入两条不同道路，第一条在前");
            assertFalse(DeferredInitialRoadConstructionService.isConstructionComplete(level, chunk));
            RoadConstructionLedger.markComplete(level, chunk, fingerprints.get(0));
            assertFalse(DeferredInitialRoadConstructionService.isConstructionComplete(level, chunk),
                    "第一条完成不能替区块内的第二条结案");
            RoadConstructionLedger.markComplete(level, chunk, fingerprints.get(1));
            assertTrue(DeferredInitialRoadConstructionService.isConstructionComplete(level, chunk));
            assertTrue(DeferredInitialRoadConstructionService.isConstructionComplete(level, new ChunkPos(0, 0)));
        });
        // 重开从道路文件重建区块索引；已落盘的台账须继续认出这两条路，邻区块仍未完工。
        inTemporaryWorld(root, level -> {
            assertEquals(2, RoadShardStorage.queryChunk(level, chunk).size());
            assertTrue(DeferredInitialRoadConstructionService.isConstructionComplete(level, chunk));
            assertEquals(1, RoadShardStorage.queryChunk(level, new ChunkPos(1, -1)).size());
            assertFalse(DeferredInitialRoadConstructionService.isConstructionComplete(level, new ChunkPos(1, -1)));
        });
    }

    @Test void partialRoadIndexCannotSettleOrCompileAChunk(@TempDir Path root) throws Exception {
        var chunk = new ChunkPos(0, -1);
        var visible = road(false);
        var missing = road(true, -4);
        long visibleFingerprint = RoadShardStorage.computeFingerprint(visible);
        long missingFingerprint = RoadShardStorage.computeFingerprint(missing);
        var filename = new ArrayList<String>();
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(visible, missing));
            RoadConstructionLedger.markComplete(level, chunk, visibleFingerprint);
            filename.add(RoadShardStorage.storedEntries(level).stream()
                    .filter(entry -> entry.fingerprint() == missingFingerprint).findFirst().orElseThrow().fileName());
        });
        Path roadFile;
        try (var files = Files.walk(root)) {
            roadFile = files.filter(p -> p.getFileName().toString().equals(filename.getFirst()))
                    .findFirst().orElseThrow();
        }
        // 暂时移走一条道路文件来模拟启动时的读取故障；索引仍指向两条路。
        Path removed = Files.move(roadFile, root.resolve("unavailable.nbt"));
        try {
            inTemporaryWorld(root, level -> {
                assertEquals(List.of(visibleFingerprint), RoadShardStorage.queryChunk(level, chunk).stream()
                        .map(RoadShardStorage::computeFingerprint).toList());
                assertAll(
                        () -> assertEquals(RoadChunkPlan.Outcome.RETRYABLE_FAILURE,
                                RoadWorldgenPlanCache.get(level, chunk, new ModConfig()).outcome()),
                        () -> assertFalse(DeferredInitialRoadConstructionService.isConstructionComplete(level, chunk)));
            });
        } finally {
            Files.move(removed, roadFile);
        }
        inTemporaryWorld(root, level -> {
            assertEquals(2, RoadWorldgenPlanCache.get(level, chunk, new ModConfig()).slices().size());
            assertFalse(DeferredInitialRoadConstructionService.isConstructionComplete(level, chunk));
        });
    }

    @Test void refusalReportsFromTheSameOldRoadKeepBothGapsAfterRestart(@TempDir Path root) throws Exception {
        var original = road(false);
        long id = RoadShardStorage.computeFingerprint(original);
        var first = new ConstructionGapReport(original, List.of(2, 3));
        var second = new ConstructionGapReport(original, List.of(6, 7));
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoad(level, original);
            assertEquals(RoadChunkStore.GapOutcome.APPLIED, RoadShardStorage.mergeConstructionGaps(level, Map.of(id, first::mergeInto)));
            assertEquals(RoadChunkStore.GapOutcome.APPLIED, RoadShardStorage.mergeConstructionGaps(level, Map.of(id, second::mergeInto)));
            assertEquals(2L, RoadShardStorage.constructionGapRevision(level));
            assertEquals(RoadChunkStore.GapOutcome.UNCHANGED, RoadShardStorage.mergeConstructionGaps(level, Map.of(id, first::mergeInto)));
            assertEquals(2L, RoadShardStorage.constructionGapRevision(level), "重复报告不触发地图重取");
        });
        inTemporaryWorld(root, level -> {
            var loaded = RoadShardStorage.loadByFingerprint(level, id);
            assertEquals(List.of(
                    new RoadSpan(new BlockPos(4, 64, -8), new BlockPos(5, 64, -8), SpanType.PROTECTED_GAP,
                            "construction-refusal"),
                    new RoadSpan(new BlockPos(8, 64, -8), new BlockPos(9, 64, -8), SpanType.PROTECTED_GAP,
                            "construction-refusal")), loaded.spans());
            assertEquals(original.targetY(), loaded.targetY());
        });
    }

    @Test void constructionGapsOverlayPublishedBridgeAndTunnelTypesAfterDiskReopen(@TempDir Path root) {
        var base = road(false);
        var centers = base.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        for (var type : List.of(SpanType.TUNNEL, SpanType.ROAD_CROSSING, SpanType.CULVERT,
                SpanType.BRIDGE, SpanType.TUNNEL_JUNCTION, SpanType.JUNCTION_ANCHOR)) {
            var originalSpan = new RoadSpan(centers.get(1), centers.get(8), type);
            var original = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                    base.roadSegmentList(), List.of(originalSpan), base.targetY(), base.ownerA2dKey(), base.ownerB2dKey());
            long fingerprint = RoadShardStorage.computeFingerprint(original);
            var report = new ConstructionGapReport(original, List.of(3, 4));
            Path directory = root.resolve(type.name());
            try (var store = new RoadChunkStore(directory)) {
                store.addRoads(List.of(original));
                assertEquals(RoadChunkStore.GapOutcome.APPLIED,
                        store.mergeConstructionGaps(Map.of(fingerprint, report::mergeInto)).outcome(), type.name());
                assertEquals(RoadChunkStore.GapOutcome.UNCHANGED,
                        store.mergeConstructionGaps(Map.of(fingerprint, report::mergeInto)).outcome());
            }
            try (var reopened = new RoadChunkStore(directory)) {
                var loaded = reopened.loadAll().getFirst();
                assertEquals(List.of(originalSpan,
                        new RoadSpan(centers.get(3), centers.get(4), SpanType.PROTECTED_GAP,
                                "construction-refusal")), loaded.spans());
                assertEquals(original.roadSegmentList(), loaded.roadSegmentList());
                assertEquals(original.targetY(), loaded.targetY());
            }
        }
    }

    @Test void staleRefusalDoesNotDiscardAnotherRoadsGapOrMapInvalidation(@TempDir Path root) throws Exception {
        var original = road(false);
        var other = road(true, -4);
        long id = RoadShardStorage.computeFingerprint(original);
        long otherId = RoadShardStorage.computeFingerprint(other);
        var bridge = new RoadData(original.width(), original.roadType(), original.materials(),
                original.slabMaterials(), original.roadSegmentList(), List.of(new RoadSpan(
                        original.roadSegmentList().get(3).middlePos(), original.roadSegmentList().get(4).middlePos(),
                        SpanType.BRIDGE)), original.targetY(), original.ownerA2dKey(), original.ownerB2dKey());
        var stale = new ConstructionGapReport(original, List.of(3, 4));
        var valid = new ConstructionGapReport(other, List.of(5, 6));
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(bridge, other));
            var reports = new LinkedHashMap<Long, java.util.function.UnaryOperator<RoadData>>();
            reports.put(id, stale::mergeInto);
            reports.put(otherId, valid::mergeInto);
            assertEquals(RoadChunkStore.GapOutcome.FAILED, RoadShardStorage.mergeConstructionGaps(level, reports),
                    "过期方案继续重试，独立道路的有效缺口仍须落盘");
            assertEquals(bridge, RoadShardStorage.loadByFingerprint(level, id));
            assertEquals(valid.mergeInto(other), RoadShardStorage.loadByFingerprint(level, otherId));
            assertEquals(1, RoadShardStorage.constructionGapRevision(level), "部分提交也须刷新地图");
        });
        inTemporaryWorld(root, level -> assertEquals(valid.mergeInto(other),
                RoadShardStorage.loadByFingerprint(level, otherId)));
    }

    @Test void refusalGapsDoNotClaimReusedStationsOrMergeAcrossAnExistingGap() {
        var base = road(false);
        var centers = base.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var reuse = new RoadSpan(centers.get(4), centers.get(5), SpanType.NETWORK_REUSE);
        var existing = new RoadSpan(centers.get(8), centers.get(8), SpanType.PROTECTED_GAP);
        var original = new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(),
                base.roadSegmentList(), List.of(reuse, existing), base.targetY(), base.ownerA2dKey(), base.ownerB2dKey());
        var merged = new ConstructionGapReport(original, List.of(3, 4, 5, 6, 7, 8, 9)).mergeInto(original);
        assertEquals(List.of(reuse, existing,
                new RoadSpan(centers.get(3), centers.get(3), SpanType.PROTECTED_GAP, "construction-refusal"),
                new RoadSpan(centers.get(6), centers.get(7), SpanType.PROTECTED_GAP, "construction-refusal"),
                new RoadSpan(centers.get(9), centers.get(9), SpanType.PROTECTED_GAP, "construction-refusal")), merged.spans());
        assertSame(original, new ConstructionGapReport(original, List.of(4, 5, 8)).mergeInto(original));
    }

    @Test void existingUpperReuseDoesNotBlockARefusalOnTheLowerRoadLayer() {
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0),
                new BlockPos(2, 80, 1), new BlockPos(1, 80, 0), new BlockPos(0, 80, 0));
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var upper = new RoadSpan(centers.get(4), centers.get(5), SpanType.NETWORK_REUSE);
        var original = new RoadData(1, 0, List.of(), List.of(), segments, List.of(upper),
                centers.stream().map(BlockPos::getY).toList(), 41, 42);
        var merged = new ConstructionGapReport(original, List.of(0, 1, 4, 5)).mergeInto(original);
        assertEquals(List.of(upper, new RoadSpan(centers.get(0), centers.get(1), SpanType.PROTECTED_GAP,
                "construction-refusal")), merged.spans());
    }

    @Test void sameRoadHeightReplacementReopensConstructionAndBlocksOldPlan(@TempDir Path root) throws Exception {
        var original = road(false);
        var other = road(true, -4);
        long id = RoadShardStorage.computeFingerprint(original);
        long otherId = RoadShardStorage.computeFingerprint(other);
        var mid = new ChunkPos(0, -1);
        var west = new ChunkPos(-1, -1);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(original, other));
            var oldPlan = RoadWorldgenPlanCache.get(level, mid, new ModConfig());
            var oldSlice = oldPlan.slices().stream().filter(slice -> slice.fingerprint() == id).findFirst().orElseThrow();
            assertTrue(RoadShardStorage.isCurrentConstruction(level, id, oldSlice.source().version()));
            RoadConstructionLedger.markComplete(level, mid, id);
            RoadConstructionLedger.markAbandoned(level, west, id);
            RoadConstructionLedger.markComplete(level, mid, otherId);
            var gap = new ConstructionGapReport(original, List.of(9));
            assertEquals(RoadChunkStore.GapOutcome.APPLIED,
                    RoadShardStorage.mergeConstructionGaps(level, Map.of(id, gap::mergeInto)));
            assertTrue(RoadConstructionLedger.isComplete(level, mid, id), "追加缺口不重铺此前已落好的路");
            assertTrue(RoadShardStorage.isCurrentConstruction(level, id, oldSlice.source().version()));

            var withGap = RoadShardStorage.loadByFingerprint(level, id);
            var raised = new RoadData(withGap.width(), withGap.roadType(), withGap.materials(), withGap.slabMaterials(),
                    withGap.roadSegmentList(), withGap.spans(), Collections.nCopies(withGap.targetY().size(), 65),
                    withGap.ownerA2dKey(), withGap.ownerB2dKey());
            assertEquals(id, RoadShardStorage.computeFingerprint(raised));
            RoadShardStorage.replaceRoad(level, id, raised);
            assertFalse(RoadConstructionLedger.isSettled(level, mid, id));
            assertFalse(RoadConstructionLedger.isSettled(level, west, id));
            assertTrue(RoadConstructionLedger.isComplete(level, mid, otherId));
            assertFalse(DeferredInitialRoadConstructionService.isConstructionComplete(level, mid));

            // 模拟旧计划稍后落完，稳定指纹相同也不能把新高度记成已铺好。
            assertFalse(RoadShardStorage.commitConstruction(level, id, oldSlice.source().version(),
                    () -> RoadConstructionLedger.markComplete(level, mid, id)));
            assertFalse(RoadConstructionLedger.isSettled(level, mid, id));
            var newSlice = RoadWorldgenPlanCache.get(level, mid, new ModConfig()).slices().stream()
                    .filter(slice -> slice.fingerprint() == id).findFirst().orElseThrow();
            assertEquals(raised.targetY(), newSlice.road().targetY());
            assertTrue(RoadShardStorage.isCurrentConstruction(level, id, newSlice.source().version()));
        });
        inTemporaryWorld(root, level -> {
            assertEquals(65, RoadShardStorage.loadByFingerprint(level, id).targetY().getFirst());
            assertTrue(RoadShardStorage.loadByFingerprint(level, id).hasProtectedGap());
            assertFalse(RoadConstructionLedger.isSettled(level, mid, id));
            assertFalse(RoadConstructionLedger.isSettled(level, west, id));
            assertTrue(RoadConstructionLedger.isComplete(level, mid, otherId));
        });
    }

    @Test void staleRefusalFromBeforeBridgePlanningCannotReplaceTheNewBridge(@TempDir Path root) throws Exception {
        var original = road(false);
        long id = RoadShardStorage.computeFingerprint(original);
        var refusal = new ConstructionGapReport(original, List.of(3, 4));
        var support = new RoadSpan(new BlockPos(5, 64, -8), new BlockPos(6, 64, -8), SpanType.BRIDGE);
        var bridge = new RoadData(original.width(), original.roadType(), original.materials(),
                original.slabMaterials(), original.roadSegmentList(), List.of(support), original.targetY(),
                original.ownerA2dKey(), original.ownerB2dKey());
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoad(level, bridge);
            // 同指纹但施工语义已不同，旧报告应触发重试，且不应通知地图。
            assertEquals(id, RoadShardStorage.computeFingerprint(bridge));
            assertEquals(List.of(support), RoadShardStorage.loadByFingerprint(level, id).spans());
            assertEquals(RoadChunkStore.GapOutcome.FAILED,
                    RoadShardStorage.mergeConstructionGaps(level, Map.of(id, refusal::mergeInto)));
            assertEquals(0L, RoadShardStorage.constructionGapRevision(level));
            assertEquals(List.of(support), RoadShardStorage.loadByFingerprint(level, id).spans());
        });
    }

    @Test void sameRouteIdKeepsEachAcceptedBatchBeforeAndAfterReopen(@TempDir Path root) throws Exception {
        var start = new BlockPos(0, 80, 0);
        var shared = new BlockPos(64, 80, 0);
        var oldCorner = new BlockPos(80, 72, 64);
        var oldEnd = new BlockPos(128, 72, 64);
        var newEnd = new BlockPos(96, 80, -64);
        var original = PlayerRoute.create("旧桥与旧隧道")
                .append(start, RouteKind.BRIDGE).append(shared, RouteKind.BRIDGE)
                .append(oldCorner, RouteKind.TUNNEL).append(oldEnd, RouteKind.TUNNEL);
        // 第二批试图把已接纳的桥改成隧道，另接一条新边。原桥的转角来自旧相邻控制点。
        var extension = original.removePoint(3).removePoint(2).withName("二次提交")
                .withSegmentKind(0, RouteKind.TUNNEL).withSegmentKind(1, RouteKind.TUNNEL)
                .append(newEnd, RouteKind.TUNNEL);
        assertEquals(original.id(), extension.id());
        var oldBridge = new StructureConnection(start, shared);
        var oldTunnel = new StructureConnection(oldCorner, oldEnd);
        var newTunnel = new StructureConnection(shared, newEnd);
        var originalPaths = new ArrayList<List<BlockPos>>();
        inTemporaryWorld(root, level -> {
            assertEquals(3, RouteBuildService.submit(level, original));
            originalPaths.add(handDrawnPath(level, oldBridge));
            assertTrue(originalPaths.getFirst().stream().anyMatch(p -> p.getZ() != 0), "必须用带转角的旧桥验证走线");
            assertEquals(1, RouteBuildService.submit(level, extension), "第二次只能接纳一条新边");
            assertAcceptedRoutes(level, original, extension, oldBridge, oldTunnel, newTunnel, originalPaths.getFirst());
        });

        var edited = extension.replacePoint(2, new RoutePoint(newEnd.offset(32, 5, -32), RouteKind.ROAD));
        inTemporaryWorld(root, level -> {
            // 用尚未提交的第三版重开，不能把草稿的路径和高程指派给已接纳连接。
            assertTrue(RouteStorage.saveAll(level, Map.of(edited.id(), edited)));
            var editorFile = FileStoragePathResolver.categoryRoot(level, "routes").resolve("routes.json");
            var editorBytes = Files.readAllBytes(editorFile);
            assertEquals(4, RouteBuildService.rebuildRegistryFromStorage(level, List.of(edited)));
            assertAcceptedRoutes(level, original, extension, oldBridge, oldTunnel, newTunnel, originalPaths.getFirst());
            assertArrayEquals(editorBytes, Files.readAllBytes(editorFile), "恢复施工意图不能覆盖最新未提交草稿");
        });
    }

    @Test void acceptedBatchesRestoreWhenEditorFileIsMissingOrUnreadable(@TempDir Path root) throws Exception {
        var start = new BlockPos(0, 80, 0);
        var shared = new BlockPos(64, 80, 0);
        var oldCorner = new BlockPos(80, 72, 64);
        var oldEnd = new BlockPos(128, 72, 64);
        var newEnd = new BlockPos(96, 80, -64);
        var original = PlayerRoute.create("编辑文件未落盘的旧桥隧")
                .append(start, RouteKind.BRIDGE).append(shared, RouteKind.BRIDGE)
                .append(oldCorner, RouteKind.TUNNEL).append(oldEnd, RouteKind.TUNNEL);
        var extension = original.removePoint(3).removePoint(2)
                .withSegmentKind(0, RouteKind.TUNNEL).withSegmentKind(1, RouteKind.TUNNEL)
                .append(newEnd, RouteKind.TUNNEL);
        var oldBridge = new StructureConnection(start, shared);
        var oldTunnel = new StructureConnection(oldCorner, oldEnd);
        var newTunnel = new StructureConnection(shared, newEnd);
        var originalPath = new ArrayList<List<BlockPos>>();
        inTemporaryWorld(root, level -> {
            assertEquals(3, RouteBuildService.submit(level, original));
            originalPath.add(handDrawnPath(level, oldBridge));
            assertEquals(1, RouteBuildService.submit(level, extension));
        });

        inTemporaryWorld(root, level -> {
            var editorFile = FileStoragePathResolver.categoryRoot(level, "routes").resolve("routes.json");
            assertFalse(Files.exists(editorFile), "只落盘接纳记录，模拟随后编辑文件保存失败");
            var editorRoutes = RouteStorage.loadAll(level);
            assertTrue(editorRoutes.isEmpty());
            assertEquals(4, RouteBuildService.rebuildRegistryFromStorage(level, editorRoutes.values()));
            assertAcceptedRoutes(level, original, extension, oldBridge, oldTunnel, newTunnel, originalPath.getFirst());
            assertTrue(StructureFileStorage.hasPlayerPreload(level, original.id()), "恢复须保留已提交的续建意图");
            assertFalse(Files.exists(editorFile), "恢复登记不能另写空编辑表或用提交快照替换草稿");
        });

        inTemporaryWorld(root, level -> {
            var editorFile = FileStoragePathResolver.categoryRoot(level, "routes").resolve("routes.json");
            Files.createDirectories(editorFile);
            var marker = editorFile.resolve("keep-original");
            Files.writeString(marker, "编辑文件暂时无法读取");
            var editorRoutes = RouteStorage.loadAll(level);
            assertTrue(editorRoutes.isEmpty());
            assertEquals(4, RouteBuildService.rebuildRegistryFromStorage(level, editorRoutes.values()));
            assertAcceptedRoutes(level, original, extension, oldBridge, oldTunnel, newTunnel, originalPath.getFirst());
            assertFalse(RouteStorage.saveAll(level, editorRoutes), "重建施工登记不能解除编辑文件的读失败保护");
            assertEquals("编辑文件暂时无法读取", Files.readString(marker));
        });
    }

    @Test void unreadableSubmissionFileDoesNotFallBackToEditorOrWriteEitherFile(@TempDir Path root) throws Exception {
        var route = PlayerRoute.create("已保存但接纳记录不可读")
                .append(new BlockPos(0, 80, 0), RouteKind.BRIDGE)
                .append(new BlockPos(64, 80, 0), RouteKind.BRIDGE).withStatus(RouteStatus.READY);
        inTemporaryWorld(root, level -> {
            assertTrue(RouteStorage.saveAll(level, Map.of(route.id(), route)));
            var editorFile = FileStoragePathResolver.categoryRoot(level, "routes").resolve("routes.json");
            var editorBytes = Files.readAllBytes(editorFile);
            var stateFile = FileStoragePathResolver.categoryRoot(level, "structures").resolve("state.json");
            Files.createDirectories(stateFile);
            var marker = stateFile.resolve("keep-original");
            Files.writeString(marker, "接纳记录暂时无法读取");
            assertEquals(0, RouteBuildService.rebuildRegistryFromStorage(level, List.of(route)));
            assertEquals(0, RouteBuildRegistry.totalRegistered(level));
            assertArrayEquals(editorBytes, Files.readAllBytes(editorFile));
            assertEquals("接纳记录暂时无法读取", Files.readString(marker));
        });
    }

    @Test void cancelledRouteStaysDeletedAndCannotReclaimANewOwnersEdge(@TempDir Path root) throws Exception {
        var start = new BlockPos(0, 80, 0);
        var end = new BlockPos(64, 80, 0);
        var edge = new StructureConnection(start, end);
        var cancelled = PlayerRoute.create("取消的桥").append(start, RouteKind.BRIDGE).append(end, RouteKind.BRIDGE);
        var replacement = PlayerRoute.create("新主人的隧道").append(start, RouteKind.TUNNEL).append(end, RouteKind.TUNNEL);
        var replacementPath = new ArrayList<List<BlockPos>>();
        inTemporaryWorld(root, level -> {
            assertEquals(1, RouteBuildService.submit(level, cancelled));
            assertEquals(1, RouteBuildService.cancel(level, cancelled));
            RouteBuildRegistry.removeRoute(level, cancelled.id());
            assertTrue(RouteStorage.saveAll(level, Map.of()), "模拟删除编辑路线后保存空编辑表");
            assertTrue(StructureFileStorage.playerRouteSubmissions(level, cancelled.id()).isEmpty());
            assertTrue(StructureFileStorage.getStructureConnections(level).isEmpty());
        });
        inTemporaryWorld(root, level -> {
            assertEquals(0, RouteBuildService.rebuildRegistryFromStorage(level, RouteStorage.loadAll(level).values()));
            assertNull(RouteBuildRegistry.lookup(level, edge));
            assertEquals(0, RouteBuildService.rebuildRegistryFromStorage(level,
                    List.of(cancelled.withStatus(RouteStatus.READY))), "遗留 READY 编辑条目也不能复活已取消连接");
            assertEquals(1, RouteBuildService.submit(level, replacement));
            replacementPath.add(handDrawnPath(level, edge));
        });
        inTemporaryWorld(root, level -> {
            assertEquals(1, RouteBuildService.rebuildRegistryFromStorage(level, RouteStorage.loadAll(level).values()));
            assertEquals(replacement.id(), RouteBuildRegistry.lookup(level, edge).routeId());
            assertNull(RouteBuildRegistry.getRoute(level, cancelled.id()));
            assertEquals(replacementPath.getFirst(), handDrawnPath(level, edge));
            assertConstructionIntent(level, edge, 80, SpanType.TUNNEL);
        });
    }

    @Test void cancellingPendingEdgesRetainsTheStartedBatchesIntent(@TempDir Path root) throws Exception {
        var start = new BlockPos(0, 80, 0);
        var middle = new BlockPos(64, 80, 0);
        var end = new BlockPos(128, 80, 0);
        var route = PlayerRoute.create("保留已开工的桥")
                .append(start, RouteKind.BRIDGE).append(middle, RouteKind.TUNNEL).append(end, RouteKind.TUNNEL);
        var started = new StructureConnection(start, middle,
                net.shiroha233.roadweaver.core.model.ConnectionStatus.GENERATING);
        var pending = new StructureConnection(middle, end);
        inTemporaryWorld(root, level -> {
            assertEquals(2, RouteBuildService.submit(level, route));
            StructureFileStorage.setStructureConnections(level, List.of(started, pending));
            var key = net.shiroha233.roadweaver.core.model.PlannedPathKey.of(pending);
            RoadGenerationService.onServerStarting();
            RoadGenerationService.QUEUE.add(pending);
            RoadGenerationService.PROCESSED.put(key, true);
            assertEquals(1, RouteBuildService.cancel(level, route));
            assertFalse(RoadGenerationService.QUEUE.contains(pending));
            assertFalse(RoadGenerationService.PROCESSED.containsKey(key));
            assertEquals(List.of(started), StructureFileStorage.getStructureConnections(level));
        });
        inTemporaryWorld(root, level -> {
            assertEquals(1, RouteBuildService.rebuildRegistryFromStorage(level, List.of()));
            assertNotNull(RouteBuildRegistry.lookup(level, started));
            assertNull(RouteBuildRegistry.lookup(level, pending));
            assertConstructionIntent(level, started, 80, SpanType.BRIDGE);
        });
    }

    @Test void legacyCancelledMetadataCannotRestoreAbsentEdgesOrReclaimANewOwner(@TempDir Path root) throws Exception {
        var start = new BlockPos(0, 80, 0);
        var end = new BlockPos(64, 80, 0);
        var edge = new StructureConnection(start, end);
        var old = PlayerRoute.create("旧版取消后遗留的桥").append(start, RouteKind.BRIDGE).append(end, RouteKind.BRIDGE);
        var next = PlayerRoute.create("新接纳的隧道").append(start, RouteKind.TUNNEL).append(end, RouteKind.TUNNEL);
        inTemporaryWorld(root, level -> assertEquals(1, RouteBuildService.submit(level, old)));
        var stateFile = root.resolve("round114/data/roadweaver/persistence/structures/minecraft_overworld/state.json");
        var state = com.google.gson.JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
        // 模拟旧版已删连接却未裁提交记录，读取恢复本身不能改写这个历史文件。
        state.add("connections", new com.google.gson.JsonArray());
        Files.writeString(stateFile, state.toString());
        var originalBytes = Files.readAllBytes(stateFile);
        inTemporaryWorld(root, level -> {
            assertEquals(0, RouteBuildService.rebuildRegistryFromStorage(level, List.of()));
            assertNull(RouteBuildRegistry.lookup(level, edge));
            assertArrayEquals(originalBytes, Files.readAllBytes(stateFile));
            assertEquals(1, RouteBuildService.submit(level, next));
            assertTrue(StructureFileStorage.playerRouteSubmissions(level, old.id()).isEmpty());
        });
        inTemporaryWorld(root, level -> {
            assertEquals(1, RouteBuildService.rebuildRegistryFromStorage(level, List.of()));
            assertEquals(next.id(), RouteBuildRegistry.lookup(level, edge).routeId());
            assertNull(RouteBuildRegistry.getRoute(level, old.id()));
            assertConstructionIntent(level, edge, 80, SpanType.TUNNEL);
        });
    }

    @Test void invalidEarlierSnapshotDoesNotBlockALaterHealthyBatch(@TempDir Path root) throws Exception {
        var start = new BlockPos(0, 80, 0);
        var middle = new BlockPos(64, 80, 0);
        var end = new BlockPos(128, 80, 0);
        var original = PlayerRoute.create("部分提交损坏")
                .append(start, RouteKind.BRIDGE).append(middle, RouteKind.TUNNEL).append(end, RouteKind.TUNNEL);
        var extension = original.removePoint(2).append(new BlockPos(96, 80, 0), RouteKind.TUNNEL);
        var oldBridge = new StructureConnection(start, middle);
        var healthyTunnel = new StructureConnection(middle, extension.end());
        var healthyPath = new ArrayList<List<BlockPos>>();
        inTemporaryWorld(root, level -> {
            assertEquals(2, RouteBuildService.submit(level, original));
            assertEquals(1, RouteBuildService.submit(level, extension));
            healthyPath.add(handDrawnPath(level, healthyTunnel));
        });
        var stateFile = root.resolve("round114/data/roadweaver/persistence/structures/minecraft_overworld/state.json");
        var state = com.google.gson.JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
        var meta = state.getAsJsonObject("meta");
        String key = "player_route_submissions:" + original.id();
        var batches = com.google.gson.JsonParser.parseString(meta.get(key).getAsString()).getAsJsonArray();
        batches.get(0).getAsJsonObject().addProperty("snapshot", "{broken");
        meta.addProperty(key, batches.toString());
        Files.writeString(stateFile, state.toString());
        var originalBytes = Files.readAllBytes(stateFile);
        inTemporaryWorld(root, level -> {
            assertEquals(1, RouteBuildService.rebuildRegistryFromStorage(level, List.of()));
            assertNull(RouteBuildRegistry.lookup(level, oldBridge));
            assertEquals(extension.points(), RouteBuildRegistry.routeFor(level, healthyTunnel).points());
            assertEquals(healthyPath.getFirst(), handDrawnPath(level, healthyTunnel));
            assertConstructionIntent(level, healthyTunnel, 80, SpanType.TUNNEL);
            assertArrayEquals(originalBytes, Files.readAllBytes(stateFile), "单批读取失败不能改写原始接纳记录");
        });
    }

    @Test void conflictingLegacyOwnersSkipOnlyTheDisputedEdge(@TempDir Path root) throws Exception {
        var start = new BlockPos(0, 80, 0);
        var middle = new BlockPos(64, 80, 0);
        var end = new BlockPos(128, 80, 0);
        var first = PlayerRoute.create("旧档的桥")
                .append(start, RouteKind.BRIDGE).append(middle, RouteKind.BRIDGE).append(end, RouteKind.BRIDGE);
        var second = PlayerRoute.create("同边残留的隧道")
                .append(start, RouteKind.TUNNEL).append(middle, RouteKind.TUNNEL);
        var disputed = new StructureConnection(start, middle);
        var unique = new StructureConnection(middle, end);
        inTemporaryWorld(root, level -> assertEquals(2, RouteBuildService.submit(level, first)));
        var stateFile = root.resolve("round114/data/roadweaver/persistence/structures/minecraft_overworld/state.json");
        var state = com.google.gson.JsonParser.parseString(Files.readString(stateFile)).getAsJsonObject();
        var record = new com.google.gson.JsonObject();
        record.addProperty("snapshot", PlayerRoute.CODEC.encodeStart(com.mojang.serialization.JsonOps.INSTANCE, second)
                .getOrThrow(IllegalArgumentException::new).toString());
        var edges = new com.google.gson.JsonArray();
        edges.add(StructureFileStorage.playerEdge(disputed));
        record.add("edges", edges);
        var batches = new com.google.gson.JsonArray();
        batches.add(record);
        state.getAsJsonObject("meta").addProperty("player_route_submissions:" + second.id(), batches.toString());
        Files.writeString(stateFile, state.toString());
        var originalBytes = Files.readAllBytes(stateFile);
        inTemporaryWorld(root, level -> {
            assertEquals(1, RouteBuildService.rebuildRegistryFromStorage(level, List.of()));
            assertNull(RouteBuildRegistry.lookup(level, disputed), "持久归属矛盾时不能按枚举顺序择主");
            assertEquals(first.id(), RouteBuildRegistry.lookup(level, unique).routeId());
            assertConstructionIntent(level, unique, 80, SpanType.BRIDGE);
            assertArrayEquals(originalBytes, Files.readAllBytes(stateFile));
        });
    }

    @Test void legacyConnectionMigrationRestoresReadyRoutesOnceAndPreservesCancellation(@TempDir Path root) throws Exception {
        var route = PlayerRoute.create("附件里的旧桥")
                .append(new BlockPos(0, 80, 0), RouteKind.BRIDGE)
                .append(new BlockPos(64, 80, 0), RouteKind.BRIDGE).withStatus(RouteStatus.READY);
        var edge = new StructureConnection(route.start(), route.end());
        var sourceReads = new java.util.concurrent.atomic.AtomicInteger();
        inTemporaryWorld(root, level -> {
            assertTrue(RouteStorage.saveAll(level, Map.of(route.id(), route)));
            StructureFileStorage.migrateLegacyConnections(level, () -> {
                sourceReads.incrementAndGet();
                return List.of(edge);
            });
            assertEquals(List.of(edge), StructureFileStorage.getStructureConnections(level));
            assertEquals(1, RouteBuildService.rebuildRegistryFromStorage(level, RouteStorage.loadAll(level).values()));
            assertConstructionIntent(level, edge, 80, SpanType.BRIDGE);
            assertEquals(1, RouteBuildService.cancel(level, route));
            StructureFileStorage.migrateLegacyConnections(level, () -> fail("取消后的空表不能再次读取旧附件"));
            assertTrue(StructureFileStorage.getStructureConnections(level).isEmpty());
        });
        inTemporaryWorld(root, level -> {
            StructureFileStorage.migrateLegacyConnections(level, () -> fail("迁移完成标记必须跨重进保留"));
            assertTrue(StructureFileStorage.getStructureConnections(level).isEmpty());
            assertEquals(0, RouteBuildService.rebuildRegistryFromStorage(level, RouteStorage.loadAll(level).values()));
        });
        assertEquals(1, sourceReads.get());
    }

    @Test void migrationSourceAndTargetReadFailuresCannotMarkSuccess(@TempDir Path root) throws Exception {
        var edge = new StructureConnection(new BlockPos(0, 80, 0), new BlockPos(64, 80, 0));
        inTemporaryWorld(root.resolve("source"), level -> {
            assertThrows(IllegalStateException.class, () -> StructureFileStorage.migrateLegacyConnections(level,
                    () -> { throw new IllegalStateException("旧附件读取失败"); }));
            var file = FileStoragePathResolver.categoryRoot(level, "structures").resolve("state.json");
            assertFalse(Files.exists(file), "源读取失败不能写迁移标记");
            StructureFileStorage.migrateLegacyConnections(level, () -> List.of(edge));
            assertEquals(List.of(edge), StructureFileStorage.getStructureConnections(level));
        });
        var targetRoot = root.resolve("target");
        inTemporaryWorld(targetRoot, level -> {
            var file = FileStoragePathResolver.categoryRoot(level, "structures").resolve("state.json");
            Files.createDirectories(file);
            StructureFileStorage.migrateLegacyConnections(level, () -> fail("目标读失败时不得用附件覆盖结构状态"));
            assertTrue(Files.isDirectory(file));
            try (var entries = Files.list(file)) {
                assertEquals(0, entries.count());
            }
            Files.delete(file);
        });
        inTemporaryWorld(targetRoot, level -> {
            StructureFileStorage.migrateLegacyConnections(level, () -> List.of(edge));
            assertEquals(List.of(edge), StructureFileStorage.getStructureConnections(level));
        });
    }

    @Test void explicitEmptyConnectionWriteCannotImportLegacyEdgesLater(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of());
            StructureFileStorage.migrateLegacyConnections(level, () -> fail("主动写入的空表已是本存档权威结果"));
            assertTrue(StructureFileStorage.getStructureConnections(level).isEmpty());
        });
        inTemporaryWorld(root, level -> {
            StructureFileStorage.migrateLegacyConnections(level, () -> fail("空表的权威标记必须持久化"));
            assertTrue(StructureFileStorage.getStructureConnections(level).isEmpty());
        });
    }

    @Test void failedMigrationWriteRetriesAndExistingFileConnectionsRemainAuthoritative(@TempDir Path root) throws Exception {
        var edge = new StructureConnection(new BlockPos(0, 80, 0), new BlockPos(64, 80, 0));
        inTemporaryWorld(root, level -> {
            var file = FileStoragePathResolver.categoryRoot(level, "structures").resolve("state.json");
            Files.createDirectories(file.getParent());
            Files.writeString(file, "{\"connections\":[]}");
            assertTrue(StructureFileStorage.getStructureConnections(level).isEmpty());
            var backup = file.resolveSibling("state.before-migration");
            Files.move(file, backup);
            Files.createDirectory(file);
            var blocker = file.resolve("keep-original");
            Files.writeString(blocker, "阻止替换目标目录");
            assertThrows(IllegalStateException.class, () -> StructureFileStorage.migrateLegacyConnections(level, () -> List.of(edge)));
            assertEquals("{\"connections\":[]}", Files.readString(backup));
            assertEquals("阻止替换目标目录", Files.readString(blocker));
            Files.delete(blocker);
            Files.delete(file);
            Files.move(backup, file);
            StructureFileStorage.migrateLegacyConnections(level, () -> List.of(edge));
            assertEquals(List.of(edge), StructureFileStorage.getStructureConnections(level));
        });
        var file = root.resolve("round114/data/roadweaver/persistence/structures/minecraft_overworld/state.json");
        var state = com.google.gson.JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        state.getAsJsonObject("meta").remove("legacy_connections_migrated");
        Files.writeString(file, state.toString());
        inTemporaryWorld(root, level -> {
            StructureFileStorage.migrateLegacyConnections(level, () -> fail("已有非空连接表不能被旧附件覆盖"));
            assertEquals(List.of(edge), StructureFileStorage.getStructureConnections(level));
        });
    }

    @Test void clientJoinRestoresSubmittedTasksEvenWithoutEditorRoutes() throws Exception {
        var repo = Path.of("").toAbsolutePath();
        if (!Files.isDirectory(repo.resolve("fabric"))) repo = repo.getParent();
        var source = repo.resolve("fabric/src/main/java/net/shiroha233/roadweaver/client/fabric/ClientInit.java");
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var provider = repo.resolve("fabric/src/main/java/net/shiroha233/roadweaver/persistence/fabric/FabricWorldDataProvider.java");
            var parse = (com.sun.source.util.JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"),
                    null, files.getJavaFileObjects(source, provider));
            var bodies = new ArrayList<String>();
            var providerBodies = new ArrayList<String>();
            new com.sun.source.util.TreeScanner<Void, Void>() {
                @Override
                public Void visitMethod(com.sun.source.tree.MethodTree method, Void unused) {
                    if (method.getName().contentEquals("rebuildRouteRegistry")) bodies.add(method.getBody().toString());
                    if (method.getName().contentEquals("getStructureConnections")) providerBodies.add(method.getBody().toString());
                    return super.visitMethod(method, unused);
                }
            }.scan(parse.parse(), null);
            assertEquals(1, bodies.size());
            assertFalse(bodies.getFirst().contains("routes.isEmpty()"), "空编辑表仍须调度已接纳任务恢复");
            assertTrue(bodies.getFirst().contains("rebuildRegistryFromStorage(level, routes)"));
            int migration = bodies.getFirst().indexOf("WorldDataProvider.getInstance().getStructureConnections(level)");
            assertTrue(migration >= 0 && migration < bodies.getFirst().indexOf("rebuildRegistryFromStorage(level, routes)"),
                    "开局已完成的旧档也必须先做平台迁移再恢复手绘意图");
            assertEquals(1, providerBodies.size());
            assertTrue(providerBodies.getFirst().contains("migrateLegacyConnections(level"));
            assertTrue(providerBodies.getFirst().contains("WorldDataAttachment.CONNECTED_STRUCTURES"));
            assertFalse(providerBodies.getFirst().contains("setStructureConnections(level"), "平台不能按空表反复导入旧附件");
        }
    }

    private static void assertAcceptedRoutes(ServerLevel level, PlayerRoute first, PlayerRoute later,
            StructureConnection oldBridge, StructureConnection oldTunnel, StructureConnection newTunnel,
            List<BlockPos> originalPath) {
        assertEquals(first.points(), RouteBuildRegistry.routeFor(level, oldBridge).points());
        assertEquals(first.points(), RouteBuildRegistry.routeFor(level, oldTunnel).points());
        assertEquals(later.points(), RouteBuildRegistry.routeFor(level, newTunnel).points());
        assertEquals(originalPath, handDrawnPath(level, oldBridge));
        // 换线前后的远端分居不同区块，补建不能只取最新路线对象。
        var candidates = RouteBuildRegistry.routeChunks(level, first.id());
        assertTrue(candidates.contains(ChunkPos.asLong(8, 4)));
        assertTrue(candidates.contains(ChunkPos.asLong(6, -4)));

        assertConstructionIntent(level, oldBridge, 80, SpanType.BRIDGE);
        assertConstructionIntent(level, oldTunnel, 72, SpanType.TUNNEL);
    }

    private static void assertConstructionIntent(ServerLevel level, StructureConnection connection, int height, SpanType type) {
        // 自然规划给平地，实际施工入口必须覆盖成该次提交指定的高度和桥隧。
        assertEquals(connection.from().getZ(), connection.to().getZ());
        var centers = new ArrayList<RoadSegmentPlacement>();
        for (int x = connection.from().getX(); x <= connection.to().getX(); x += 2) {
            var p = new BlockPos(x, 64, connection.from().getZ());
            centers.add(new RoadSegmentPlacement(p, List.of(p)));
        }
        var generated = new RoadData(3, 1, List.of(), List.of(), centers, List.of(),
                Collections.nCopies(centers.size(), 64), 11, 20);
        var apply = PlayerRouteBuildIntent.forConnection(level, connection);
        assertNotNull(apply);
        var patched = apply.apply(generated);
        assertEquals(Collections.nCopies(centers.size(), height), patched.targetY());
        assertEquals(List.of(type), patched.spans().stream().map(RoadSpan::type).toList());
    }

    private static List<BlockPos> handDrawnPath(ServerLevel level, StructureConnection connection) {
        // 预置缓存保留当前精度和重试精度，取最后登记的精度核对真实消费口。
        var cfg = net.shiroha233.roadweaver.config.ConfigService.get().pathfindingCost();
        var mode = TerrainSamplingSessions.forLevel(level).effectiveMode();
        return PlannedPathCache.find(level, connection, mode, cfg.withPathGridStep(
                cfg.effectivePathGridStep() == 2 ? 1 : 2)).orElseThrow();
    }

    static void inTemporaryWorld(Path root, WorldCheck check) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        // 只提供真实存档目录和维度；测试直接选施工队列，不以启动整台游戏代替验证。
        var f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) f.get(null);
        var server = (DedicatedServer) unsafe.allocateInstance(DedicatedServer.class);
        var level = (ServerLevel) unsafe.allocateInstance(ReplayLevel.class);
        try (var access = LevelStorageSource.createDefault(root).createAccess("round114")) {
            set(MinecraftServer.class,server,"storageSource",access);
            set(ServerLevel.class,level,"server",server);
            set(Level.class,level,"dimension",Level.OVERWORLD);
            try {
                check.run(level);
            } finally {
                PendingStructureStorage.clear(level);
                PendingRoadsideVillageStorage.clear(level);
                RouteBuildRegistry.onWorldLeave(level);
                PlannedPathCache.clear(level);
                TerrainSamplingSessions.clear(level);
                RoadConstructionLedger.close(level);
                DeferredInitialRoadConstructionService.clear(level);
                RoadWorldgenPlanCache.clear(level);
                RoadShardStorage.closeConnection(level);
                StructureFileStorage.clearForLevel(level);
            }
        }
    }

    /** 复用已有真存储夹具，重开时只换世界实例并沿用同一个存档路径。 */
    interface WorldCheck {
        void run(ServerLevel level) throws Exception;
    }

    private static final class ReplayLevel extends ServerLevel {
        private ReplayLevel() {
            super(null, null, null, null, null, null, null, false, 0, List.of(), false, null);
        }

        @Override public long getSeed() { return 4012810801942395573L; }
        @Override public BlockPos getSharedSpawnPos() { return new BlockPos(-32, 68, -208); }
    }

    private static void set(Class<?> type,Object obj,String name,Object value) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(obj,value);
    }
}
