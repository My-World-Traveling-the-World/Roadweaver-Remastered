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
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException;
import net.shiroha233.roadweaver.pathlogic.tunnel.DryRoadCutFinalizer;
import net.shiroha233.roadweaver.pathlogic.tunnel.HalfOpenTunnelRecovery;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 真实forWorld接线与局部原始列缓存共同受测，任何隐式申请区块都会立即失败。 */
final class PlanningBlockReadsTest {
    private static final BlockPos POSITION = new BlockPos(-1, 65, 16);
    private static final long KEY = AccurateHeightSample.key(-1, 16);

    @Test
    void carvedStoneCanGuideTunnelSelectionBeforeBuildingsAreComplete() {
        var tag = new net.minecraft.nbt.CompoundTag();
        for (var name : List.of("minecraft:noise", "surface", "missing")) {
            tag.putString("Status", name);
            assertFalse(SavedRoadChunks.supportsRead(tag, ChunkStatus.CARVERS));
        }
        for (var name : List.of("minecraft:carvers", "features", "minecraft:light")) {
            tag.putString("Status", name);
            assertTrue(SavedRoadChunks.supportsRead(tag, ChunkStatus.CARVERS));
            assertFalse(SavedRoadChunks.supportsRead(tag, ChunkStatus.FULL));
        }
        tag.putString("Status", "minecraft:full");
        assertTrue(SavedRoadChunks.supportsRead(tag, ChunkStatus.FULL));
    }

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
    void evictedTunnelColumnsStillReadLoadedBlocksBeforeNaturalTerrain() {
        var authorized = new java.util.HashSet<Long>();
        for (int x = -1; x < 256; x++) authorized.add(AccurateHeightSample.key(x, 16));
        var loaded = new java.util.concurrent.atomic.AtomicReference<BlockState>();
        var reads = new AtomicInteger();
        var blocks = new PlanningBlockReads(authorized, p -> loaded.get(), (x, z) -> {
            reads.incrementAndGet();
            return new NoiseColumn(65, new BlockState[]{Blocks.STONE.defaultBlockState(), Blocks.WATER.defaultBlockState()});
        }, (x, z) -> null);
        for (int x = -1; x < 256; x++) assertTrue(blocks.get(new BlockPos(x, 65, 16)).is(Blocks.STONE));
        loaded.set(Blocks.GLASS.defaultBlockState());
        assertTrue(blocks.get(POSITION).is(Blocks.GLASS));
        assertEquals(257, reads.get());
        loaded.set(null);
        assertTrue(blocks.get(POSITION).is(Blocks.STONE));
        assertTrue(blocks.get(POSITION.above()).is(Blocks.WATER));
        assertEquals(258, reads.get(), "补回同一洞壳列后继续复用");
        assertThrows(PlanningSnapshotUnavailableException.class, () -> blocks.get(POSITION.west()));
    }

    @Test
    void confirmedRiverWaterUsesTheBedAndSurfaceBounds() {
        var waterReads = new AtomicInteger();
        var blocks = new PlanningBlockReads(Set.of(KEY), position -> Blocks.STONE.defaultBlockState(),
                (x, z) -> { throw new AssertionError("已加载数据不补采噪声列"); },
                (x, z) -> {
                    waterReads.incrementAndGet();
                    return new StreamsReflowingCompat.SurfaceWater(66, 64, false);
                });
        assertTrue(blocks.get(POSITION.atY(64)).is(Blocks.STONE));
        assertTrue(blocks.get(POSITION).is(Blocks.WATER));
        assertTrue(blocks.get(POSITION.atY(66)).is(Blocks.WATER));
        assertTrue(blocks.get(POSITION.atY(67)).is(Blocks.STONE));
        assertEquals(1, waterReads.get(), "同一候选的整列水位只读一次");
        var unknown = new PlanningBlockReads(Set.of(KEY), position -> Blocks.STONE.defaultBlockState(),
                (x, z) -> null, (x, z) -> new StreamsReflowingCompat.SurfaceWater(Integer.MIN_VALUE, Integer.MIN_VALUE, false));
        assertThrows(PlanningSnapshotUnavailableException.class, () -> unknown.get(POSITION));
    }

