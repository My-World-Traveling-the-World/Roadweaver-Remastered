package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 真实forWorld接线与局部原始列缓存共同受测，任何隐式申请区块都会立即失败。 */
final class PlanningBlockReadsTest {
    private static final BlockPos POSITION = new BlockPos(-1, 65, 16);
    private static final long KEY = AccurateHeightSample.key(-1, 16);

    @Test
    void missingCandidateSampleDoesNotReadLoadedOrNativeWorld() {
        var reads = new AtomicInteger();
        var blocks = new PlanningBlockReads(Set.of(), position -> { reads.incrementAndGet(); return null; },
                (x, z) -> { reads.incrementAndGet(); return null; }, (x, z) -> { reads.incrementAndGet(); return null; });
        assertThrows(PlanningSnapshotUnavailableException.class, () -> blocks.get(POSITION));
        assertEquals(0, reads.get());
    }

    @Test
    void loadedBlocksWinAndNativeColumnsAreCachedOnlyForThisValidation() {
        var nativeReads = new AtomicInteger();
        var source = (net.shiroha233.roadweaver.pathlogic.bridge.BridgeConstructionWater.OriginalColumns) (x, z) -> {
            nativeReads.incrementAndGet();
            return new NoiseColumn(64, new BlockState[]{Blocks.STONE.defaultBlockState(), Blocks.WATER.defaultBlockState(), Blocks.AIR.defaultBlockState()});
        };
        var loaded = new PlanningBlockReads(Set.of(KEY), position -> Blocks.BLUE_STAINED_GLASS.defaultBlockState(), source, (x, z) -> null);
        assertTrue(loaded.get(POSITION).is(Blocks.BLUE_STAINED_GLASS));
        assertEquals(0, nativeReads.get());
        var blocks = new PlanningBlockReads(Set.of(KEY), position -> null, source, (x, z) -> null);
        assertTrue(blocks.get(POSITION).is(Blocks.WATER));
        assertTrue(blocks.get(POSITION.above()).isAir());
        assertEquals(1, nativeReads.get());
        new PlanningBlockReads(Set.of(KEY), position -> null, source, (x, z) -> null).get(POSITION);
        assertEquals(2, nativeReads.get(), "不同候选验收不共享可变原始列缓存");
    }

    @Test
    void confirmedRiverWaterUsesTheBedAndSurfaceBounds() {
        var blocks = new PlanningBlockReads(Set.of(KEY), position -> Blocks.STONE.defaultBlockState(),
                (x, z) -> { throw new AssertionError("已加载数据不补采噪声列"); },
                (x, z) -> new StreamsReflowingCompat.SurfaceWater(66, 64, false));
        assertTrue(blocks.get(POSITION.atY(64)).is(Blocks.STONE));
        assertTrue(blocks.get(POSITION).is(Blocks.WATER));
        assertTrue(blocks.get(POSITION.atY(66)).is(Blocks.WATER));
        assertTrue(blocks.get(POSITION.atY(67)).is(Blocks.STONE));
        var unknown = new PlanningBlockReads(Set.of(KEY), position -> Blocks.STONE.defaultBlockState(),
                (x, z) -> null, (x, z) -> new StreamsReflowingCompat.SurfaceWater(Integer.MIN_VALUE, Integer.MIN_VALUE, false));
        assertThrows(PlanningSnapshotUnavailableException.class, () -> unknown.get(POSITION));
    }

    @Test
    void actualForWorldContextUsesItsLoadedBlockPortAndRejectsAnUnprefetchedColumn() throws Exception {
        var level = level();
        var sampler = allocate(AccurateHeightSampler.class);
        var context = RoadConstructionVolumePlanner.Context.forWorld(level, sampler, StreamsReflowingCompat.openSession(null),
                Map.of(KEY, new AccurateHeightSample(128, 128, 128)));
        assertTrue(context.blockAt().get(POSITION).is(Blocks.WATER));
        assertEquals(1, level.chunks.reads);
        assertEquals(128, context.terrain().sample(-1, 16));
        assertThrows(PlanningSnapshotUnavailableException.class, () -> context.blockAt().get(POSITION.east()));
        assertFalse(context.originalTunnelGround().open(POSITION.getX(), POSITION.getZ(), 70));
    }

