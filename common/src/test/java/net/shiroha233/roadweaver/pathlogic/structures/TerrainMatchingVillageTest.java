/* 文件职责：通过真实池元素和规划快照复核地形匹配村道、局部村界及其建筑保护。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import com.mojang.datafixers.util.Either;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntBinaryOperator;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.Level;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.pools.SinglePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool.Projection;
import net.minecraft.world.level.levelgen.structure.templatesystem.LiquidSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessorList;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.shiroha233.roadweaver.compat.SinglePoolElementTemplateAccess;
import net.shiroha233.roadweaver.compat.StructureTemplatePaletteAccess;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TerrainMatchingVillageTest {
    @Test
    void matchingStreetKeepsEmptyColumnsAndHeadroomFree() throws Exception {
        try (var scene = new Scene((x, z) -> 64)) {
            var road = scene.piece(Map.of(BlockPos.ZERO, Blocks.DIRT_PATH.defaultBlockState(),
                    new BlockPos(4, 0, 0), Blocks.DIRT_PATH.defaultBlockState()), Rotation.NONE);
            assertFalse(road.intersects(2, 0, 64, 64, 0), "模板中间空列不能由整片保守盒填满");
            assertFalse(road.intersects(0, 0, 64, 68, 0), "土径上方保留通行净空");
            assertTrue(road.intersectsSolid(0, 0, 63, 63), "原有土径仍按实体保护");
            assertTrue(road.occupancy().isVillagePath(0, 63, 0));
        }
    }

    @Test
    void matchingProjectionUsesEachRotatedColumnAndKeepsRealWalls() throws Exception {
        try (var scene = new Scene((x, z) -> z == 0 ? 70 : 55)) {
            var road = scene.piece(Map.of(BlockPos.ZERO, Blocks.DIRT_PATH.defaultBlockState(),
                    new BlockPos(4, 0, 0), Blocks.DIRT_PATH.defaultBlockState(),
                    new BlockPos(4, 1, 0), Blocks.STONE_BRICKS.defaultBlockState()), Rotation.CLOCKWISE_90);
            assertTrue(road.occupancy().isVillagePath(0, 69, 0));
            assertTrue(road.occupancy().isVillagePath(0, 54, 4));
            assertTrue(road.intersectsSolid(0, 4, 55, 55), "随坡下移后墙体仍受保护");
            var snapshot = PlanningSnapshot.forRoute(new StructureConnection(
                    new BlockPos(-50, 0, 0), new BlockPos(50, 0, 0)), List.of(road),
                    Set.of(), Set.of(), Set.of());
            assertNotNull(snapshot.findConstructionCollision(0, 4, 55, 55, 55));
            assertFalse(road.intersectsSolid(0, 4, 64, 64), "固定模板旧高度不再产生幽灵墙");
            assertEquals(2, scene.columns.get(), "每个实际模板列只补采一次");
        }
    }

    @Test
    void villageConnectorFindsAProjectedPathOutsideItsOriginalVerticalBox() throws Exception {
        try (var scene = new Scene((x, z) -> 70)) {
            var path = scene.piece(Map.of(BlockPos.ZERO, Blocks.DIRT_PATH.defaultBlockState()), Rotation.NONE);
            var connection = new StructureConnection(BlockPos.ZERO, new BlockPos(0, 0, 40));
            var snapshot = PlanningSnapshot.forRoute(connection, List.of(path), Set.of(), Set.of(), Set.of(path.owner()));
            var centers = IntStream.range(8, 20).mapToObj(z -> new BlockPos(0, 70, z)).toList();
            var segments = PathPostProcessor.rasterizeStations(centers, 3);
            var road = new RoadData(3, 0, List.of(), List.of(), segments, List.of(),
                    java.util.Collections.nCopies(12, 70), 121L, 122L);
            var connected = VillagePathConnector.connect(road, connection, false, snapshot,
                    (x, z) -> 70, (x, z) -> Water.dry(),
                    candidate -> RoadDataValidator.validateForPublication(candidate).valid());
            assertEquals(19, connected.roadSegmentList().size());
            assertEquals(new BlockPos(0, 70, 1), connected.roadSegmentList().getFirst().middlePos());
        }
    }

    @Test
    void vanillaPlainsStreetUsesItsProjectedFloorWithoutAnAirWall() throws Exception {
        String resource = "/data/minecraft/structure/village/plains/streets/straight_01.nbt";
        try (var scene = new Scene((x, z) -> 72);
             var stream = getClass().getResourceAsStream(resource)) {
            assertNotNull(stream, resource);
            var source = new StructureTemplate();
            source.load(BuiltInRegistries.BLOCK.asLookup(),
                    NbtIo.readCompressed(stream, NbtAccounter.unlimitedHeap()));
            var sourceBlocks = source.filterBlocks(BlockPos.ZERO, new StructurePlaceSettings(), Blocks.DIRT_PATH);
            assertFalse(sourceBlocks.isEmpty());
            var palette = new PaletteTemplate(sourceBlocks);
            var occupancy = new PieceOccupancy(() -> palette, new BlockPos(1056, 64, -1200),
                    Mirror.NONE, Rotation.NONE, BlockPos.ZERO, true, List.of(),
                    columns -> scene.sampler.sampleValidationColumns(columns, ignored -> {}).samples());
            var block = sourceBlocks.getFirst();
            int floor = 71 + block.pos().getY();
            int x = 1056 + block.pos().getX(), z = -1200 + block.pos().getZ();
            assertTrue(occupancy.isVillagePath(x, floor, z), "1056 村庄原版路片按天然地表投影");
            assertFalse(occupancy.intersects(x, z, floor + 1, floor + 3, 0));
            assertTrue(occupancy.intersectsSolid(x, z, floor, floor));
        }
    }

    @Test
    void missingProjectionColumnsStayRetryableAndCannotEraseTheBuilding() throws Exception {
        var attempts = new AtomicInteger();
        var template = new PaletteTemplate(List.of(new StructureTemplate.StructureBlockInfo(
                BlockPos.ZERO, Blocks.STONE_BRICKS.defaultBlockState(), null)));
        var occupancy = new PieceOccupancy(() -> template, new BlockPos(0, 64, 0),
                Mirror.NONE, Rotation.NONE, BlockPos.ZERO, true, List.of(), columns -> {
                    if (attempts.getAndIncrement() == 0) return Map.of();
                    return Map.of(AccurateHeightSample.key(0, 0), new AccurateHeightSample(70, 70, 70));
                });
        assertThrows(PlanningSnapshotUnavailableException.class, () -> occupancy.intersectsSolid(0, 0, 69, 69));
        assertTrue(occupancy.intersectsSolid(0, 0, 69, 69));
        assertEquals(2, attempts.get());
    }

    @Test
    void projectedFallingCapAndOuterTrimUseTheirActualHeightsAndLocalBounds() throws Exception {
        try (var scene = new Scene((x, z) -> 70)) {
            var cap = scene.piece(Map.of(BlockPos.ZERO, Blocks.GRAVEL.defaultBlockState()), Rotation.NONE);
            var connection = new StructureConnection(new BlockPos(-50, 0, 0), new BlockPos(50, 0, 0));
            var snapshot = PlanningSnapshot.forRoute(connection, List.of(cap), Set.of(), Set.of(), Set.of());
            assertSame(cap, snapshot.findFallingCapCollision(0, 0, 69, 69));
            assertNull(snapshot.findFallingCapCollision(0, 0, 64, 64));
            assertTrue(snapshot.insideAnyStructureBox(0, 0, 69, 69));
            assertFalse(snapshot.insideAnyStructureBox(0, 0, 64, 64));

            var villageConnection = new StructureConnection(new BlockPos(2, 0, 2), new BlockPos(40, 0, 40));
            var road = IntStream.rangeClosed(5, 30).mapToObj(i -> new BlockPos(i, 65, i))
                    .map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
            var trimmed = StructureRoadOffsetService.trimPathNearStructure(scene.level, road,
                    villageConnection.from(), villageConnection.to(), true, village(true));
            assertEquals(road, trimmed, "正式外层裁线不得把局部村口再次裁到聚合盒外");
            var elevated = IntStream.rangeClosed(2, 30).mapToObj(i -> new BlockPos(i, 110, i))
                    .map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
            assertEquals(elevated, village(true).stopAtVillageBuilding(villageConnection, elevated));
            assertEquals(elevated, StructureRoadOffsetService.trimPathNearStructure(scene.level, elevated,
                    villageConnection.from(), villageConnection.to(), true, village(true)),
                    "已有村庄证据但竖向错层时，外层不能再次按元数据盒裁线");
        }
    }

    @Test
    void concaveVillageKeepsOwnershipButDoesNotClipItsEmptyCorner() {
        var snapshot = village(false);
        assertNotNull(snapshot.villageOwnerAt(15, 15), "归属元数据仍保留整村聚合范围");
        assertArrayEquals(new boolean[]{false, true, false}, snapshot.passThroughVillageGapMask(List.of(
                new BlockPos(15, 65, 15), new BlockPos(2, 65, 12), new BlockPos(2, 110, 12))));
    }

    @Test
    void villageApproachStopsAtTheLocalArmInBothDirections() {
        var connection = new StructureConnection(new BlockPos(2, 0, 2), new BlockPos(40, 0, 40));
        var centers = IntStream.rangeClosed(2, 30).mapToObj(i -> new BlockPos(i, 65, i)).toList();
        var road = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var snapshot = village(true);
        var clipped = snapshot.stopAtVillageBuilding(connection, road);
        assertNotNull(clipped);
        assertEquals(new BlockPos(5, 65, 5), clipped.getFirst().middlePos(),
                "村庄凹角空地已经离开局部建筑片，不能继续裁到整村大盒之外");
        assertEquals(clipped.reversed(), snapshot.stopAtVillageBuilding(connection, road.reversed()));
    }

    private static PlanningSnapshot village(boolean endpoint) {
        var owner = new StructureOwnerKey(0L, "minecraft:village_plains");
        var first = new OwnedStructureBox(owner, new BoundingBox(0, 64, 0, 4, 68, 20),
                Map.of(new BlockPos(0, 64, 0), Blocks.STONE_BRICKS.defaultBlockState(),
                        new BlockPos(4, 68, 20), Blocks.STONE_BRICKS.defaultBlockState()));
        var second = new OwnedStructureBox(owner, new BoundingBox(0, 64, 0, 20, 68, 4),
                Map.of(new BlockPos(0, 64, 0), Blocks.STONE_BRICKS.defaultBlockState(),
                        new BlockPos(20, 68, 4), Blocks.STONE_BRICKS.defaultBlockState()));
        return PlanningSnapshot.forRoute(new StructureConnection(new BlockPos(2, 0, 2), new BlockPos(40, 0, 40)),
                List.of(first, second), Set.of(), Set.of(), endpoint ? Set.of(owner) : Set.of());
    }

    /** 测试只替换天然高度后端，池元素、模板解析和碰撞查询均使用正式实现。 */
    private static final class Scene implements AutoCloseable {
        private final ServerLevel level;
        private final Map<ServerLevel, AccurateHeightSampler> shared;
        private final AccurateHeightSampler sampler;
        private final AtomicInteger columns = new AtomicInteger();

        @SuppressWarnings("unchecked")
        Scene(IntBinaryOperator surface) throws Exception {
            var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            level = (ServerLevel) ((sun.misc.Unsafe) unsafeField.get(null)).allocateInstance(TestLevel.class);
            var backend = new AccurateHeightBackend() {
                @Override public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> chunks) {
                    throw new AssertionError("只允许模板实际列补采");
                }
                @Override public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
                    var result = new HashMap<Long, AccurateHeightSample>();
                    for (var p : positions) {
                        int y = surface.applyAsInt(p.getX(), p.getZ());
                        result.put(AccurateHeightSample.key(p.getX(), p.getZ()), new AccurateHeightSample(y, y, y));
                    }
                    columns.addAndGet(result.size());
                    return result;
                }
                @Override public String backendName() { return "matching-village-columns"; }
            };
            var constructor = AccurateHeightSampler.class.getDeclaredConstructor(ServerLevel.class, AccurateHeightBackend.class);
            constructor.setAccessible(true);
            sampler = constructor.newInstance(level, backend);
            var sharedField = AccurateHeightSampler.class.getDeclaredField("SHARED_SAMPLERS");
            sharedField.setAccessible(true);
            shared = (Map<ServerLevel, AccurateHeightSampler>) sharedField.get(null);
            synchronized (shared) { shared.put(level, sampler); }
        }

        OwnedStructureBox piece(Map<BlockPos, BlockState> blocks, Rotation rotation) throws Exception {
            var template = new PaletteTemplate(blocks.entrySet().stream()
                    .map(e -> new StructureTemplate.StructureBlockInfo(e.getKey(), e.getValue(), null)).toList());
            var origin = new BlockPos(0, 64, 0);
            var bounds = new BoundingBox(-4, 64, -4, 4, 65, 4);
            var piece = new PoolElementStructurePiece(null, new Element(template), origin, 0, rotation,
                    bounds, LiquidSettings.APPLY_WATERLOGGING);
            return new OwnedStructureBox(new StructureOwnerKey(0L, "minecraft:village_plains"),
                    bounds, PieceOccupancy.forPiece(level, piece));
        }

        @Override public void close() {
            synchronized (shared) { shared.remove(level, sampler); }
        }
    }

    private static final class Element extends SinglePoolElement implements SinglePoolElementTemplateAccess {
        private final StructureTemplate source;
        Element(StructureTemplate source) {
            super(Either.right(source), Holder.direct(new StructureProcessorList(List.of())),
                    Projection.TERRAIN_MATCHING, Optional.empty());
            this.source = source;
        }
        @Override public StructureTemplate roadweaver$getTemplate(StructureTemplateManager manager) { return source; }
    }

    private static final class PaletteTemplate extends StructureTemplate implements StructureTemplatePaletteAccess {
        private final List<Palette> palettes;
        PaletteTemplate(List<StructureBlockInfo> blocks) throws Exception {
            var constructor = Palette.class.getDeclaredConstructor(List.class);
            constructor.setAccessible(true);
            palettes = List.of(constructor.newInstance(blocks));
        }
        @Override public List<Palette> roadweaver$getPalettes() { return palettes; }
    }

    private static final class TestLevel extends ServerLevel {
        private TestLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public int getSeaLevel() { return 63; }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public long getSeed() { return 1056L; }
        @Override public StructureTemplateManager getStructureManager() { return null; }
    }
}
