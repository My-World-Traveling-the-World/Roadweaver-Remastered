/* 文件职责：核对端点附近结构的惰性解码、拼图落块占地与村道路面识别。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import net.shiroha233.roadweaver.compat.StructureTemplatePaletteAccess;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EndpointVillageLazyVerificationTest {
    @Test
    void completedDistanceSkipsRemainingHousesButStillChecksTiedVillages() throws Exception {
        var lamp = villageJigsaws("plains_lamp_1");
        var decoded = new AtomicInteger();
        Supplier<StructureTemplate> probe = () -> {
            decoded.incrementAndGet();
            return lamp;
        };
        var owner = new StructureOwnerKey(1L, "minecraft:village_plains");
        var other = new StructureOwnerKey(2L, "minecraft:village_plains");
        var houses = new java.util.ArrayList<OwnedStructureBox>();
        for (int x = 3; x < 131; x++) houses.add(lazyHouse(owner, x, probe));
        var inferred = EndpointOwnerResolver.inferNearbyEndpointOwner(BlockPos.ZERO, houses);
        assertEquals(owner, inferred.owner());
        assertEquals(9L, inferred.distanceSquared());
        assertEquals(1, decoded.get());
        houses.add(lazyHouse(other, -5, probe));
        org.junit.jupiter.api.Assertions.assertNull(EndpointOwnerResolver.inferNearbyEndpointOwner(BlockPos.ZERO, houses));
        assertEquals(2, decoded.get());
        assertEquals("template-blocks", houses.getLast().occupancyKind());
        assertEquals("template-blocks", houses.get(100).occupancyKind());
        assertEquals(3, decoded.get(), "后续路幅碰撞检查仍可按需取证");
    }

    @Test
    void endpointInferenceUsesWholeVillageBeforeDecodingAndVerifiedHousesAfterwards() throws Exception {
        var lamp = villageJigsaws("plains_lamp_1");
        var decoded = new AtomicInteger();
        Supplier<StructureTemplate> probe = () -> { decoded.incrementAndGet(); return lamp; };
        var village = new StructureOwnerKey(1L, "minecraft:village_plains");
        var distant = new StructureOwnerKey(2L, "minecraft:village_plains");
        var east = lazyHouse(village, 32, probe);
        var west = lazyHouse(village, -32, probe);
        var far = lazyHouse(distant, 160, probe);
        var inferred = EndpointOwnerResolver.inferNearbyEndpointOwner(BlockPos.ZERO, List.of(east, west, far));
        assertEquals(village, inferred.owner(), "端点夹在两座远房之间，也归属同一村庄");
        assertEquals(2, decoded.get(), "整村都在匹配范围之外时不解析该村模板");

        var fallback = new OwnedStructureBox(village, new BoundingBox(0, 62, 0, 1, 69, 1));
        assertEquals(null, EndpointOwnerResolver.inferNearbyEndpointOwner(BlockPos.ZERO, List.of(east, fallback)),
                "仅有未核实的盒贴近端点，实物仍在匹配范围外");
    }

    @Test
    void clusterCountUsesDistinctVerifiedPiecesInsteadOfOverlappingChunkBuckets() throws Exception {
        var lamp = villageJigsaws("plains_lamp_1");
        var decoded = new AtomicInteger();
        Supplier<StructureTemplate> probe = () -> { decoded.incrementAndGet(); return lamp; };
        var owner = new StructureOwnerKey(5L, "test:tower");
        var first = lazyHouse(owner, -16, probe);
        var second = lazyHouse(owner, 0, probe);
        var fallback = new OwnedStructureBox(owner, new BoundingBox(64, 60, 0, 65, 68, 1));
        var route = new StructureConnection(BlockPos.ZERO, new BlockPos(100, 64, 0));
        var pair = PlanningSnapshot.forRoute(route, List.of(first, second, fallback), Set.of(), Set.of(), Set.of());
        assertTrue(ObstacleJudge.buildClusterBoxes(pair).isEmpty());
        assertEquals(0, decoded.get(), "两个实物片即使跨块也不足成簇");
        var third = lazyHouse(owner, 16, probe);
        var cluster = PlanningSnapshot.forRoute(route, List.of(first, second, fallback, third), Set.of(), Set.of(), Set.of());
        assertEquals(new BoundingBox(-16, 64, 0, 18, 69, 2), ObstacleJudge.buildClusterBoxes(cluster).get(owner));
        assertEquals(3, decoded.get());
    }

    private static OwnedStructureBox lazyHouse(StructureOwnerKey owner, int x, Supplier<StructureTemplate> template) {
        return new OwnedStructureBox(owner, new BoundingBox(x, 64, 0, x + 2, 69, 2),
                new PieceOccupancy(template, new BlockPos(x, 64, 0), Mirror.NONE, Rotation.NONE, BlockPos.ZERO, true));
    }

    @Test
    void savedPlainsLampHasFenceCollisionOnlyAfterJigsawReplacement() throws Exception {
        var lamp = villageJigsaws("plains_lamp_1");
        var origin = new BlockPos(1046, 68, -1214);
        var placed = new PieceOccupancy(() -> lamp, origin, Mirror.NONE, Rotation.NONE, BlockPos.ZERO, true);
        var markers = new PieceOccupancy(() -> lamp, origin, Mirror.NONE, Rotation.NONE, BlockPos.ZERO, false);
        assertEquals(false, markers.intersects(1047, -1213, 68, 68, 0));
        assertEquals(true, placed.intersectsSolid(1047, -1213, 68, 68));
        // 栅栏碰撞高于一格，上一层仍会撞上，普通整方块没有这一特征。
        assertEquals(true, placed.intersects(1047, -1213, 69, 69, 0));
        assertFalse(placed.isVillagePath(1047, 68, -1213));
    }

    @Test
    void savedPlainsFountainRotatesTheJigsawPathToTheVillageEntrance() throws Exception {
        var fountain = villageJigsaws("town_centers/plains_fountain_01");
        var origin = new BlockPos(1056, 67, -1200);
        var placed = new PieceOccupancy(() -> fountain, origin, Mirror.NONE, Rotation.CLOCKWISE_180, BlockPos.ZERO, true);
        assertTrue(placed.isVillagePath(1056, 67, -1206));
        assertFalse(placed.isVillagePath(1056, 67, -1194));
        assertEquals(false, placed.intersects(1056, -1206, 68, 68, 0));
    }

    @Test
    void lastPlacementReplacesOldFenceCollisionAndPathWithinOnePalette() throws Exception {
        var template = new JigsawPalette(List.of(jigsaw(0, "minecraft:oak_fence"), jigsaw(0, "minecraft:dirt_path"),
                jigsaw(0, "minecraft:chest"), jigsaw(0, "minecraft:structure_void")));
        var placed = new PieceOccupancy(() -> template, BlockPos.ZERO, Mirror.NONE, Rotation.NONE, BlockPos.ZERO, true);
        assertEquals(true, placed.intersectsSolid(0, 0, 0, 0));
        assertFalse(placed.isVillagePath(0, 0, 0));
        assertEquals(false, placed.intersects(0, 0, 1, 1, 0));
    }

    @Test
    void alternativePalettesKeepTheirOwnFinalPlacements() throws Exception {
        var template = new JigsawPalette(List.of(jigsaw(0, "minecraft:oak_fence")),
                List.of(jigsaw(0, "minecraft:dirt_path")));
        var placed = new PieceOccupancy(() -> template, BlockPos.ZERO, Mirror.NONE, Rotation.NONE, BlockPos.ZERO, true);
        assertTrue(placed.isVillagePath(0, 0, 0));
        assertEquals(true, placed.intersects(0, 0, 1, 1, 0));
    }

    @Test
    void emptyOrInvalidReplacementDoesNotEraseOtherTemplateBlocks() throws Exception {
        var template = new JigsawPalette(List.of(jigsaw(0, "minecraft:air"), jigsaw(1, "minecraft:structure_void"),
                jigsaw(2, "minecraft:unknown_block"), jigsaw(3, ""), jigsaw(4, "minecraft:dirt_path")));
        var placed = new PieceOccupancy(() -> template, BlockPos.ZERO, Mirror.NONE, Rotation.NONE, BlockPos.ZERO, true);
        for (int x = 0; x < 4; x++) assertEquals(false, placed.intersectsSolid(x, 0, 0, 0));
        assertTrue(placed.isVillagePath(4, 0, 0));
    }

    @Test
    void repeatedInvalidAndIgnoredStatesPreserveTheLastEffectivePlacement() throws Exception {
        String invalid = "minecraft:unknown_block";
        String duplicateProperty = "minecraft:oak_fence[north=true,north=false]";
        var template = new JigsawPalette(List.of(
                jigsaw(0, "minecraft:dirt_path"), jigsaw(0, invalid), jigsaw(0, "minecraft:air"),
                jigsaw(0, "minecraft:structure_void"),
                jigsaw(1, "minecraft:oak_fence"), jigsaw(1, duplicateProperty),
                jigsaw(1, "minecraft:structure_void"),
                jigsaw(2, duplicateProperty), jigsaw(2, "minecraft:dirt_path"), jigsaw(2, invalid),
                jigsaw(3, "minecraft:dandelion"), jigsaw(3, invalid), jigsaw(3, "minecraft:air"),
                jigsaw(4, invalid), jigsaw(4, "minecraft:structure_void")));
        var placed = new PieceOccupancy(() -> template, BlockPos.ZERO, Mirror.NONE, Rotation.NONE,
                BlockPos.ZERO, true);

        assertTrue(placed.isVillagePath(0, 0, 0));
        assertTrue(placed.intersectsSolid(0, 0, 0, 0));
        assertTrue(placed.intersects(1, 0, 1, 1, 0), "重复属性解析失败后仍保留之前有效的栅栏高度");
        assertTrue(placed.isVillagePath(2, 0, 0));
        assertFalse(placed.intersectsSolid(3, 0, 0, 0), "可清装饰不因非法后继标记变成建筑");
        assertEquals(FallingCapOccupancy.AIR, placed.fallingCapOccupancyAt(3, 0, 0));
        assertFalse(placed.intersectsSolid(4, 0, 0, 0));
        assertEquals("template-blocks", placed.kind());
    }

    @Test
    void repeatedJigsawStatesKeepProjectedCollisionAndClutterAcrossTransforms() throws Exception {
        var states = Map.of(
                "minecraft:dirt_path", Blocks.DIRT_PATH.defaultBlockState(),
                "minecraft:oak_fence", Blocks.OAK_FENCE.defaultBlockState(),
                "minecraft:dandelion", Blocks.DANDELION.defaultBlockState(),
                "minecraft:gravel", Blocks.GRAVEL.defaultBlockState(),
                "minecraft:oak_stairs[facing=east]",
                Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST));
        var names = new java.util.ArrayList<>(states.keySet());
        names.addAll(List.of("minecraft:air", "minecraft:unknown_block", ""));
        var markers = new java.util.ArrayList<StructureBlockInfo>();
        for (int z : List.of(0, 2)) {
            for (int x = 0; x < names.size(); x++) {
                var marker = jigsaw(x, names.get(x));
                markers.add(new StructureBlockInfo(marker.pos().offset(0, 0, z), marker.state(), marker.nbt()));
            }
        }
        var template = new JigsawPalette(markers);
        var origin = new BlockPos(100, 64, -100);
        var pivot = new BlockPos(1, 0, 1);
        for (Mirror mirror : Mirror.values()) {
            for (Rotation rotation : Rotation.values()) {
                var expectedBlocks = new java.util.HashMap<BlockPos, BlockState>();
                for (var marker : markers) {
                    var state = states.get(marker.nbt().getString("final_state"));
                    if (state == null) continue;
                    var position = StructureTemplate.transform(marker.pos(), mirror, rotation, pivot).offset(origin);
                    position = position.atY(69 + Math.floorMod(position.getX() + position.getZ(), 3));
                    expectedBlocks.put(position, state.mirror(mirror).rotate(rotation));
                }
                var columns = new AtomicInteger();
                var placed = new PieceOccupancy(() -> template, origin, mirror, rotation, pivot, true,
                        List.of(), positions -> {
                            columns.addAndGet(positions.size());
                            var samples = new java.util.HashMap<Long, AccurateHeightSample>();
                            for (var position : positions) {
                                int y = 70 + Math.floorMod(position.getX() + position.getZ(), 3);
                                samples.put(AccurateHeightSample.key(position.getX(), position.getZ()),
                                        new AccurateHeightSample(y, y, y));
                            }
                            return samples;
                        });
                var expected = PieceOccupancy.fromBlocks(expectedBlocks);
                for (var marker : markers) {
                    var position = StructureTemplate.transform(marker.pos(), mirror, rotation, pivot).offset(origin);
                    for (int y = 68; y <= 74; y++) {
                        int x = position.getX(), z = position.getZ();
                        assertEquals(expected.intersects(x, z, y, y, 0), placed.intersects(x, z, y, y, 0));
                        assertEquals(expected.intersectsSolid(x, z, y, y), placed.intersectsSolid(x, z, y, y));
                        assertEquals(expected.isVillagePath(x, y, z), placed.isVillagePath(x, y, z));
                        assertEquals(expected.fallingCapOccupancyAt(x, y, z), placed.fallingCapOccupancyAt(x, y, z));
                    }
                }
                assertEquals(10, columns.get(), "无效与空气标记不补采，重复状态的不同列仍分别保留");
            }
        }
    }

    @Test
    void incompleteProjectionReparsesCurrentJigsawStateOnRetry() throws Exception {
        var marker = jigsaw(0, "minecraft:dirt_path");
        var template = new JigsawPalette(List.of(marker));
        var attempts = new AtomicInteger();
        var placed = new PieceOccupancy(() -> template, BlockPos.ZERO, Mirror.NONE, Rotation.NONE,
                BlockPos.ZERO, true, List.of(), positions -> attempts.getAndIncrement() == 0
                        ? Map.of() : Map.of(AccurateHeightSample.key(0, 0), new AccurateHeightSample(70, 70, 70)));

        assertThrows(PlanningSnapshotUnavailableException.class, () -> placed.isVillagePath(0, 69, 0));
        marker.nbt().putString("final_state", "minecraft:stone_bricks");

        assertFalse(placed.isVillagePath(0, 69, 0));
        assertTrue(placed.intersectsSolid(0, 0, 69, 69));
        assertEquals(2, attempts.get());
    }

    private static StructureBlockInfo jigsaw(int x, String finalState) {
        var data = new CompoundTag();
        data.putString("final_state", finalState);
        return new StructureBlockInfo(new BlockPos(x, 0, 0), Blocks.JIGSAW.defaultBlockState(), data);
    }

    /** 只提取原版连接点，排除相邻灯柱或喷泉方块对碰撞断言的影响。 */
    private static JigsawPalette villageJigsaws(String path) throws Exception {
        String resource = "/data/minecraft/structure/village/plains/" + path + ".nbt";
        try (var stream = EndpointVillageLazyVerificationTest.class.getResourceAsStream(resource)) {
            assertNotNull(stream, resource);
            var source = new StructureTemplate();
            source.load(BuiltInRegistries.BLOCK.asLookup(), NbtIo.readCompressed(stream, NbtAccounter.unlimitedHeap()));
            return new JigsawPalette(source.filterBlocks(BlockPos.ZERO, new StructurePlaceSettings(), Blocks.JIGSAW));
        }
    }

    /** 离线套件没有模板访问混入，用原版调色板接入生产解码入口。 */
    private static final class JigsawPalette extends StructureTemplate implements StructureTemplatePaletteAccess {
        private final List<Palette> palettes;

        @SafeVarargs
        JigsawPalette(List<StructureBlockInfo>... alternatives) throws ReflectiveOperationException {
            var constructor = Palette.class.getDeclaredConstructor(List.class);
            constructor.setAccessible(true);
            palettes = new java.util.ArrayList<>();
            for (var blocks : alternatives) palettes.add(constructor.newInstance(blocks));
        }

        @Override
        public List<Palette> roadweaver$getPalettes() {
            return palettes;
        }
    }

    @Test
    void farVillageBuildingDoesNotDecodeItsTemplate() {
        var decoded = new AtomicInteger();
        Supplier<StructureTemplate> probe = () -> { decoded.incrementAndGet(); return null; };
        var near = new BlockPos(5, 70, 5);
        var far = new BlockPos(5, 70, 200);
        var start = new StructureOwnerKey(0L, "minecraft:village_plains");
        var related = new StructureOwnerKey(1L, "minecraft:village_plains");
        var connection = new StructureConnection(BlockPos.ZERO, new BlockPos(40, 0, 0));
        // 用同家族的近点作非空正控，远点只能在触发解码前排除。
        var boxes = List.of(
                new OwnedStructureBox(related, BoundingBox.fromCorners(near, near),
                        new PieceOccupancy(probe, near, Mirror.NONE, Rotation.NONE, BlockPos.ZERO, true)),
                new OwnedStructureBox(related, BoundingBox.fromCorners(far, far),
                        new PieceOccupancy(probe, far, Mirror.NONE, Rotation.NONE, BlockPos.ZERO, true)));
        assertEquals(Set.of(start), PlanningSnapshot.expandEndpointVillageOwners(connection, boxes, Set.of(start)));
        assertEquals(1, decoded.get(), "只允许近处同村庄建筑进入惰性解码");
    }

    @Test
    void collisionBoundsKeepFarQueriesEquivalentToShapeScan() {
        var occupancy = PieceOccupancy.fromBlocks(Map.of(
                new BlockPos(0, 0, 0), Blocks.STONE.defaultBlockState(),
                new BlockPos(2, 1, 0), Blocks.OAK_FENCE.defaultBlockState()));

        assertTrue(occupancy.intersects(0, 0, 0, 0, 0));
        assertTrue(occupancy.intersects(2, 0, 1, 1, 0));
        assertFalse(occupancy.intersects(100, 100, 0, 4, 2));
        assertEquals(BoundingBox.fromCorners(new BlockPos(0, 0, 0), new BlockPos(2, 2, 0)),
                occupancy.collisionBounds());
    }
}
