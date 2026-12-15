/* 文件职责：用主世界真实分片和连接表重放出生点借道、原路回退与玩家编辑。 */
package net.shiroha233.roadweaver.generation;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.junction.NetworkJunctionDependencies;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static net.shiroha233.roadweaver.generation.RoadCommitReplayTest.inTemporaryWorld;
import static org.junit.jupiter.api.Assertions.*;

class SpawnRoadReplayTest {
    private static final BlockPos SPAWN = new BlockPos(-32, 68, -208);
    private static final BlockPos JOIN = SPAWN.north(36);
    private static final BlockPos VILLAGE = JOIN.east(80);
    private static final BlockPos WEST = JOIN.west(64);
    private static final BlockPos NORTH = JOIN.north(40);
    private static final StructureConnection ORIGINAL = new StructureConnection(VILLAGE, SPAWN);

    @ParameterizedTest
    @ValueSource(strings = {"noShard", "published", "deleted", "player", "mismatch"})
    void interruptedPublicationRecoversOnlyMatchingUnclaimedRoad(String interruption, @TempDir Path root) throws Exception {
        var remote = new StructureConnection(WEST, JOIN);
        var direct = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        var key = PlannedPathKey.of(ORIGINAL);
        var result = new InitialGenManager.GenResult(key, ORIGINAL, RoadGenerationService.InitialTaskResult.COMPLETED, direct);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(ORIGINAL, remote));
            new InitialRoadReceipt(List.of(ORIGINAL), List.of(), Map.of(key, result)).stage(level, List.of(direct));
            if (interruption.equals("mismatch")) RoadShardStorage.addRoad(level, route(List.of(SPAWN, JOIN, VILLAGE), SPAWN, VILLAGE));
            else if (!interruption.equals("noShard")) RoadShardStorage.addRoad(level, direct);
            if (interruption.equals("deleted")) StructureFileStorage.suppressConnection(level, SPAWN, VILLAGE);
            if (interruption.equals("player")) {
                StructureFileStorage.setStructureConnections(level, List.of(remote));
                StructureFileStorage.addPlayerConnections(level, UUID.randomUUID(), List.of(ORIGINAL), "{}");
            }
        });
        inTemporaryWorld(root, level -> {
            InitialRoadReceipt.recover(level);
            InitialRoadReceipt.recover(level);
            var connections = StructureFileStorage.getStructureConnections(level);
            assertTrue(connections.contains(remote));
            if (interruption.equals("deleted")) assertEquals(List.of(remote), connections);
            else {
                var status = interruption.equals("published") ? ConnectionStatus.COMPLETED : ConnectionStatus.PLANNED;
                assertTrue(connections.contains(new StructureConnection(VILLAGE, SPAWN, status)));
            }
            assertEquals(interruption.equals("noShard") ? 0 : 1, RoadShardStorage.loadAll(level).size());
        });
    }

    @Test void interruptedBranchRestoresItsActualEndpointsAndSupplement(@TempDir Path root) throws Exception {
        var main = new StructureConnection(WEST, VILLAGE);
        var branch = new StructureConnection(SPAWN, JOIN);
        var roads = List.of(road(WEST, VILLAGE), road(SPAWN, JOIN));
        var key = PlannedPathKey.of(ORIGINAL);
        var result = new InitialGenManager.GenResult(key, branch, RoadGenerationService.InitialTaskResult.COMPLETED, roads.getLast());
        inTemporaryWorld(root, level -> {
            StructureFileStorage.setStructureConnections(level, List.of(ORIGINAL));
            new InitialRoadReceipt(List.of(ORIGINAL), List.of(main), Map.of(key, result)).stage(level, roads);
            RoadShardStorage.addRoads(level, roads);
        });
        inTemporaryWorld(root, level -> {
            InitialRoadReceipt.recover(level);
            assertEquals(List.of(new StructureConnection(SPAWN, JOIN, ConnectionStatus.COMPLETED),
                    new StructureConnection(WEST, VILLAGE, ConnectionStatus.COMPLETED)),
                    StructureFileStorage.getStructureConnections(level));
        });
    }

    @Test void continuationDoesNotStealManualOrNewEdges() {
        var auto = new StructureConnection(JOIN, WEST);
        var manual = new StructureConnection(JOIN, NORTH);
        var completed = new StructureConnection(VILLAGE, SPAWN, ConnectionStatus.COMPLETED);
        var other = new StructureConnection(SPAWN, WEST);
        var owned = Set.of(PlannedPathKey.of(ORIGINAL), PlannedPathKey.of(auto), PlannedPathKey.of(manual));
        assertEquals(List.of(auto), InitialRoadContinuation.remaining(owned,
                List.of(manual, completed, auto, other), edge -> !edge.equals(manual)));
        assertTrue(InitialRoadContinuation.remaining(owned, List.of(other, completed), edge -> true).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"接通", "主路断开", "高架跨越", "保护缺口", "未提交", "已删除"})
    void reloadRechecksTheActualPavementFromSpawnToTheVillageBoundary(String variant, @TempDir Path root)
            throws Exception {
        var branch = road(SPAWN, JOIN);
        var donor = road(WEST, VILLAGE.west(16), WEST, VILLAGE);
        var spans = switch (variant) {
            case "主路断开" -> List.of(new RoadSpan(JOIN.east(10), JOIN.east(25), SpanType.NETWORK_REUSE));
            case "保护缺口" -> List.of(new RoadSpan(JOIN.west(18), JOIN.west(12), SpanType.PROTECTED_GAP));
            default -> List.<RoadSpan>of();
        };
        var heights = variant.equals("高架跨越") ? Collections.nCopies(donor.roadSegmentList().size(), 99) : donor.targetY();
        var actual = new RoadData(3, 0, List.of(), List.of(), donor.roadSegmentList(), spans,
                heights, donor.ownerA2dKey(), donor.ownerB2dKey());
        var pending = new StructureConnection(NORTH, WEST);
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addStructures(level, List.of(new StructureInfo(VILLAGE, "minecraft:village_plains")),
                    StructureFileStorage.SOURCE_PREDICTED);
            RoadShardStorage.addRoads(level, List.of(branch, actual));
            StructureFileStorage.setStructureConnections(level, List.of(pending,
                    new StructureConnection(SPAWN.atY(0), JOIN.atY(0), ConnectionStatus.COMPLETED),
                    new StructureConnection(WEST, VILLAGE, variant.equals("未提交") ? ConnectionStatus.FAILED : ConnectionStatus.COMPLETED)));
            if (variant.equals("已删除")) StructureFileStorage.suppressConnection(level, WEST, VILLAGE);
        });
        inTemporaryWorld(root, level -> {
            var saved = StructureFileStorage.getStructureConnections(level);
            boolean connected = variant.equals("接通");
            assertEquals(connected, SpawnFirstRoutes.connected(level, saved, List.of()));
            var selected = SpawnFirstRoutes.select(level, List.of(pending), saved);
            assertEquals(connected, selected.connected());
            assertEquals(connected ? List.of(pending) : List.of(), selected.remaining());
            assertEquals(connected, SpawnFirstRoutes.preselect(level, List.of(pending), saved).connected());
        });
    }

    @Test void reloadAlsoRecognizesTheVillageBranchWhenSpawnOwnsTheDonor(@TempDir Path root) throws Exception {
        inTemporaryWorld(root, level -> {
            StructureFileStorage.addStructures(level, List.of(new StructureInfo(VILLAGE, "minecraft:village_plains")),
                    StructureFileStorage.SOURCE_PREDICTED);
            RoadShardStorage.addRoads(level, List.of(road(NORTH, SPAWN), road(VILLAGE, JOIN)));
            StructureFileStorage.setStructureConnections(level, List.of(
                    new StructureConnection(NORTH, SPAWN, ConnectionStatus.COMPLETED),
                    new StructureConnection(VILLAGE, JOIN, ConnectionStatus.COMPLETED)));
        });
        inTemporaryWorld(root, level -> assertTrue(SpawnFirstRoutes.connected(level,
                StructureFileStorage.getStructureConnections(level), List.of())));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void threeApproachesStillReachSpawnWhenAnOtherwiseValidDonorLosesItsFarEnd(
            boolean clipped, @TempDir Path root) throws Exception {
        var donor = road(WEST, VILLAGE);
        var actual = clipped ? road(WEST, VILLAGE.west(16), WEST, VILLAGE) : donor;
        var direct = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        var option = option(donor);
        var branch = road(SPAWN, JOIN);
        var northern = route(List.of(NORTH, NORTH.east(80), VILLAGE), NORTH, VILLAGE);
        var result = new InitialGenManager.GenResult(PlannedPathKey.of(ORIGINAL), option.branch(),
                RoadGenerationService.InitialTaskResult.COMPLETED, branch);
        inTemporaryWorld(root, level -> {
            assertEquals(SPAWN, level.getSharedSpawnPos());
            var batch = new InitialRoadBatchPublisher(level, Set.of(), List.of(option));
            var input = new ArrayList<>(List.of(actual, direct, branch, northern));
            var published = batch.commitAlternatives(input);
            assertEquals(3, published.roads().size());
            assertTrue(published.roads().contains(clipped ? direct : branch));
            var connection = InitialPlanLifecycleOps.settledConnection(ORIGINAL, result, option, published);
            assertEquals(ConnectionStatus.COMPLETED, connection.status());
            assertTrue(PlanningUtils.sameEdge(clipped ? ORIGINAL : option.branch(), connection));
            StructureFileStorage.setStructureConnections(level, List.of(connection,
                    new StructureConnection(WEST, VILLAGE, ConnectionStatus.COMPLETED),
                    new StructureConnection(NORTH, VILLAGE, ConnectionStatus.COMPLETED)));
        });
        inTemporaryWorld(root, level -> {
            var roads = RoadShardStorage.loadAll(level);
            assertEquals(3, roads.size());
            assertTrue(roads.contains(clipped ? direct : branch));
            assertFalse(roads.contains(clipped ? branch : direct));
            var reloaded = StructureFileStorage.getStructureConnections(level);
            assertEquals(3, reloaded.size());
            assertTrue(reloaded.stream().anyMatch(edge -> edge.status() == ConnectionStatus.COMPLETED
                    && PlanningUtils.sameEdge(edge, clipped ? ORIGINAL : option.branch())));
            var reached = walkFromSpawn(roads);
            assertTrue(reached.contains(VILLAGE));
            assertTrue(reached.contains(NORTH));
            if (!clipped) assertTrue(reached.contains(WEST));
        });
    }

    @Test void nearSeamAloneCannotReplaceAStoredSpawnRoad(@TempDir Path root) throws Exception {
        var donor = road(WEST, VILLAGE.west(16), WEST, VILLAGE);
        var original = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        var clipped = road(SPAWN, JOIN, SPAWN, VILLAGE);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(donor, original));
            assertFalse(RoadShardStorage.commitJunction(level, donor, original, donor, clipped));
        });
        inTemporaryWorld(root, level -> {
            var roads = RoadShardStorage.loadAll(level);
            assertTrue(roads.contains(original));
            assertFalse(roads.contains(clipped));
            assertTrue(walkFromSpawn(roads).contains(VILLAGE));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingSpawnApproachKeepsTheProtectedOriginalOrReportsFailure(boolean keepOriginal, @TempDir Path root)
            throws Exception {
        var donor = road(WEST, VILLAGE);
        var option = option(donor);
        var branch = road(SPAWN.north(12), JOIN, SPAWN, JOIN);
        var direct = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        var gap = new RoadSpan(SPAWN.east(18), SPAWN.east(36), SpanType.PROTECTED_GAP);
        var interrupted = new RoadData(3, 0, List.of(), List.of(), direct.roadSegmentList(), List.of(gap),
                direct.targetY(), direct.ownerA2dKey(), direct.ownerB2dKey());
        var result = new InitialGenManager.GenResult(PlannedPathKey.of(ORIGINAL), option.branch(),
                RoadGenerationService.InitialTaskResult.COMPLETED, branch);
        inTemporaryWorld(root, level -> {
            var batch = new InitialRoadBatchPublisher(level, Set.of(), List.of(option));
            var input = new ArrayList<>(List.of(donor, branch));
            if (keepOriginal) input.add(interrupted);
            var published = batch.commitAlternatives(input);
            assertFalse(published.roads().contains(branch));
            assertTrue(InitialNetworkAttachment.publishedJunctions(List.of(option), published).isEmpty());
            var connection = InitialPlanLifecycleOps.settledConnection(ORIGINAL, result, option, published);
            assertEquals(ORIGINAL.from(), connection.from());
            assertEquals(ORIGINAL.to(), connection.to());
            assertEquals(keepOriginal ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.FAILED, connection.status());
            StructureFileStorage.setStructureConnections(level, List.of(connection));
        });
        inTemporaryWorld(root, level -> {
            assertEquals(keepOriginal ? List.of(donor, interrupted) : List.of(donor), RoadShardStorage.loadAll(level));
            var saved = StructureFileStorage.getStructureConnections(level).getFirst();
            assertEquals(keepOriginal ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.FAILED, saved.status());
            assertEquals(PlannedPathKey.of(ORIGINAL), PlannedPathKey.of(saved));
        });
    }

    @Test void deletedSavedDonorCannotSupportAShortcutAtPublication(@TempDir Path root) throws Exception {
        var donor = road(WEST, VILLAGE);
        var option = option(donor);
        var saved = new InitialNetworkAttachment.Candidate(ORIGINAL, option.branch(), option.donor(),
                RoadShardStorage.computeFingerprint(donor), JOIN, 0, 80, donor);
        var direct = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoad(level, donor);
            StructureFileStorage.suppressConnection(level, WEST, VILLAGE);
            var batch = new InitialRoadBatchPublisher(level, Set.of(), List.of(saved));
            var published = batch.commitAlternatives(new ArrayList<>(List.of(direct, road(SPAWN, JOIN))));
            assertEquals(List.of(direct), published.roads());
        });
        inTemporaryWorld(root, level -> assertTrue(RoadShardStorage.loadAll(level).contains(direct)));
    }

    @Test void aStoredSecondaryCannotLeaveAnotherBorrowerWithoutPavement(@TempDir Path root) throws Exception {
        var donor = road(WEST, VILLAGE);
        var original = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        var shorter = road(SPAWN, JOIN, SPAWN, VILLAGE);
        var shared = road(SPAWN, SPAWN.east(64));
        var base = road(SPAWN.east(20), SPAWN.east(56));
        var reuse = new RoadSpan(SPAWN.east(26), SPAWN.east(48), SpanType.NETWORK_REUSE);
        var dependent = new RoadData(3, 0, List.of(), List.of(), base.roadSegmentList(), List.of(reuse),
                base.targetY(), base.ownerA2dKey(), base.ownerB2dKey());
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoads(level, List.of(donor, original, dependent));
            assertFalse(RoadShardStorage.commitJunction(level, donor, original, donor, shorter));
        });
        inTemporaryWorld(root, level -> {
            var roads = RoadShardStorage.loadAll(level);
            assertTrue(roads.contains(original));
            assertTrue(walkFromSpawn(roads).contains(SPAWN.east(36)));
            // 另一条同高道路接替原路的铺面后，允许相同的改线。
            RoadShardStorage.addRoad(level, shared);
            assertTrue(RoadShardStorage.commitJunction(level, donor, original, donor, shorter));
        });
        inTemporaryWorld(root, level -> {
            var roads = RoadShardStorage.loadAll(level);
            assertTrue(roads.contains(shorter));
            assertTrue(roads.contains(shared));
            assertTrue(roads.contains(dependent));
            assertTrue(walkFromSpawn(roads).contains(VILLAGE));
        });
    }

    @Test void automaticAttachmentNeedsTheOtherEndpointAndAllowsALongDetour(@TempDir Path root) throws Exception {
        var candidate = road(SPAWN, JOIN);
        var detour = route(List.of(JOIN, JOIN.north(112), VILLAGE.north(112), VILLAGE), JOIN, VILLAGE);
        inTemporaryWorld(root, level -> {
            assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, candidate));
            var high = new RoadData(3, 0, List.of(), List.of(), detour.roadSegmentList(), List.of(),
                    Collections.nCopies(detour.roadSegmentList().size(), 124), detour.ownerA2dKey(), detour.ownerB2dKey());
            RoadShardStorage.addRoad(level, high);
            assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, candidate));
            var elevated = new RoadData(3, 0, List.of(), List.of(), candidate.roadSegmentList(), List.of(),
                    Collections.nCopies(candidate.roadSegmentList().size(), 124), candidate.ownerA2dKey(), candidate.ownerB2dKey());
            assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level,
                    new StructureConnection(SPAWN.atY(0), VILLAGE.atY(0)), elevated));
            for (var type : List.of(SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE)) {
                var gap = new RoadSpan(JOIN.north(16), JOIN.north(24), type);
                var interrupted = new RoadData(3, 0, List.of(), List.of(), detour.roadSegmentList(), List.of(gap),
                        detour.targetY(), detour.ownerA2dKey(), detour.ownerB2dKey());
                RoadShardStorage.addRoad(level, interrupted);
                assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, candidate));
            }
            RoadShardStorage.addRoad(level, detour);
            assertTrue(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, candidate));
        });
    }

    @Test void villageEntranceRequiresRegisteredVillageAndAnActualRouteToItsBoundary(@TempDir Path root)
            throws Exception {
        var access = road(SPAWN, JOIN);
        var approach = road(WEST, VILLAGE.west(16), WEST, VILLAGE);
        inTemporaryWorld(root, level -> {
            RoadShardStorage.addRoad(level, approach);
            assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, access));
            StructureFileStorage.addStructures(level, List.of(new StructureInfo(VILLAGE, "minecraft:village_plains")),
                    StructureFileStorage.SOURCE_PREDICTED);
            assertTrue(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, access));
            assertFalse(RoadTaskExecutor.reachesOriginalEndpoints(level, ORIGINAL, road(SPAWN, JOIN.south(6))));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reloadHonorsSuppressionAndPlayerOwnershipBeforeRegistryRecovery(boolean player, @TempDir Path root)
            throws Exception {
        var donor = road(WEST, VILLAGE);
        var option = option(donor);
        var direct = route(List.of(SPAWN, SPAWN.east(80), VILLAGE), SPAWN, VILLAGE);
        inTemporaryWorld(root, level -> {
            if (player) StructureFileStorage.addPlayerConnections(level, UUID.randomUUID(), List.of(ORIGINAL), "{}");
            else StructureFileStorage.suppressConnection(level, SPAWN, VILLAGE);
        });
        inTemporaryWorld(root, level -> {
            assertFalse(InitialNetworkAttachment.allowsAutomaticReplacement(level, ORIGINAL));
            var batch = new InitialRoadBatchPublisher(level, Set.of(), List.of(option));
            var input = new ArrayList<>(List.of(donor, direct, road(SPAWN, JOIN)));
            batch.commitAlternatives(input);
        });
        inTemporaryWorld(root, level -> {
            assertEquals(player ? List.of(donor, direct) : List.of(donor), RoadShardStorage.loadAll(level));
            assertEquals(player ? List.of(ORIGINAL) : List.of(), StructureFileStorage.getStructureConnections(level));
        });
    }

    private static InitialNetworkAttachment.Candidate option(RoadData donor) {
        var branch = new StructureConnection(SPAWN.atY(0), JOIN.atY(0));
        return new InitialNetworkAttachment.Candidate(ORIGINAL, branch, InitialPlanLifecycleOps.ownerKey(donor),
                0, JOIN, 0, 80, donor);
    }

    private static RoadData road(BlockPos from, BlockPos to) {
        return road(from, to, from, to);
    }

    private static RoadData road(BlockPos from, BlockPos to, BlockPos ownerA, BlockPos ownerB) {
        return route(List.of(from, to), ownerA, ownerB);
    }

    private static RoadData route(List<BlockPos> turns, BlockPos ownerA, BlockPos ownerB) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 1; i < turns.size(); i++) {
            var start = turns.get(i - 1);
            var end = turns.get(i);
            int dx = Integer.compare(end.getX(), start.getX());
            int dz = Integer.compare(end.getZ(), start.getZ());
            for (var point = start; ; point = point.offset(dx, 0, dz)) {
                if (i == 1 || !point.equals(start)) {
                    stations.add(new RoadSegmentPlacement(point, List.of(point.offset(-dz, 0, dx), point,
                            point.offset(dz, 0, -dx))));
                }
                if (point.equals(end)) break;
            }
        }
        return new RoadData(3, 0, List.of(), List.of(), stations, List.of(), Collections.nCopies(stations.size(), 68),
                PlanningUtils.pos2dKey(ownerA), PlanningUtils.pos2dKey(ownerB));
    }

    /** 独立于生产并查集，从重读的三格宽平地铺面作四邻域逐格搜索，拒绝借道站自证接通。 */
    private static Set<BlockPos> walkFromSpawn(List<RoadData> roads) {
        var surface = new HashSet<BlockPos>();
        for (var road : roads) {
            var mask = ConstructionSpanMasks.of(road, 0);
            for (int i = 0; i < mask.size(); i++) {
                if (mask.protectedGapAt(i) || mask.networkReuseAt(i)) continue;
                for (var cell : road.roadSegmentList().get(i).positions()) surface.add(cell.atY(road.targetY().get(i)));
            }
        }
        assertTrue(surface.contains(SPAWN));
        var reached = new HashSet<BlockPos>();
        var pending = new ArrayDeque<BlockPos>();
        pending.add(SPAWN);
        while (!pending.isEmpty()) {
            var here = pending.removeFirst();
            if (!reached.add(here)) continue;
            for (var next : List.of(here.north(), here.south(), here.east(), here.west())) {
                if (surface.contains(next)) pending.add(next);
            }
        }
        return reached;
    }
}
