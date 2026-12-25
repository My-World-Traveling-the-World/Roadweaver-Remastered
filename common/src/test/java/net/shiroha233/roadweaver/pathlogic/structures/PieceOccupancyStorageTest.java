/* 文件职责：复核原始类型占地表的零坐标、分类合并与发布后的输入隔离。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.shiroha233.roadweaver.compat.StructureTemplatePaletteAccess;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PieceOccupancyStorageTest {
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
        assertTrue(occupancy.intersectsSolid(0, 0, 0, 0));
        assertEquals(FallingCapOccupancy.REMOVABLE, occupancy.fallingCapOccupancyAt(0, 0, 0));
        assertTrue(occupancy.intersects(0, 0, 1, 1, 0));
        assertEquals(FallingCapOccupancy.AIR, occupancy.fallingCapOccupancyAt(1, 0, 0));
        assertPublishedMapRejectsWrites(occupancy);
        palettes.palettes.clear();
        assertTrue(occupancy.isVillagePath(0, 0, 0), "解析发布后不再依赖可变调色板");
        assertTrue(occupancy.intersects(0, 0, 1, 1, 0));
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
