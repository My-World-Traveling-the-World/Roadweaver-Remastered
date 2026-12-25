/* 文件职责：从原生结构片收集入口验证非拼图模板的实体保护及普通结构的端点归属用途。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import com.mojang.serialization.Lifecycle;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;
import net.minecraft.world.level.levelgen.structure.structures.ShipwreckPieces;
import net.minecraft.world.level.levelgen.structure.structures.ShipwreckStructure;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.shiroha233.roadweaver.compat.StructureTemplatePaletteAccess;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.runtime.NonBlockingChunkFutureAccess;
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

    @Test
    void worldgenSelfReferenceCollectsNativeTemplateOnlyOnce() throws Exception {
        var scene = new WorldgenScene();
        var structure = scene.structure("ruin");
        var chunk = scene.chunk(new ChunkPos(6, 6));
        chunk.starts.put(structure, start(chunk.position, shipwreck()));
        chunk.references.put(structure, new LongOpenHashSet(new long[]{chunk.position.toLong()}));
        long collections = StructureAvoidanceDiagnostics.WORLDGEN_START_COLLECTIONS.get();
        long duplicates = StructureAvoidanceDiagnostics.WORLDGEN_DUPLICATE_START_REFERENCES.get();

        var entry = WorldgenAvoidance.resolveWorldgenEntry(scene.level, 6, 6);

        assertNotNull(entry);
        assertTrue(entry.ready);
        assertEquals(1, entry.boxes.size(), "本块起点和自引用必须共用一次模板占地");
        var owned = entry.boxes.iterator().next();
        assertTrue(owned.intersects(100, 100, 64, 64, 0));
        assertFalse(owned.intersects(102, 100, 64, 66, 0));
        assertEquals(1, scene.level.chunks.reads, "自引用不必再次读取相同原生区块");
        assertEquals(collections + 1, StructureAvoidanceDiagnostics.WORLDGEN_START_COLLECTIONS.get());
        assertEquals(duplicates + 1, StructureAvoidanceDiagnostics.WORLDGEN_DUPLICATE_START_REFERENCES.get());
    }

    @Test
    void worldgenSameChunkKeepsTemplateAndFallbackStructureOwners() throws Exception {
        var scene = new WorldgenScene();
        var template = scene.structure("ruin");
        var fallback = scene.structure("mine");
        var chunk = scene.chunk(new ChunkPos(6, 6));
        chunk.starts.put(template, start(chunk.position, shipwreck()));
        chunk.starts.put(fallback, start(chunk.position, new BoxPiece()));
        chunk.references.put(template, new LongOpenHashSet(new long[]{chunk.position.toLong()}));
        chunk.references.put(fallback, new LongOpenHashSet(new long[]{chunk.position.toLong()}));

        var entry = WorldgenAvoidance.resolveWorldgenEntry(scene.level, 6, 6);

        assertNotNull(entry);
        assertEquals(2, entry.boxes.size(), "同块不同结构的模板和元数据都必须保留");
        assertEquals(Set.of(new StructureOwnerKey(chunk.position.toLong(), "fixture:ruin"),
                        new StructureOwnerKey(chunk.position.toLong(), "fixture:mine")),
                entry.boxes.stream().map(OwnedStructureBox::owner).collect(java.util.stream.Collectors.toSet()));
        var metadata = entry.boxes.stream().filter(box -> box.owner().structureId().equals("fixture:mine"))
                .findFirst().orElseThrow();
        assertEquals("fallback-box", metadata.occupancyKind());
        assertFalse(metadata.intersects(100, 100, 64, 66, 0));
        assertEquals(1, scene.level.chunks.reads);
    }

    @Test
    void worldgenNeighborChunkIsReadOnceForDifferentStructures() throws Exception {
        var scene = new WorldgenScene();
        var template = scene.structure("ruin");
        var fallback = scene.structure("mine");
        var current = scene.chunk(new ChunkPos(5, 6));
        var neighbor = scene.chunk(new ChunkPos(6, 6));
        neighbor.starts.put(template, start(neighbor.position, shipwreck()));
        neighbor.starts.put(fallback, start(neighbor.position, new BoxPiece()));
        current.references.put(template, new LongOpenHashSet(new long[]{neighbor.position.toLong()}));
        current.references.put(fallback, new LongOpenHashSet(new long[]{neighbor.position.toLong()}));

        var entry = WorldgenAvoidance.resolveWorldgenEntry(scene.level, 5, 6);

        assertNotNull(entry);
        assertEquals(2, entry.boxes.size());
        assertEquals(2, scene.level.chunks.reads, "两个结构引用同一邻块时只读取一次该邻块");
    }

    @Test
    void worldgenSameStructureFromDifferentChunksKeepsBothOwners() throws Exception {
        var scene = new WorldgenScene();
        var structure = scene.structure("mine");
        var current = scene.chunk(new ChunkPos(5, 6));
        var first = scene.chunk(new ChunkPos(6, 6));
        var second = scene.chunk(new ChunkPos(7, 6));
        first.starts.put(structure, start(first.position, new BoxPiece()));
        second.starts.put(structure, start(second.position, new BoxPiece()));
        current.references.put(structure, new LongOpenHashSet(
                new long[]{first.position.toLong(), second.position.toLong()}));

        var entry = WorldgenAvoidance.resolveWorldgenEntry(scene.level, 5, 6);

        assertNotNull(entry);
        assertEquals(Set.of(new StructureOwnerKey(first.position.toLong(), "fixture:mine"),
                        new StructureOwnerKey(second.position.toLong(), "fixture:mine")),
                entry.boxes.stream().map(OwnedStructureBox::owner).collect(java.util.stream.Collectors.toSet()));
        assertEquals(3, scene.level.chunks.reads);
    }

    @Test
    void worldgenMissingNeighborLeavesCollectionUnresolved() throws Exception {
        var scene = new WorldgenScene();
        var structure = scene.structure("mine");
        var current = scene.chunk(new ChunkPos(6, 6));
        current.starts.put(structure, start(current.position, new BoxPiece()));
        current.references.put(structure, new LongOpenHashSet(
                new long[]{current.position.toLong(), ChunkPos.asLong(7, 6)}));

        assertNull(WorldgenAvoidance.resolveWorldgenEntry(scene.level, 6, 6),
                "本块已收集仍不能把缺邻块的部分结果标记为完整");
    }

    @Test
    void worldgenDeduplicationDoesNotReuseMovedPieceAcrossCollections() throws Exception {
        var scene = new WorldgenScene();
        var structure = scene.structure("ruin");
        var current = scene.chunk(new ChunkPos(6, 6));
        var piece = shipwreck();
        current.starts.put(structure, start(current.position, piece));
        current.references.put(structure, new LongOpenHashSet(new long[]{current.position.toLong()}));
        var before = WorldgenAvoidance.resolveWorldgenEntry(scene.level, 6, 6);
        assertNotNull(before);
        assertTrue(before.boxes.iterator().next().intersects(100, 100, 64, 64, 0));

        piece.move(0, 10, 0);
        var after = WorldgenAvoidance.resolveWorldgenEntry(scene.level, 6, 6);

        assertNotNull(after);
        var owned = after.boxes.iterator().next();
        assertFalse(owned.intersects(100, 100, 64, 64, 0));
        assertTrue(owned.intersects(100, 100, 74, 74, 0),
                "原生落位调整后下一轮必须按当前模板位置重新收集");
    }

    @Test
    void manualReferencesLoadOneChunkForDifferentStructureOwners() throws Exception {
        var scene = new WorldgenScene();
        var template = scene.structure("ruin");
        var fallback = scene.structure("mine");
        var chunk = scene.chunk(new ChunkPos(6, 6));
        chunk.starts.put(template, start(chunk.position, shipwreck()));
        chunk.starts.put(fallback, start(chunk.position, new BoxPiece()));

        var boxes = PreparedStartResolver.requestManualStartChunks(scene.level, List.of(
                new ManualStartReference(template, chunk.position.toLong()),
                new ManualStartReference(fallback, chunk.position.toLong()))).join();

        assertEquals(1, scene.level.chunks.requests, "同块不同结构应共用一次真实起始块请求");
        assertEquals(Set.of(new StructureOwnerKey(chunk.position.toLong(), "fixture:ruin"),
                        new StructureOwnerKey(chunk.position.toLong(), "fixture:mine")),
                boxes.stream().map(OwnedStructureBox::owner).collect(java.util.stream.Collectors.toSet()));
        assertEquals(2, boxes.size());
    }

    @Test
    void repeatedManualReferenceDoesNotDuplicateNativeTemplateOccupancy() throws Exception {
        var scene = new WorldgenScene();
        var structure = scene.structure("ruin");
        var chunk = scene.chunk(new ChunkPos(6, 6));
        chunk.starts.put(structure, start(chunk.position, shipwreck()));
        var reference = new ManualStartReference(structure, chunk.position.toLong());

        var boxes = PreparedStartResolver.requestManualStartChunks(
                scene.level, List.of(reference, reference, reference)).join();

        assertEquals(1, boxes.size(), "模板占地按实例比较，必须在收集前按引用身份去重");
        assertEquals(1, scene.level.chunks.requests);
        assertTrue(boxes.getFirst().intersects(100, 100, 64, 64, 0));
        assertFalse(boxes.getFirst().intersects(102, 100, 64, 66, 0));
    }

    @Test
    void manualReferencesKeepDifferentOriginsAndRefreshMovedTemplates() throws Exception {
        var scene = new WorldgenScene();
        var structure = scene.structure("ruin");
        var first = scene.chunk(new ChunkPos(6, 6));
        var second = scene.chunk(new ChunkPos(7, 6));
        var piece = shipwreck();
        first.starts.put(structure, start(first.position, piece));
        second.starts.put(structure, start(second.position, new BoxPiece()));
        var references = List.of(new ManualStartReference(structure, first.position.toLong()),
                new ManualStartReference(structure, second.position.toLong()));
        var before = PreparedStartResolver.requestManualStartChunks(scene.level, references).join();
        assertEquals(2, before.size());
        assertEquals(2, scene.level.chunks.requests);

        piece.move(0, 10, 0);
        var after = PreparedStartResolver.requestManualStartChunks(scene.level, references).join();

        assertEquals(4, scene.level.chunks.requests, "每轮都请求当前区块，不能跨轮保留过期的模板位置");
        assertEquals(Set.of(new StructureOwnerKey(first.position.toLong(), "fixture:ruin"),
                        new StructureOwnerKey(second.position.toLong(), "fixture:ruin")),
                after.stream().map(OwnedStructureBox::owner).collect(java.util.stream.Collectors.toSet()));
        var moved = after.stream().filter(box -> box.owner().startChunkKey() == first.position.toLong())
                .findFirst().orElseThrow();
        assertFalse(moved.intersects(100, 100, 64, 64, 0));
        assertTrue(moved.intersects(100, 100, 74, 74, 0));
    }

    @Test
    void missingManualStartFailsTheBatchAndCanBeRetriedAfterLoading() throws Exception {
        var scene = new WorldgenScene();
        var structure = scene.structure("mine");
        var first = scene.chunk(new ChunkPos(6, 6));
        first.starts.put(structure, start(first.position, new BoxPiece()));
        var references = List.of(new ManualStartReference(structure, first.position.toLong()),
                new ManualStartReference(structure, ChunkPos.asLong(7, 6)));
        assertThrows(java.util.concurrent.CompletionException.class,
                () -> PreparedStartResolver.requestManualStartChunks(scene.level, references).join());

        var second = scene.chunk(new ChunkPos(7, 6));
        second.starts.put(structure, start(second.position, new BoxPiece()));
        var recovered = PreparedStartResolver.requestManualStartChunks(scene.level, references).join();

        assertEquals(2, recovered.size(), "缺失块恢复后重新请求，不能保留失败或部分成功结果");
        assertEquals(4, scene.level.chunks.requests);
    }

    @Test
    void queuedManualResolutionKeepsTheReferencesCapturedAtSubmission() throws Exception {
        var scene = new WorldgenScene();
        var structure = scene.structure("mine");
        var chunk = scene.chunk(new ChunkPos(6, 6));
        chunk.starts.put(structure, start(chunk.position, new BoxPiece()));
        var references = new ArrayList<>(List.of(
                new ManualStartReference(structure, chunk.position.toLong())));
        scene.level.server.queued = true;

        var pending = PreparedStartResolver.requestManualStartChunks(scene.level, references);
        assertFalse(pending.isDone());
        references.clear();
        scene.level.server.queued = false;
        scene.level.server.tasks.removeFirst().run();

        assertEquals(1, pending.join().size(), "调用方清空临时列表不能让已提交的建筑保护静默消失");
        assertEquals(1, scene.level.chunks.requests);
    }

    private static ShipwreckPieces.ShipwreckPiece shipwreck() throws Exception {
        var manager = allocate(TemplateManager.class);
        manager.source = new PaletteTemplate();
        return new ShipwreckPieces.ShipwreckPiece(manager,
                ResourceLocation.fromNamespaceAndPath("fixture", "ruin"), ORIGIN, Rotation.NONE, false);
    }

    private static StructureStart start(ChunkPos chunk, StructurePiece piece) {
        return new StructureStart(null, chunk, 0, new PiecesContainer(List.of(piece)));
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

    /** 只替换已加载区块的读取，真实原生起点表、引用表和模板解析走正式收集入口。 */
    private static final class WorldgenScene {
        final TestLevel level;
        final MappedRegistry<Structure> structures = new MappedRegistry<>(Registries.STRUCTURE, Lifecycle.stable());

        WorldgenScene() throws Exception {
            level = allocate(TestLevel.class);
            level.registry = new RegistryAccess.ImmutableRegistryAccess(List.of(structures));
            level.server = allocate(TestServer.class);
            level.server.tasks = new ArrayList<>();
            level.chunks = allocate(TestChunks.class);
            level.chunks.loaded = new HashMap<>();
        }

        Structure structure(String path) throws Exception {
            return Registry.register(structures, ResourceLocation.fromNamespaceAndPath("fixture", path),
                    allocate(ShipwreckStructure.class));
        }

        TestChunk chunk(ChunkPos pos) throws Exception {
            var chunk = allocate(TestChunk.class);
            chunk.position = pos;
            chunk.starts = new HashMap<>();
            chunk.references = new HashMap<>();
            level.chunks.loaded.put(pos.toLong(), chunk);
            return chunk;
        }
    }

    private static final class TestLevel extends ServerLevel {
        RegistryAccess registry;
        TestChunks chunks;
        TestServer server;
        private TestLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public RegistryAccess registryAccess() { return registry; }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
        @Override public TestServer getServer() { return server; }
        @Override public net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension() {
            return net.minecraft.world.level.Level.OVERWORLD;
        }
        @Override public long getSeed() { return 37612L; }
    }

    private static final class TestServer extends DedicatedServer {
        boolean queued;
        List<Runnable> tasks;
        private TestServer() { super(null, null, null, null, null, null, null, null); }
        @Override public boolean isSameThread() { return !queued; }
        @Override public void execute(Runnable task) {
            if (queued) tasks.add(task);
            else task.run();
        }
    }

    private static final class TestChunks extends ServerChunkCache implements NonBlockingChunkFutureAccess {
        Map<Long, TestChunk> loaded;
        int reads;
        int requests;
        private TestChunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
        @Override public LevelChunk getChunkNow(int x, int z) {
            reads++;
            return loaded.get(ChunkPos.asLong(x, z));
        }
        @Override public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean create) {
            requests++;
            var chunk = loaded.get(ChunkPos.asLong(x, z));
            if (chunk == null) throw new IllegalStateException("离线起始块尚未提供");
            return chunk;
        }
        @Override public CompletableFuture<ChunkResult<ChunkAccess>> roadweaver$invokeGetChunkFutureMainThread(
                int x, int z, ChunkStatus status, boolean create) {
            try {
                return CompletableFuture.completedFuture(ChunkResult.of(getChunk(x, z, status, create)));
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }
        @Override public <T> void addRegionTicket(TicketType<T> type, ChunkPos pos, int distance, T key) {}
        @Override public <T> void removeRegionTicket(TicketType<T> type, ChunkPos pos, int distance, T key) {}
    }

    private static final class TestChunk extends LevelChunk {
        ChunkPos position;
        Map<Structure, StructureStart> starts;
        Map<Structure, LongSet> references;
        private TestChunk() { super(null, new ChunkPos(0, 0)); }
        @Override public ChunkPos getPos() { return position; }
        @Override public Map<Structure, StructureStart> getAllStarts() { return starts; }
        @Override public Map<Structure, LongSet> getAllReferences() { return references; }
        @Override public StructureStart getStartForStructure(Structure structure) { return starts.get(structure); }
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
