/* 文件职责：验证出生点首批选路、依赖闭包与发布后连通判定。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static net.shiroha233.roadweaver.core.model.PlannedRoute.Mode.BRIDGE;
import static net.shiroha233.roadweaver.core.model.PlannedRoute.Mode.ROAD;
import static net.shiroha233.roadweaver.planning.PlanningUtils.pos2dKey;
import static org.junit.jupiter.api.Assertions.*;

class SpawnFirstRoutesTest {
    private static final BlockPos SPAWN = new BlockPos(-20, 73, -3);
    private static final BlockPos GATE = SPAWN.east(16);
    private static final BlockPos VILLAGE = SPAWN.east(40);
    private static final Set<Long> VILLAGES = Set.of(pos2dKey(VILLAGE));
    private static final StructureConnection DIRECT = new StructureConnection(SPAWN.atY(0), VILLAGE.atY(0));
    private static final StructureConnection FAR = new StructureConnection(VILLAGE, SPAWN.east(500));

    @Test
    void topologyNeedsNoDraftAndKeepsTaskOrderAcrossReversedLegs() {
        var approach = new StructureConnection(GATE, SPAWN.atY(0));
        var exit = new StructureConnection(VILLAGE, GATE.atY(0));
        var unrelated = new StructureConnection(SPAWN.east(1), VILLAGE);
        var tasks = List.of(FAR, exit, unrelated, approach);
        var split = topology(tasks, List.of(), VILLAGES);
        assertEquals(List.of(exit, approach), split.first());
        assertEquals(List.of(FAR, unrelated), split.remaining());
        assertFalse(split.connected());
        assertThrows(UnsupportedOperationException.class, () -> split.first().clear());
    }

    @Test
    void equalCostsAlwaysPickTheSameVillageRegardlessOfInputOrder() {
        var other = new StructureConnection(SPAWN, SPAWN.west(40));
        var villages = Set.of(pos2dKey(VILLAGE), pos2dKey(other.to()));
        var tasks = List.of(DIRECT, other, FAR);
        assertEquals(List.of(other), topology(tasks, List.of(), villages).first());
        assertEquals(List.of(other), topology(tasks.reversed(), List.of(), villages).first());
    }

    @Test
    void singleVillageChainReadsEachStationOnceWithoutRebuildingSharedSections() {
        var approach = new StructureConnection(SPAWN, GATE);
        var exit = new StructureConnection(GATE, VILLAGE);
        var tasks = List.of(approach, exit);
        var paths = new HashMap<StructureConnection, List<BlockPos>>();
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        for (var edge : tasks) {
            paths.put(edge, new java.util.AbstractList<>() {
                @Override public BlockPos get(int index) {
                    reads.incrementAndGet();
                    return edge.from().east(index);
                }
                @Override public int size() { return edge.to().getX() - edge.from().getX() + 1; }
            });
        }
        var split = SpawnFirstRoutes.choose(SPAWN, VILLAGES, tasks, List.of(), paths, 3, 0);
        assertEquals(tasks, split.first());
        assertEquals(42, reads.get(), "两段各计一次村口站，回边不重复遍历");
        assertEquals(tasks, SpawnFirstRoutes.nextBatch(SPAWN, tasks, 2, paths.keySet(), 3, 0, edge -> {
            throw new AssertionError("整批入选时无须读取借道草稿");
        }));
    }

    @Test
    void noSpawnOrKnownVillageLeavesTheEntireBatchInTheOriginalFlow() {
        var tasks = List.of(FAR, new StructureConnection(SPAWN.east(), VILLAGE));
        assertEquals(tasks, topology(tasks, List.of(), VILLAGES).first());
        assertTrue(topology(List.of(DIRECT, FAR), List.of(), Set.of()).remaining().isEmpty());
        assertFalse(topology(tasks, List.of(), Set.of(pos2dKey(SPAWN))).connected());
    }

    @Test
    void aTopologyPathCannotReleaseSpawnWhenPavementWasNotConfirmed() {
        var branch = new StructureConnection(SPAWN, GATE, ConnectionStatus.COMPLETED);
        var junction = new StructureConnection(GATE.atY(80), VILLAGE, ConnectionStatus.COMPLETED);
        var tasks = List.of(DIRECT, FAR);
        var restored = topology(tasks, List.of(branch, junction), VILLAGES);
        assertFalse(restored.connected());
        assertEquals(List.of(DIRECT), restored.first());
        assertEquals(List.of(FAR), restored.remaining());
        for (var state : ConnectionStatus.values()) {
            if (state == ConnectionStatus.COMPLETED) continue;
            var incomplete = new StructureConnection(GATE, VILLAGE, state);
            var existing = List.of(branch, incomplete);
            assertEquals(List.of(DIRECT), topology(tasks, existing, VILLAGES).first());
        }
    }

    @Test
    void settledRoadsCostNoNewConstructionAndARejectedLegAllowsAnAlternate() {
        var existing = new StructureConnection(SPAWN, GATE, ConnectionStatus.COMPLETED);
        var approach = new StructureConnection(GATE, VILLAGE);
        var tasks = List.of(DIRECT, FAR, approach);
        assertEquals(List.of(approach), topology(tasks, List.of(existing), VILLAGES).first());
        var failed = new StructureConnection(GATE, VILLAGE, ConnectionStatus.FAILED);
        assertEquals(List.of(DIRECT), topology(List.of(DIRECT, FAR), List.of(existing, failed), VILLAGES).first());
    }

    @Test
    void availableDetourWinsOverMissingDraftAndPlayerRoadsStayOutOfSelection() {
        var a = new StructureConnection(SPAWN, SPAWN.north(40));
        var b = new StructureConnection(a.to(), VILLAGE);
        var manual = new StructureConnection(SPAWN, SPAWN.west(1));
        var tasks = List.of(manual, DIRECT, b, a);
        var villages = Set.of(pos2dKey(VILLAGE), pos2dKey(manual.to()));
        var paths = Map.of(a, List.of(SPAWN, a.to()), b, List.of(a.to(), VILLAGE), DIRECT, List.<BlockPos>of());
        var split = SpawnFirstRoutes.choose(SPAWN, villages, tasks, List.of(), paths, 3, 0);
        assertEquals(List.of(b, a), split.first());
        assertEquals(List.of(manual, DIRECT), split.remaining());
    }

    @Test
    void directionalPreselectionKeepsTheWholeAlternativeVillageChain() {
        var firstJunction = SPAWN.north(400);
        var secondJunction = SPAWN.north(1000);
        var northVillage = SPAWN.north(1700);
        var northA = new StructureConnection(SPAWN, firstJunction);
        var northB = new StructureConnection(secondJunction, firstJunction);
        var northC = new StructureConnection(secondJunction, northVillage);
        var unrelated = new StructureConnection(SPAWN.west(5000), SPAWN.west(6000));
        var tasks = List.of(DIRECT, northB, unrelated, northA, northC);
        var villages = Set.of(pos2dKey(VILLAGE), pos2dKey(northVillage));
        for (var order : List.of(tasks, tasks.reversed())) {
            var selected = SpawnFirstRoutes.chooseDirections(SPAWN, villages, order, List.of(), Set.copyOf(tasks), 3, 0);
            assertEquals(order.stream().filter(edge -> edge != unrelated).toList(), selected.first());
            assertEquals(List.of(unrelated), selected.remaining());
            var drafts = new HashMap<StructureConnection, List<BlockPos>>();
            for (var edge : selected.first()) drafts.put(edge, List.of(edge.from().atY(64), edge.to().atY(64)));
            drafts.put(DIRECT, List.of(SPAWN.atY(64), SPAWN.east(20).atY(84), VILLAGE.atY(64)));
            var quality = SpawnFirstRoutes.chooseAfterCoarse(SPAWN, villages, order, List.of(), drafts, 3, 0);
            assertEquals(order.stream().filter(edge -> edge != DIRECT && edge != unrelated).toList(), quality.first(),
                    "粗采后的缓坡质量比较必须拿到通向北村的全部草稿");
        }
    }

    @Test
    void singleExistingExitKeepsItsVillageChainWithoutInventingOtherDirections() {
        var approach = new StructureConnection(SPAWN, GATE);
        var exit = new StructureConnection(GATE, VILLAGE);
        var manual = new StructureConnection(SPAWN, SPAWN.north(40));
        var orphan = new StructureConnection(SPAWN.south(100), SPAWN.south(400));
        var tasks = List.of(manual, approach, orphan, exit);
        var selected = SpawnFirstRoutes.chooseDirections(SPAWN, VILLAGES, tasks, List.of(),
                Set.of(approach, exit, orphan), 3, 0);
        assertEquals(List.of(approach, exit), selected.first());
        assertEquals(List.of(manual, orphan), selected.remaining());
    }

    @Test
    void qualityComparisonReusesEdgeMetricsWhenManyVillagePathsShareTheSameGrid() {
        var tasks = new java.util.ArrayList<StructureConnection>();
        var paths = new HashMap<StructureConnection, List<BlockPos>>();
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        for (int x = 0; x < 5; x++) {
            for (int z = 0; z < 5; z++) {
                var from = SPAWN.offset(x * 64, 0, z * 64);
                var endpoints = new java.util.ArrayList<BlockPos>();
                if (x < 4) endpoints.add(from.east(64));
                if (z < 4) endpoints.add(from.south(64));
                for (var to : endpoints) {
                    var edge = new StructureConnection(from, to);
                    tasks.add(edge);
                    paths.put(edge, new java.util.AbstractList<>() {
                        @Override public int size() { return 65; }
                        @Override public BlockPos get(int index) {
                            reads.incrementAndGet();
                            return from.offset((to.getX() - from.getX()) * index / 64, 0,
                                    (to.getZ() - from.getZ()) * index / 64).atY(64);
                        }
                    });
                }
            }
        }
        var result = SpawnFirstRoutes.chooseAfterCoarse(SPAWN, Set.of(pos2dKey(SPAWN.offset(256, 0, 256))),
                tasks, List.of(), paths, 3, 0);
        assertFalse(result.first().isEmpty());
        assertTrue(reads.get() <= tasks.size() * 65 * 8,
                "每边只统计一次质量，另保留共享路段识别所需的线性访问，不能随候选链数重复扫稿");
    }

    @Test
    void coarseQualityPrefersBuildableGentleDetourBeforeShortSteepRoute() {
        var eastVillage = SPAWN.east(40);
        var northVillage = SPAWN.north(40);
        var steep = new StructureConnection(SPAWN.atY(0), eastVillage.atY(0));
        var gentle = new StructureConnection(SPAWN.atY(0), northVillage.atY(0));
        var tasks = List.of(steep, gentle);
        var paths = Map.of(
                steep, List.<BlockPos>of(SPAWN.atY(64), SPAWN.east(20).atY(84), eastVillage.atY(64)),
                gentle, List.<BlockPos>of(SPAWN.atY(64), SPAWN.west(40).atY(66),
                        SPAWN.west(20).north(20).atY(67), northVillage.atY(68)));
        var split = SpawnFirstRoutes.chooseAfterCoarse(SPAWN, Set.of(pos2dKey(eastVillage), pos2dKey(northVillage)),
                tasks, List.of(), paths, 3, 0);
        assertEquals(List.of(gentle), split.first(), "粗稿质量排序应先看坡度和可施工性，最后才看长度");
        assertEquals(List.of(steep), split.remaining());
    }

    @Test
    void coarseQualityRejectsAZeroHorizontalVerticalJumpBeforeComparingLength() {
        var westVillage = SPAWN.west(12);
        var southVillage = SPAWN.south(80);
        var verticalJump = new StructureConnection(SPAWN.atY(0), westVillage.atY(0));
        var valid = new StructureConnection(SPAWN.atY(0), southVillage.atY(0));
        var tasks = List.of(verticalJump, valid);
        var paths = Map.of(
                verticalJump, List.<BlockPos>of(SPAWN.atY(64), SPAWN.above(12), westVillage.atY(64)),
                valid, List.<BlockPos>of(SPAWN.atY(64), SPAWN.south(40).atY(66), southVillage.atY(64)));
        var split = SpawnFirstRoutes.chooseAfterCoarse(SPAWN, Set.of(pos2dKey(westVillage), pos2dKey(southVillage)),
                tasks, List.of(), paths, 3, 0);
        assertEquals(List.of(valid), split.first(), "不可施工的垂直跳站不能因为距离短而优先");
    }

    @Test
    void coarseQualityTreatsCompletedApproachAsNeutralAndKeepsThePendingVillageLeg() {
        var junction = SPAWN.east(24);
        var village = junction.east(40);
        var completed = new StructureConnection(SPAWN.atY(0), junction.atY(0), ConnectionStatus.COMPLETED);
        var pending = new StructureConnection(junction.atY(0), village.atY(0));
        var paths = Map.of(pending, List.<BlockPos>of(junction.atY(64), junction.east(20).atY(65), village.atY(64)));
        var split = SpawnFirstRoutes.chooseAfterCoarse(SPAWN, Set.of(pos2dKey(village)), List.of(pending),
                List.of(completed), paths, 3, 0);
        assertEquals(List.of(pending), split.first());
    }

    @Test
    void preselectionOnlyExpandsOnceAlongPotentialSharedCrossings() {
        var first = new StructureConnection(SPAWN, SPAWN.east(1800));
        var parallel = new StructureConnection(SPAWN.north(536), first.to().north(536));
        var further = new StructureConnection(SPAWN.north(537), first.to().north(537));
        var crossing = new StructureConnection(SPAWN.east(700).north(1000), SPAWN.east(700).south(1000));
        var sameExit = new StructureConnection(first.to().west(1100).south(120), first.to().atY(0));
        var otherExit = new StructureConnection(first.to(), first.to().east(400));
        var player = new StructureConnection(SPAWN.north(200), first.to().north(200));
        var tasks = List.of(parallel, further, crossing, player, first, otherExit, sameExit);
        var villages = Set.of(pos2dKey(first.to()));
        var paths = new HashMap<StructureConnection, List<BlockPos>>();
        for (var edge : tasks) if (!edge.equals(player)) paths.put(edge, List.of());
        var split = SpawnFirstRoutes.choose(SPAWN, villages, tasks, List.of(), paths, 3, 24);
        assertEquals(List.of(parallel, crossing, first, sameExit), split.first());
        assertEquals(List.of(further, player, otherExit), split.remaining());
        assertEquals(split, SpawnFirstRoutes.chooseDirections(SPAWN, villages, tasks, List.of(), paths.keySet(), 3, 24),
                "四方向完整链确定后只扩一圈共桥候选，不能把上一圈继续当主路扩散");
        assertEquals(List.of(first), SpawnFirstRoutes.choose(SPAWN, villages, tasks, List.of(), paths, 3, 0).first());
        paths.replaceAll((edge, path) -> List.of(edge.from(), edge.to()));
        assertEquals(List.of(first), SpawnFirstRoutes.choose(SPAWN, villages, tasks, List.of(), paths, 3, 0).first());
    }

    @Test
    void sharedDeckIncludesItsReversedTrunkButSkipsAnotherLevelAndIsolatedCrossings() {
        var shared = new StructureConnection(GATE.north(20), GATE.south(35));
        var donor = new StructureConnection(GATE.north(12), GATE.east(27));
        var upper = new StructureConnection(GATE.north(3), GATE.south(11));
        var crossing = new StructureConnection(GATE.west(11), GATE.south(9));
        var deck = GATE.north(2);
        var paths = new HashMap<StructureConnection, List<BlockPos>>();
        paths.put(DIRECT, new PlannedRoute(List.of(SPAWN, GATE, VILLAGE), List.of(ROAD, BRIDGE, ROAD)));
        paths.put(shared, new PlannedRoute(List.of(shared.from(), deck, GATE.south(), GATE.south(2),
                GATE.south(3), GATE.south(4), shared.to()), List.of(ROAD, BRIDGE, ROAD, ROAD, ROAD, ROAD, ROAD)));
        paths.put(upper, new PlannedRoute(List.of(upper.from(), GATE.above(7), upper.to()), List.of(ROAD, BRIDGE, ROAD)));
        paths.put(donor, List.of(donor.from(), GATE.south(4), GATE.south(3), GATE.south(2), GATE.south(), donor.to()));
        paths.put(crossing, List.of(crossing.from(), GATE, crossing.to()));
        var tasks = List.of(donor, upper, DIRECT, crossing, shared);
        var split = SpawnFirstRoutes.choose(SPAWN, VILLAGES, tasks, List.of(), paths, 3, 0);
        assertEquals(List.of(donor, DIRECT, shared), split.first());
        assertEquals(List.of(upper, crossing), split.remaining());
        assertEquals(List.of(DIRECT), SpawnFirstRoutes.choose(SPAWN, VILLAGES, tasks, List.of(), paths, 1, 0).first());
        assertEquals(List.of(DIRECT), SpawnFirstRoutes.choose(SPAWN, VILLAGES, tasks, List.of(), paths, 0, 0).first());
    }

    @Test
    void backgroundBatchAddsOneCorridorRingThenFollowsExistingSharedDrafts() {
        var parallel = new StructureConnection(SPAWN.north(500), VILLAGE.north(500));
        var secondRing = new StructureConnection(SPAWN.north(900), VILLAGE.north(900));
        var donor = new StructureConnection(SPAWN.north(1200), VILLAGE.north(1200));
        var tasks = List.of(secondRing, donor, DIRECT, parallel);
        var paths = new HashMap<StructureConnection, List<BlockPos>>();
        for (var edge : tasks) paths.put(edge, List.of());
        assertEquals(List.of(DIRECT), SpawnFirstRoutes.nextBatch(SPAWN, tasks, 1, paths.keySet(), 5, 0, paths::get));
        var reads = new java.util.HashSet<StructureConnection>();
        var batch = SpawnFirstRoutes.nextBatch(SPAWN, tasks, 1, paths.keySet(), 5, 24, edge -> {
            assertTrue(reads.add(edge));
            return paths.get(edge);
        });
        assertEquals(List.of(DIRECT, parallel), batch);
        assertEquals(Set.of(DIRECT, parallel), reads);
        var start = SPAWN.north(850);
        paths.put(parallel, List.of(parallel.from(), start, start.east(), start.east(2), start.east(3), parallel.to()));
        paths.put(donor, List.of(donor.from(), start, start.east(), start.east(2), start.east(3), donor.to()));
        assertEquals(List.of(donor, DIRECT, parallel),
                SpawnFirstRoutes.nextBatch(SPAWN, tasks, 1, paths.keySet(), 5, 24, paths::get));
    }

    @Test
    void backgroundBatchUsesEitherEndpointKeepsEqualDistanceOrderAndSeparatesManualWork() {
        var nearEnd = new StructureConnection(SPAWN.north(1200), SPAWN.north());
        var nearStart = new StructureConnection(SPAWN.east(), SPAWN.south(600));
        var tasks = List.of(FAR, nearEnd, nearStart);
        var paths = Map.of(nearStart, List.<BlockPos>of(), FAR, List.<BlockPos>of());
        assertEquals(List.of(nearEnd), SpawnFirstRoutes.nextBatch(SPAWN, tasks, 1, paths.keySet(), 5, 24, paths::get));
        assertEquals(List.of(nearStart),
                SpawnFirstRoutes.nextBatch(SPAWN, tasks.reversed(), 1, paths.keySet(), 5, 0, paths::get));
        assertEquals(List.of(nearEnd, nearStart),
                SpawnFirstRoutes.nextBatch(SPAWN, tasks, 2, paths.keySet(), 5, 0, paths::get));
        assertTrue(SpawnFirstRoutes.nextBatch(SPAWN, tasks, 0, paths.keySet(), 5, 0, paths::get).isEmpty());
    }

    private static SpawnFirstRoutes topology(List<StructureConnection> tasks, List<StructureConnection> existing,
                                             Set<Long> villages) {
        var paths = new HashMap<StructureConnection, List<BlockPos>>();
        for (var edge : tasks) paths.put(edge, List.of());
        return SpawnFirstRoutes.choose(SPAWN, villages, tasks, existing, paths, 3, 0);
    }
}
