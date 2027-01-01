/* 文件职责：验证嵌套恢复、临时扩宽及线程隔离，防止一个搜索污染后续道路。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.runtime.RoadLifecycle;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager.TaskRole;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlanningSnapshotActivationTest {
    @Test
    void sanctuaryPagesDoNotAliasNegativeColumnsOrHideFailedSamples() {
        var calls = new HashMap<String, Integer>();
        var sanctuary = new SanctuaryPlanningMask((x, z) -> {
            int attempt = calls.merge(x + "," + z, 1, Integer::sum);
            if (x == -1 && z == -1 && attempt == 1) throw new IllegalStateException("首次取样失败");
            return x == -1 && z == -1;
        });
        var negative = new net.minecraft.core.BlockPos(-1, 64, -1);
        try (var scope = PlanningSnapshotActivation.activate(PlanningSnapshot.EMPTY, 0, sanctuary)) {
            assertTrue(sanctuary.mayIntersectEdge(negative.west(20), negative.east(20), 0),
                    "旧版群系没有圆形边界，不能跳过边内取样");
            assertThrows(IllegalStateException.class, () -> SanctuaryPlanningMask.blocks(negative, 0));
            assertTrue(SanctuaryPlanningMask.blocks(negative, 0));
            assertFalse(SanctuaryPlanningMask.blocks(negative.offset(128, 0, 128), 0));
            assertFalse(SanctuaryPlanningMask.blocks(negative.offset(128, 0, 0), 0));
            assertFalse(SanctuaryPlanningMask.blocks(negative.offset(0, 0, 128), 0));
            for (var mode : StructureAvoidanceService.BuildingObstacleMode.values()) {
                try (var active = ObstacleJudge.withBuildingObstacleMode(mode)) {
                    assertTrue(ObstacleJudge.blocksPlanningObstacle(negative.offset(1, -35, 1), 1));
                }
            }
            assertEquals(2, calls.get("-1,-1"));
            assertEquals(4, calls.size());
        }
    }

    @Test
    void sanctuaryUsesTheActualBiomeColumnsAndCannotBeDisabledByTheBuildingPenaltyMode() throws Exception {
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var sanctuary = new SanctuaryPlanningMask((x, z) -> {
            reads.incrementAndGet();
            return x == 0;
        });
        var point = new net.minecraft.core.BlockPos(5, 80, 0);
        var empty = PlanningSnapshot.EMPTY;
        var mode = StructureAvoidanceService.BuildingObstacleMode.PENALTY;
        try (var scope = PlanningSnapshotActivation.activate(empty, 0, sanctuary);
             var ignored = ObstacleJudge.withBuildingObstacleMode(mode)) {
            assertFalse(ObstacleJudge.blocksPlanningObstacle(point, 1));
            assertTrue(ObstacleJudge.blocksPlanningObstacle(point, 2), "路肩触及相邻群系列时才阻挡");
            assertTrue(StructureAvoidanceService.shouldAvoidPlanning(point.west(2), 0));
            assertFalse(StructureAvoidanceService.shouldAvoidPlanning(point, 0),
                    "同一16格区块内的普通群系列仍可规划");
            int before = reads.get();
            assertTrue(ObstacleJudge.blocksPlanningObstacle(point.atY(-40), 2));
            assertEquals(before, reads.get(), "圣域整列保护应复用已查群系列");
            try (var nested = PlanningSnapshotActivation.activate(empty, 0, null)) {
                assertFalse(ObstacleJudge.blocksPlanningObstacle(point, 2));
                assertTrue(nested.testInParent(() -> ObstacleJudge.blocksPlanningObstacle(point, 2)));
            }
            try (var executor = Executors.newSingleThreadExecutor()) {
                assertNull(executor.submit(SanctuaryPlanningMask.ACTIVE::get).get(3, TimeUnit.SECONDS));
            }
        }
        assertNull(SanctuaryPlanningMask.ACTIVE.get());
    }

    @Test
    void aLargeRequestedDetourKeepsItsFarBoundaryInsteadOfTheOldAreaCap() {
        var center = new net.minecraft.core.BlockPos(-13, 80, 27);
        assertEquals(800, SnapshotOrchestrator.clampCircleProbeRadius(800));
        var probes = SnapshotOrchestrator.circleProbes(center, 800);
        assertTrue(probes.size() > 256);
        for (int[] direction : List.of(new int[]{1, 0}, new int[]{-1, 0}, new int[]{0, 1}, new int[]{0, -1})) {
            assertTrue(probes.stream().anyMatch(point ->
                    (point.getX() - center.getX()) * direction[0]
                            + (point.getZ() - center.getZ()) * direction[1] >= 784),
                    "远端绕行方向必须取得对应建筑证据");
        }
        assertTrue(probes.stream().allMatch(point ->
                center.distSqr(point) <= 800L * 800 + 256), "圆窗外的区块不参与扩扫");
    }

    @Test
    void startupSchedulingRoleDoesNotDependOnReportingMainProgress() throws Exception {
        var field = net.shiroha233.roadweaver.generation.InitialGenManager.class.getDeclaredField("active");
        field.setAccessible(true);
        boolean previous = field.getBoolean(null);
        var structure = net.shiroha233.roadweaver.runtime.ThreadPoolManager.TaskRole.STRUCTURE;
        var initial = net.shiroha233.roadweaver.runtime.ThreadPoolManager.TaskRole.INITIAL;
        try {
            field.setBoolean(null, true);
            assertEquals(TaskRole.SNAPSHOT, PreparedStartResolver.resolutionRole(TaskRole.SNAPSHOT));
            assertEquals(initial, PreparedStartResolver.resolutionRole(null));
            assertEquals(initial, PreparedStartResolver.resolutionRole(structure),
                    "开局补扫和不回写主进度的走廊仍使用开局解析窗口");
            field.setBoolean(null, false);
            assertEquals(structure, PreparedStartResolver.resolutionRole(null));
            assertEquals(structure, PreparedStartResolver.resolutionRole(structure));
            assertEquals(initial, PreparedStartResolver.resolutionRole(initial),
                    "显式调度角色仍由调用批次保留，实际许可另按当前会话核对");
        } finally {
            field.setBoolean(null, previous);
        }
    }

    @Test
    void allRouteWorkersCanWaitForCorridorAndEndpointRefreshTogether() throws Exception {
        var active = InitialGenManager.class.getDeclaredField("active");
        var workers = InitialGenManager.class.getDeclaredField("roadGenerationWorkersActive");
        active.setAccessible(true);
        workers.setAccessible(true);
        boolean previousActive = active.getBoolean(null);
        boolean previousWorkers = workers.getBoolean(null);
        boolean stopping = RoadLifecycle.isStopping();
        var queue = new CorridorSnapshotQueue();
        try {
            RoadLifecycle.beginStarting();
            active.setBoolean(null, true);
            workers.setBoolean(null, true);
            for (int capacity : List.of(1, 12, 24)) {
                ThreadPoolManager.resizeInitialPool(capacity);
                var started = new CountDownLatch(capacity);
                var parents = new ArrayList<Future<?>>();
                for (int i = 0; i < capacity; i++) {
                    parents.add(ThreadPoolManager.submit(TaskRole.INITIAL, () -> {
                        started.countDown();
                        assertTrue(started.await(5, TimeUnit.SECONDS));
                        var role = PreparedStartResolver.resolutionRole(TaskRole.SNAPSHOT);
                        var corridor = queue.submit(() -> ThreadPoolManager.runAsync(role,
                                () -> assertEquals(TaskRole.SNAPSHOT, ThreadPoolManager.currentTaskRole())));
                        corridor.get(5, TimeUnit.SECONDS);
                        var endpoint = ThreadPoolManager.supplyAsync(PreparedStartResolver.resolutionRole(null),
                                ThreadPoolManager::currentTaskRole);
                        assertEquals(TaskRole.SNAPSHOT, endpoint.get(5, TimeUnit.SECONDS));
                        return null;
                    }));
                }
                for (var parent : parents) parent.get(10, TimeUnit.SECONDS);
            }
        } finally {
            queue.cancelAll();
            ThreadPoolManager.onServerStopping();
            workers.setBoolean(null, previousWorkers);
            active.setBoolean(null, previousActive);
            if (stopping) RoadLifecycle.beginStopping();
        }
    }

    @Test
    void nestedExpansionRestoresTheExactOuterSnapshotEvenOnFailure() {
        var previous = StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get();
        var original = new PlanningSnapshot(Set.of(), Map.of(), Set.of(), Set.of(), Set.of(), LongSets.emptySet(), 2);
        try {
            StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.remove();
            try (var outer = PlanningSnapshotActivation.activate(original, 0)) {
                assertSame(original, StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get());
                assertThrows(IllegalArgumentException.class, () -> {
                    try (var inner = PlanningSnapshotActivation.activate(original, 3)) {
                        assertEquals(5, StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get().roadRadius());
                        assertEquals(2, original.roadRadius());
                        throw new IllegalArgumentException("controlled search failure");
                    }
                });
                assertSame(original, StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get());
            }
            assertNull(StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get());
        } finally { restore(previous); }
    }

    @Test
    void publicMissingRouteScopeRemainsEmptyAndCannotLeakAcrossThreads() throws Exception {
        var previous = StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get();
        try (var pool = Executors.newSingleThreadExecutor()) {
            StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.remove();
            try (var scope = StructureAvoidanceService.activatePlanningSnapshot(null, null)) {
                assertSame(PlanningSnapshot.EMPTY, StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get());
                assertNull(pool.submit(() -> StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get()).get(5, TimeUnit.SECONDS));
            }
            assertNull(StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get());
        } finally { restore(previous); }
    }

    @Test
    void candidateValidationUsesOuterRadiusAndSearchResumesWithItsOwnRadius() {
        var original = new PlanningSnapshot(Set.of(), Map.of(), Set.of(), Set.of(), Set.of(), LongSets.emptySet(), 2);
        try (var outer = PlanningSnapshotActivation.activate(original, 0);
             var search = PlanningSnapshotActivation.activate(original, 3)) {
            var expanded = StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get();
            assertEquals(5, expanded.roadRadius());
            // 正式纵断面可拒绝或抛异常，后续候选仍需查局部扩大过的保护范围。
            assertFalse(search.testInParent(() -> {
                assertSame(original, StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get());
                return false;
            }));
            assertSame(expanded, StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get());
            assertThrows(IllegalArgumentException.class, () -> search.testInParent(() -> {
                assertSame(original, StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get());
                throw new IllegalArgumentException("controlled validation failure");
            }));
            assertSame(expanded, StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.get());
        }
    }

    private static void restore(PlanningSnapshot previous) {
        // 用例自身也恢复原线程上下文，不能让顺序执行掩盖泄漏。
        if (previous == null) StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.remove();
        else StructureAvoidanceCache.ACTIVE_PLANNING_SNAPSHOT.set(previous);
    }
}
