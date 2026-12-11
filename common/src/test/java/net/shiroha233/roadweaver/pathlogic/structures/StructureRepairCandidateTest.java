/* 文件职责：通过正式精确修复入口核对地表失败后的隧道候选、失败回传与取消传播。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.planning.terrain.StructureRepair;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StructureRepairCandidateTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void surfaceWithoutAPathStillReachesTheTunnelCandidate() throws Exception {
        // 横墙贯穿整个搜索圆，地表无法绕开，下方仍保留可连续接回两端的通道。
        try (var scene = new RepairScene(wall(-40, 40, 64), 64)) {
            var result = scene.repair();
            assertNull(result.lastRejectedCenter(), "地表无路不能跳过可用的隧道候选");
            assertNull(result.lastRejectionReason());
            assertEquals(-1, result.lastRejectedIndex());
            assertEquals(scene.path.getFirst(), result.path().getFirst());
            assertEquals(scene.path.getLast(), result.path().getLast());
            assertTrue(result.path().stream().anyMatch(position -> position.getY() < 58),
                    "路径应下穿墙体并为正式建筑净空留出高度");
            scene.assertClear(result.path());
        }
    }

    @Test
    void aUsableSurfaceCandidateKeepsBothEndpointsAndTheInputPath() throws Exception {
        try (var scene = new RepairScene(wall(-2, 2, 64), 64)) {
            var original = List.copyOf(scene.path);
            var path = StructureRepair.repairStructureIntersectionsAtExactClearance(scene.path, scene.level,
                    scene.sampler, new PathfindingCostConfig(), scene.connection, 32);
            assertEquals(original, scene.path, "修复不能原地修改调用方草稿");
            assertEquals(original.getFirst(), path.getFirst());
            assertEquals(original.getLast(), path.getLast());
            assertTrue(path.stream().allMatch(position -> position.getY() == 64), "可用地表候选优先接受");
            assertTrue(path.stream().anyMatch(position -> Math.abs(position.getZ()) > 5));
            scene.assertClear(path);
        }
    }

    @Test
    void everyRejectedCandidateKeepsThePathAndReturnsTheConflict() throws Exception {
        try (var scene = new RepairScene(wall(-40, 40, 40), 64)) {
            var original = List.copyOf(scene.path);
            var result = scene.repair();
            assertEquals(original, result.path(), "全部候选失败时保留本轮输入");
            assertEquals(original, scene.path);
            assertNotNull(result.lastRejectedCenter());
            assertTrue(result.lastRejectedIndex() >= 0 && result.lastRejectedIndex() < result.path().size());
            assertEquals("unresolved", result.lastRejectionReason());
            assertThrows(UnsupportedOperationException.class, () -> result.path().add(BlockPos.ZERO));
        }
    }

    @Test
    void cancellationPropagatesAndRestoresTheParentSnapshot() throws Exception {
        try (var scene = new RepairScene(wall(-40, 40, 64), 64);
                var ignored = PlanningSnapshotActivation.activate(PlanningSnapshot.EMPTY, 0)) {
            Thread.currentThread().interrupt();
            try {
                assertThrows(CancellationException.class, scene::repair);
                assertTrue(Thread.currentThread().isInterrupted(), "修复必须保留任务中断位");
                assertSame(PlanningSnapshot.EMPTY, ObstacleJudge.activeRoutingSnapshot(), "取消仍须恢复外层快照");
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void unavailableInputsReturnTheOriginalReferenceWithoutARejection() {
        var path = List.of(BlockPos.ZERO, BlockPos.ZERO.east());
        var result = StructureRepair.repairStructureIntersectionsAtExactClearanceDetailed(
                path, null, null, new PathfindingCostConfig(), null, 32);
        assertSame(path, result.path());
        assertNull(result.lastRejectedCenter());
        assertEquals(-1, result.lastRejectedIndex());
        assertNull(result.lastRejectionReason());
        assertNull(StructureRepair.repairStructureIntersectionsAtExactClearance(
                null, null, null, null, null, 32));
    }

    private static Map<BlockPos, BlockState> wall(int minZ, int maxZ, int minY) {
        var blocks = new HashMap<BlockPos, BlockState>();
        for (int z = minZ; z <= maxZ; z++) {
            for (int y = minY; y <= 80; y++) {
                blocks.put(new BlockPos(0, y, z), Blocks.OAK_PLANKS.defaultBlockState());
            }
        }
        return blocks;
    }

    /** 只替换世界和高度数据，修复编排、三维搜索、建筑体积与接纳策略均走正式实现。 */
    private static final class RepairScene implements AutoCloseable {
        final List<BlockPos> path = new ArrayList<>();
        final ServerLevel level;
        final AccurateHeightSampler sampler;
        final StructureConnection connection;
        final RouteKey key;
        final PlanningSnapshot previous;
        final boolean previousAvoidance = ConfigService.get().structurePrediction().structureAvoidanceEnabled();
        final int previousWidth = ConfigService.get().roadAppearance().roadWidth();

        RepairScene(Map<BlockPos, BlockState> blocks, int terrainY) throws ReflectiveOperationException {
            for (int x = -24; x <= 24; x++) path.add(new BlockPos(x, 64, 0));
            level = allocate(RepairLevel.class);
            sampler = sampler(terrainY);
            connection = new StructureConnection(path.getFirst(), path.getLast());
            key = StructureAvoidanceService.routeKey(level, connection);
            ConfigService.get().roadAppearance().setRoadWidth(5);
            // 已有快照直接绑定到正式路线键，离线回归不请求世界预测或区块生成。
            ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(false);
            var box = new OwnedStructureBox(new StructureOwnerKey(0L, "test:repair-wall"),
                    new BoundingBox(0, -64, -40, 0, 80, 40), blocks);
            var snapshot = PlanningSnapshot.forRoute(connection, List.of(box), Set.of(), Set.of(), Set.of());
            previous = StructureAvoidanceCache.PLANNING_SNAPSHOTS.put(key, snapshot);
            try (var ignored = StructureAvoidanceService.activatePlanningSnapshot(level, connection, 3)) {
                assertTrue(StructureAvoidanceService.shouldAvoidPlanning(new BlockPos(0, 64, 0), 3),
                        "输入必须确实命中正式结构体积");
            }
        }

        StructureRepair.ExactStructureRepairOutcome repair() {
            return StructureRepair.repairStructureIntersectionsAtExactClearanceDetailed(
                    path, level, sampler, new PathfindingCostConfig(), connection, 32);
        }

        void assertClear(List<BlockPos> result) {
            try (var ignored = StructureAvoidanceService.activatePlanningSnapshot(level, connection, 3)) {
                for (int index = 1; index < result.size(); index++) {
                    var from = result.get(index - 1);
                    var to = result.get(index);
                    int parts = Math.max(Math.abs(to.getX() - from.getX()), Math.abs(to.getZ() - from.getZ()));
                    assertTrue(Math.abs(to.getY() - from.getY()) <= Math.floor(Math.hypot(
                            to.getX() - from.getX(), to.getZ() - from.getZ())), "候选须满足正式逐边坡限");
                    for (int part = 0; part <= parts; part++) {
                        double ratio = part / (double) Math.max(1, parts);
                        var point = new BlockPos((int) Math.round(from.getX() + (to.getX() - from.getX()) * ratio),
                                (int) Math.round(from.getY() + (to.getY() - from.getY()) * ratio),
                                (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * ratio));
                        assertFalse(StructureAvoidanceService.shouldAvoidPlanning(point, 3),
                                "候选完整边须通过正式建筑体积检查 " + point);
                    }
                }
            }
        }

        @Override public void close() {
            if (previous == null) StructureAvoidanceCache.PLANNING_SNAPSHOTS.remove(key);
            else StructureAvoidanceCache.PLANNING_SNAPSHOTS.put(key, previous);
            ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(previousAvoidance);
            ConfigService.get().roadAppearance().setRoadWidth(previousWidth);
        }
    }

    private static AccurateHeightSampler sampler(int terrainY) throws ReflectiveOperationException {
        var backend = new AccurateHeightBackend() {
            @Override public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
                throw new AssertionError("局部修复应按列采样");
            }
            @Override public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
                var samples = new HashMap<Long, AccurateHeightSample>();
                for (var position : positions) {
                    samples.put(AccurateHeightSample.key(position.getX(), position.getZ()),
                            new AccurateHeightSample(terrainY, terrainY, terrainY));
                }
                return samples;
            }
            @Override public String backendName() { return "structure-repair-columns"; }
        };
        var constructor = AccurateHeightSampler.class.getDeclaredConstructor(ServerLevel.class, AccurateHeightBackend.class);
        constructor.setAccessible(true);
        return constructor.newInstance(null, backend);
    }

    private static <T> T allocate(Class<T> type) throws ReflectiveOperationException {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    private static final class RepairLevel extends ServerLevel {
        private RepairLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public long getSeed() { return 0L; }
        @Override public int getMinBuildHeight() { return -64; }
    }
}
