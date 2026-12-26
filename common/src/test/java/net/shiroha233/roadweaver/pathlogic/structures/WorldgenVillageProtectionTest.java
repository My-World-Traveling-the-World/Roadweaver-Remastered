package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 施工时用已解码的模板验证村口占地，区块查询和挖填快照必须认出同一处建筑。 */
class WorldgenVillageProtectionTest {
    @Test
    void constructionBatchKeepsBothSidesOfSharedPiecesAndPreviousEvidence() {
        long west = ChunkPos.asLong(-1, 12);
        long east = ChunkPos.asLong(0, 12);
        var owner = new StructureOwnerKey(west, "test:village");
        var left = new OwnedStructureBox(owner, new BoundingBox(-3, 62, 192, -2, 64, 194));
        var across = new OwnedStructureBox(owner, new BoundingBox(-1, 62, 192, 1, 64, 194));
        var right = new OwnedStructureBox(owner, new BoundingBox(2, 62, 192, 4, 64, 194));
        var cache = StructureAvoidanceCache.CHUNK_BBOX_CACHE;
        var previousWest = cache.remove(west);
        var previousEast = cache.remove(east);
        try {
            StructureAvoidanceService.mergeConstructionBoxes(west, List.of(left));
            StructureAvoidanceService.indexConstructionBoxes(List.of(across, right, across));
            var restored = cache.get(east);
            assertEquals(Set.of(left, across), cache.get(west).boxes);
            assertEquals(Set.of(right, across), restored.boxes);
            StructureAvoidanceService.indexConstructionBoxes(List.of(right, across));
            assertSame(restored, cache.get(east), "重复发布同一批结构片应复用已确认的区块集合");
        } finally {
            if (previousWest == null) cache.remove(west);
            else cache.put(west, previousWest);
            if (previousEast == null) cache.remove(east);
            else cache.put(east, previousEast);
        }
    }