    @Test
    void naturalBridgeHeightUsesOnlyConsistentCandidateSamplesEvenWhenTheLiveChunkIsWet() throws Exception {
        var level = level();
        long inconsistent = AccurateHeightSample.key(0, 16);
        var context = RoadConstructionVolumePlanner.Context.forWorld(level, allocate(AccurateHeightSampler.class),
                StreamsReflowingCompat.openSession(null), Map.of(
                        KEY, new AccurateHeightSample(65, 51, 65),
                        inconsistent, new AccurateHeightSample(61, 62, 61)));
        var reads = assertInstanceOf(PlanningBlockReads.class, context.blockAt());
        assertEquals(65, reads.firstAirY(KEY));
        assertEquals(Integer.MAX_VALUE, reads.firstAirY(inconsistent));
        assertEquals(Integer.MAX_VALUE, reads.firstAirY(AccurateHeightSample.key(-1, 17)));
        assertEquals(0, level.chunks.reads);
        assertTrue(reads.get(POSITION).is(Blocks.WATER), "精采天然高度不能覆盖真实区块中的方块");
        level.chunks.chunk = null;
        assertTrue(reads.get(POSITION).isAir(), "区块缺席时可直接确认天然净空，夹具没有可供回源的生成器");
        assertEquals(2, level.chunks.reads, "即使精采确认净空也要重新查实时区块");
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
    void disablingBuildingAvoidanceNeedsNoSnapshotAndKeepsTheCapturedSetting() throws Exception {
        var level = level();
        level.chunks.chunk.blocks = position -> Blocks.STONE.defaultBlockState();
        var config = new ModConfig();
        config.structurePrediction().setStructureAvoidanceEnabled(false);
        RoadConstructionVolumePlanner.Context context;
        try (var ignored = ConfigService.useRouteSettings(config)) {
            context = RoadConstructionVolumePlanner.Context.forWorld(level, allocate(AccurateHeightSampler.class),
                    StreamsReflowingCompat.openSession(null), Map.of(KEY, new AccurateHeightSample(128, 128, 128)));
        }
        config.structurePrediction().setStructureAvoidanceEnabled(true);
        var road = new RoadData(1, 0, List.of(), List.of(), List.of(), List.of(), List.of(),
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        assertFalse(context.blockAt().optionalBlocked(road, POSITION),
                "关闭普通建筑避让的候选不应请求本来就未创建的建筑快照");
        assertThrows(PlanningSnapshotUnavailableException.class,
                () -> context.blockAt().optionalBlocked(road, POSITION.east()),
                "关闭建筑避让仍要求当前列具有真实采样授权");
        level.chunks.chunk.blocks = position -> Blocks.CHEST.defaultBlockState();
        assertTrue(context.blockAt().optionalBlocked(road, POSITION), "方块实体仍独立保护");
        level.chunks.chunk.blocks = position -> Blocks.BEDROCK.defaultBlockState();
        assertTrue(context.blockAt().optionalBlocked(road, POSITION), "基岩仍独立保护");
        var upper = new BlockState(Blocks.STONE, new it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap<>(),
                com.mojang.serialization.MapCodec.unit(Blocks.STONE::defaultBlockState)) {
            @Override public net.minecraft.core.Holder<Block> getBlockHolder() {
                return net.minecraft.core.Holder.Reference.createStandAlone(
                        net.minecraft.core.registries.BuiltInRegistries.BLOCK.holderOwner(),
                        net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.BLOCK,
                                net.minecraft.resources.ResourceLocation.parse("waystones:waystone")));
            }
        };
        assertFalse(upper.hasBlockEntity(), "夹具明确模拟无方块实体的上半部");
        level.chunks.chunk.blocks = position -> upper;
        assertTrue(context.blockAt().optionalBlocked(road, POSITION), "传送石上半部按方块归属独立保护");
        level.chunks.chunk.blocks = position -> Blocks.STONE.defaultBlockState();
        var shape = tannyjung.tanshugetrees_handcode.systems.Caches.TreeShape.data;
        try {
            tannyjung.tanshugetrees_handcode.systems.Caches.TreeShape.data = new short[]{1143, 0, 0, 0};
            assertTrue(HugeTreeReservation.reserveResult(level, "trees/guard", POSITION, null, -1).reserved());
            assertTrue(context.blockAt().optionalBlocked(road, POSITION), "巨树预留仍独立保护");
        } finally {
            tannyjung.tanshugetrees_handcode.systems.Caches.TreeShape.data = shape;
            HugeTreeReservation.clearForLevel(level);
        }
        assertFalse(context.blockAt().optionalBlocked(road, POSITION), "释放树预留后普通石列继续可用");
    }

    @Test
    void disabledBuildingsStillCheckTheRealWallPort(@TempDir java.nio.file.Path folder) throws Exception {
        var source = folder.resolve("WallRoadApi.java");
        java.nio.file.Files.writeString(source, """
                package local.plaincraft.greatwall.api;
                public final class WallRoadApi {
                    public static boolean blocks(int x, int y, int z) { return x == -1 && z == 16 && y == 65; }
                    public static boolean biomeExcludesRoad(int x, int z) { return false; }
                }
                """);
        assertEquals(0, javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-encoding", "UTF-8", "-proc:none", "-d", folder.toString(), source.toString()));
        var classes = RoadConstructionVolumePlanner.class.getProtectionDomain().getCodeSource().getLocation();
        var guardClasses = net.shiroha233.roadweaver.compat.GreatWallRoadGuard.class
                .getProtectionDomain().getCodeSource().getLocation();
        try (var loader = new java.net.URLClassLoader(new java.net.URL[]{folder.toUri().toURL(), classes, guardClasses},
                getClass().getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith(RoadConstructionVolumePlanner.class.getName())
                        || name.startsWith(PlanningBlockReads.class.getName())
                        || name.startsWith("net.shiroha233.roadweaver.compat.GreatWallRoadGuard")
                        || name.startsWith("net.shiroha233.roadweaver.compat.WallRoadAdapter")
                        || name.equals("local.plaincraft.greatwall.api.WallRoadApi")) {
                    synchronized (getClassLoadingLock(name)) {
                        var loaded = findLoadedClass(name);
                        if (loaded == null) loaded = findClass(name);
                        if (resolve) resolveClass(loaded);
                        return loaded;
                    }
                }
                return super.loadClass(name, resolve);
            }
        }) {
            var level = level();
            level.chunks.chunk.blocks = position -> Blocks.STONE.defaultBlockState();
            var config = new ModConfig();
            config.structurePrediction().setStructureAvoidanceEnabled(false);
            var contextClass = loader.loadClass(RoadConstructionVolumePlanner.Context.class.getName());
            var factory = contextClass.getMethod("forWorld", ServerLevel.class, AccurateHeightSampler.class,
                    StreamsReflowingCompat.SamplingSession.class, Map.class);
            Object context;
            try (var ignored = ConfigService.useRouteSettings(config)) {
                context = factory.invoke(null, level, allocate(AccurateHeightSampler.class),
                        StreamsReflowingCompat.openSession(null), Map.of(KEY, new AccurateHeightSample(128, 128, 128)));
            }
            var blocks = (net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionVolumes.BlockLookup)
                    contextClass.getMethod("blockAt").invoke(context);
            assertTrue(blocks.optionalBlocked(null, POSITION), "关闭建筑开关仍须查询实际长城接口");
            assertFalse(blocks.optionalBlocked(null, POSITION.above()), "三维长城保护不能错误扩成整列");
        }
    }

