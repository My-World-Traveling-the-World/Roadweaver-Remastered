package net.shiroha233.roadweaver.persistence.files;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 开局断点的解析与读取重试契约。
 * 旧存档的 {@code schema=1} 仍解析为无阶段断点，由调用方从头恢复。
 * 读取故障的短期只读状态到期后重新读取，时钟可为负值或跨越长整型边界。
 */
final class InitialGenerationCheckpointStoreTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void resumeAndCompletionKeepTheOriginalAreaAcrossSpawnAndRadiusChanges(@TempDir Path save) throws Exception {
        var start = world(save, new BlockPos(-1, 64, -17));
        var original = new InitialGenerationCheckpointStore.InitialArea(-1, -2, 96);
        InitialGenerationCheckpointStore.begin(start, 96);
        start.spawn = new BlockPos(4096, 64, 4096);
        InitialGenerationCheckpointStore.recordProgress(start, "ROAD_GENERATION", 4, 12);
        assertEquals(original, InitialGenerationCheckpointStore.initialArea(start));

        // 换世界实例从磁盘恢复，同一区块内的移动不改变范围。
        var resumed = world(save, new BlockPos(-16, 88, -32));
        assertEquals(4, InitialGenerationCheckpointStore.readResumePoint(resumed).orElseThrow().done());
        assertTrue(InitialGenerationCheckpointStore.matchesInitialArea(resumed, 96));
        assertFalse(InitialGenerationCheckpointStore.matchesInitialArea(resumed, 97));
        InitialGenerationCheckpointStore.begin(resumed, 96);
        var reopened = world(save, resumed.spawn);
        assertEquals(new InitialGenerationCheckpointStore.ResumePoint("ROAD_GENERATION", 4, 12),
                InitialGenerationCheckpointStore.readResumePoint(reopened).orElseThrow());
        resumed.spawn = new BlockPos(0, 88, -32);
        assertFalse(InitialGenerationCheckpointStore.matchesInitialArea(resumed, 96));
        resumed.spawn = new BlockPos(-1, 88, -16);
        assertFalse(InitialGenerationCheckpointStore.matchesInitialArea(resumed, 96));

