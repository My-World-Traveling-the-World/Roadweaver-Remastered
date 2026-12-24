/* 文件职责：把存档 CSV 接入正式精采和只读世界查询，离线回放不启动服务器或区块生成。 */
package net.shiroha233.roadweaver.tuning;

import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.shiroha233.roadweaver.pathfinding.sampling.*;
import net.shiroha233.roadweaver.pathlogic.grade.UnknownEndpointHeightRegistry;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;

/** 高度图仅描述实心地层和表面水，不包含地下洞穴、建筑体素或动态流体。 */
final class SavedTerrainAccess implements AutoCloseable {
    final RealTerrain terrain;
    final ServerLevel level;
    final TerrainSamplingCache cache = new TerrainSamplingCache();
    final AccurateHeightSampler sampler;
    private final boolean dimensionCache;
    private final Queue<Runnable> pendingServerTasks = new ConcurrentLinkedQueue<>();

    SavedTerrainAccess(RealTerrain terrain) throws ReflectiveOperationException {
        this(terrain, SavedTerrainExport.BuildRange.DEFAULT);
    }

    SavedTerrainAccess(RealTerrain terrain, SavedTerrainExport.BuildRange range) throws ReflectiveOperationException {
        this(terrain, range, false);
    }

    /** 冻结旧仓以维度为键且端点锁全局共享，限在独立回放进程内使用。 */
    SavedTerrainAccess(RealTerrain terrain, SavedTerrainExport.BuildRange range, boolean dimensionCache)
            throws ReflectiveOperationException {
        this(terrain, range, dimensionCache, null);
    }

