package net.shiroha233.roadweaver.pathlogic.grade;

import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 直接验证生产注册表的预协商优先、动态下调和数组隔离。 */
final class UnknownEndpointHeightConsistencyTest {
    @AfterEach
    void clearRegistry() {
        UnknownEndpointHeightRegistry.clearAll();
    }

    @Test
    void preplannedHeightWinsForEveryIncomingDirection() {
        UnknownEndpointHeightRegistry.preplan(42, 70);
        assertEquals(70, height(42, 110, 120));
        assertEquals(70, height(42, 64, 60));
    }

    @Test
    void sharedProfileIsFrozenOnInputAndCopiedOnRead() {
        int[] shared = {70, 71, 71};
        UnknownEndpointHeightRegistry.preplan(42, 70, shared);
        shared[1] = 100;
        int[] read = UnknownEndpointHeightRegistry.lockedProfile(42);
        assertArrayEquals(new int[]{70, 71, 71}, read);
        read[1] = -20;
        assertArrayEquals(new int[]{70, 71, 71}, UnknownEndpointHeightRegistry.lockedProfile(42));
    }

    @Test
    void replacingOnlyTheHeightClearsThePreviousApproach() {
        UnknownEndpointHeightRegistry.preplan(42, 70, new int[]{70, 71});
        UnknownEndpointHeightRegistry.preplan(42, 65);
        assertEquals(65, height(42, 90, 90));
        assertNull(UnknownEndpointHeightRegistry.lockedProfile(42));
    }

    @Test
    void laterHighApproachCannotRaiseTheLowestSeenHeight() {
        assertEquals(84, height(42, 84, 90));
        assertEquals(70, height(42, 84, 70));
        assertEquals(70, height(42, 100, 110));
    }

    @Test
    void clearingDropsBothPreplannedAndDynamicHeights() {
        UnknownEndpointHeightRegistry.preplan(42, 70, new int[]{70});
        height(43, 70, 70);
        UnknownEndpointHeightRegistry.clearAll();
        assertNull(UnknownEndpointHeightRegistry.lockedProfile(42));
        assertEquals(80, height(42, 80, 90));
        assertEquals(85, height(43, 85, 90));
    }

    private static int height(long key, int surface, int approach) {
        int[] profile = new int[32];
        Arrays.fill(profile, approach);
        return UnknownEndpointHeightRegistry.lockedHeight(key, surface, profile, profile, 0, SurfaceGradeLimits.capture());
    }
}