        InitialGenerationCheckpointStore.markCompleted(start);
        var completed = world(save, start.spawn);
        assertTrue(InitialGenerationCheckpointStore.hasCompleted(completed));
        assertEquals(original, InitialGenerationCheckpointStore.initialArea(completed));
        InitialGenerationCheckpointStore.clear(start);
        assertFalse(InitialGenerationCheckpointStore.isActive(start));
        assertFalse(InitialGenerationCheckpointStore.hasCompleted(start));
    }

    @Test
    void onlyLegacyCompletedCheckpointsCanAdoptTheCurrentArea(@TempDir Path save) throws Exception {
        var level = world(save, new BlockPos(1024, 64, 0));
        var path = FileStoragePathResolver.categoryRoot(level, "initial-generation").resolve("checkpoint.txt");
        Files.createDirectories(path.getParent());
        Files.writeString(path, "schema=2\nstate=ACTIVE\nphase=ROAD_GENERATION\n");
        assertFalse(InitialGenerationCheckpointStore.matchesInitialArea(level, 128));
        assertNull(InitialGenerationCheckpointStore.initialArea(level));

        Files.writeString(path, "schema=1\nstate=COMPLETED\n");
        var old = world(save, level.spawn);
        assertTrue(InitialGenerationCheckpointStore.hasCompleted(old));
        assertEquals(64, InitialGenerationCheckpointStore.initialArea(old).centerChunkX());

        Files.writeString(path, "schema=2\nstate=COMPLETED\ninitialArea=0,0,2147483647\n");
        assertNull(InitialGenerationCheckpointStore.initialArea(world(save, level.spawn)));
    }

    // 只装配断点读写使用的存档目录、维度和出生点。
    private static TestLevel world(Path save, BlockPos spawn) throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var allocator = (sun.misc.Unsafe) field.get(null);
        var level = (TestLevel) allocator.allocateInstance(TestLevel.class);
        level.server = (TestServer) allocator.allocateInstance(TestServer.class);
        level.server.root = save;
        level.spawn = spawn;
        return level;
    }

    private static final class TestLevel extends ServerLevel {
        TestServer server;
        BlockPos spawn;
        private TestLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public TestServer getServer() { return server; }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public BlockPos getSharedSpawnPos() { return spawn; }
    }

    private static final class TestServer extends DedicatedServer {
        Path root;
        private TestServer() { super(null, null, null, null, null, null, null, null); }
        @Override public Path getWorldPath(LevelResource resource) { return root; }
    }

    @Test
    void legacySchemaWithoutPhaseFallsBackToRestart() {
        // 旧版真实文件（本机存档实证）只有这三行。
        Optional<InitialGenerationCheckpointStore.ResumePoint> point =
                InitialGenerationCheckpointStore.parseResumePoint(List.of(
                        "schema=1",
                        "state=ACTIVE",
                        "updatedAtSeconds=1789202584"));

        assertTrue(point.isPresent(), "legacy checkpoint must still parse");
        assertFalse(point.orElseThrow().hasPhase(),
                "legacy checkpoint has no phase -> caller restarts from scratch (0.8.355 之前的行为)");
        assertEquals(0, point.orElseThrow().done());
        assertEquals(0, point.orElseThrow().total());
    }

    @Test
    void schemaTwoResumePointCarriesPhaseAndProgress() {
        Optional<InitialGenerationCheckpointStore.ResumePoint> point =
                InitialGenerationCheckpointStore.parseResumePoint(List.of(
                        "schema=2",
                        "state=ACTIVE",
                        "phase=ROAD_GENERATION",
                        "done=40",
                        "total=119",
                        "updatedAtSeconds=1789202600"));

        assertTrue(point.isPresent());
        assertEquals("ROAD_GENERATION", point.orElseThrow().phaseName());
        assertEquals(40, point.orElseThrow().done());
        assertEquals(119, point.orElseThrow().total());
        assertTrue(point.orElseThrow().hasPhase());
    }

    @Test
    void completedCheckpointParsesWithoutPhase() {
        // markCompleted 写入的形态：state=COMPLETED 且不带 phase。
        Optional<InitialGenerationCheckpointStore.ResumePoint> point =
                InitialGenerationCheckpointStore.parseResumePoint(List.of(
                        "schema=2",
                        "state=COMPLETED",
                        "updatedAtSeconds=1789202600"));

        assertTrue(point.isPresent());
        assertFalse(point.orElseThrow().hasPhase(),
                "a completed run is never resumed");
    }

    @Test
    void malformedNumbersFallBackToZeroInsteadOfThrowing() {
        // 断点文件可能被外部工具改坏或被截断；解析必须绝不抛异常。
        Optional<InitialGenerationCheckpointStore.ResumePoint> point =
                InitialGenerationCheckpointStore.parseResumePoint(List.of(
                        "schema=2",
                        "state=ACTIVE",
                        "phase=COARSE_SAMPLING",
                        "done=not-a-number",
                        "total=-5"));

        assertTrue(point.isPresent());
        assertEquals("COARSE_SAMPLING", point.orElseThrow().phaseName());
        assertEquals(0, point.orElseThrow().done(), "malformed done -> 0");
        assertEquals(0, point.orElseThrow().total(), "negative total -> 0");
    }

    @Test
    void blankPhaseIsTreatedAsNoPhase() {
        Optional<InitialGenerationCheckpointStore.ResumePoint> point =
                InitialGenerationCheckpointStore.parseResumePoint(List.of(
                        "schema=2",
                        "state=ACTIVE",
                        "phase=",
                        "done=3",
                        "total=9"));

        assertTrue(point.isPresent());
        assertFalse(point.orElseThrow().hasPhase(), "empty phase must not be treated as resumable");
    }

    @Test
    void emptyOrNullInputIsEmpty() {
        assertTrue(InitialGenerationCheckpointStore.parseResumePoint(List.of()).isEmpty());
        assertTrue(InitialGenerationCheckpointStore.parseResumePoint(null).isEmpty());
    }

    @Test void aTransientReadFailureExpiresAndReloadsTheCompletedCheckpoint(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var path = directory.resolve("checkpoint.txt");
        java.nio.file.Files.createDirectory(path);
        Object world = new Object();
        var unavailable = InitialGenerationCheckpointStore.cachedState(world, path);
        assertFalse(unavailable.readable);
        java.nio.file.Files.delete(path);
        java.nio.file.Files.writeString(path, "schema=2\nstate=COMPLETED\n");
        var recovered = InitialGenerationCheckpointStore.cachedState(world, path, unavailable.retryAfterNanos + 1);
        assertTrue(recovered.readable);
        assertTrue(recovered.completed);
        assertFalse(recovered.active);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs = {-10_000_000_000L, Long.MAX_VALUE - 1_000_000_000L})
    void retryDeadlineUsesElapsedTimeAcrossNegativeAndWrappedNanoTime(long now,
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var path = directory.resolve("checkpoint.txt");
        java.nio.file.Files.createDirectory(path);
        Object world = new Object();
        var unavailable = InitialGenerationCheckpointStore.cachedState(world, path, now);
        assertFalse(unavailable.readable);
        java.nio.file.Files.delete(path);
        java.nio.file.Files.writeString(path, "schema=2\nstate=COMPLETED\n");
        assertEquals(unavailable, InitialGenerationCheckpointStore.cachedState(world, path, now + 1));
        var recovered = InitialGenerationCheckpointStore.cachedState(world, path, unavailable.retryAfterNanos + 1);
        assertTrue(recovered.readable);
        assertTrue(recovered.completed);
    }

}
