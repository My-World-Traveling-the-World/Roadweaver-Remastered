/* 文件职责：从原生结构片收集入口验证非拼图模板的实体保护及普通结构的端点归属用途。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;
import net.minecraft.world.level.levelgen.structure.structures.ShipwreckPieces;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.shiroha233.roadweaver.compat.StructureTemplatePaletteAccess;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NonJigsawStructureConsumersTest {
    private static final BlockPos ORIGIN = new BlockPos(100, 64, 100);
    private static final StructureOwnerKey OWNER = new StructureOwnerKey(0L, "fixture:ruin");

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void nativeShipwreckPieceProtectsItsSolidBlocksWithoutFillingTemplateHoles() throws Exception {
        var manager = allocate(TemplateManager.class);
        manager.source = new PaletteTemplate();
        var piece = new ShipwreckPieces.ShipwreckPiece(manager,
                ResourceLocation.fromNamespaceAndPath("fixture", "ruin"), ORIGIN, Rotation.NONE, false);
        var boxes = collect(piece);
        assertEquals(1, boxes.size());
        var owned = boxes.getFirst();
        assertEquals("template-blocks", owned.occupancyKind());
        assertTrue(WorldgenAvoidance.isVerifiedBuilding(owned));

        var snapshot = PlanningSnapshot.forRoute(new StructureConnection(
                new BlockPos(0, 64, 0), new BlockPos(200, 64, 0)), boxes, Set.of(), Set.of(), Set.of());
        assertSame(owned, snapshot.findConstructionCollision(100, 100, 64, 64, 64));
        assertNull(snapshot.findConstructionCollision(102, 100, 64, 66, 64),
                "模板两端有墙，空出的中间列仍允许道路通过");
        assertNull(snapshot.findConstructionCollision(100, 100, 65, 66, 65),
                "实体上方不能被原生结构包围盒误挡");
    }

    @Test
    void unsupportedPieceKeepsEndpointIdentityWithoutCreatingAnArtificialWall() throws Exception {
        var boxes = collect(new BoxPiece());
        assertEquals(1, boxes.size());
        var owned = boxes.getFirst();
        assertEquals("fallback-box", owned.occupancyKind());
        assertFalse(WorldgenAvoidance.isVerifiedBuilding(owned));
        var connection = new StructureConnection(ORIGIN, new BlockPos(200, 64, 100));
        var registered = new StructureOwnerKey(ChunkPos.asLong(6, 6), OWNER.structureId());
        var owners = EndpointOwnerResolver.resolveEndpointOwnersFromInfos(connection,
                List.of(new StructureInfo(ORIGIN, OWNER.structureId())), boxes);
        assertEquals(Set.of(registered, OWNER), owners,
                "登记坐标与原生起始区块不同时，普通包围盒仍用于找回实际端点归属");
        var withoutBoxes = EndpointOwnerResolver.resolveEndpointOwnersFromInfos(connection,
                List.of(new StructureInfo(ORIGIN, OWNER.structureId())), List.of());
        assertEquals(Set.of(registered), withoutBoxes);
        var snapshot = PlanningSnapshot.forRoute(connection, boxes, Set.of(), Set.of(), Set.of());
        assertNull(snapshot.findConstructionCollision(100, 100, 64, 66, 64),
                "仅有元数据盒不能冒充已经确认的建筑实体");
    }

    private static List<OwnedStructureBox> collect(StructurePiece piece) throws Exception {
        var boxes = new ArrayList<OwnedStructureBox>();
        var start = new StructureStart(null, new ChunkPos(0, 0), 0, new PiecesContainer(List.of(piece)));
        WorldgenAvoidance.collectPieces(allocate(ServerLevel.class), OWNER, start, boxes);
        return boxes;
    }

    /** 只绕过离线环境的世界和资源管理器构造，结构片、收集、解析和消费均调用正式代码。 */
    private static <T> T allocate(Class<T> type) throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    private static final class TemplateManager extends StructureTemplateManager {
        private StructureTemplate source;
        private TemplateManager() { super(null, null, null, null); }
        @Override public StructureTemplate getOrCreate(ResourceLocation id) { return source; }
    }

    /** 固定模板保留两端实体与中间空列，避免用占地测试替身代替正式模板解析。 */
    private static final class PaletteTemplate extends StructureTemplate implements StructureTemplatePaletteAccess {
        private final List<Palette> palettes;
        PaletteTemplate() throws Exception {
            var constructor = Palette.class.getDeclaredConstructor(List.class);
            constructor.setAccessible(true);
            palettes = List.of(constructor.newInstance(List.of(
                    new StructureBlockInfo(BlockPos.ZERO, Blocks.STONE_BRICKS.defaultBlockState(), null),
                    new StructureBlockInfo(new BlockPos(4, 0, 0), Blocks.STONE_BRICKS.defaultBlockState(), null))));
        }
        @Override public Vec3i getSize() { return new Vec3i(5, 3, 1); }
        @Override public BoundingBox getBoundingBox(StructurePlaceSettings settings, BlockPos origin) {
            return BoundingBox.fromCorners(origin, origin.offset(4, 2, 0));
        }
        @Override public List<Palette> roadweaver$getPalettes() { return palettes; }
    }

    /** 无可读模板的原生结构片，只提供真实元数据范围。 */
    private static final class BoxPiece extends StructurePiece {
        BoxPiece() {
            super(StructurePieceType.MINE_SHAFT_CORRIDOR, 0,
                    BoundingBox.fromCorners(ORIGIN, ORIGIN.offset(4, 2, 0)));
        }
        @Override protected void addAdditionalSaveData(
                StructurePieceSerializationContext context, CompoundTag tag) {}
        @Override public void postProcess(WorldGenLevel level, StructureManager manager, ChunkGenerator generator,
                RandomSource random, BoundingBox bounds, ChunkPos chunk, BlockPos origin) {
            throw new AssertionError("消费者验证不得启动结构落块");
        }
    }
}