    @Test
    void actualForWorldUsesAnAlreadyPreparedSnapshotForAnUnownedRoad() throws Exception {
        var level = level();
        var snapshot = FootprintStructureFixture.snapshot(POSITION);
        var context = RoadConstructionVolumePlanner.Context.forWorld(level, allocate(AccurateHeightSampler.class),
                StreamsReflowingCompat.openSession(null), Map.of(KEY, new AccurateHeightSample(128, 128, 128)), snapshot);
        var road = new RoadData(1, 0, List.of(), List.of(), List.of(), List.of(), List.of(), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        assertTrue(context.blockAt().optionalBlocked(road, POSITION));
        var legacy = RoadConstructionVolumePlanner.Context.forWorld(level, allocate(AccurateHeightSampler.class),
                StreamsReflowingCompat.openSession(null), Map.of(KEY, new AccurateHeightSample(128, 128, 128)));
        assertThrows(PlanningSnapshotUnavailableException.class, () -> legacy.blockAt().optionalBlocked(road, POSITION),
                "缺保护快照不能以默认无保护继续铺玻璃");
    }

    @Test
    void actualForWorldDoesNotTreatFailedRiverEvidenceAsDryGround() throws Exception {
        var method = StreamsReflowingCompat.SamplingSession.class.getDeclaredMethod("failed");
        method.setAccessible(true);
        var failed = (StreamsReflowingCompat.SamplingSession) method.invoke(null);
        var context = RoadConstructionVolumePlanner.Context.forWorld(level(), allocate(AccurateHeightSampler.class), failed,
                Map.of(KEY, new AccurateHeightSample(128, 128, 128)));
        assertThrows(PlanningSnapshotUnavailableException.class, () -> context.blockAt().get(POSITION));
    }

    @Test
    void missingNeighbourDoesNotHideKnownLavaOrChangeAnEarlierSnapshot() throws Exception {
        var level = level();
        level.server = allocate(FakeServer.class);
        var blocks = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
        var known = POSITION.atY(80);
        var neighbour = known.east();
        blocks.set(15, 0, 0, Blocks.LAVA.defaultBlockState());
        blocks.set(0, 0, 0, Blocks.LAVA.defaultBlockState());
        level.chunks.chunk.sections = new LevelChunkSection[]{new LevelChunkSection(blocks, null)};
        level.chunks.onlyHome = true;
        var first = LoadedRoadFluids.capture(level, List.of(known), List.of(80), 3, false);
        assertEquals(known, first.firstHazard(known, 80, 80));
        assertNull(first.firstHazard(neighbour, 80, 80));
        level.chunks.onlyHome = false;
        var second = LoadedRoadFluids.capture(level, List.of(known), List.of(80), 3, false);
        assertEquals(neighbour, second.firstHazard(neighbour, 80, 80));
        assertNull(first.firstHazard(neighbour, 80, 80));
    }

    @Test
    void workerSnapshotPathReturnsTheSameLoadedLavaEvidence() throws Exception {
        var level = level();
        level.server = allocate(FakeServer.class);
        level.server.sameThread = false;
        level.chunks.onlyHome = true;
        var roadColumn = POSITION.atY(80);
        var blocks = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
        blocks.set(roadColumn.getX() & 15, roadColumn.getY() & 15, roadColumn.getZ() & 15,
                Blocks.LAVA.defaultBlockState());
        level.chunks.chunk.sections = new LevelChunkSection[]{new LevelChunkSection(blocks, null)};

        var snapshot = LoadedRoadFluids.capture(level, List.of(roadColumn), List.of(80), 3, false);
        assertEquals(roadColumn, snapshot.firstHazard(roadColumn, 80, 80));
    }

    @Test
    void capturesLavaInTheRoofWhenItCrossesASectionBoundary() throws Exception {
        var level = level();
        level.server = allocate(FakeServer.class);
        var chunk = level.chunks.chunk;
        var blocks = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
        var roof = POSITION.atY(80);
        blocks.set(roof.getX() & 15, 0, roof.getZ() & 15, Blocks.LAVA.defaultBlockState());
        chunk.sections = new LevelChunkSection[]{new LevelChunkSection(blocks, null)};
        // 净空十六格到 Y=79，顶板正好落入下一个区段。流体快照还须隔离后来的区块写入。
        var surface = roof.below(17);
        var snapshot = LoadedRoadFluids.capture(level, List.of(surface), List.of(surface.getY()), 16, true);
        blocks.set(roof.getX() & 15, 0, roof.getZ() & 15, Blocks.AIR.defaultBlockState());
        assertNull(snapshot.firstHazard(surface, surface.getY(), 79));
        assertEquals(roof, snapshot.firstHazard(surface, surface.getY(), 80));
    }

    @Test
    void scansOnlySectionsIntersectingTheRequestedHeightInTallWorlds() throws Exception {
        var level = level();
        level.server = allocate(FakeServer.class);
        level.height = 6144;
        var chunk = level.chunks.chunk;
        level.chunks.onlyHome = true;
        chunk.firstSectionY = -4;
        chunk.sections = new LevelChunkSection[384];

        var requestedSection = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
        requestedSection.set(POSITION.getX() & 15, POSITION.getY() & 15, POSITION.getZ() & 15,
                Blocks.LAVA.defaultBlockState());
        chunk.sections[8] = new LevelChunkSection(requestedSection, null);

        var distantSection = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
        distantSection.set(POSITION.getX() & 15, 0, POSITION.getZ() & 15, Blocks.LAVA.defaultBlockState());
        chunk.sections[300] = new LevelChunkSection(distantSection, null);

        var snapshot = LoadedRoadFluids.capture(level, List.of(POSITION), List.of(POSITION.getY()), 3, false);
        assertEquals(POSITION, snapshot.firstHazard(POSITION, POSITION.getY(), POSITION.getY()));
        assertEquals(1, chunk.sectionYReads, "区段定位次数不随维度总高度增长");
        assertNull(snapshot.firstHazard(POSITION, 4736, 4736),
                "远离道路高程的流体段不应进入道路流体快照");
    }

    @Test
    void clippedSectionRangeMatchesThePreviousHeightIntersectionAtBoundaries() throws Exception {
        var lava = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.LAVA.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
        int[][] cases = {{-64, -64, 1}, {-17, -16, 1}, {-1, 0, 16}, {15, 16, 1},
                {6063, 6079, 16}, {-128, -65, 1}, {6080, 6100, 3}, {-64, 6079, 1}};
        for (int[] example : cases) {
            var level = level();
            level.height = 6144;
            level.server = allocate(FakeServer.class);
            level.chunks.onlyHome = true;
            var chunk = level.chunks.chunk;
            chunk.firstSectionY = -4;
            chunk.sections = new LevelChunkSection[384];
            java.util.Arrays.fill(chunk.sections, new LevelChunkSection(lava, null));
            var column = POSITION.atY(example[0]);
            var snapshot = LoadedRoadFluids.capture(level, List.of(column), List.of(example[0], example[1]),
                    example[2], false);
            int minY = Math.max(-64, example[0] - 1);
            int maxY = Math.min(6079, example[1] + example[2]);
            for (int index = 0; index < chunk.sections.length; index++) {
                int sectionBase = (chunk.firstSectionY + index) * 16;
                boolean selected = sectionBase <= maxY && sectionBase + 15 >= minY;
                var actual = snapshot.firstHazard(column, sectionBase, sectionBase + 15);
                assertEquals(selected ? column.atY(sectionBase) : null, actual,
                        "高度窗口 " + minY + ".." + maxY + " 的第 " + index + " 节快照必须与原交集规则一致");
            }
            assertEquals(1, chunk.sectionYReads);
        }
    }

    private static FakeLevel level() throws Exception {
        var level = allocate(FakeLevel.class);
        level.height = 384;
        level.chunks = allocate(FakeChunks.class);
        level.chunks.chunk = allocate(FakeChunk.class);
        level.chunks.chunk.firstSectionY = 5;
        level.chunks.state = allocate(ChunkGeneratorStructureState.class);
        return level;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    private static final class FakeServer extends DedicatedServer {
        boolean sameThread = true;
        private FakeServer() { super(null, null, null, null, null, null, null, null); }
        @Override public boolean isSameThread() { return sameThread; }
        @Override public void execute(Runnable task) { task.run(); }
    }

    private static final class FakeLevel extends ServerLevel {
        FakeServer server;
        int height;
        @Override public FakeServer getServer() { return server; }
        @Override public int getMinBuildHeight() { return -64; }
        @Override public int getHeight() { return height; }
        FakeChunks chunks;
        private FakeLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
    }

    private static final class FakeChunks extends ServerChunkCache {
        FakeChunk chunk;
        ChunkGeneratorStructureState state;
        int reads;
        private FakeChunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
        boolean onlyHome;
        @Override public LevelChunk getChunkNow(int x, int z) {
            reads++;
            return onlyHome && (x != -1 || z != 1) ? null : chunk;
        }
        @Override public ChunkGenerator getGenerator() { return null; }
        @Override public ChunkGeneratorStructureState getGeneratorState() { return state; }
        @Override public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean create) {
            throw new AssertionError("终验不得申请区块");
        }
    }

    private static final class FakeChunk extends LevelChunk {
        LevelChunkSection[] sections;
        int firstSectionY;
        int sectionYReads;
        @Override public LevelChunkSection[] getSections() { return sections; }
        @Override public int getSectionYFromSectionIndex(int index) { sectionYReads++; return firstSectionY + index; }
        @Override public ChunkPos getPos() { return new ChunkPos(POSITION); }
        @Override public int getHeight(Heightmap.Types type, int x, int z) { return 80; }
        @Override public int getMinBuildHeight() { return -64; }
        private FakeChunk() { super(null, new ChunkPos(-1, 1)); }
        @Override public BlockState getBlockState(BlockPos position) { return Blocks.WATER.defaultBlockState(); }
    }
}
