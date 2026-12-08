/* 文件职责：验证闲时任务在真正生成前被中断时释放在途归属并沿取消退出。 */
package net.shiroha233.roadweaver.generation;

import java.lang.reflect.InvocationTargetException;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IdleTaskCancellationTest {
    @Test
    void interruptedIdleEntryReleasesInFlightWithoutReadingTheWorld() throws Exception {
        var pause = IdleRoadGenerationService.class.getDeclaredField("runtimePausedForDimension");
        var inFlightField = IdleRoadGenerationService.class.getDeclaredField("IN_FLIGHT");
        pause.setAccessible(true);
        inFlightField.setAccessible(true);
        @SuppressWarnings("unchecked") var inFlight = (Map<PlannedPathKey, Object>) inFlightField.get(null);
        var connection = new StructureConnection(BlockPos.ZERO, new BlockPos(32, 0, 32));
        var key = PlannedPathKey.of(connection);
        var running = Class.forName(IdleRoadGenerationService.class.getName() + "$RunningTask");
        var constructor = running.getDeclaredConstructor(RuntimeGenerationBudget.Permit.class);
        constructor.setAccessible(true);
        Object task = constructor.newInstance(RoadGenerationService.tryAcquireRuntimeSlot(3));
        var entry = IdleRoadGenerationService.class.getDeclaredMethod("runIdleTask", ServerLevel.class,
                StructureConnection.class, PlannedPathKey.class, int.class, long.class, running);
        entry.setAccessible(true);
        boolean previous = pause.getBoolean(null);
        try {
            pause.setBoolean(null, false);
            inFlight.put(key, task);
            Thread.currentThread().interrupt();
            var failure = assertThrows(InvocationTargetException.class,
                    () -> entry.invoke(null, null, connection, key, 100, ThreadPoolManager.currentEpoch(), task));
            assertInstanceOf(java.util.concurrent.CancellationException.class, failure.getCause());
            assertFalse(inFlight.containsKey(key));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            pause.setBoolean(null, previous);
            inFlight.remove(key);
        }
    }
}