    @Test
    void actualWorldHalfOpenRecoveryWorksWithoutBuildingSnapshots() throws Exception {
        var level = level();
        var sampler = cliffSampler();
        var cache = new TerrainSamplingCache();
        var samplerField = TerrainSamplingCache.class.getDeclaredField("accurateSampler");
        samplerField.setAccessible(true);
        samplerField.set(cache, sampler);
        var config = new ModConfig();
        config.structurePrediction().setStructureAvoidanceEnabled(false);
        try (var ignored = ConfigService.useRouteSettings(config)) {
            var centers = java.util.stream.IntStream.range(0, 60)
                    .mapToObj(x -> new BlockPos(x, 64, 0)).toList();
            var original = new RoadData(5, 0, List.of(), List.of(),
                    PathPostProcessor.rasterizeStations(centers, 5), List.of(),
                    java.util.Collections.nCopies(60, 64), 121L, 122L);
            var shelf = DryRoadCutFinalizer.repairSideFill(level, original, cache, 20, 40, 30, 4,
                    candidate -> RoadDataValidator.validateFinalRoad(candidate).valid());
            assertNotSame(original, shelf);
            assertEquals(1, shelf.roadSegmentList().get(30).openTunnelSide());
            var section = PlannedSectionBuilder.plannedSection(shelf.roadSegmentList().get(30), 30,
                    shelf.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList(),
                    shelf.targetY().stream().mapToInt(Integer::intValue).toArray(), 16);
            var wet = section.walls().stream().filter(column -> cliffGround(column) >= 66)
                    .findFirst().orElseThrow().above();
            level.chunks.chunk.blocks = position -> position.equals(wet)
                    ? Blocks.WATER.defaultBlockState() : Blocks.STONE.defaultBlockState();
            var checks = new AtomicInteger();
            var recovered = HalfOpenTunnelRecovery.recover(level, shelf, cache,
                    StreamsReflowingCompat.openSession(null), candidate -> { checks.incrementAndGet(); return true; });
            assertNotSame(shelf, recovered, "正式世界入口应完成闭洞及新外扩列枚举");
            assertEquals(1, checks.get(), "完整施工枚举成功后才交给后续验收");
            assertEquals(0, recovered.roadSegmentList().get(30).openTunnelSide());
            assertEquals(shelf.targetY(), recovered.targetY());
            assertEquals(shelf.spans(), recovered.spans());
        }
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

    private static int cliffGround(BlockPos column) {
        if (column.getX() < 20 || column.getX() > 40) return 64;
        return column.getZ() <= -3 ? 66 : column.getZ() < 0 ? 64 : 55;
    }

    private static AccurateHeightSampler cliffSampler() throws Exception {
        var backend = new AccurateHeightBackend() {
            @Override public Map<Long, AccurateHeightChunk> sampleChunks(java.util.Collection<Long> chunks) {
                throw new AssertionError("挂壁恢复只能按所需列采样");
            }
            @Override public Map<Long, AccurateHeightSample> samplePositions(java.util.Collection<BlockPos> columns) {
                var result = new java.util.HashMap<Long, AccurateHeightSample>();
                for (var column : columns) {
                    int y = cliffGround(column);
                    result.put(AccurateHeightSample.key(column.getX(), column.getZ()),
                            new AccurateHeightSample(y, y, y));
                }
                return result;
            }
            @Override public String backendName() { return "wet-shelf-columns"; }
        };
        var constructor = AccurateHeightSampler.class.getDeclaredConstructor(ServerLevel.class, AccurateHeightBackend.class);
        constructor.setAccessible(true);
        return constructor.newInstance(null, backend);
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
        @Override public net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension() {
            return net.minecraft.world.level.Level.OVERWORLD;
        }
        @Override public long getSeed() { return 0L; }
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
        java.util.function.Function<BlockPos, BlockState> blocks;
        LevelChunkSection[] sections;
        int firstSectionY;
        int sectionYReads;
        @Override public LevelChunkSection[] getSections() { return sections; }
        @Override public int getSectionYFromSectionIndex(int index) { sectionYReads++; return firstSectionY + index; }
        @Override public ChunkPos getPos() { return new ChunkPos(POSITION); }
        @Override public int getHeight(Heightmap.Types type, int x, int z) { return 80; }
        @Override public int getMinBuildHeight() { return -64; }
        private FakeChunk() { super(null, new ChunkPos(-1, 1)); }
        @Override public BlockState getBlockState(BlockPos position) {
            return blocks == null ? Blocks.WATER.defaultBlockState() : blocks.apply(position);
        }
    }
}
