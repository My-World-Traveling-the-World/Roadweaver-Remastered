/* 文件职责：验证普通路面平滑继续满足整幅道路的侧向支撑上界。 */
package net.shiroha233.roadweaver.pathlogic.grade;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SurfaceProfileSmoothingTest {
    @Test
    void averagingCannotRaiseTheRoadAboveItsShoulderFillBudget() {
        int[] profile = {64, 64, 60, 64, 64};
        int[] terrain = {64, 64, 64, 64, 64};
        int[] support = {64, 64, 58, 64, 64};
        var limits = new SurfaceGradeLimits(5, 2, 8, 2, 7, 3);
        var smoothed = RoadGradePlanner.smoothProfileWithinBudget(profile, terrain, support, null, limits);
        assertTrue(smoothed[2] <= 60);
        assertEquals(64, smoothed[0]);
        assertEquals(64, smoothed[4]);
    }
}
