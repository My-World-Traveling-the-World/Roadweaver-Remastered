/* 文件职责：验证隧道局修两种目标的切换时机、额度共享与父链恢复。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LocalCandidateFrontiersTest {
    @Test
    void tunnelReserveUsesRemainingTimeAndResumesTheUnspentCostQueue() {
        var first = new AccurateGradeRepairPlanner.Node(0, 68, 0, -1, 0, 0, 0, 0, null);
        var next = new AccurateGradeRepairPlanner.Node(2, 69, 0, 0, 10, 2, 0, 10, first);
        var frontiers = new LocalCandidateFrontiers(first, 16, 0, true, 100, 1_000L);
        frontiers.reserveTunnelCandidate(400L);
        assertSame(first, frontiers.poll());
        frontiers.offer(next);
        assertTrue(frontiers.prepare(10, 699L));
        assertEquals("engineering_cost", frontiers.objective());
        assertTrue(frontiers.prepare(10, 700L));
        assertEquals("horizontal_length", frontiers.objective());
        assertSame(first, frontiers.poll());
        frontiers.rejected(11, 710L);
        assertTrue(frontiers.prepare(60, 850L));
        assertEquals("engineering_cost", frontiers.objective());
        assertSame(next, frontiers.poll(), "验收退回后仍应从原造价队列接着搜");
    }

    @Test
    void independentLengthStatesKeepShorterParentsAndUseEngineeringCostOnlyForLengthTies() {
        var first = new AccurateGradeRepairPlanner.Node(0, 68, 0, -1, 0, 0, 0, 0, null);
        var costParent = new AccurateGradeRepairPlanner.Node(8, 72, 0, 0, 100, 20, 0, 100, first);
        var frontiers = new LocalCandidateFrontiers(first, 16, 0, true, 100, 1_000L);
        assertEquals(first, frontiers.poll());
        frontiers.offer(costParent);
        assertFalse(frontiers.improves(costParent.key(), 120, 16), "原造价表会丢掉更短但较贵的同状态父链");
        frontiers.rejected(20, 200L);
        assertEquals("horizontal_length", frontiers.objective());
        assertEquals(first, frontiers.poll());
        assertTrue(frontiers.improves(costParent.key(), 120, 16));
        var shorter = new AccurateGradeRepairPlanner.Node(8, 72, 0, 0, 120, 16, 0, 120, first);
        frontiers.offer(shorter);
        assertFalse(frontiers.improves(shorter.key(), 130, 16));
        assertTrue(frontiers.improves(shorter.key(), 110, 16));
        var cheaperTie = new AccurateGradeRepairPlanner.Node(8, 72, 0, 0, 110, 16, 0, 110, first);
        frontiers.offer(cheaperTie);
        assertFalse(frontiers.current(shorter));
        assertTrue(frontiers.current(cheaperTie));
        frontiers.rejected(30, 300L);
        assertEquals("engineering_cost", frontiers.objective());
        assertSame(costParent, frontiers.poll(), "恢复时不能清空或重建原造价父链");
        assertFalse(frontiers.improves(costParent.key(), 120, 16));
    }

    @Test
    void theLengthSliceUsesHalfTheRemainingStatesAndTimeAndCanOnlyStartOnce() {
        var first = new AccurateGradeRepairPlanner.Node(0, 68, 0, -1, 0, 0, 0, 0, null);
        for (String stop : List.of("state", "wall", "queue")) {
            var frontiers = new LocalCandidateFrontiers(first, 16, 0, true, 100, 1_000L);
            assertEquals(first, frontiers.poll());
            var paused = new AccurateGradeRepairPlanner.Node(2, 69, 0, 0, 10, 2, 0, 10, first);
            frontiers.offer(paused);
            frontiers.rejected(20, 200L);
            assertTrue(frontiers.prepare(59, 599L));
            assertEquals("horizontal_length", frontiers.objective());
            if (stop.equals("state")) {
                assertTrue(frontiers.prepare(60, 599L));
            } else if (stop.equals("wall")) {
                assertTrue(frontiers.prepare(21, 600L));
            } else {
                assertEquals(first, frontiers.poll());
                assertTrue(frontiers.prepare(21, 300L));
            }
            assertEquals("engineering_cost", frontiers.objective());
            assertSame(paused, frontiers.poll());
            frontiers.rejected(61, 700L);
            assertEquals("engineering_cost", frontiers.objective(), "同一窗口只能试一次独立长度目标");
        }
        var legacy = new LocalCandidateFrontiers(first, 16, 0, false, 100, 1_000L);
        legacy.rejected(20, 200L);
        assertEquals("engineering_cost", legacy.objective());
    }
}
