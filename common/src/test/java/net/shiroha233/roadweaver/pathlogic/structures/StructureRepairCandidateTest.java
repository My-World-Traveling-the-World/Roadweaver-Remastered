/* 文件职责：通过正式精确修复入口核对地表失败后的隧道候选、失败回传与取消传播。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.IntBinaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.planning.terrain.StructureRepair;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StructureRepairCandidateTest {
    @Test
    void anOccupiedFixedEndpointSkipsEquivalentSearchesAndPreservesTheRoadForGapRecovery() throws Exception {
        var points = java.util.stream.IntStream.rangeClosed(0, 48)
                .mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        try (var scene = new RepairScene(Map.of(points.getFirst(), Blocks.STONE_BRICKS.defaultBlockState()),
                (x, z) -> { reads.incrementAndGet(); return 64; }, points,
                new BoundingBox(0, 64, 0, 0, 64, 0))) {
            var result = scene.repair();
            assertEquals(points, result.path());
            assertEquals("occupied_fixed_endpoint", result.lastRejectionReason());
            assertEquals(0, result.lastRejectedIndex());
            assertEquals(points.getFirst(), result.lastRejectedCenter());
            assertEquals(0, reads.get(), "固定端点不变的地表、隧道和多半径重搜没有可用解");
        }
    }

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void blockedVillageEntranceDoesNotDivertTheSearchFromAnInteriorWall() throws Exception {
        var points = java.util.stream.IntStream.rangeClosed(-64, 24)
                .mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var blocks = wall(-2, 2, 62);
        blocks.put(points.getFirst(), Blocks.STONE_BRICKS.defaultBlockState());
        try (var scene = new RepairScene(blocks, (x, z) -> 64, points,
                new BoundingBox(-64, 62, -2, 0, 80, 2))) {
            var targeted = StructureRepair.repairAtStation(points, scene.level, scene.sampler,
                    new PathfindingCostConfig(), scene.connection, 32, 64, new BoundingBox(0, 62, -2, 0, 80, 2));
            assertNull(targeted.lastRejectedCenter());
            assertEquals(points.subList(0, 30), targeted.path().subList(0, 30));
            assertNotEquals(points, targeted.path());
            scene.assertClear(targeted.path().subList(30, targeted.path().size()));
            var initial = scene.repair();
            assertEquals("occupied_fixed_endpoint", initial.lastRejectionReason());
            assertEquals(points.getFirst(), initial.path().getFirst());
            assertNotEquals(points, initial.path(), "固定村口不能阻止内部建筑的绕行");
            scene.assertClear(initial.path().subList(30, initial.path().size()));
        }
    }

    @Test
    void verticalSearchObstacleDoesNotExtendTheActualConstructionHeight() {
        var owner = new StructureOwnerKey(0L, "test:overhead-tower");
        var column = new BlockPos(0, 64, 0);
        var box = new OwnedStructureBox(owner, new BoundingBox(0, 64, 0, 0, 80, 0),
                Map.of(column.above(13), Blocks.OAK_PLANKS.defaultBlockState()));
        var connection = new StructureConnection(column.west(24), column.east(24));
        var snapshot = PlanningSnapshot.forRoute(connection, List.of(box)).forceVerticalOwner(owner);
        assertTrue(snapshot.blocks(column, 0), "绕行仍要避开曾经碰撞的整列");
        assertNull(snapshot.findConstructionCollision(0, 0, 63, 68, 63), "低层施工不应碰撞高处楼板");
        assertNotNull(snapshot.findConstructionCollision(0, 0, 63, 77, 63), "确实要挖到楼板时仍须避让");
    }

    @Test
    void saved1056TowerRejectsTwoRealColumnsAndAcceptsTheActualHeightDetour() throws Exception {
        com.google.gson.JsonObject fixture;
        try (var input = new java.io.InputStreamReader(new java.util.zip.GZIPInputStream(
                java.util.Objects.requireNonNull(getClass().getResourceAsStream(
                        "/construction/1056-tower-clearance.json.gz"))), java.nio.charset.StandardCharsets.UTF_8)) {
            fixture = com.google.gson.JsonParser.parseReader(input).getAsJsonObject();
        }
        var centers = new ArrayList<BlockPos>();
        var stations = new ArrayList<RoadSegmentPlacement>();
        var targets = new ArrayList<Integer>();
        for (int i = 0; i < fixture.getAsJsonArray("centers").size(); i++) {
            var center = position(fixture.getAsJsonArray("centers").get(i).getAsJsonArray());
            int target = fixture.getAsJsonArray("targetY").get(i).getAsInt();
            centers.add(center.atY(target));
            targets.add(target);
            var columns = new ArrayList<BlockPos>();
            fixture.getAsJsonArray("positions").get(i).getAsJsonArray().forEach(v -> columns.add(position(v.getAsJsonArray())));
            stations.add(new RoadSegmentPlacement(center, columns, true));
        }
        var blocks = new HashMap<BlockPos, BlockState>();
        fixture.getAsJsonArray("blocks").forEach(v -> {
            var row = v.getAsJsonArray();
            var block = net.minecraft.core.registries.BuiltInRegistries.BLOCK.get(
                    net.minecraft.resources.ResourceLocation.parse(row.get(3).getAsString()));
            blocks.put(position(row), block.defaultBlockState());
        });
        var heights = new HashMap<Long, Integer>();
        fixture.getAsJsonArray("columns").forEach(v -> {
            var row = v.getAsJsonArray();
            heights.put(AccurateHeightSample.key(row.get(0).getAsInt(), row.get(1).getAsInt()), row.get(4).getAsInt());
        });
        IntBinaryOperator height = (x, z) -> java.util.Objects.requireNonNull(
                heights.get(AccurateHeightSample.key(x, z)), "真实塔绕行不允许代填缺样");
        var bounds = new BoundingBox(1921, 212, -892, 1950, 255, -869);
        var span = new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL);
        try (var scene = new RepairScene(blocks, height, centers, bounds)) {
            var context = new RoadConstructionVolumePlanner.Context(null, height::applyAsInt, (x, z) -> false, null);
            var snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(scene.key);
            var original = new RoadData(5, 0, List.of(), List.of(), stations, List.of(span), targets, 1, 2);
            var collisions = new java.util.TreeSet<Integer>();
            assertTrue(RoadConstructionVolumePlanner.visit(original, context, volume -> {
                var collision = volume.kind() == RoadConstructionVolumePlanner.Kind.TUNNEL_FALLING_CAP
                        ? snapshot.findFallingCapCollision(volume.x(), volume.z(), volume.minY(), volume.maxY())
                        : snapshot.findConstructionCollision(volume.x(), volume.z(), volume.minY(), volume.maxY(), volume.villageMinY());
                if (collision != null) collisions.add(volume.segmentIndex() + 945);
                return true;
            }));
            assertEquals(Set.of(988, 990), collisions, "原先23站只有两站施工确实触及塔基");
            var repaired = scene.repair();
            assertNull(repaired.lastRejectedCenter());
            assertEquals(centers.getFirst(), repaired.path().getFirst());
            assertEquals(centers.getLast(), repaired.path().getLast());
            scene.assertClear(repaired.path());
            var path = PathPostProcessor.densifyStationGaps(repaired.path(), 2);
            var rebuilt = new RoadData(5, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(path, 5),
                    List.of(new RoadSpan(path.getFirst(), path.getLast(), SpanType.TUNNEL)),
                    path.stream().map(BlockPos::getY).toList(), 1, 2);
            assertTrue(RoadConstructionVolumePlanner.visit(rebuilt, context, volume ->
                    (volume.kind() == RoadConstructionVolumePlanner.Kind.TUNNEL_FALLING_CAP
                            ? snapshot.findFallingCapCollision(volume.x(), volume.z(), volume.minY(), volume.maxY())
                            : snapshot.findConstructionCollision(volume.x(), volume.z(), volume.minY(), volume.maxY(), volume.villageMinY())) == null),
                    "精确修复、补站和重建整幅之后仍须保护实际建筑");
        }
    }

    private static BlockPos position(com.google.gson.JsonArray row) {
        return new BlockPos(row.get(0).getAsInt(), row.get(1).getAsInt(), row.get(2).getAsInt());
    }

    @Test
    void surfaceWithoutAPathStillReachesTheTunnelCandidate() throws Exception {
        // 横墙贯穿整个搜索圆，地表无法绕开，下方仍保留可连续接回两端的通道。
        try (var scene = new RepairScene(wall(-40, 40, 64), 64)) {
            var requestsField = net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplingStats.class
                    .getDeclaredField("totalRequests");
            requestsField.setAccessible(true);
            var requests = (java.util.concurrent.atomic.AtomicLong) requestsField.get(null);
            long beforeRequests = requests.get();
            long beforeColumns = net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplingStats.getTotalBaseHeightSamples();
            var result = scene.repair();
            assertNull(result.lastRejectedCenter(), "地表无路不能跳过可用的隧道候选");
            assertNull(result.lastRejectionReason());
            assertEquals(-1, result.lastRejectedIndex());
            assertEquals(scene.path.getFirst(), result.path().getFirst());
            assertEquals(scene.path.getLast(), result.path().getLast());
            assertTrue(result.path().stream().anyMatch(position -> position.getY() < 58),
                    "路径应下穿墙体并为正式建筑净空留出高度");
            scene.assertClear(result.path());
            long computed = net.shiroha233.roadweaver.pathfinding.sampling.AccurateSamplingStats.getTotalBaseHeightSamples() - beforeColumns;
            long repeated = requests.get() - beforeRequests - computed;
            assertTrue(repeated < scene.path.size(),
                    "地表与隧道候选只允许接点核对重复请求，不能重新准备整个窗口，重复列=" + repeated);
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
    void endpointVillageWallIsActivelyDetouredBeforeFinalVolumeValidation() throws Exception {
        assertEndpointWallDetour("ctov:small/village_plains");
    }

    @Test
    void registeredBarnWallIsActivelyDetouredBeforeFinalVolumeValidation() throws Exception {
        assertEndpointWallDetour("mvs:barn");
    }

    private static void assertEndpointWallDetour(String structureId) throws Exception {
        try (var scene = new RepairScene(wall(-2, 2, 64), 64)) {
            var snapshot = scene.asEndpoint(structureId);
            assertFalse(StructureAvoidanceService.forceVerticalObstacle(
                    scene.level, scene.connection, snapshot.boxes().iterator().next().owner()),
                    "入口竖向投影没有变化，不能据此重复同一轮局修");
            var repaired = scene.repair();
            assertNull(repaired.lastRejectedCenter());
            assertNotEquals(scene.path, repaired.path(), "端点实墙必须在局修中主动避开");
            scene.assertClear(repaired.path());
            var path = PathPostProcessor.densifyStationGaps(repaired.path(), 2);
            var road = new RoadData(5, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(path, 5),
                    List.of(), path.stream().map(BlockPos::getY).toList(), 1, 2);
            var context = new RoadConstructionVolumePlanner.Context(null, (x, z) -> 64, (x, z) -> false, null);
            assertTrue(RoadConstructionVolumePlanner.visit(road, context, volume ->
                    snapshot.findConstructionCollision(volume.x(), volume.z(), volume.minY(), volume.maxY(),
                            volume.villageMinY()) == null), "绕行后完整路幅须通过相同端点的实际施工体积检查");
        }
    }

    @Test
    void verticalRetryReportsOnlyActualObstacleChanges() throws Exception {
        try (var scene = new RepairScene(wall(-2, 2, 64), 64)) {
            var snapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(scene.key);
            var owner = snapshot.boxes().iterator().next().owner();
            assertTrue(StructureAvoidanceService.forceVerticalObstacle(scene.level, scene.connection, owner));
            assertFalse(StructureAvoidanceService.forceVerticalObstacle(scene.level, scene.connection, owner),
                    "已生效的同一投影不能再次领取结构重搜");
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
            this(blocks, (x, z) -> terrainY, java.util.stream.IntStream.rangeClosed(-24, 24)
                    .mapToObj(x -> new BlockPos(x, 64, 0)).toList(), new BoundingBox(0, -64, -40, 0, 80, 40));
            try (var ignored = StructureAvoidanceService.activatePlanningSnapshot(level, connection, 3)) {
                assertTrue(StructureAvoidanceService.shouldAvoidPlanning(new BlockPos(0, 64, 0), 3),
                        "输入必须确实命中正式结构体积");
            }
        }

        RepairScene(Map<BlockPos, BlockState> blocks, IntBinaryOperator terrain, List<BlockPos> centers,
                BoundingBox bounds) throws ReflectiveOperationException {
            path.addAll(centers);
            level = allocate(RepairLevel.class);
            sampler = sampler(terrain);
            connection = new StructureConnection(path.getFirst(), path.getLast());
            key = StructureAvoidanceService.routeKey(level, connection);
            ConfigService.get().roadAppearance().setRoadWidth(5);
            // 已有快照直接绑定到正式路线键，离线回归不请求世界预测或区块生成。
            ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(false);
            var box = new OwnedStructureBox(new StructureOwnerKey(0L, "test:repair-wall"),
                    bounds, blocks);
            var snapshot = PlanningSnapshot.forRoute(connection, List.of(box), Set.of(), Set.of(), Set.of());
            previous = StructureAvoidanceCache.PLANNING_SNAPSHOTS.put(key, snapshot);
        }

        StructureRepair.ExactStructureRepairOutcome repair() {
            return StructureRepair.repairStructureIntersectionsAtExactClearanceDetailed(
                    path, level, sampler, new PathfindingCostConfig(), connection, 32);
        }

        PlanningSnapshot asEndpoint(String structureId) {
            var owner = new StructureOwnerKey(new ChunkPos(connection.from()).toLong(), structureId);
            var boxes = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(key).boxes().stream()
                    .map(piece -> new OwnedStructureBox(owner, piece.box(), piece.occupancy())).toList();
            var owners = EndpointOwnerResolver.resolveEndpointOwnersFromInfos(connection, List.of(
                    new StructureInfo(connection.from(), structureId),
                    new StructureInfo(connection.to(), "test:destination")), boxes);
            assertTrue(owners.contains(owner));
            var snapshot = PlanningSnapshot.forRoute(connection, boxes, Set.of(), Set.of(), owners);
            StructureAvoidanceCache.PLANNING_SNAPSHOTS.put(key, snapshot);
            return snapshot;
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

    private static AccurateHeightSampler sampler(IntBinaryOperator terrain) throws ReflectiveOperationException {
        var backend = new AccurateHeightBackend() {
            @Override public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
                throw new AssertionError("局部修复应按列采样");
            }
            @Override public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
                var samples = new HashMap<Long, AccurateHeightSample>();
                for (var position : positions) {
                    int terrainY = terrain.applyAsInt(position.getX(), position.getZ());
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
