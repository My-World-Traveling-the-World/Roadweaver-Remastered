/* 文件职责：复核占地表发布隔离及世界坐标碰撞形状的等价提取。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.shiroha233.roadweaver.compat.StructureTemplatePaletteAccess;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PieceOccupancyStorageTest {
    @Test
    void largePiecesKeepExactShapeDecisionsAcrossCellsAndPartialHeights() throws Exception {
        var input = new LinkedHashMap<BlockPos, BlockState>();
        for (int z = -16; z < 16; z++) {
            for (int x = -16; x < 16; x++) {
                if ((x + z) % 3 != 0) input.put(new BlockPos(x, (x - z) & 3, z), Blocks.STONE_SLAB.defaultBlockState());
            }
        }
        var piece = PieceOccupancy.fromBlocks(input);
        var shapes = collisionShapes(piece);
        assertTrue(shapes.size() >= 128);
        for (int x = -18; x <= 18; x++) {
            for (int z = -18; z <= 18; z++) {
                for (int radius : new int[]{0, 1, 4}) {
                    int y = (x + z) & 3;
                    var road = new AABB(x - radius, y, z - radius, x + radius + 1, y + 1, z + radius + 1);
                    assertEquals(shapes.stream().anyMatch(road::intersects), piece.intersects(x, z, y, y, radius));
                }
            }
        }
        var box = new AABB(-4.25, 0.5, -0.5, 0.5, 2, 4);
        assertNull(PieceShapeIndex.build(java.util.Collections.nCopies(128, box), box),
                "大量跨六桶的大盒应沿用线性检查");
        var mixed = new ArrayList<>(java.util.Collections.nCopies(127, new AABB(-1, 1, 1, 0, 2, 2)));
        mixed.add(box);
        var index = PieceShapeIndex.build(mixed, box);
        assertNotNull(index);
        assertTrue(index.intersects(new AABB(-5, 1, -1, -4, 2, 0)));
        assertTrue(index.intersects(new AABB(0, 1, 3, 1, 2, 4)));
        assertFalse(index.intersects(new AABB(0, 1, 4, 1, 2, 5)));
        assertFalse(index.intersects(new AABB(0, 0, 1, 1, 0.5, 2)));
    }

    @Test
    void actualBlocksRemainAFrozenSnapshotIncludingZeroAndEmptyKeys() throws Exception {
        var position = new BlockPos.MutableBlockPos(0, 0, 0);
        var input = new LinkedHashMap<BlockPos, BlockState>();
        input.put(position, Blocks.GRAVEL.defaultBlockState());
        input.put(new BlockPos(-1, 0, 0), Blocks.DIRT_PATH.defaultBlockState());
        var occupancy = PieceOccupancy.fromBlocks(input);
        input.clear();
        position.set(100, 100, 100);

        assertEquals(FallingCapOccupancy.REMOVABLE, occupancy.fallingCapOccupancyAt(0, 0, 0));
        assertFalse(occupancy.intersectsSolid(0, 0, 0, 0));
        assertTrue(occupancy.isVillagePath(-1, 0, 0));
        assertEquals(FallingCapOccupancy.AIR, occupancy.fallingCapOccupancyAt(1, 0, 0));
        assertFalse(occupancy.intersectsSolid(1, 0, 0, 0));
        assertFalse(occupancy.isVillagePath(1, 0, 0));
        assertPublishedMapRejectsWrites(occupancy);

        var singleton = PieceOccupancy.fromBlocks(Map.of(BlockPos.ZERO, Blocks.DIRT_PATH.defaultBlockState()));
        assertTrue(singleton.isVillagePath(0, 0, 0));
        assertFalse(singleton.isVillagePath(1, 0, 0));
        assertPublishedMapRejectsWrites(singleton);

        for (var empty : List.of(PieceOccupancy.fromBlocks(null),
                PieceOccupancy.fromBlocks(Map.of(BlockPos.ZERO, Blocks.AIR.defaultBlockState())))) {
            assertEquals("template-blocks", empty.kind());
            assertEquals(FallingCapOccupancy.AIR, empty.fallingCapOccupancyAt(0, 0, 0));
            assertFalse(empty.intersects(0, 0, 0, 0, 0));
            assertPublishedMapRejectsWrites(empty);
        }
    }

    @Test
    void alternativePalettesMergeFlagsAtZeroBeforePublication() throws Exception {
        var palettes = new PaletteTemplate(List.of(block(Blocks.GRAVEL)), List.of(block(Blocks.DIRT_PATH)),
                List.of(block(Blocks.OAK_FENCE)));
        var occupancy = new PieceOccupancy(() -> palettes, BlockPos.ZERO,
                Mirror.NONE, Rotation.NONE, BlockPos.ZERO, false);

        assertTrue(occupancy.isVillagePath(0, 0, 0));
        assertFalse(occupancy.isVillagePaving(BlockPos.ZERO), "候选调色板中的栅栏不能被土径掩盖");
        assertTrue(occupancy.intersectsSolid(0, 0, 0, 0));
        assertEquals(FallingCapOccupancy.REMOVABLE, occupancy.fallingCapOccupancyAt(0, 0, 0));
        assertTrue(occupancy.intersects(0, 0, 1, 1, 0));
        assertEquals(FallingCapOccupancy.AIR, occupancy.fallingCapOccupancyAt(1, 0, 0));
        assertPublishedMapRejectsWrites(occupancy);
        palettes.palettes.clear();
        assertTrue(occupancy.isVillagePath(0, 0, 0), "解析发布后不再依赖可变调色板");
        assertTrue(occupancy.intersects(0, 0, 1, 1, 0));
    }

    @Test
    void directShapeExtractionKeepsActualBlockShapeOrderAndClutterSemantics() throws Exception {
        var blocks = shapeBlocks();
        var expected = new ArrayList<AABB>();
        for (var entry : blocks.entrySet()) {
            appendLegacyShapes(expected, entry.getKey(), entry.getValue());
        }
        var occupancy = PieceOccupancy.fromBlocks(blocks);

        assertEquals(expected, collisionShapes(occupancy));
        assertFalse(occupancy.intersects(20, 0, 0, 0, 0), "薄雪保持可清杂物语义");
        assertEquals(FallingCapOccupancy.AIR, occupancy.fallingCapOccupancyAt(20, 0, 0));
        assertFalse(occupancy.intersectsSolid(15, 0, 0, 0), "可清理火把不能作为建筑实体拒路");
        assertFalse(occupancy.intersects(15, 0, 0, 0, 0), "空形状不产生建筑碰撞");
    }

    @Test
    void directShapeExtractionMatchesLegacyForEveryMirrorRotationAndTerrainProjection() throws Exception {
        var blocks = shapeBlocks();
        var infos = blocks.entrySet().stream().map(entry ->
                new StructureTemplate.StructureBlockInfo(entry.getKey(), entry.getValue(), null)).toList();
        var template = new PaletteTemplate(infos);
        var origin = new BlockPos(-100, 64, 200);
        var pivot = new BlockPos(1, 0, 1);
        for (var mirror : Mirror.values()) {
            for (var rotation : Rotation.values()) {
                for (boolean projected : List.of(false, true)) {
                    var expected = new ArrayList<AABB>();
                    for (var info : infos.reversed()) {
                        var position = StructureTemplate.transform(info.pos(), mirror, rotation, pivot).offset(origin);
                        if (projected) position = position.atY(projectedY(position) - 1 + info.pos().getY());
                        if (!AboveColumnClearer.isCapClutter(info.state())) {
                            appendLegacyShapes(expected, position, info.state().mirror(mirror).rotate(rotation));
                        }
                    }
                    var occupancy = new PieceOccupancy(() -> template, origin, mirror, rotation, pivot,
                            false, List.of(), projected ? positions -> {
                                var samples = new LinkedHashMap<Long, AccurateHeightSample>();
                                for (var position : positions) {
                                    int y = projectedY(position);
                                    samples.put(AccurateHeightSample.key(position.getX(), position.getZ()),
                                            new AccurateHeightSample(y, y, y));
                                }
                                return samples;
                            } : null);

                    occupancy.collisionBounds();
                    assertEquals(expected, collisionShapes(occupancy),
                            "mirror=" + mirror + " rotation=" + rotation + " projected=" + projected);
                }
            }
        }
    }

    private static Map<BlockPos, BlockState> shapeBlocks() {
        var blocks = new LinkedHashMap<BlockPos, BlockState>();
        blocks.put(BlockPos.ZERO, Blocks.STONE_BRICKS.defaultBlockState());
        blocks.put(new BlockPos(5, 0, 0), Blocks.OAK_STAIRS.defaultBlockState());
        blocks.put(new BlockPos(10, 0, 0), Blocks.OAK_FENCE.defaultBlockState());
        blocks.put(new BlockPos(15, 0, 0), Blocks.TORCH.defaultBlockState());
        blocks.put(new BlockPos(20, 0, 0), Blocks.SNOW.defaultBlockState()
                .setValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS, 8));
        return blocks;
    }

    private static int projectedY(BlockPos position) {
        return 70 + Math.floorMod(position.getX() + position.getZ(), 3);
    }

    /** 保留原来的列表提取作为独立对照，检查部分方块形状和枚举顺序。 */
    private static void appendLegacyShapes(List<AABB> shapes, BlockPos position, BlockState state) {
        if (AboveColumnClearer.isCapClutter(state)) return;
        var collision = state.getCollisionShape(EmptyBlockGetter.INSTANCE, position, CollisionContext.empty());
        for (var local : collision.toAabbs()) shapes.add(local.move(position));
    }

    @SuppressWarnings("unchecked")
    private static List<AABB> collisionShapes(PieceOccupancy occupancy) throws Exception {
        var field = PieceOccupancy.class.getDeclaredField("collisionBoxes");
        field.setAccessible(true);
        return (List<AABB>) field.get(occupancy);
    }

    private static StructureTemplate.StructureBlockInfo block(net.minecraft.world.level.block.Block block) {
        return new StructureTemplate.StructureBlockInfo(BlockPos.ZERO, block.defaultBlockState(), null);
    }

    @SuppressWarnings("unchecked")
    private static void assertPublishedMapRejectsWrites(PieceOccupancy occupancy) throws Exception {
        var field = PieceOccupancy.class.getDeclaredField("occupied");
        field.setAccessible(true);
        var map = (Map<Long, Byte>) field.get(occupancy);
        assertThrows(UnsupportedOperationException.class, () -> map.put(1L, (byte) 1));
    }

    private static final class PaletteTemplate extends StructureTemplate implements StructureTemplatePaletteAccess {
        private final List<Palette> palettes = new ArrayList<>();

        @SafeVarargs
        PaletteTemplate(List<StructureBlockInfo>... alternatives) throws Exception {
            var constructor = Palette.class.getDeclaredConstructor(List.class);
            constructor.setAccessible(true);
            for (var blocks : alternatives) palettes.add(constructor.newInstance(blocks));
        }

        @Override public List<Palette> roadweaver$getPalettes() { return palettes; }
    }
}
