/* 文件职责：在同一临时存档验证粗地形瓦片的生成器隔离、旧路径失效和版本清理。 */
package net.shiroha233.roadweaver.persistence.files;

import com.mojang.serialization.DynamicOps;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.RegistrySetBuilder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.flat.FlatLayerInfo;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.storage.LevelResource;
import net.shiroha233.roadweaver.generation.InitialGenManager;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTile;
import net.shiroha233.roadweaver.pathfinding.terrain.region.CoarseTerrainTileKey;
import net.shiroha233.roadweaver.persistence.WorldgenFingerprintService;
import net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class CoarseTerrainTileFileStorageTest {
    private static HolderLookup.Provider registries;
    private static RegistryAccess access;
    private final List<ServerLevel> levels = new ArrayList<>();
    @TempDir Path save;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        registries = VanillaRegistries.createLookup();
        access = serializationAccess(registries);
    }

    private static RegistryAccess serializationAccess(HolderLookup.Provider provider) {
        return new RegistryAccess.ImmutableRegistryAccess(List.of()) {
            @Override public <V> RegistryOps<V> createSerializationContext(DynamicOps<V> ops) {
                return provider.createSerializationContext(ops);
            }
        };
    }

    @Test void failedPrerequisiteDoesNotQueueRegionsOrPersistFailureForTheSameGenerator() throws Exception {
        var level = world(42, flat(4));
        try {
            InitialGenManager.reserveStartup(level);
            InitialGenManager.failStartup(level);
            assertEquals("FAILED", RoadPlanningReadinessIndex.requestRegion(level, -9, 4));
            assertEquals("FAILED", RoadPlanningReadinessIndex.regionState(level, -9, 4));
            InitialGenManager.resetForServerStop();
            assertEquals("UNPLANNED", RoadPlanningReadinessIndex.regionState(world(42, flat(4)), -9, 4));
        } finally {
            InitialGenManager.resetForServerStop();
            RoadPlanningReadinessIndex.clearRuntime();
        }
    }

    @Test
    void differentPayloadUnderTheSameNoiseSettingsKeyInvalidatesTheTile() throws Exception {
        var key = key(2);
        CoarseTerrainTileFileStorage.saveTile(overworldWithSeaLevel(63), tile(key, 72));
        assertHeight(overworldWithSeaLevel(63), key, 72);
        assertNull(CoarseTerrainTileFileStorage.loadTile(overworldWithSeaLevel(69), key));
    }

    private TestLevel overworldWithSeaLevel(int seaLevel) throws Exception {
        var defaults = NoiseGeneratorSettings.dummy();
        var settings = new NoiseGeneratorSettings(defaults.noiseSettings(), defaults.defaultBlock(), defaults.defaultFluid(),
                defaults.noiseRouter(), defaults.surfaceRule(), List.of(), seaLevel, true, false, false, false);
        var plains = registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS).value();
        var lookup = new RegistrySetBuilder()
                .add(Registries.BIOME, context -> context.register(Biomes.PLAINS, plains))
                .add(Registries.NOISE_SETTINGS, context -> context.register(NoiseGeneratorSettings.OVERWORLD, settings))
                .build(RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        var biome = new FixedBiomeSource(lookup.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS));
        var holder = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var level = world(42, new NoiseBasedChunkGenerator(biome, holder));
        level.registry = serializationAccess(lookup);
        return level;
    }

    @AfterEach
    void unload() {
        levels.forEach(WorldgenFingerprintService::clear);
    }

    @Test
    void reopeningOneSaveReusesOnlyMatchingGeneratorParametersAndSeed() throws Exception {
        var key = key(2);
        var first = world(42, flat(4));
        CoarseTerrainTileFileStorage.saveTile(first, tile(key, 72));
        WorldgenFingerprintService.clear(first);
        assertHeight(world(42, flat(4)), key, 72);
        assertNull(CoarseTerrainTileFileStorage.loadTile(world(43, flat(4)), key));
        assertNull(CoarseTerrainTileFileStorage.loadTile(world(42, flat(7)), key));

        var noise = world(42, noise(Biomes.PLAINS, NoiseGeneratorSettings.OVERWORLD));
        assertNull(CoarseTerrainTileFileStorage.loadTile(noise, key));
        CoarseTerrainTileFileStorage.saveTile(noise, tile(key, 99));
        WorldgenFingerprintService.clear(noise);
        assertHeight(world(42, noise(Biomes.PLAINS, NoiseGeneratorSettings.OVERWORLD)), key, 99);
        assertNull(CoarseTerrainTileFileStorage.loadTile(world(42, noise(Biomes.OCEAN, NoiseGeneratorSettings.OVERWORLD)), key));
        assertNull(CoarseTerrainTileFileStorage.loadTile(world(42, noise(Biomes.PLAINS, NoiseGeneratorSettings.AMPLIFIED)), key));
        assertHeight(world(42, flat(4)), key, 72);
    }

    @Test
    void neverFallsBackToEitherUnfingerprintedLayout() throws Exception {
        var level = world(42, flat(4));
        var root = FileStoragePathResolver.categoryRoot(level, "terrain");
        var key = key(2);
        byte[] bytes = CoarseTerrainTileFileStorage.encode(tile(key, 13));
        for (String oldPath : List.of("1/8/-1/3.bin", "2/1/8/-1/3.bin")) {
            Path file = root.resolve(oldPath);
            Files.createDirectories(file.getParent());
            Files.write(file, bytes);
            assertNull(CoarseTerrainTileFileStorage.loadTile(level, key), oldPath);
        }
        CoarseTerrainTileFileStorage.saveTile(level, tile(key, 86));
        assertHeight(level, key, 86);
    }

    @Test
    void missingGeneratorIdentityDisablesDiskForThatLevelAndCancellationIsRetryable() throws Exception {
        var key = key(2);
        var level = world(42, flat(4));
        CoarseTerrainTileFileStorage.saveTile(level, tile(key, 72));
        var reopened = world(42, flat(4));
        reopened.chunks.failure = new CancellationException();
        assertThrows(CancellationException.class, () -> CoarseTerrainTileFileStorage.loadTile(reopened, key));
        reopened.chunks.failure = null;
        assertHeight(reopened, key, 72);

        var broken = world(42, flat(4));
        broken.chunks.failure = new IllegalStateException("模拟生成器身份不可用");
        assertNull(CoarseTerrainTileFileStorage.loadTile(broken, key));
        broken.chunks.failure = null;
        CoarseTerrainTileFileStorage.saveTile(broken, tile(key, 99));
        assertNull(CoarseTerrainTileFileStorage.loadTile(broken, key));
        WorldgenFingerprintService.clear(broken);
        assertHeight(broken, key, 72);
    }

    @Test
    void cleanupOnlyRetiresOlderSchemasAndPreservesUnknownEntries() throws Exception {
        var level = world(42, flat(4));
        for (int schema = 1; schema <= 3; schema++) {
            CoarseTerrainTileFileStorage.saveTile(level, tile(key(schema), 50 + schema));
        }
        var root = FileStoragePathResolver.categoryRoot(level, "terrain");
        Path unknown = Files.writeString(root.resolve("notes.txt"), "保留");
        Path unversioned = root.resolve("1/8/-1/3.bin");
        Files.createDirectories(unversioned.getParent());
        Files.write(unversioned, CoarseTerrainTileFileStorage.encode(tile(key(1), 12)));
        CoarseTerrainTileFileStorage.deleteBySchemaVersion(level, 0);
        assertHeight(level, key(1), 51);
        CoarseTerrainTileFileStorage.deleteBySchemaVersion(level, 2);
        CoarseTerrainTileFileStorage.deleteBySchemaVersion(level, 2);
        assertNull(CoarseTerrainTileFileStorage.loadTile(level, key(1)));
        assertHeight(level, key(2), 52);
        assertHeight(level, key(3), 53);
        assertTrue(Files.exists(unversioned));
        assertEquals("保留", Files.readString(unknown));
    }

    private static void assertHeight(ServerLevel level, CoarseTerrainTileKey key, int height) {
        var loaded = CoarseTerrainTileFileStorage.loadTile(level, key);
        assertNotNull(loaded);
        assertEquals(height, loaded.heights()[0]);
    }

    private static CoarseTerrainTileKey key(int schema) {
        return new CoarseTerrainTileKey(Level.OVERWORLD.location(), -1, 3, 1, 8, schema);
    }

    private static CoarseTerrainTile tile(CoarseTerrainTileKey key, int height) {
        var samples = new short[key.sampleWidth() * key.sampleHeight()];
        Arrays.fill(samples, (short) height);
        return new CoarseTerrainTile(key, 63, key.sampleWidth(), key.sampleHeight(), samples, samples, new byte[samples.length]);
    }

    private static FlatLevelSource flat(int thickness) {
        var biome = registries.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        var settings = new FlatLevelGeneratorSettings(Optional.empty(), biome, List.of());
        settings.getLayersInfo().add(new FlatLayerInfo(thickness, Blocks.STONE));
        settings.updateLayers();
        return new FlatLevelSource(settings);
    }

    private static NoiseBasedChunkGenerator noise(ResourceKey<Biome> biome, ResourceKey<NoiseGeneratorSettings> settings) {
        var source = new FixedBiomeSource(registries.lookupOrThrow(Registries.BIOME).getOrThrow(biome));
        return new NoiseBasedChunkGenerator(source, registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(settings));
    }

    // 仅装配读写入口需要的世界查询。文件进入本用例的临时目录，生成器使用原版编解码器。
    private TestLevel world(long seed, ChunkGenerator generator) throws Exception {
        var level = allocate(TestLevel.class);
        level.server = allocate(TestServer.class);
        level.server.root = save;
        level.chunks = allocate(TestChunks.class);
        level.chunks.generator = generator;
        level.seed = seed;
        level.registry = access;
        levels.add(level);
        return level;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    private static final class TestLevel extends ServerLevel {
        TestServer server;
        TestChunks chunks;
        long seed;
        RegistryAccess registry;
        private TestLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public TestServer getServer() { return server; }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public RegistryAccess registryAccess() { return registry; }
        @Override public long getSeed() { return seed; }
        @Override public net.minecraft.core.BlockPos getSharedSpawnPos() { return net.minecraft.core.BlockPos.ZERO; }
    }

    private static final class TestChunks extends ServerChunkCache {
        ChunkGenerator generator;
        RuntimeException failure;
        private TestChunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
        @Override public ChunkGenerator getGenerator() {
            if (failure != null) throw failure;
            return generator;
        }
    }

    private static final class TestServer extends DedicatedServer {
        Path root;
        private TestServer() { super(null, null, null, null, null, null, null, null); }
        @Override public Path getWorldPath(LevelResource resource) { return root; }
    }
}
