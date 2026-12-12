/* 文件职责：重放海滩村道上方的雕刻范围，按层对照完工存档的方块。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipFile;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.data.worldgen.Carvers;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import net.minecraft.world.level.levelgen.carver.ConfiguredWorldCarver;

/** 依次传入 Terralith 包、完工服目录、Tectonic 包和 CTOV 包。后三项可从末尾省略。 */
public final class SavedBeachCarverReplay {
    // 海滩第 43、72、107 片相接的 3×12 段，投影前 Y=63，完工路面 Y=62。
    private static final int MIN_X = -1601, MAX_X = -1599;
    private static final int MIN_Z = 1189, MAX_Z = 1200;
    private static final String CONFIG = "data/minecraft/worldgen/configured_carver/canyon.json";

    private SavedBeachCarverReplay() {}

    public static void main(String[] args) throws IOException {
        if (args.length < 1 || args.length > 4) throw new IllegalArgumentException("需要 Terralith 包，可选服目录、Tectonic 包和 CTOV 包");
        Path jar = Path.of(args[0]).toAbsolutePath();
        Path server = args.length >= 2 ? Path.of(args[1]) : jar.getParent().getParent();
        Path world = server.resolve("world");
        long seed = SavedVillageSurfaces.seed(world.resolve("level.dat"));
        byte[] region = Files.readAllBytes(world.resolve("region/r.-4.2.mca"));
        var range = savedChunk(region, MIN_X >> 4, MIN_Z >> 4).range();
        int height = range.maxYExclusive() - range.minY();
        var bounds = LevelHeightAccessor.create(range.minY(), height);

        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var lookup = VanillaRegistries.createLookup();
        var beach = lookup.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.BEACH);
        // 空区块初始化时按平原键取默认群系。回放区只含石头与空气，跳过地表铺沙。
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        biomes.register(Biomes.PLAINS, beach.value(), RegistrationInfo.BUILT_IN);
        biomes.freeze();
        var context = context(beach, bounds);
        var registry = lookup.lookupOrThrow(Registries.CONFIGURED_CARVER);
        // 以本次存档的雕刻器顺序设种子。原版峡谷作为同序号对照单独计算。
        var canyon = new Scenario("Terralith 峡谷", 2, canyon(jar, lookup));
        var cases = List.of(
                new Scenario("普通洞穴", 0, registry.getOrThrow(Carvers.CAVE).value()),
                new Scenario("深层洞穴", 1, registry.getOrThrow(Carvers.CAVE_EXTRA_UNDERGROUND).value()),
                new Scenario("原版峡谷", 2, registry.getOrThrow(Carvers.CANYON).value()),
                canyon);
        System.out.println("种子=" + seed + " 高度范围=" + range);
        for (var scenario : cases) {
            var layers = new TreeMap<Integer, Map<String, Integer>>();
            for (int x = MIN_X >> 4; x <= MAX_X >> 4; x++) {
                for (int z = MIN_Z >> 4; z <= MAX_Z >> 4; z++) {
                    var saved = savedChunk(region, x, z);
                    if (!saved.range().equals(range)) throw new IOException("海滩区块高度范围不一致");
                    var empty = new ProtoChunk(new ChunkPos(x, z), UpgradeData.EMPTY, bounds, biomes, null);
                    var mask = scenario.scan(seed, context, empty, beach, null);
                    compare(mask, empty.getPos(), saved, layers);
                }
            }
            System.out.println(scenario.name() + " " + layers);
        }
        if (args.length >= 3) {
            var tectonic = Path.of(args[2]);
            var preset = SavedBeachAquifer.load(jar, tectonic, lookup, bounds, seed, null);
            Path file = server.resolve("config/tectonic.json");
            var configured = args.length == 4 || Files.exists(file) ? SavedBeachAquifer.load(jar, tectonic, lookup, bounds, seed,
                    SavedTectonicConfig.read(file, bounds)) : null;
            var carved = new HashMap<BlockPos, BlockState>();
            var estimates = new TreeMap<String, Integer>();
            int changes = 0;
            var layers = new TreeMap<Integer, Map<String, Integer>>();
            for (int x = MIN_X >> 4; x <= MAX_X >> 4; x++) {
                for (int z = MIN_Z >> 4; z <= MAX_Z >> 4; z++) {
                    var saved = savedChunk(region, x, z);
                    var target = new ChunkPos(x, z);
                    var reference = stoneSection(target, bounds, biomes);
                    var base = preset.forChunk(reference);
                    canyon.scan(seed, context, reference, beach, base.aquifer());
                    var chunk = configured == null ? reference : stoneSection(target, bounds, biomes);
                    var noise = configured == null ? base : configured.forChunk(chunk);
                    if (configured != null) canyon.scan(seed, context, chunk, beach, noise.aquifer());
                    for (var pos : roadSection(chunk.getPos())) {
                        carved.put(pos.immutable(), chunk.getBlockState(pos));
                        if (chunk.getBlockState(pos) != reference.getBlockState(pos)) changes++;
                        if (pos.getY() == 63) {
                            int first = base.preliminarySurfaceLevel(pos.getX(), pos.getZ());
                            int second = noise.preliminarySurfaceLevel(pos.getX(), pos.getZ());
                            estimates.merge(first + " -> " + second, 1, Integer::sum);
                        }
                        String before = BuiltInRegistries.BLOCK.getKey(chunk.getBlockState(pos).getBlock()).toString();
                        String after = saved.blockState(pos.getX(), pos.getY(), pos.getZ()).getString("Name");
                        layers.computeIfAbsent(pos.getY(), ignored -> new TreeMap<>())
                                .merge(before + " -> " + after, 1, Integer::sum);
                    }
                }
            }
            if (configured != null) System.out.println("预设到实服配置的地表估高 " + estimates + " 雕刻变化格数=" + changes);
            System.out.println((configured == null ? "数据包预设" : "实服配置") + "含水层雕刻与完工落块 " + layers);
            if (args.length == 4) SavedBeachPlacementReplay.run(world, Path.of(args[3]), carved);
        }
    }

    /** 噪声副本中这四层全为石头。只填研究段，保留周围空气，单独观察雕刻写入。 */
    private static ProtoChunk stoneSection(ChunkPos target, LevelHeightAccessor bounds, MappedRegistry<Biome> biomes) {
        var chunk = new ProtoChunk(target, UpgradeData.EMPTY, bounds, biomes, null);
        for (var pos : roadSection(target)) chunk.setBlockState(pos, Blocks.STONE.defaultBlockState(), false);
        return chunk;
    }

    private static SavedTerrainExport.Chunk savedChunk(byte[] region, int x, int z) throws IOException {
        var root = SavedTerrainExport.readRoot(region, x, z);
        if (!"minecraft:full".equals(root.getString("Status"))) throw new IOException("未完工区块 " + x + "," + z);
        return SavedTerrainExport.decodeChunk(root);
    }

    /** 只替换离线注册表缺失的方块标签。原版先写掩码再判断能否挖除，空区块的空气始终不参与替换。 */
    private static ConfiguredWorldCarver<?> canyon(Path jar, HolderLookup.Provider lookup) throws IOException {
        try (var zip = new ZipFile(jar.toFile())) {
            var entry = zip.getEntry(CONFIG);
            if (entry == null) throw new IOException("模组包缺少 " + CONFIG);
            try (var reader = new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8)) {
                var data = JsonParser.parseReader(reader).getAsJsonObject();
                var config = data.getAsJsonObject("config");
                if (!"#minecraft:overworld_carver_replaceables".equals(config.get("replaceable").getAsString())) {
                    throw new IOException("峡谷可替换方块配置与历史版本不一致");
                }
                config.addProperty("replaceable", "minecraft:stone");
                return ConfiguredWorldCarver.DIRECT_CODEC.parse(RegistryOps.create(JsonOps.INSTANCE, lookup), data)
                        .getOrThrow();
            }
        }
    }

    /** 峡谷按生成高度抽取每层宽度，使用存档的扩展高度。空区块跳过含水层与地表材料计算。 */
    private static CarvingContext context(Holder<Biome> beach, LevelHeightAccessor bounds) {
        var dummy = NoiseGeneratorSettings.dummy();
        var noise = new NoiseSettings(bounds.getMinBuildHeight(), bounds.getHeight(), 1, 2);
        var settings = new NoiseGeneratorSettings(noise, dummy.defaultBlock(), dummy.defaultFluid(),
                dummy.noiseRouter(), dummy.surfaceRule(), List.of(), 63, false, true, false, false);
        var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(beach), Holder.direct(settings));
        return new CarvingContext(generator, RegistryAccess.EMPTY, bounds, null, null, settings.surfaceRule());
    }

    private record Scenario(String name, int index, ConfiguredWorldCarver<?> carver) {
        /** 按原版每个目标区块向外搜索八个区块。分别保留起点贡献，避免多条峡谷重复计数。 */
        CarvingMask scan(long seed, CarvingContext context, ProtoChunk chunk, Holder<Biome> beach, Aquifer aquifer) {
            var target = chunk.getPos();
            var mask = new CarvingMask(chunk.getHeight(), chunk.getMinBuildHeight());
            var random = new WorldgenRandom(new LegacyRandomSource(0));
            for (int x = target.x - 8; x <= target.x + 8; x++) {
                for (int z = target.z - 8; z <= target.z + 8; z++) {
                    random.setLargeFeatureSeed(seed + index, x, z);
                    if (!carver.isStartChunk(random)) continue;
                    var origin = new ChunkPos(x, z);
                    var local = new CarvingMask(chunk.getHeight(), chunk.getMinBuildHeight());
                    carver.carve(context, chunk, pos -> beach, random, aquifer, origin, local);
                    int top = 0;
                    for (var pos : roadSection(target)) {
                        int localX = pos.getX() & 15, localZ = pos.getZ() & 15;
                        if (!local.get(localX, pos.getY(), localZ)) continue;
                        mask.set(localX, pos.getY(), localZ);
                        if (pos.getY() == 63) top++;
                    }
                    if (top > 0) System.out.println(name + " 起点=" + origin + " 目标=" + target + " 顶层命中=" + top);
                }
            }
            return mask;
        }
    }

    private static Iterable<BlockPos> roadSection(ChunkPos target) {
        return BlockPos.betweenClosed(Math.max(MIN_X, target.getMinBlockX()), 60, Math.max(MIN_Z, target.getMinBlockZ()),
                Math.min(MAX_X, target.getMaxBlockX()), 63, Math.min(MAX_Z, target.getMaxBlockZ()));
    }

    private static void compare(CarvingMask mask, ChunkPos target, SavedTerrainExport.Chunk saved,
                                Map<Integer, Map<String, Integer>> layers) {
        for (var pos : roadSection(target)) {
            int x = pos.getX(), y = pos.getY(), z = pos.getZ();
            String side = mask.get(x & 15, y, z & 15) ? "内 " : "外 ";
            String block = saved.blockState(x, y, z).getString("Name");
            layers.computeIfAbsent(y, ignored -> new TreeMap<>()).merge(side + block, 1, Integer::sum);
        }
    }
}
