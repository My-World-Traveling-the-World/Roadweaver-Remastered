/* 文件职责：用落盘分片核对补边、首村放行与连接表重提。 */
package net.shiroha233.roadweaver.generation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.ConstructionGapReport;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.persistence.files.FileStoragePathResolver;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.chunk.RoadFingerprint;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.ConnectionTopologyReconciler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static net.shiroha233.roadweaver.generation.RoadCommitReplayTest.inTemporaryWorld;
import static net.shiroha233.roadweaver.planning.PlanningUtils.pos2dKey;
import static org.junit.jupiter.api.Assertions.*;

class PublishedTopologyTest {
    private static final BlockPos SPAWN = new BlockPos(-32, 68, -208);
    private static final BlockPos MIDDLE = SPAWN.east(48);
    private static final BlockPos VILLAGE = SPAWN.east(96);
    private static final StructureConnection DIRECT = new StructureConnection(SPAWN, VILLAGE);
    private static final List<StructureConnection> COMPLETED = List.of(
            new StructureConnection(SPAWN, MIDDLE, ConnectionStatus.COMPLETED),
            new StructureConnection(VILLAGE, MIDDLE, ConnectionStatus.COMPLETED));

    @Test
    void upperRoadReadFirstCannotTakeTheSpawnRoutesUnspecifiedJunction(@TempDir Path root) throws Exception {
        var highExit = MIDDLE.east(72);
        var high = new StructureConnection(MIDDLE.atY(0), highExit.atY(0), ConnectionStatus.COMPLETED);
        var low = new StructureConnection(MIDDLE.atY(0), VILLAGE.atY(0), ConnectionStatus.COMPLETED);
        var spawn = new StructureConnection(SPAWN.atY(0), MIDDLE.atY(0), ConnectionStatus.COMPLETED);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(road(MIDDLE, highExit, 91),
                    road(MIDDLE, VILLAGE, 68), road(SPAWN, MIDDLE, 68)));
            for (var edges : List.of(List.of(high, low, spawn), List.of(spawn, low, high))) {
                var view = PublishedPavement.planningView(level, edges);
                var graph = InitialNetworkConnectivity.from(view);
                assertTrue(graph.connected(SPAWN, VILLAGE), "实际下层通路不能被先读入的高架占掉");
                assertFalse(graph.connected(SPAWN, highExit), "高架与地面在同一列，不能跨层借边");
            }
        });
    }

    @Test
    void stackedDuplicateEndpointsExposeFalseProjectedConnectivity(@TempDir Path root) throws Exception {
        var end = SPAWN.east(48);
        var lower = new StructureConnection(SPAWN, end, ConnectionStatus.COMPLETED);
        var upper = new StructureConnection(SPAWN.above(22), end.above(22), ConnectionStatus.COMPLETED);
        var stacked = List.of(lower, upper);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(road(SPAWN, end, 68), road(SPAWN, end, 90)));

            var published = PublishedPavement.planningView(level, stacked);
            var verified = InitialNetworkConnectivity.from(published);
            var gap = published.stream().filter(edge -> edge.status() == ConnectionStatus.PROTECTED_GAP).findFirst().orElseThrow();

            assertEquals(1, published.stream().filter(edge -> edge.status() == ConnectionStatus.COMPLETED).count());
            assertEquals(1, published.stream().filter(edge -> edge.status() == ConnectionStatus.PROTECTED_GAP).count(),
                    "两条同投影、相差 22 格的独立路线不能同时保留为完成连接");
            assertTrue(verified.connected(gap.from(), gap.to()), "纯 X/Z 连通图会借用另一层的完成边");
            assertFalse(verified.connectedAtLayer(gap.from(), gap.to()), "另一层的完成边不能证明本层已连通");
            assertTrue(InitialConnectivityRepair.needsSupplement(gap, verified),
                    "叠层路线应继续进入替代选边");
        });
    }

    @Test
    void singleOverlappingEndpointCannotJoinDifferentLayersAcrossInputOrders(@TempDir Path root) throws Exception {
        var first = SPAWN.east(320);
        var junction = first.east(48);
        var end = first.east(96);
        var lower = new StructureConnection(first.atY(68), end.atY(68), ConnectionStatus.COMPLETED);
        var upperFirst = new StructureConnection(first.atY(90), junction.atY(90), ConnectionStatus.COMPLETED);
        var upperSecond = new StructureConnection(junction.atY(90), end.atY(90), ConnectionStatus.COMPLETED);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(road(first, junction, 90), road(junction, end, 90)));
            for (var edges : List.of(List.of(lower, upperFirst, upperSecond),
                    List.of(upperSecond, upperFirst, lower))) {
                var published = PublishedPavement.planningView(level, edges);
                var gap = published.stream().filter(edge -> PlannedPathKey.of(edge).equals(PlannedPathKey.of(lower)))
                        .findFirst().orElseThrow();
                var topology = InitialNetworkConnectivity.from(published);

                assertEquals(ConnectionStatus.PROTECTED_GAP, gap.status());
                assertEquals(2, published.stream().filter(edge -> edge.status() == ConnectionStatus.COMPLETED).count());
                assertTrue(topology.connected(gap.from(), gap.to()), "兼容二维图仍显示投影连通");
                assertFalse(topology.connectedAtLayer(gap.from(), gap.to()), "两侧各有一次投影接点，但高层不能替代地面路线");
                assertTrue(InitialConnectivityRepair.needsSupplement(gap, topology));
            }
        });
    }

    @Test
    void disconnectedCompletedEdgesCannotJoinDifferentPhysicalLayers(@TempDir Path root) throws Exception {
        var first = SPAWN.east(320);
        var junction = first.east(48);
        var last = junction.east(48);
        var highEdge = new StructureConnection(first.atY(0), junction.atY(0), ConnectionStatus.COMPLETED);
        var lowEdge = new StructureConnection(junction.atY(0), last.atY(0), ConnectionStatus.COMPLETED);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(road(first, junction, 90), road(junction, last, 68)));
            var forward = PublishedPavement.planningView(level, List.of(highEdge, lowEdge));
            var reversed = PublishedPavement.planningView(level, List.of(lowEdge, highEdge));

            assertEquals(ConnectionStatus.COMPLETED, forward.getFirst().status());
            assertEquals(ConnectionStatus.PROTECTED_GAP, forward.getLast().status());
            assertEquals(ConnectionStatus.PROTECTED_GAP, reversed.getFirst().status());
            assertEquals(ConnectionStatus.COMPLETED, reversed.getLast().status());
            assertFalse(InitialNetworkConnectivity.from(forward).connected(first, last));
            assertFalse(InitialNetworkConnectivity.from(reversed).connected(first, last));
        });
    }

    @Test
    void validUnanchoredSameLayerChainRemainsCompleted(@TempDir Path root) throws Exception {
        var first = SPAWN.east(320);
        var junction = first.east(48);
        var last = junction.east(48);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(road(first, junction, 68), road(junction, last, 69)));
            var edges = List.of(
                    new StructureConnection(first.atY(0), junction.atY(0), ConnectionStatus.COMPLETED),
                    new StructureConnection(junction.atY(0), last.atY(0), ConnectionStatus.COMPLETED));
            var view = PublishedPavement.planningView(level, edges);

            assertTrue(view.stream().allMatch(edge -> edge.status() == ConnectionStatus.COMPLETED));
            assertTrue(InitialNetworkConnectivity.from(view).connected(first, last));
        });
    }

    @Test
    void brokenHigherRoadCannotProvideLayerEvidenceForLowerRoute(@TempDir Path root) throws Exception {
        var first = SPAWN.east(320);
        var last = first.east(48);
        var end = last.east(48);
        var lowRoad = road(first, last, 68);
        var lowFingerprint = RoadFingerprint.compute(lowRoad);
        var brokenHighRoad = brokenHighRoadWithLowerFingerprint(first, last, lowFingerprint);
        var unspecified = new StructureConnection(first.atY(0), last.atY(0), ConnectionStatus.COMPLETED);
        var downstream = new StructureConnection(last.atY(0), end.atY(0), ConnectionStatus.COMPLETED);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(brokenHighRoad, lowRoad, road(last, end, 68)));
            for (var edges : List.of(List.of(unspecified, downstream), List.of(downstream, unspecified))) {
                var view = PublishedPavement.planningView(level, edges);
                assertEquals(ConnectionStatus.COMPLETED, view.getFirst().status());
                assertEquals(ConnectionStatus.COMPLETED, view.getLast().status());
                assertTrue(InitialNetworkConnectivity.from(view).connected(first, end));
            }
        });
    }

    @Test
    void duplicateOwnerLayersOnlyKeepThePhysicallyMatchedHeightAcrossInputOrder(@TempDir Path root) throws Exception {
        var first = SPAWN.east(320);
        var last = first.east(48);
        var lowRoad = road(first, last, 68);
        var low = new StructureConnection(first.atY(68), last.atY(68), ConnectionStatus.COMPLETED);
        var high = new StructureConnection(first.atY(90), last.atY(90), ConnectionStatus.COMPLETED);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoad(level, lowRoad);
            var forward = PublishedPavement.planningView(level, List.of(low, high));
            var reversed = PublishedPavement.planningView(level, List.of(high, low));
            assertEquals(List.of(ConnectionStatus.COMPLETED, ConnectionStatus.PROTECTED_GAP),
                    forward.stream().map(StructureConnection::status).toList());
            assertEquals(List.of(ConnectionStatus.PROTECTED_GAP, ConnectionStatus.COMPLETED),
                    reversed.stream().map(StructureConnection::status).toList());
        });
    }

    @Test
    void lateConstructionGapInvalidatesBothQueuesAcrossReopen(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var first = road(SPAWN, MIDDLE, 68);
            publish(level, List.of(first, road(MIDDLE, VILLAGE, 68)));
            checkCoverage(level, true);
            var report = new ConstructionGapReport(first, List.of(21, 22, 23, 24));
            RoadShardStorage.mergeConstructionGaps(level,
                    Map.of(RoadShardStorage.computeFingerprint(first), report::mergeInto));
            checkCoverage(level, false);
        });
        inTemporaryWorld(root, level -> {
            checkCoverage(level, false);
            var view = PublishedPavement.planningView(level, COMPLETED);
            assertEquals(ConnectionStatus.PROTECTED_GAP, view.getFirst().status());
            assertEquals(COMPLETED.getLast(), view.getLast());
            assertEquals(COMPLETED, StructureFileStorage.getStructureConnections(level));
        });
    }

    @Test
    void missingApproachCannotCloseTheDetourButVillageTrimCan(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var shortRoad = road(SPAWN.east(24), MIDDLE, 68);
            var missing = new RoadData(3, 0, List.of(), List.of(), shortRoad.roadSegmentList(), List.of(),
                    shortRoad.targetY(), pos2dKey(SPAWN), pos2dKey(MIDDLE));
            var trimmed = road(MIDDLE, VILLAGE.west(16), 68);
            var village = new RoadData(3, 0, List.of(), List.of(), trimmed.roadSegmentList(), List.of(),
                    trimmed.targetY(), pos2dKey(MIDDLE), pos2dKey(VILLAGE));
            publish(level, List.of(missing, village));
            var view = PublishedPavement.planningView(level, COMPLETED);
            assertEquals(ConnectionStatus.PROTECTED_GAP, view.getFirst().status());
            assertEquals(ConnectionStatus.COMPLETED, view.getLast().status(), "村界内合法收口仍算道路接通");
            assertTrue(RoadTaskExecutor.reachesOriginalEndpoints(level,
                    new StructureConnection(MIDDLE, VILLAGE.above()), village, List.of()));
            assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level,
                    new StructureConnection(MIDDLE, VILLAGE.above(2)), village, List.of()));
        });
        inTemporaryWorld(root, level -> {
            checkCoverage(level, false);
            RoadShardStorage.addRoad(level, road(SPAWN, MIDDLE, 68));
            checkCoverage(level, true);
        });
    }

    @Test
    void matchingOwnerKeysCannotBridgeTwoFloorsOrMissingRoads(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            publish(level, List.of(road(SPAWN, MIDDLE, 68)));
            checkCoverage(level, false);
            RoadShardStorage.addRoads(level, List.of(road(MIDDLE, VILLAGE, 91)));
            checkCoverage(level, false);
            RoadShardStorage.addRoads(level, List.of(road(MIDDLE, VILLAGE, 68)));
            checkCoverage(level, true);
        });
    }

    @Test
    void repeatedQueriesKeepStackedLayersLocalAcrossChunkBorders(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var start = new BlockPos(-25, 68, -17);
            var overlap = start.east(8);
            var end = overlap.east(33);
            // 上层跨过负坐标区块边界，只有第一列和下层重合。两层高度的低十二位相同。
            var bridge = overlap.above(4096);
            var exit = end.above(4096);
            RoadShardStorage.addRoads(level, List.of(road(start, overlap, start.getY()), road(bridge, exit, exit.getY())));
            var published = new PublishedPavement(level, List.of(
                    new StructureConnection(start, overlap, ConnectionStatus.COMPLETED),
                    new StructureConnection(bridge, exit, ConnectionStatus.COMPLETED)));
            assertFalse(published.connects(start, end.atY(0)));
            assertTrue(published.connects(bridge, exit));
            assertFalse(published.connects(end, start));
            assertTrue(published.connects(overlap, start));
            assertFalse(published.connects(bridge, end));
        });
    }

    @Test
    void missingDonorKeepsBothLegsOfADetourUntilPavingExists(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var first = road(SPAWN, MIDDLE, 68);
            var span = new RoadSpan(SPAWN.east(15), SPAWN.east(29), SpanType.NETWORK_REUSE);
            var borrowed = new RoadData(3, 0, List.of(), List.of(), first.roadSegmentList(), List.of(span),
                    first.targetY(), first.ownerA2dKey(), first.ownerB2dKey());
            publish(level, List.of(borrowed, road(MIDDLE, VILLAGE, 68)));
            checkCoverage(level, false);
            RoadShardStorage.addRoads(level, List.of(first));
            checkCoverage(level, true);
            assertEquals(2, new PublishedPavement(level, COMPLETED).confirmed().size());
        });
    }

    @Test
    void mixedBatchSettlesOnceAndSkipsPlayerTakeover(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            var first = new StructureConnection(SPAWN, MIDDLE);
            var taken = new StructureConnection(VILLAGE, MIDDLE);
            var key = PlannedPathKey.of(first);
            var result = new InitialGenManager.GenResult(key, first, RoadGenerationService.InitialTaskResult.COMPLETED,
                    road(SPAWN, MIDDLE, 68));
            var persisted = new InitialGenManager.PersistedBatch(Set.of(InitialNetworkAttachment.flatKey(first)),
                    Set.of(), Set.of());
            var batch = new InitialRoadGenerationCoordinator.PublishedBatch(List.of(DIRECT, taken),
                    Map.of(key, result), persisted, List.of(), Map.of());
            StructureFileStorage.setStructureConnections(level, List.of(DIRECT, first));
            StructureFileStorage.addPlayerConnections(level, UUID.randomUUID(), List.of(taken), "{}");
            var current = new ArrayList<>(StructureFileStorage.getStructureConnections(level));
            assertEquals(2, InitialPlanLifecycleOps.applyBatch(level, current, batch).size());
            assertTrue(current.contains(new StructureConnection(SPAWN, VILLAGE, ConnectionStatus.FILTERED)));
            assertTrue(current.contains(COMPLETED.getFirst()));
            assertTrue(current.contains(taken));
            assertTrue(InitialPlanLifecycleOps.applyBatch(level, current, batch).isEmpty());
        });
    }

    @Test
    void failedWriteCannotSuppressAnIdenticalRetry(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(DIRECT));
            var file = FileStoragePathResolver.categoryRoot(level, "structures").resolve("state.json");
            var saved = Files.move(file, file.resolveSibling("state.before"));
            Files.createDirectory(file);
            var blocker = Files.writeString(file.resolve("block"), "阻止替换");
            assertThrows(IllegalStateException.class, () -> StructureFileStorage.setStructureConnections(level, COMPLETED));
            Files.delete(blocker);
            Files.delete(file);
            Files.move(saved, file);
            StructureFileStorage.setStructureConnections(level, COMPLETED);
        });
        inTemporaryWorld(root, level -> assertEquals(COMPLETED, StructureFileStorage.getStructureConnections(level)));
    }

    @Test
    void resubmissionReplacesRequestIdentityWithoutRewritingIdenticalState(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(DIRECT));
            long version = StructureFileStorage.snapshotVersion(level);
            var replacement = new StructureConnection(SPAWN, VILLAGE);
            StructureFileStorage.setStructureConnections(level, List.of(replacement));
            assertSame(replacement, StructureFileStorage.getStructureConnections(level).getFirst());
            assertEquals(version, StructureFileStorage.snapshotVersion(level));
            StructureFileStorage.setStructureConnections(level, COMPLETED);
            assertNotEquals(version, StructureFileStorage.snapshotVersion(level));
        });
        inTemporaryWorld(root, level -> assertEquals(COMPLETED, StructureFileStorage.getStructureConnections(level)));
    }

    private static void checkCoverage(ServerLevel level, boolean covered) {
        var existing = StructureFileStorage.getStructureConnections(level);
        var pending = new ArrayList<>(existing);
        pending.add(DIRECT);
        assertEquals(covered, SpawnFirstRoutes.connected(level, existing, List.of()));
        var next = SpawnFirstRoutes.select(level, List.of(DIRECT), existing);
        assertEquals(covered, next.connected(), "下一轮须先按已发布铺面判断首村连通");
        assertEquals(covered ? List.of() : List.of(DIRECT), next.first());
        assertEquals(covered ? List.of(DIRECT) : List.of(), next.remaining());
        assertEquals(covered, RoadGenerationService.reconcileConnections(level, pending).removed().contains(DIRECT));
        assertEquals(!covered, ConnectionTopologyReconciler.reconcile(level, existing, List.of(DIRECT))
                .added().contains(DIRECT));
        var bend = MIDDLE.north(32);
        var detour = List.of(new StructureConnection(SPAWN, bend), new StructureConnection(bend, VILLAGE));
        assertEquals(covered ? detour.subList(0, 1) : detour,
                ConnectionTopologyReconciler.reconcile(level, existing, detour).added());
    }

    private static void publish(ServerLevel level, List<RoadData> roads) {
        StructureFileStorage.addStructures(level, List.of(new StructureInfo(VILLAGE, "minecraft:village_plains")),
                StructureFileStorage.SOURCE_PREDICTED);
        RoadShardStorage.addRoads(level, roads);
        StructureFileStorage.setStructureConnections(level, COMPLETED);
    }

    private static RoadData road(BlockPos start, BlockPos end, int height) {
        var placements = new ArrayList<RoadSegmentPlacement>();
        for (int x = start.getX(); x <= end.getX(); x++) {
            var point = new BlockPos(x, height, start.getZ());
            placements.add(new RoadSegmentPlacement(point, List.of(point.north(), point, point.south())));
        }
        return new RoadData(3, 0, List.of(), List.of(), placements, List.of(),
                Collections.nCopies(placements.size(), height), pos2dKey(start), pos2dKey(end));
    }

    private static RoadData brokenHighRoadWithLowerFingerprint(BlockPos start, BlockPos end, long fingerprintLimit) {
        for (int height = 90; height <= 140; height++) {
            var candidate = roadWithGap(start, end, height, 12, 20);
            if (Long.compareUnsigned(RoadFingerprint.compute(candidate), fingerprintLimit) < 0) return candidate;
        }
        throw new IllegalStateException("测试夹具无法生成排序靠前的断裂高层道路");
    }

    private static RoadData roadWithGap(BlockPos start, BlockPos end, int height, int firstGap, int lastGap) {
        var base = road(start, end, height);
        var segments = new ArrayList<RoadSegmentPlacement>(base.roadSegmentList().size());
        for (int index = 0; index < base.roadSegmentList().size(); index++) {
            var segment = base.roadSegmentList().get(index);
            var positions = index >= firstGap && index < lastGap ? List.<BlockPos>of() : segment.positions();
            segments.add(new RoadSegmentPlacement(segment.middlePos(), positions));
        }
        return new RoadData(base.width(), base.roadType(), base.materials(), base.slabMaterials(), segments,
                base.spans(), Collections.nCopies(segments.size(), height), base.ownerA2dKey(), base.ownerB2dKey());
    }
}
