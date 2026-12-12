/* 文件职责：从海滩存档对应的地形包读取含水层所需的密度与噪声，供峡谷雕刻离线对照。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import net.minecraft.world.level.levelgen.synth.NormalNoise.NoiseParameters;

/** 按包内预设或实服配置复算雕刻器的零密度请求，地形高度使用存档的扩展范围。 */
record SavedBeachAquifer(NoiseGeneratorSettings settings, RandomState random) {
    private static final String PACK = "resourcepacks/tectonic/";
    private static final String OVERLAY = PACK + "overlay.terratonic/";
    private static final Set<String> INPUTS = Set.of("barrier", "fluid_level_floodedness", "fluid_level_spread",
            "lava", "erosion", "depth", "initial_density_without_jaggedness");

    static SavedBeachAquifer load(Path terralith, Path tectonic, HolderLookup.Provider vanilla,
                                  LevelHeightAccessor bounds, long seed, SavedTectonicConfig config) throws IOException {
        var functions = new HashMap<ResourceLocation, JsonElement>();
        var noises = new HashMap<ResourceLocation, JsonElement>();
        JsonObject overworld;
        try (var terrain = new ZipFile(terralith.toFile()); var terrainPack = new ZipFile(tectonic.toFile())) {
            collect(terrain, "data/", functions, noises);
            collect(terrainPack, PACK + "data/", functions, noises);
            String overlay = config == null ? "overlay.datapack" : "overlay.mod";
            collect(terrainPack, PACK + overlay + "/data/", functions, noises);
            collect(terrainPack, OVERLAY + "data/", functions, noises);
            overworld = read(terrainPack, OVERLAY + "data/minecraft/worldgen/noise_settings/overworld.json").getAsJsonObject();
        }
        if (config != null) config.applyNoiseSeeds(noises);
        var parameters = new MappedRegistry<>(Registries.NOISE, Lifecycle.stable());
        vanilla.lookupOrThrow(Registries.NOISE).listElements().forEach(holder -> {
            var key = holder.key();
            if (!noises.containsKey(key.location())) parameters.register(key, holder.value(), RegistrationInfo.BUILT_IN);
        });
        noises.forEach((id, json) -> parameters.register(ResourceKey.create(Registries.NOISE, id),
                NoiseParameters.DIRECT_CODEC.parse(JsonOps.INSTANCE, json).getOrThrow(), RegistrationInfo.BUILT_IN));
        parameters.freeze();
        var router = decodeRouter(overworld.getAsJsonObject("noise_router"), functions,
                vanilla.lookupOrThrow(Registries.DENSITY_FUNCTION), parameters.asLookup(), config);
        var grid = overworld.getAsJsonObject("noise");
        var noise = new NoiseSettings(bounds.getMinBuildHeight(), bounds.getHeight(),
                grid.get("size_horizontal").getAsInt(), grid.get("size_vertical").getAsInt());
        if (!"minecraft:water".equals(overworld.getAsJsonObject("default_fluid").get("Name").getAsString())) {
            throw new IOException("海滩默认流体与回放条件不符");
        }
        var settings = new NoiseGeneratorSettings(noise, Blocks.STONE.defaultBlockState(),
                Blocks.WATER.defaultBlockState(), router, NoiseGeneratorSettings.dummy().surfaceRule(), List.of(),
                overworld.get("sea_level").getAsInt(), false, overworld.get("aquifers_enabled").getAsBoolean(),
                false, overworld.get("legacy_random_source").getAsBoolean());
        return new SavedBeachAquifer(settings, RandomState.create(settings, parameters.asLookup(), seed));
    }

    /** 只解析七个入口可达的密度函数。先登记引用，再逐个绑定，避免内联展开重复的样条树。 */
    private static NoiseRouter decodeRouter(JsonObject json, Map<ResourceLocation, JsonElement> resources,
            HolderLookup.RegistryLookup<DensityFunction> vanilla, HolderLookup.RegistryLookup<NoiseParameters> noises,
            SavedTectonicConfig config) {
        var registry = new MappedRegistry<>(Registries.DENSITY_FUNCTION, Lifecycle.stable());
        var references = registry.createRegistrationLookup();
        var pending = new ArrayDeque<ResourceKey<DensityFunction>>();
        var lookup = new HolderLookup.RegistryLookup.Delegate<DensityFunction>() {
            public HolderLookup.RegistryLookup<DensityFunction> parent() { return vanilla; }

            public Optional<Holder.Reference<DensityFunction>> get(ResourceKey<DensityFunction> key) {
                if (!resources.containsKey(key.location())) return vanilla.get(key);
                if (registry.getHolder(key).isEmpty()) pending.add(key);
                return references.get(key);
            }
        };
        var ops = RegistryOps.create(JsonOps.INSTANCE, HolderLookup.Provider.create(Stream.of(lookup, noises)));
        for (String field : json.keySet()) {
            if (!INPUTS.contains(field)) json.addProperty(field, 0);
        }
        var router = NoiseRouter.CODEC.parse(ops, json).getOrThrow();
        while (!pending.isEmpty()) {
            var key = pending.remove();
            var node = resources.get(key.location());
            if (config != null) node = config.resolve(node);
            var function = DensityFunction.DIRECT_CODEC.parse(ops, node).getOrThrow();
            registry.register(key, function, RegistrationInfo.BUILT_IN);
        }
        registry.freeze();
        return router;
    }

    private static void collect(ZipFile zip, String prefix, Map<ResourceLocation, JsonElement> functions,
                                Map<ResourceLocation, JsonElement> noises) throws IOException {
        for (var entry : zip.stream().toList()) {
            String name = entry.getName();
            if (!name.startsWith(prefix) || !name.endsWith(".json")) continue;
            var parts = name.substring(prefix.length(), name.length() - 5).split("/", 4);
            if (parts.length != 4 || !parts[1].equals("worldgen")) continue;
            if (!parts[2].equals("density_function") && !parts[2].equals("noise")) continue;
            var target = parts[2].equals("noise") ? noises : functions;
            target.put(ResourceLocation.fromNamespaceAndPath(parts[0], parts[3]), read(zip, name));
        }
    }

    private static JsonElement read(ZipFile zip, String name) throws IOException {
        var entry = zip.getEntry(name);
        if (entry == null) throw new IOException("缺少地形资源 " + name);
        try (var reader = new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader);
        }
    }

    NoiseChunk forChunk(ProtoChunk chunk) {
        int lavaLevel = settings.noiseSettings().minY() + 10;
        var lava = new Aquifer.FluidStatus(lavaLevel, Blocks.LAVA.defaultBlockState());
        var water = new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
        var structures = new Beardifier(new ObjectArrayList<Beardifier.Rigid>().listIterator(),
                new ObjectArrayList<JigsawJunction>().listIterator());
        return NoiseChunk.forChunk(chunk, random, structures, settings,
                (x, y, z) -> y < Math.min(lavaLevel, settings.seaLevel()) ? lava : water, Blender.empty());
    }
}
