/* 文件职责：核对端点附近结构的惰性解码、拼图落块占地与村道路面识别。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import net.shiroha233.roadweaver.compat.StructureTemplatePaletteAccess;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EndpointVillageLazyVerificationTest {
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
