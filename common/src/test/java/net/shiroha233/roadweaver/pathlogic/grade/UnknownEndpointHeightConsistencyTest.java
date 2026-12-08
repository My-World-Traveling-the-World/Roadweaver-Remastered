package net.shiroha233.roadweaver.pathlogic.grade;

import java.util.Arrays;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 直接验证生产注册表的预协商优先、动态下调和数组隔离。 */
final class UnknownEndpointHeightConsistencyTest {
    private ServerLevel level;
    private UnknownEndpointHeightRegistry registry;

    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @BeforeEach
    void createWorldRegistry() throws ReflectiveOperationException {
        level = emptyLevel();
        registry = UnknownEndpointHeightRegistry.forLevel(level);
    }

    /** 这些用例只验证实例归属，不读取或创建区块。 */
    private static ServerLevel emptyLevel() throws ReflectiveOperationException {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (ServerLevel) ((sun.misc.Unsafe) field.get(null)).allocateInstance(ServerLevel.class);
    }

    @AfterEach
    void clearRegistry() {
        UnknownEndpointHeightRegistry.clearAll();
    }

    @Test
    void preplannedHeightWinsForEveryIncomingDirection() {
        registry.preplan(42, 70);
        assertEquals(70, height(42, 110, 120));
        assertEquals(70, height(42, 64, 60));
    }

    @Test
    void sharedProfileIsFrozenOnInputAndCopiedOnRead() {
        int[] shared = {70, 71, 71};
        registry.preplan(42, 70, shared);
        shared[1] = 100;
        int[] read = registry.lockedProfile(42);
        assertArrayEquals(new int[]{70, 71, 71}, read);
        read[1] = -20;
        assertArrayEquals(new int[]{70, 71, 71}, registry.lockedProfile(42));
    }

    @Test
    void replacingOnlyTheHeightClearsThePreviousApproach() {
        registry.preplan(42, 70, new int[]{70, 71});
        registry.preplan(42, 65);
        assertEquals(65, height(42, 90, 90));
        assertNull(registry.lockedProfile(42));
    }

    @Test
    void laterHighApproachCannotRaiseTheLowestSeenHeight() {
        assertEquals(84, height(42, 84, 90));
        assertEquals(70, height(42, 84, 70));
        assertEquals(70, height(42, 100, 110));
    }

    @Test
    void clearingDropsBothPreplannedAndDynamicHeights() {
        registry.preplan(42, 70, new int[]{70});
        height(43, 70, 70);
        UnknownEndpointHeightRegistry.clearAll();
        registry = UnknownEndpointHeightRegistry.forLevel(level);
        assertNull(registry.lockedProfile(42));
        assertEquals(80, height(42, 80, 90));
        assertEquals(85, height(43, 85, 90));
    }

    @Test
    void worldInstancesHaveIndependentAgreementAndIndividualEviction() throws ReflectiveOperationException {
        var otherLevel = emptyLevel();
        var other = UnknownEndpointHeightRegistry.forLevel(otherLevel);
        registry.preplan(42, 70, new int[]{70, 71});
        other.preplan(42, 84, new int[]{84, 85});
        assertArrayEquals(new int[]{70, 71}, registry.lockedProfile(42));
        assertArrayEquals(new int[]{84, 85}, other.lockedProfile(42));
        assertSame(registry, UnknownEndpointHeightRegistry.forLevel(level));
        UnknownEndpointHeightRegistry.clear(level);
        assertNull(UnknownEndpointHeightRegistry.forLevel(level).lockedProfile(42));
        assertSame(other, UnknownEndpointHeightRegistry.forLevel(otherLevel));
        assertArrayEquals(new int[]{84, 85}, other.lockedProfile(42));
    }

    private int height(long key, int surface, int approach) {
        int[] profile = new int[32];
        Arrays.fill(profile, approach);
        return registry.lockedHeight(key, surface, profile, profile, 0, SurfaceGradeLimits.capture());
    }
}
