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
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.path.PlannedPathCache;
import net.shiroha233.roadweaver.planning.terrain.TerrainSamplingSessions;
import net.shiroha233.roadweaver.route.PlayerRoute;
import net.shiroha233.roadweaver.route.PlayerRouteBuildIntent;
import net.shiroha233.roadweaver.route.RouteBuildRegistry;
import net.shiroha233.roadweaver.route.RouteBuildService;
import net.shiroha233.roadweaver.route.RouteKind;
import net.shiroha233.roadweaver.route.RoutePoint;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan;
import net.shiroha233.roadweaver.worldgen.road.RoadWorldgenPlanCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RoadCommitReplayTest {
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
            var field = DeferredInitialRoadConstructionService.class.getDeclaredField("STATES");
            field.setAccessible(true);
            Object state = ((Map<?,?>)field.get(null)).get(level);
            assertNotNull(state);
            var pending = state.getClass().getDeclaredField("pending");
            pending.setAccessible(true);
            assertEquals(List.of(right),((DeferredChunkQueue)pending.get(state)).select(key -> DeferredChunkQueue.Probe.BUILDABLE).build());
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
                    new RoadSpan(new BlockPos(4, 64, -8), new BlockPos(5, 64, -8), SpanType.PROTECTED_GAP),
                    new RoadSpan(new BlockPos(8, 64, -8), new BlockPos(9, 64, -8), SpanType.PROTECTED_GAP)), loaded.spans());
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
                        new RoadSpan(centers.get(3), centers.get(4), SpanType.PROTECTED_GAP)), loaded.spans());
                assertEquals(original.roadSegmentList(), loaded.roadSegmentList());
                assertEquals(original.targetY(), loaded.targetY());
            }
        }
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
                new RoadSpan(centers.get(3), centers.get(3), SpanType.PROTECTED_GAP),
                new RoadSpan(centers.get(6), centers.get(7), SpanType.PROTECTED_GAP),
                new RoadSpan(centers.get(9), centers.get(9), SpanType.PROTECTED_GAP)), merged.spans());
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
        assertEquals(List.of(upper, new RoadSpan(centers.get(0), centers.get(1), SpanType.PROTECTED_GAP)), merged.spans());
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
            assertEquals(4, RouteBuildService.rebuildRegistryFromStorage(level, List.of(edited)));
            assertAcceptedRoutes(level, original, extension, oldBridge, oldTunnel, newTunnel, originalPaths.getFirst());
        });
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

    private static void inTemporaryWorld(Path root, WorldCheck check) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        // 只提供真实存档目录和维度；测试直接选施工队列，不以启动整台游戏代替验证。
        var f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) f.get(null);
        var server = (DedicatedServer) unsafe.allocateInstance(DedicatedServer.class);
        var level = (ServerLevel) unsafe.allocateInstance(ServerLevel.class);
        try (var access = LevelStorageSource.createDefault(root).createAccess("round114")) {
            set(MinecraftServer.class,server,"storageSource",access);
            set(ServerLevel.class,level,"server",server);
            set(Level.class,level,"dimension",Level.OVERWORLD);
            try {
                check.run(level);
            } finally {
                RouteBuildRegistry.onWorldLeave(level);
                PlannedPathCache.clear(level);
                TerrainSamplingSessions.clear(level);
                RoadConstructionLedger.close(level);
                DeferredInitialRoadConstructionService.clear(level);
                RoadWorldgenPlanCache.clear(level);
                RoadShardStorage.closeConnection(level);
            }
        }
    }

    /** 复用已有真存储夹具，重开时只换世界实例并沿用同一个存档路径。 */
    private interface WorldCheck {
        void run(ServerLevel level) throws Exception;
    }

    private static void set(Class<?> type,Object obj,String name,Object value) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(obj,value);
    }
}
