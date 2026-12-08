/* 文件职责：从运行期实际预算入口复现优先刷新增发许可和旧任务污染新生命周期计数。 */
package net.shiroha233.roadweaver.generation;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeSlotAccountingTest {
    private int normalLimit;
    private int priorityLimit;

    @BeforeEach
    void isolate() {
        var performance = ConfigService.get().performance();
        normalLimit = performance.maxConcurrentGenerations();
        priorityLimit = performance.playerRoutePriorityMaxThreads();
        performance.setMaxConcurrentGenerations(3);
        performance.setPlayerRoutePriorityMaxThreads(5);
        RoadGenerationService.onServerStarting();
    }

    @AfterEach
    void restore() {
        var performance = ConfigService.get().performance();
        performance.setMaxConcurrentGenerations(normalLimit);
        performance.setPlayerRoutePriorityMaxThreads(priorityLimit);
        RoadGenerationService.onServerStarting();
    }

    @Test
    void priorityRefreshCannotRefillPermitsAlreadyHeldByOtherWork() {
        assertEquals(5, RoadGenerationService.playerRoutePriorityLimit());
        for (int i = 0; i < 5; i++) assertNotNull(RoadGenerationService.tryAcquireRuntimeSlot(5));
        assertEquals(5, RoadGenerationService.playerRoutePriorityLimit());
        assertNull(RoadGenerationService.tryAcquireRuntimeSlot(5), "刷新优先级不能给在途任务重复增发共享许可");
    }

    @Test
    void lateTaskCannotDebitTheNextLifecycleCounter() {
        var old = new RoadGenerationService.RunningTask(RoadGenerationService.tryAcquireRuntimeSlot(3));
        RoadGenerationService.onServerStarting();
        new RoadGenerationService.RunningTask(RoadGenerationService.tryAcquireRuntimeSlot(3));
        var key = PlannedPathKey.of(BlockPos.ZERO, BlockPos.ZERO.east(32));
        RoadGenerationService.finishRunningTask(key, old);
        assertEquals(1, RoadGenerationService.RUNNING_COUNT.get(), "旧任务收尾只能释放它原来取得的计数和许可");
        assertEquals(0, old.counter.get());
    }

    @Test
    void returningOnePermitTwiceCannotCreateAnExtraSlot() {
        var permit = RoadGenerationService.tryAcquireRuntimeSlot(1);
        assertNotNull(permit);
        permit.close();
        permit.close();
        assertNotNull(RoadGenerationService.tryAcquireRuntimeSlot(1));
        assertNull(RoadGenerationService.tryAcquireRuntimeSlot(1));
    }

    @Test
    void reducingCapacityWaitsForTheActualInFlightCountToFall() {
        var permits = new java.util.ArrayList<RuntimeGenerationBudget.Permit>();
        for (int i = 0; i < 5; i++) permits.add(RoadGenerationService.tryAcquireRuntimeSlot(5));
        permits.get(0).close();
        permits.get(1).close();
        assertNull(RoadGenerationService.tryAcquireRuntimeSlot(3));
        permits.get(2).close();
        assertNotNull(RoadGenerationService.tryAcquireRuntimeSlot(3));
        assertNull(RoadGenerationService.tryAcquireRuntimeSlot(3));
    }

    @Test
    void automaticPriorityCanUseTwoSlotsWhenNormalCapacityIsOne() {
        ConfigService.get().performance().setMaxConcurrentGenerations(1);
        ConfigService.get().performance().setPlayerRoutePriorityMaxThreads(0);
        int limit = RoadGenerationService.playerRoutePriorityLimit();
        assertEquals(2, limit);
        assertNotNull(RoadGenerationService.tryAcquireRuntimeSlot(limit));
        assertNotNull(RoadGenerationService.tryAcquireRuntimeSlot(limit));
        assertNull(RoadGenerationService.tryAcquireRuntimeSlot(limit));
        assertNull(RoadGenerationService.tryAcquireRuntimeSlot(1), "闲时入口服从同一份真实占用");
    }

    @Test
    void latePermitReturnCannotReplenishTheNextLifecycleBudget() {
        var old = RoadGenerationService.tryAcquireRuntimeSlot(1);
        RoadGenerationService.onServerStarting();
        assertNotNull(RoadGenerationService.tryAcquireRuntimeSlot(1));
        old.close();
        assertNull(RoadGenerationService.tryAcquireRuntimeSlot(1));
    }

    @Test
    void finishingATaskTwiceReleasesItsCountAndPermitOnce() {
        var task = new RoadGenerationService.RunningTask(RoadGenerationService.tryAcquireRuntimeSlot(1));
        var key = PlannedPathKey.of(BlockPos.ZERO, BlockPos.ZERO.east(32));
        RoadGenerationService.finishRunningTask(key, task);
        RoadGenerationService.finishRunningTask(key, task);
        assertEquals(0, RoadGenerationService.RUNNING_COUNT.get());
        assertNotNull(RoadGenerationService.tryAcquireRuntimeSlot(1));
        assertNull(RoadGenerationService.tryAcquireRuntimeSlot(1));
    }

    @Test
    void simultaneousAcquisitionAndDuplicateReturnsRespectTheSameCapacity() throws Exception {
        var permits = new java.util.ArrayList<RuntimeGenerationBudget.Permit>();
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(6)) {
            var requests = new java.util.ArrayList<java.util.concurrent.Future<RuntimeGenerationBudget.Permit>>();
            for (int i = 0; i < 24; i++) requests.add(executor.submit(() -> RoadGenerationService.tryAcquireRuntimeSlot(3)));
            for (var request : requests) {
                var permit = request.get(3, java.util.concurrent.TimeUnit.SECONDS);
                if (permit != null) permits.add(permit);
            }
            assertEquals(3, permits.size());
            for (var permit : permits) {
                executor.submit(permit::close);
                executor.submit(permit::close);
            }
        }
        for (int i = 0; i < 3; i++) assertNotNull(RoadGenerationService.tryAcquireRuntimeSlot(3));
        assertNull(RoadGenerationService.tryAcquireRuntimeSlot(3));
    }

    @Test
    void cancellationBeforeTheBodyRunsReleasesTheActualTaskRegistration() {
        var key = PlannedPathKey.of(BlockPos.ZERO, BlockPos.ZERO.east(32));
        var task = new RoadGenerationService.RunningTask(RoadGenerationService.tryAcquireRuntimeSlot(1));
        var future = new java.util.concurrent.CompletableFuture<Void>();
        RoadGenerationService.PROCESSED.put(key, true);
        RoadGenerationService.registerRunningTask(key, task, future);
        assertSame(task, RoadGenerationService.RUNNING_TASKS.get(key));
        assertTrue(future.cancel(true));
        assertFalse(RoadGenerationService.RUNNING_TASKS.containsKey(key));
        assertFalse(RoadGenerationService.PROCESSED.containsKey(key), "排队取消后连接仍可被下一次队列刷新拾取");
        assertEquals(0, RoadGenerationService.RUNNING_COUNT.get());
        assertNotNull(RoadGenerationService.tryAcquireRuntimeSlot(1));
    }

    @Test
    void completionBeforeRegistrationCannotLeaveAStaleRunningEntry() {
        var key = PlannedPathKey.of(BlockPos.ZERO, BlockPos.ZERO.east(32));
        var task = new RoadGenerationService.RunningTask(RoadGenerationService.tryAcquireRuntimeSlot(1));
        RoadGenerationService.registerRunningTask(key, task, java.util.concurrent.CompletableFuture.completedFuture(null));
        assertFalse(RoadGenerationService.RUNNING_TASKS.containsKey(key));
        assertEquals(0, RoadGenerationService.RUNNING_COUNT.get());
        assertNotNull(RoadGenerationService.tryAcquireRuntimeSlot(1));
    }

    @Test
    void cancellationOfAnOldResultKeepsTheNewTaskAndQueueClaim() {
        var key = PlannedPathKey.of(BlockPos.ZERO, BlockPos.ZERO.east(32));
        var old = new RoadGenerationService.RunningTask(RoadGenerationService.tryAcquireRuntimeSlot(1));
        var oldFuture = new java.util.concurrent.CompletableFuture<Void>();
        RoadGenerationService.registerRunningTask(key, old, oldFuture);
        RoadGenerationService.onServerStarting();
        var current = new RoadGenerationService.RunningTask(RoadGenerationService.tryAcquireRuntimeSlot(1));
        RoadGenerationService.registerRunningTask(key, current, new java.util.concurrent.CompletableFuture<>());
        RoadGenerationService.PROCESSED.put(key, true);
        oldFuture.cancel(true);
        assertSame(current, RoadGenerationService.RUNNING_TASKS.get(key));
        assertTrue(RoadGenerationService.PROCESSED.containsKey(key));
        assertEquals(1, RoadGenerationService.RUNNING_COUNT.get());
        assertNull(RoadGenerationService.tryAcquireRuntimeSlot(1));
    }

    @Test
    void lateIdleCleanupRetainsTheNewLifecycleClaimAndCounter() throws Exception {
        var idle = IdleRoadGenerationService.class;
        var taskType = Class.forName(idle.getName() + "$RunningTask");
        var constructor = taskType.getDeclaredConstructor(RuntimeGenerationBudget.Permit.class);
        constructor.setAccessible(true);
        var flights = idle.getDeclaredField("IN_FLIGHT");
        var counter = idle.getDeclaredField("RUNNING");
        var pause = idle.getDeclaredField("runtimePausedForDimension");
        flights.setAccessible(true);
        counter.setAccessible(true);
        pause.setAccessible(true);
        var entry = idle.getDeclaredMethod("runIdleTask", net.minecraft.server.level.ServerLevel.class,
                net.shiroha233.roadweaver.core.model.StructureConnection.class, PlannedPathKey.class,
                int.class, long.class, taskType);
        entry.setAccessible(true);
        var connection = new net.shiroha233.roadweaver.core.model.StructureConnection(BlockPos.ZERO, BlockPos.ZERO.east(32));
        var key = PlannedPathKey.of(connection);
        boolean paused = pause.getBoolean(null);
        IdleRoadGenerationService.onServerStarted();
        Object old = constructor.newInstance(RoadGenerationService.tryAcquireRuntimeSlot(3));
        IdleRoadGenerationService.onServerStarted();
        Object current = constructor.newInstance(RoadGenerationService.tryAcquireRuntimeSlot(3));
        @SuppressWarnings("unchecked") var currentFlights = (java.util.Map<PlannedPathKey, Object>) flights.get(null);
        currentFlights.put(key, current);
        try {
            pause.setBoolean(null, true);
            entry.invoke(null, null, connection, key, 100,
                    net.shiroha233.roadweaver.runtime.ThreadPoolManager.currentEpoch(), old);
            assertSame(current, currentFlights.get(key));
            assertEquals(1, ((java.util.concurrent.atomic.AtomicInteger) counter.get(null)).get());
        } finally {
            IdleRoadGenerationService.onServerStarted();
            pause.setBoolean(null, paused);
        }
    }
}