    @Test
    void constructionChecksTheActualSanctuaryColumnInsteadOfItsChunkCenter() {
        var sanctuary = net.minecraft.core.Holder.Reference.createStandAlone(
                new net.minecraft.core.HolderOwner<net.minecraft.world.level.biome.Biome>() {},
                ResourceKey.create(net.minecraft.core.registries.Registries.BIOME,
                        net.minecraft.resources.ResourceLocation.fromNamespaceAndPath(
                                "plaincraft_erdtree_sanctuary", "test")));
        var ordinary = net.minecraft.core.Holder.Reference.createStandAlone(
                new net.minecraft.core.HolderOwner<net.minecraft.world.level.biome.Biome>() {},
                net.minecraft.world.level.biome.Biomes.PLAINS);
        for (int protectedX : List.of(0, 8)) {
            var world = (net.minecraft.world.level.WorldGenLevel) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[]{net.minecraft.world.level.WorldGenLevel.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getLevel" -> null;
                        case "getBiome" -> (((BlockPos) args[0]).getX() >> 2) == (protectedX >> 2) ? sanctuary : ordinary;
                        case "getBlockState" -> Blocks.AIR.defaultBlockState();
                        default -> throw new AssertionError("未声明的世界访问 " + method.getName());
                    });
            assertTrue(net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety.isProtectedColumn(
                    world, new BlockPos(protectedX, 80, 1)));
            assertFalse(net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety.isProtectedColumn(
                    world, new BlockPos(5, 80, 1)), "同块内另一普通群系列允许施工");
        }
    }

    @Test
    void unknownStructureSnapshotDoesNotBlockWorldgenDecoration() throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var level = (TestLevel) ((sun.misc.Unsafe) field.get(null)).allocateInstance(TestLevel.class);
        var position = new BlockPos(32, 70, -16);
        long chunk = new ChunkPos(position).toLong();
        ChunkEntry previous = StructureAvoidanceCache.CHUNK_BBOX_CACHE.remove(chunk);
        boolean enabled = ConfigService.get().structureAvoidanceEnabled();
        try {
            ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(true);
            assertFalse(WorldgenAvoidance.shouldAvoid(level, position),
                    "未准备结构快照时不能让装饰暂时阻断道路区域");
            assertSame(ChunkEntry.UNREADY, StructureAvoidanceCache.CHUNK_BBOX_CACHE.get(chunk));
            var owner = new StructureOwnerKey(chunk, "test:tower");
            var piece = new OwnedStructureBox(owner, BoundingBox.fromCorners(position, position),
                    Map.of(position, Blocks.STONE_BRICKS.defaultBlockState()));
            StructureAvoidanceService.indexConstructionBoxes(List.of(piece));
            StructureAvoidanceService.mergeConstructionBoxes(chunk, List.of());
            assertTrue(WorldgenAvoidance.shouldAvoid(level, position), "迟到的空预加载不能擦掉塔楼");
            assertFalse(WorldgenAvoidance.shouldAvoid(level, position.east()));
        } finally {
            ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(enabled);
            if (previous == null) StructureAvoidanceCache.CHUNK_BBOX_CACHE.remove(chunk);
            else StructureAvoidanceCache.CHUNK_BBOX_CACHE.put(chunk, previous);
        }
    }

    @Test
    void pendingChunkStillProtectsVerifiedVillageTemplateAtTheRightHeight() throws Exception {
        var wall = new BlockPos(34, 71, -12);
        var village = new StructureOwnerKey(new ChunkPos(wall).toLong(), "minecraft:village_plains");
        try (var scene = new Scene(village, wall, Map.of(wall, Blocks.STONE_BRICKS.defaultBlockState()))) {
            StructureAvoidanceCache.CHUNK_BBOX_CACHE.remove(scene.chunk);
            assertTrue(WorldgenAvoidance.shouldAvoidConstruction(scene.level, wall.below(), scene.road));
            scene.assertProtected(wall, true);
            scene.assertProtected(wall.below(), false);
            assertFalse(WorldgenAvoidance.shouldAvoidConstruction(scene.level, wall.east(), scene.road));
        }
    }

    @Test
    void readyEmptyOrPartialChunkCannotEraseVerifiedTemplateVoxels() throws Exception {
        var wall = new BlockPos(34, 71, -12);
        var village = new StructureOwnerKey(new ChunkPos(wall).toLong(), "minecraft:village_plains");
        try (var scene = new Scene(village, wall, Map.of(wall, Blocks.STONE_BRICKS.defaultBlockState()))) {
            for (var pieces : List.of(Set.<OwnedStructureBox>of(), Set.of(new OwnedStructureBox(
                    village, BoundingBox.fromCorners(wall.east(4), wall.east(4)),
                    Map.of(wall.east(4), Blocks.STONE_BRICKS.defaultBlockState()))))) {
                StructureAvoidanceCache.CHUNK_BBOX_CACHE.put(scene.chunk, new ChunkEntry(pieces, true));
                scene.assertProtected(wall, true);
                scene.assertProtected(wall.below(), false);
                scene.assertProtected(wall.south(), false);
            }
        }
    }

    @Test
    void savedVillageFenceEaveAndWindowRemainProtectedAtEndpoint() throws Exception {
        // 09278 沙滩村第90片的丛林木栅栏由处理器换为相同连接方向的椰木栅栏。
        var fence = new BlockPos(-1651, 64, 1213);
        var beach = new StructureOwnerKey(ChunkPos.asLong(-102, 72), "ctov:medium/village_beach");
        var fenceState = Blocks.JUNGLE_FENCE.defaultBlockState()
                .setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.WEST, true);
        try (var scene = new Scene(beach, fence, Map.of(fence, fenceState))) {
            scene.assertProtected(fence, true);
            scene.assertProtected(fence.south(), false);
            assertTrue(WorldgenAvoidance.shouldAvoidConstruction(scene.level, fence.below(), scene.road));
        }
        // 城堡村第117片以 (1866,171,414) 为原点，模板楼梯旋转后朝西。
        var eave = new BlockPos(7, 5, 10).rotate(Rotation.CLOCKWISE_180).offset(1866, 171, 414);
        var stairs = Blocks.SPRUCE_STAIRS.defaultBlockState().setValue(BlockStateProperties.HALF, Half.TOP)
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST).rotate(Rotation.CLOCKWISE_180);
        var fort = new StructureOwnerKey(ChunkPos.asLong(115, 29), "ctov:medium/village_plains_fortified");
        try (var scene = new Scene(fort, eave, Map.of(eave, stairs))) {
            scene.assertProtected(new BlockPos(1859, 176, 404), true);
            scene.assertProtected(eave.below(), false);
            assertTrue(WorldgenAvoidance.shouldAvoidPrepared(scene.level, eave.below(6), scene.road));
            assertFalse(WorldgenAvoidance.shouldAvoidPrepared(scene.level, eave.below(7), scene.road));
        }
        var alpine = new StructureOwnerKey(ChunkPos.asLong(133, -83), "ctov:small/village_mountain_alpine");
        var pane = new BlockPos(5, 2, 1).rotate(Rotation.CLOCKWISE_180).offset(2149, 291, -1283);
        var glass = Blocks.GLASS_PANE.defaultBlockState()
                .setValue(BlockStateProperties.EAST, true).setValue(BlockStateProperties.WEST, true);
        try (var scene = new Scene(alpine, pane, Map.of(pane, glass))) {
            scene.assertProtected(new BlockPos(2144, 293, -1284), true);
            scene.assertProtected(pane.south(), false);
        }
    }

    @Test
    void villagePathIsKeptButLooseCoverAndEmptyBoxesDoNotBlockTheApproach() throws Exception {
        var path = new BlockPos(1073, 67, -1158);
        var village = new StructureOwnerKey(ChunkPos.asLong(66, -75), "minecraft:village_plains");
        try (var scene = new Scene(village, path, Map.of(path, Blocks.DIRT_PATH.defaultBlockState(),
                path.south().above(), Blocks.SHORT_GRASS.defaultBlockState(),
                path.south(2).above(), Blocks.SNOW.defaultBlockState(),
                path.south(3), Blocks.GRAVEL.defaultBlockState()))) {
            scene.assertProtected(path, true);
            scene.assertProtected(path.above(), false);
            scene.assertProtected(path.south().above(), false);
            scene.assertProtected(path.south(2).above(), false);
            scene.assertProtected(path.south(3), false);
            assertFalse(WorldgenAvoidance.shouldAvoidPrepared(scene.level, path.south().above(), scene.road));
        }
    }

    @Test
    void looseTorchesDoNotProtectTheRoadButTheirSupportsAndContainersStillDo() throws Exception {
        var torch = new BlockPos(1073, 68, -1158);
        var owner = new StructureOwnerKey(ChunkPos.asLong(66, -75), "minecraft:village_plains");
        try (var scene = new Scene(owner, torch, Map.of(
                torch, Blocks.TORCH.defaultBlockState(),
                torch.east(), Blocks.SOUL_WALL_TORCH.defaultBlockState(),
                torch.below(), Blocks.COBBLESTONE_WALL.defaultBlockState(),
                torch.west(), Blocks.CHEST.defaultBlockState()))) {
            scene.assertProtected(torch, false);
            scene.assertProtected(torch.east(), false);
            scene.assertProtected(torch.below(), true);
            scene.assertProtected(torch.west(), true);
        }
    }

    @Test
    void actualPaverPreservesEndpointVillagePathInNaturalAndArtificialRoads() throws Exception {
        var floor = new BlockPos(1073, 67, -1158);
        var owner = new StructureOwnerKey(ChunkPos.asLong(66, -75), "minecraft:village_plains");
        for (int roadType : List.of(0, 1)) {
            for (boolean halfStep : List.of(false, true)) {
                try (var scene = new Scene(owner, floor, Map.of(floor, Blocks.DIRT_PATH.defaultBlockState()))) {
                    var writes = new java.util.HashMap<BlockPos, BlockState>();
                    var biome = net.minecraft.core.Holder.direct(
                            new net.minecraft.world.level.biome.Biome.BiomeBuilder()
                                    .hasPrecipitation(true).temperature(0.8F).downfall(0.4F)
                                    .specialEffects(new net.minecraft.world.level.biome.BiomeSpecialEffects.Builder()
                                            .fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                                    .mobSpawnSettings(net.minecraft.world.level.biome.MobSpawnSettings.EMPTY)
                                    .generationSettings(net.minecraft.world.level.biome.BiomeGenerationSettings.EMPTY).build());
                    var world = (net.minecraft.world.level.WorldGenLevel) java.lang.reflect.Proxy.newProxyInstance(
                            getClass().getClassLoader(), new Class<?>[]{net.minecraft.world.level.WorldGenLevel.class},
                            (proxy, method, args) -> switch (method.getName()) {
                                case "getLevel" -> scene.level;
                                case "getBiome" -> biome;
                                case "getMinBuildHeight" -> -64;
                                case "getMaxBuildHeight" -> 320;
                                case "getSeaLevel" -> 63;
                                case "hasChunk" -> true;
                                case "getFluidState" -> net.minecraft.world.level.material.Fluids.EMPTY.defaultFluidState();
                                case "getHeight" -> floor.getY() + 1;
                                case "getBlockState" -> writes.getOrDefault(args[0],
                                        floor.equals(args[0]) ? Blocks.DIRT_PATH.defaultBlockState() : Blocks.AIR.defaultBlockState());
                                case "isEmptyBlock" -> !floor.equals(args[0]) && !writes.containsKey(args[0]);
                                case "setBlock" -> { writes.put(((BlockPos) args[0]).immutable(), (BlockState) args[1]); yield true; }
                                default -> throw new AssertionError("未声明的世界访问 " + method.getName());
                            });
                    var surface = floor.above();
                    var refusals = new java.util.HashMap<Integer, String>();
                    var segment = new net.shiroha233.roadweaver.core.model.RoadSegmentPlacement(surface, List.of(surface));
                    var grade = new net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.SegmentGrade(
                            new int[]{surface.getY()}, new int[]{surface.getY()}, false, true, halfStep);
                    var road = new RoadData(1, roadType, List.of(), List.of(), List.of(segment), List.of(),
                            List.of(surface.getY()), scene.road.ownerA2dKey(), scene.road.ownerB2dKey());
                    var request = new net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.PaveRequest(
                            road, segment, 0, List.of(surface), new int[]{surface.getY()}, grade, roadType,
                            List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()),
                            net.minecraft.util.RandomSource.create(1), new net.shiroha233.roadweaver.config.ModConfig(),
                            refusals, false, false, null);
                    assertTrue(net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver.paveSegment(world, request), refusals::toString);
                    assertFalse(writes.containsKey(floor), "村道保持原高程与材质");
                }
            }
        }
    }

    @Test
    void nonVillageEndpointRetainsItsAccessExemption() throws Exception {
        var pos = new BlockPos(0, 65, 0);
        var owner = new StructureOwnerKey(0L, "test:road_stop");
        try (var scene = new Scene(owner, pos, Map.of(pos, Blocks.STONE_BRICKS.defaultBlockState()))) {
            scene.assertProtected(pos, false);
            assertTrue(WorldgenAvoidance.shouldAvoidPreparedExact(scene.level, pos, null),
                    "无端点归属的道路仍要避开此处建筑");
        }
    }

    /** 只提供维度和种子，任何区块加载都超出本测试的只读缓存范围。 */
    private static final class TestLevel extends ServerLevel {
        private TestLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public long getSeed() { return 9278L; }
    }

    private static final class Scene implements AutoCloseable {
        final TestLevel level;
        final RoadData road;
        private final long chunk;
        private final RouteKey route;
        private final boolean enabled = ConfigService.get().structureAvoidanceEnabled();
        private final ChunkEntry previousChunk;
        private final PlanningSnapshot previousSnapshot;
        private final Set<StructureOwnerKey> previousOwners;

        Scene(StructureOwnerKey owner, BlockPos pos, Map<BlockPos, BlockState> states) throws Exception {
            var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            level = (TestLevel) ((sun.misc.Unsafe) field.get(null)).allocateInstance(TestLevel.class);
            var connection = new StructureConnection(new ChunkPos(owner.startChunkKey()).getWorldPosition(), pos.east(100));
            road = new RoadData(3, 0, List.of(), List.of(), List.of(), List.of(), List.of(),
                    PlanningUtils.pos2dKey(connection.from()), PlanningUtils.pos2dKey(connection.to()));
            var box = BoundingBox.fromCorners(pos.offset(-8, -8, -8), pos.offset(8, 8, 8));
            var pieces = Set.of(new OwnedStructureBox(owner, box), new OwnedStructureBox(owner, box, states));
            var snapshot = PlanningSnapshot.forRoute(connection, List.copyOf(pieces), Set.of(), Set.of(), Set.of(owner));
            route = StructureAvoidanceService.routeKey(level, road);
            chunk = new ChunkPos(pos).toLong();
            previousOwners = StructureAvoidanceCache.ROUTE_ENDPOINT_OWNERS.get(route);
            previousSnapshot = StructureAvoidanceCache.PLANNING_SNAPSHOTS.put(route, snapshot);
            previousChunk = StructureAvoidanceCache.CHUNK_BBOX_CACHE.put(chunk, new ChunkEntry(pieces, true));
            ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(true);
        }

        void assertProtected(BlockPos pos, boolean expected) {
            assertEquals(expected, WorldgenAvoidance.shouldAvoidPreparedExact(level, pos, road), "精确落块 " + pos);
            assertEquals(expected, WorldgenAvoidance.isVerifiedPreparedStructureBlock(level, pos, road), "路基挖填 " + pos);
        }

        @Override public void close() {
            StructureAvoidanceCache.CHUNK_BBOX_CACHE.compute(chunk, (key, current) -> previousChunk);
            StructureAvoidanceCache.PLANNING_SNAPSHOTS.compute(route, (key, current) -> previousSnapshot);
            StructureAvoidanceCache.ROUTE_ENDPOINT_OWNERS.compute(route, (key, current) -> previousOwners);
            ConfigService.get().structurePrediction().setStructureAvoidanceEnabled(enabled);
        }
    }
}