    SavedTerrainAccess(RealTerrain terrain, SavedTerrainExport.BuildRange range, boolean dimensionCache, Path output)
            throws ReflectiveOperationException {
        this.dimensionCache = dimensionCache;
        this.terrain = terrain;
        var replay = allocate(ReplayLevel.class);
        replay.terrain = terrain;
        replay.range = range;
        replay.chunks = allocate(ReplayChunks.class);
        replay.chunks.generator = allocate(ColumnGenerator.class);
        replay.chunks.generator.terrain = terrain;
        replay.chunks.state = allocate(ChunkGeneratorStructureState.class);
        var registries = VanillaRegistries.createLookup();
        var random = RandomState.create(NoiseGeneratorSettings.dummy(), registries.lookupOrThrow(Registries.NOISE), 0L);
        var randomField = ChunkGeneratorStructureState.class.getDeclaredField("randomState");
        randomField.setAccessible(true);
        randomField.set(replay.chunks.state, random);
        var biomeField = ColumnGenerator.class.getDeclaredField("biomeSource");
        biomeField.setAccessible(true);
        biomeField.set(replay.chunks.generator, new FixedBiomeSource(registries.lookupOrThrow(Registries.BIOME)
                .getOrThrow(Biomes.PLAINS)));
        var server = allocate(ReplayServer.class);
        server.output = output;
        // 跳过构造器仍须恢复原版回投队列，后台读取实时区块必须回到所属线程执行。
        var pending = net.minecraft.util.thread.BlockableEventLoop.class.getDeclaredField("pendingRunnables");
        pending.setAccessible(true);
        pending.set(server, pendingServerTasks);
        var thread = MinecraftServer.class.getDeclaredField("serverThread");
        thread.setAccessible(true);
        thread.set(server, Thread.currentThread());
        var serverField = ServerLevel.class.getDeclaredField("server");
        serverField.setAccessible(true);
        serverField.set(replay, server);
        level = replay;
        // 离线端点身份查询只读取本次空结构状态，不能转入真实存档路径。
        var stateType = Class.forName(StructureFileStorage.class.getName() + "$StateData");
        var stateConstructor = stateType.getDeclaredConstructor();
        stateConstructor.setAccessible(true);
        var statesField = StructureFileStorage.class.getDeclaredField("STATE_CACHE");
        statesField.setAccessible(true);
        @SuppressWarnings("unchecked") var states = (Map<Object, Object>) statesField.get(null);
        synchronized (StructureFileStorage.class) {
            states.put(dimensionCache ? level.dimension() : level, stateConstructor.newInstance());
        }
        var constructor = AccurateHeightSampler.class.getDeclaredConstructor(ServerLevel.class, AccurateHeightBackend.class);
        constructor.setAccessible(true);
        sampler = constructor.newInstance(level, new AccurateHeightBackend() {
            @Override public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
                var result = new LinkedHashMap<Long, AccurateHeightChunk>();
                for (long key : keys) {
                    var chunk = new ChunkPos(key);
                    int[] surface = new int[256], floor = new int[256];
                    for (int index = 0; index < surface.length; index++) {
                        int x = chunk.getMinBlockX() + index % 16;
                        int z = chunk.getMinBlockZ() + index / 16;
                        requireColumn(x, z);
                        surface[index] = terrain.surfaceY(x, z);
                        floor[index] = terrain.floorY(x, z);
                    }
                    result.put(key, new AccurateHeightChunk(chunk.x, chunk.z, surface, floor, surface.clone()));
                }
                return result;
            }
            @Override public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
                var result = new LinkedHashMap<Long, AccurateHeightSample>();
                for (var position : positions) {
                    int x = position.getX(), z = position.getZ();
                    requireColumn(x, z);
                    result.put(AccurateHeightSample.key(x, z), new AccurateHeightSample(
                            terrain.surfaceY(x, z), terrain.floorY(x, z), terrain.surfaceY(x, z)));
                }
                return result;
            }
            @Override public String backendName() { return "saved-csv-columns"; }
        });
        var field = TerrainSamplingCache.class.getDeclaredField("accurateSampler");
        field.setAccessible(true);
        field.set(cache, sampler);
        var shared = AccurateHeightSampler.class.getDeclaredField("SHARED_SAMPLERS");
        shared.setAccessible(true);
        @SuppressWarnings("unchecked") var samplers = (Map<ServerLevel, AccurateHeightSampler>) shared.get(null);
        synchronized (samplers) { samplers.put(level, sampler); }
        // 粗缓存与正式入口一样按四格单元索引，列高和水标记取该单元原点。
        for (String name : List.of("heightCache", "oceanFloorCache", "waterCache", "columnWaterCache")) {
            var cached = TerrainSamplingCache.class.getDeclaredField(name);
            cached.setAccessible(true);
            @SuppressWarnings("unchecked") var values = (Map<Long, Object>) cached.get(cache);
            for (int z = terrain.minZ(); z <= terrain.maxZ(); z += 4) {
                for (int x = terrain.minX(); x <= terrain.maxX(); x += 4) {
                    long key = AccurateHeightSample.key(x >> 2, z >> 2);
                    Object value = switch (name) {
                        case "heightCache" -> terrain.surfaceY(x, z);
                        case "oceanFloorCache" -> terrain.floorY(x, z);
                        default -> terrain.isWater(x, z);
                    };
                    values.put(key, value);
                }
            }
        }
    }

    /** 等待后台回投时，仅在离线服务端所属线程泵送原版任务队列。 */
    <T> T await(CompletableFuture<T> future, long timeout, TimeUnit unit)
            throws ExecutionException, InterruptedException, TimeoutException {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("离线服务端任务只能在所属线程执行");
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (!future.isDone()) {
            if (Thread.interrupted()) throw new InterruptedException("离线服务端等待被中断");
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new TimeoutException("离线服务端任务等待超时");
            var task = pendingServerTasks.poll();
            if (task != null) task.run();
            else LockSupport.parkNanos(Math.min(remaining, 1_000_000L));
        }
        return future.get();
    }

    int surface(int x, int z) {
        requireColumn(x, z);
        return terrain.surfaceY(x, z);
    }

    /** 统计正式流体快照对已加载区块入口的查询次数，不触发区块创建。 */
    int loadedChunkQueries() {
        return ((ReplayLevel) level).chunks.queries;
    }

    /** 仅提供指定区块的只读体素，供正式流体快照入口读取；不加载或生成其余区块。 */
    void loadBlocks(Map<BlockPos, BlockState> blocks) throws ReflectiveOperationException {
        var replay = (ReplayLevel) level;
        replay.chunks.loaded = new LinkedHashMap<>();
        for (var entry : blocks.entrySet()) {
            long key = ChunkPos.asLong(entry.getKey().getX() >> 4, entry.getKey().getZ() >> 4);
            var chunk = replay.chunks.loaded.get(key);
            if (chunk == null) {
                chunk = allocate(ReplayChunk.class);
                chunk.terrain = terrain;
                chunk.position = new ChunkPos(key);
                chunk.blocks = new LinkedHashMap<>();
                chunk.firstSectionY = Math.floorDiv(replay.range.minY(), 16);
                chunk.sections = new LevelChunkSection[
                        Math.floorDiv(replay.range.maxYExclusive() - 1, 16) - chunk.firstSectionY + 1];
                for (int i = 0; i < chunk.sections.length; i++) {
                    var states = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                            PalettedContainer.Strategy.SECTION_STATES);
                    chunk.sections[i] = new LevelChunkSection(states, null);
                }
                replay.chunks.loaded.put(key, chunk);
            }
            var point = entry.getKey();
            chunk.blocks.put(point.immutable(), entry.getValue());
            chunk.sections[Math.floorDiv(point.getY(), 16) - chunk.firstSectionY]
                    .setBlockState(point.getX() & 15, point.getY() & 15, point.getZ() & 15, entry.getValue());
        }
    }

    private void requireColumn(int x, int z) {
        if (!terrain.contains(x, z)) throw new IllegalArgumentException("存档缺少施工或修坡列 " + x + "," + z);
    }

    @Override public void close() {
        if (dimensionCache) {
            UnknownEndpointHeightRegistry.clearAll();
            StructureFileStorage.resetSnapshotCache();
        } else {
            UnknownEndpointHeightRegistry.clear(level);
            StructureFileStorage.clearForLevel(level);
        }
        sampler.clear();
        cache.clear();
    }

    /** 跳过世界构造器，只使用下方覆写的只读查询，禁止任何真实区块生成。 */
    private static <T> T allocate(Class<T> type) throws ReflectiveOperationException {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((sun.misc.Unsafe) field.get(null)).allocateInstance(type));
    }

    /** 纵断面拒绝时把可重放的约束快照写入本次输出目录。 */
    private static final class ReplayServer extends DedicatedServer {
        private Path output;
        private ReplayServer() {
            super(null, null, null, null, null, null, null, null);
        }

        @Override public Path getWorldPath(LevelResource resource) {
            if (output == null || resource != LevelResource.ROOT) {
                throw new UnsupportedOperationException("离线世界仅提供本轮诊断目录");
            }
            return output;
        }
    }

    private static final class ReplayLevel extends ServerLevel {
        RealTerrain terrain;
        SavedTerrainExport.BuildRange range;
        ReplayChunks chunks;
        private ReplayLevel() { super(null, null, null, null, null, null, null, false, 0, List.of(), false, null); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public BlockPos getSharedSpawnPos() { return null; }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
        @Override public int getSeaLevel() { return 63; }
        @Override public long getSeed() { return 0L; }
        @Override public int getMinBuildHeight() { return range.minY(); }
        @Override public int getHeight() { return range.maxYExclusive() - range.minY(); }
        @Override public int getHeight(Heightmap.Types type, int x, int z) {
            if (!terrain.contains(x, z)) throw new IllegalArgumentException("存档缺少世界查询列 " + x + "," + z);
            return type == Heightmap.Types.OCEAN_FLOOR_WG || type == Heightmap.Types.OCEAN_FLOOR
                    ? terrain.floorY(x, z) : terrain.surfaceY(x, z);
        }
        @Override public BlockState getBlockState(BlockPos position) {
            int x = position.getX(), z = position.getZ();
            if (!terrain.contains(x, z)) throw new IllegalArgumentException("存档缺少体素模型列 " + x + "," + z);
            if (position.getY() < terrain.floorY(x, z)) return Blocks.STONE.defaultBlockState();
            return position.getY() < terrain.surfaceY(x, z) ? Blocks.WATER.defaultBlockState() : Blocks.AIR.defaultBlockState();
        }
        @Override public boolean setBlock(BlockPos position, BlockState state, int flags, int recursion) {
            throw new UnsupportedOperationException("离线定稿回放禁止世界写入");
        }
    }

    private static final class ReplayChunks extends ServerChunkCache {
        ColumnGenerator generator;
        ChunkGeneratorStructureState state;
        Map<Long, ReplayChunk> loaded;
        int queries;
        private ReplayChunks() { super(null, null, null, null, null, null, 0, 0, false, null, null, null); }
        @Override public LevelChunk getChunkNow(int x, int z) {
            queries++;
            return loaded == null ? null : loaded.get(ChunkPos.asLong(x, z));
        }
        @Override public ChunkGenerator getGenerator() { return generator; }
        @Override public ChunkGeneratorStructureState getGeneratorState() { return state; }
        @Override public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean create) {
            throw new UnsupportedOperationException("离线定稿回放禁止加载或生成区块");
        }
    }

    /** 区块只读查询沿用 CSV 地层，指定体素另外进入正式节快照。 */
    private static final class ReplayChunk extends LevelChunk {
        RealTerrain terrain;
        ChunkPos position;
        Map<BlockPos, BlockState> blocks;
        LevelChunkSection[] sections;
        int firstSectionY;
        private ReplayChunk() { super(null, new ChunkPos(0, 0)); }
        @Override public ChunkPos getPos() { return position; }
        @Override public LevelChunkSection[] getSections() { return sections; }
        @Override public int getSectionYFromSectionIndex(int index) { return firstSectionY + index; }
        @Override public int getMinBuildHeight() { return firstSectionY * 16; }
        @Override public int getHeight() { return sections.length * 16; }
        @Override public int getHeight(Heightmap.Types type, int x, int z) {
            return terrain.surfaceY(position.getMinBlockX() + (x & 15), position.getMinBlockZ() + (z & 15)) - 1;
        }
        @Override public BlockState getBlockState(BlockPos point) {
            var explicit = blocks.get(point);
            if (explicit != null) return explicit;
            int floor = terrain.floorY(point.getX(), point.getZ());
            int surface = terrain.surfaceY(point.getX(), point.getZ());
            return (point.getY() < floor ? Blocks.STONE : point.getY() < surface ? Blocks.WATER : Blocks.AIR)
                    .defaultBlockState();
        }
    }

    /** 原始地形查询同样读取 CSV，不能另用噪声地形给存档高度模型补洞口。 */
    private static final class ColumnGenerator extends FlatLevelSource {
        RealTerrain terrain;
        net.minecraft.world.level.biome.BiomeSource biomeSource;
        private ColumnGenerator() { super(null); }
        @Override public net.minecraft.world.level.biome.BiomeSource getBiomeSource() { return biomeSource; }
        @Override public int getBaseHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor height, RandomState random) {
            if (!terrain.contains(x, z)) throw new IllegalArgumentException("存档缺少原始地形列 " + x + "," + z);
            return type == Heightmap.Types.OCEAN_FLOOR_WG ? terrain.floorY(x, z) : terrain.surfaceY(x, z);
        }
        @Override public NoiseColumn getBaseColumn(int x, int z, LevelHeightAccessor height, RandomState random) {
            int surface = getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, height, random);
            int floor = terrain.floorY(x, z);
            var blocks = new BlockState[height.getMaxBuildHeight() - height.getMinBuildHeight()];
            for (int i = 0; i < blocks.length; i++) {
                int y = height.getMinBuildHeight() + i;
                blocks[i] = (y < floor ? Blocks.STONE : y < surface ? Blocks.WATER : Blocks.AIR).defaultBlockState();
            }
            return new NoiseColumn(height.getMinBuildHeight(), blocks);
        }
    }
}
