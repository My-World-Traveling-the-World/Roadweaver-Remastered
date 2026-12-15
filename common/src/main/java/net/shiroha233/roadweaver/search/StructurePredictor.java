/* 文件职责：根据结构放置规则和噪声群系预测起始区块与定位点，避免生成世界区块。 */
package net.shiroha233.roadweaver.search;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.BuiltinStructureSets;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.StructureInfo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

public final class StructurePredictor {
    /** 普通结构查询按此顺序选择第一个允许的群系。 */
    private static final int[] BIOME_PREFILTER_SAMPLE_HEIGHTS = {
            0, 32, 64, 96, 128, 160, 192, 224, 256, 320, 384, 512, 768, 1024
    };

    private StructurePredictor() {}

    /** 范围含两端，按起始区块筛选。带偏移的结构定位点可以落在范围外。 */
    record ChunkWindow(int minX, int minZ, int maxX, int maxZ) {
        static ChunkWindow aroundSpawn(ServerLevel level, int radius) {
            var spawn = level.getSharedSpawnPos();
            int x = spawn.getX() >> 4;
            int z = spawn.getZ() >> 4;
            return new ChunkWindow(x - radius, z - radius, x + radius, z + radius);
        }

        boolean contains(ChunkPos chunk) {
            return chunk.x >= minX && chunk.x <= maxX && chunk.z >= minZ && chunk.z <= maxZ;
        }

        /** 每个散布单元只取一个候选。负坐标向下取整，顺序固定为先遍历同一列的各行。 */
        void forEachSpread(RandomSpreadStructurePlacement spread, long seed, Consumer<ChunkPos> accept) {
            forEachSpread(spread, seed, false, accept);
        }

        /** 原版散布两轴的偏移都在零至间距减分隔再减一之间，只有首行、首列可能整段落在窗口之前。 */
        void forEachSpread(RandomSpreadStructurePlacement spread, long seed, boolean prefilter,
                Consumer<ChunkPos> accept) {
            int spacing = spread.spacing();
            int startX = Math.floorDiv(minX, spacing);
            int endX = Math.floorDiv(maxX, spacing);
            int startZ = Math.floorDiv(minZ, spacing);
            int endZ = Math.floorDiv(maxZ, spacing);
            int range = prefilter && spread.getClass() == RandomSpreadStructurePlacement.class
                    ? spacing - spread.separation() : 0;
            boolean bounded = range > 0 && range <= spacing;
            if (bounded) {
                if (Math.floorMod(minX, spacing) >= range) startX++;
                if (Math.floorMod(minZ, spacing) >= range) startZ++;
            }
            for (int x = startX; x <= endX; x++) {
                for (int z = startZ; z <= endZ; z++) {
                    // 偏移只有零一种取值时直接取单元原点，后续仍完整核验频率和排斥区域等放置规则。
                    var candidate = bounded && range == 1 ? new ChunkPos(x * spacing, z * spacing)
                            : spread.getPotentialStructureChunk(seed, x * spacing, z * spacing);
                    if (contains(candidate)) accept.accept(candidate);
                }
            }
        }

        void forEachRing(ChunkGeneratorStructureState state, ConcentricRingsStructurePlacement rings,
                Consumer<ChunkPos> accept) {
            var positions = state.getRingPositionsFor(rings);
            if (positions == null) return;
            for (var candidate : positions) {
                if (contains(candidate)) accept.accept(candidate);
            }
        }

        /** 放置子类可能重写起点判定。只有原版实现能安全地按散布单元或同心环枚举。 */
        void forEachAvoidance(ChunkGeneratorStructureState state, StructurePlacement placement,
                boolean prefilter, Consumer<ChunkPos> accept) {
            Consumer<ChunkPos> collect = candidate -> {
                if (placement.isStructureChunk(state, candidate.x, candidate.z)) accept.accept(candidate);
            };
            if (placement.getClass() == ConcentricRingsStructurePlacement.class) {
                forEachRing(state, (ConcentricRingsStructurePlacement) placement, collect);
                return;
            }
            boolean denseSpread = placement.getClass() == RandomSpreadStructurePlacement.class;
            if (denseSpread) {
                var spread = (RandomSpreadStructurePlacement) placement;
                if (!prefilter || spread.spacing() != 1 || spread.separation() != 0) {
                    forEachSpread(spread, state.getLevelSeed(), prefilter, collect);
                    return;
                }
            }
            // 原版宝藏和矿井每个区块都是散布原点，先验频率再完整核验少量通过者。自定义放置逐块完整核验。
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (denseSpread && !placement.applyAdditionalChunkRestrictions(x, z, state.getLevelSeed())) continue;
                    if (placement.isStructureChunk(state, x, z)) accept.accept(new ChunkPos(x, z));
                }
            }
        }
    }

    public static List<StructureInfo> predictStructuresInRect(ServerLevel level,
            int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ,
            boolean biomePrefilter, List<String> whitelist, List<String> blacklist) {
        return predictOverworldStructuresInRect(level, minChunkX, minChunkZ, maxChunkX, maxChunkZ, biomePrefilter,
                whitelist, blacklist);
    }

    /** 村庄专用查询使用固定标签，在定位点的 Y=64 处预筛整个村庄结构集。 */
    public static List<StructureInfo> predictOverworldVillagesAroundSpawn(ServerLevel level, int radiusChunks,
            boolean biomePrefilter) {
        if (!isOverworld(level)) return List.of();
        var registry = level.registryAccess().registryOrThrow(Registries.STRUCTURE_SET);
        var villages = registry.getHolder(BuiltinStructureSets.VILLAGES);
        if (villages.isEmpty()) return List.of();
        StructureSet set = villages.get().value();
        if (!(set.placement() instanceof RandomSpreadStructurePlacement spread)) return List.of();

        var window = ChunkWindow.aroundSpawn(level, radiusChunks);
        var state = level.getChunkSource().getGeneratorState();
        var random = state.randomState();
        var source = level.getChunkSource().getGenerator().getBiomeSource();
        var allowed = biomePrefilter ? allowedBiomes(set) : null;
        List<StructureInfo> result = new ArrayList<>();
        window.forEachSpread(spread, level.getSeed(), candidate -> {
            if (!spread.isStructureChunk(state, candidate.x, candidate.z)) return;
            var locate = spread.getLocatePos(candidate);
            if (allowed != null && !allowed.contains(sampleBiomeAt(locate, source, random, 64))) return;
            result.add(new StructureInfo(locate, "village"));
        });
        return result;
    }

    /** 矩形索引按当前生成器的结构集顺序预测，包含同心环。 */
    public static List<StructureInfo> predictOverworldStructuresInRect(ServerLevel level,
            int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ,
            boolean biomePrefilter, List<String> whitelist, List<String> blacklist) {
        if (!isOverworld(level)) return List.of();
        var window = new ChunkWindow(minChunkX, minChunkZ, maxChunkX, maxChunkZ);
        var state = level.getChunkSource().getGeneratorState();
        return predict(level, window, state, state.possibleStructureSets(), true,
                biomePrefilter, new Filters(whitelist, blacklist));
    }

    /** 出生点查询按注册表顺序遍历，仅预测随机散布结构。 */
    public static List<StructureInfo> predictOverworldStructuresAroundSpawn(ServerLevel level, int radiusChunks,
            boolean biomePrefilter, List<String> whitelist, List<String> blacklist) {
        if (!isOverworld(level)) return List.of();
        var registry = level.registryAccess().registryOrThrow(Registries.STRUCTURE_SET);
        var window = ChunkWindow.aroundSpawn(level, radiusChunks);
        var state = level.getChunkSource().getGeneratorState();
        return predict(level, window, state, registry.holders().toList(), false,
                biomePrefilter, new Filters(whitelist, blacklist));
    }

    private static List<StructureInfo> predict(ServerLevel level, ChunkWindow window,
            ChunkGeneratorStructureState state, List<? extends Holder<StructureSet>> sets,
            boolean includeRings, boolean biomePrefilter, Filters filters) {
        var random = state.randomState();
        var source = level.getChunkSource().getGenerator().getBiomeSource();
        List<StructureInfo> result = new ArrayList<>();
        for (var holder : sets) {
            var set = holder.value();
            var placement = set.placement();
            if (!includeRings && !(placement instanceof RandomSpreadStructurePlacement)) continue;
            var matched = filters.select(set);
            if (matched.isEmpty()) continue;
            String label = structureId(matched.getFirst(), "structure");
            if (placement instanceof ConcentricRingsStructurePlacement rings) {
                // 同心环位置已由生成器确定，沿用首个匹配结构的标签。
                window.forEachRing(state, rings, candidate -> {
                    if (rings.isStructureChunk(state, candidate.x, candidate.z)) {
                        result.add(new StructureInfo(rings.getLocatePos(candidate), label));
                    }
                });
            } else if (placement instanceof RandomSpreadStructurePlacement spread) {
                var allowed = biomePrefilter ? allowedBiomes(matched) : null;
                window.forEachSpread(spread, level.getSeed(), candidate -> {
                    if (!spread.isStructureChunk(state, candidate.x, candidate.z)) return;
                    var locate = spread.getLocatePos(candidate);
                    var sample = sampleCandidateBiome(locate, source, random, allowed);
                    if (biomePrefilter && sample == null) return;
                    if (sample == null) sample = sampleBiomeAt(locate, source, random, 64);
                    result.add(new StructureInfo(locate, chooseStructure(matched, sample, label)));
                });
            }
        }
        return result;
    }

    private static String chooseStructure(List<Holder<Structure>> matched, Holder<Biome> sample, String fallback) {
        for (var structure : matched) {
            if (structure.value().biomes().contains(sample)) return structureId(structure, fallback);
        }
        return fallback;
    }

    private static String structureId(Holder<Structure> structure, String fallback) {
        return structure.unwrapKey().map(ResourceKey::location).map(ResourceLocation::toString).orElse(fallback);
    }

    /** 避让预测保留原结构集和真实起始区块，供后续原生结构选择使用。 */
    public static List<AvoidanceStructureCandidate> predictAvoidanceStructuresInRect(ServerLevel level,
            int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        if (!isOverworldDimension(level)) return List.of();
        var window = new ChunkWindow(minChunkX, minChunkZ, maxChunkX, maxChunkZ);
        var state = level.getChunkSource().getGeneratorState();
        boolean prefilter = ConfigService.routeSettings().planning().prefilterStructureStarts();
        List<AvoidanceStructureCandidate> result = new ArrayList<>();
        for (var holder : state.possibleStructureSets()) {
            // 由当前生成器提供可用集合，模组结构集的名称不能证明地表是否存在建筑。
            if (holder == null) continue;
            window.forEachAvoidance(state, holder.value().placement(), prefilter,
                    candidate -> result.add(new AvoidanceStructureCandidate(candidate, holder)));
        }
        return result;
    }

    /** 定位点可以跨区块，解析 STRUCTURE_STARTS 时仍使用原起始区块。 */
    public record AvoidanceStructureCandidate(ChunkPos startChunk, BlockPos pos, Holder<StructureSet> structureSet) {
        public AvoidanceStructureCandidate(ChunkPos startChunk, Holder<StructureSet> structureSet) {
            this(startChunk, structureSet.value().placement().getLocatePos(startChunk), structureSet);
        }
    }

    /** 仅统计随机散布结构在 Y=64 处的群系预筛结果，无法判断时返回 null。 */
    public static Boolean biomeWouldReject(ServerLevel level, Holder<StructureSet> structureSet, ChunkPos chunk) {
        if (level == null || structureSet == null || chunk == null) return null;
        try {
            var set = structureSet.value();
            if (!(set.placement() instanceof RandomSpreadStructurePlacement placement)) return null;
            var allowed = allowedBiomes(set);
            if (allowed.isEmpty()) return null;
            var source = level.getChunkSource().getGenerator().getBiomeSource();
            var random = level.getChunkSource().getGeneratorState().randomState();
            return !allowed.contains(sampleBiomeAt(placement.getLocatePos(chunk), source, random, 64));
        } catch (Throwable unavailable) {
            return null;
        }
    }

    private static boolean isOverworld(ServerLevel level) {
        return isOverworldDimension(level) && ConfigService.get().structurePredictionEnabled();
    }

    private static boolean isOverworldDimension(ServerLevel level) {
        return level != null && Level.OVERWORLD.equals(level.dimension());
    }

    private static Set<Holder<Biome>> allowedBiomes(StructureSet set) {
        Set<Holder<Biome>> allowed = new HashSet<>();
        for (var entry : set.structures()) {
            for (var biome : entry.structure().value().biomes()) allowed.add(biome);
        }
        return allowed;
    }

    private static Set<Holder<Biome>> allowedBiomes(List<Holder<Structure>> structures) {
        Set<Holder<Biome>> allowed = new HashSet<>();
        for (var structure : structures) {
            for (var biome : structure.value().biomes()) allowed.add(biome);
        }
        return allowed;
    }

    private static Holder<Biome> sampleCandidateBiome(BlockPos locatePos, BiomeSource source,
            RandomState random, Set<Holder<Biome>> allowed) {
        if (allowed == null || allowed.isEmpty()) return sampleBiomeAt(locatePos, source, random, 64);
        for (int height : BIOME_PREFILTER_SAMPLE_HEIGHTS) {
            var sample = sampleBiomeAt(locatePos, source, random, height);
            if (allowed.contains(sample)) return sample;
        }
        return null;
    }

    private static Holder<Biome> sampleBiomeAt(BlockPos locatePos, BiomeSource source, RandomState random, int height) {
        int qx = QuartPos.fromBlock(locatePos.getX());
        int qy = QuartPos.fromBlock(height);
        int qz = QuartPos.fromBlock(locatePos.getZ());
        return source.getNoiseBiome(qx, qy, qz, random.sampler());
    }

    private static final class Filters {
        private final List<String> whitelist;
        private final List<String> blacklist;

        private Filters(List<String> whitelist, List<String> blacklist) {
            this.whitelist = normalize(whitelist);
            this.blacklist = normalize(blacklist);
        }

        /** 空白名单允许所有已注册结构，黑名单始终优先。保留结构集内的原始选择顺序。 */
        List<Holder<Structure>> select(StructureSet set) {
            List<Holder<Structure>> matched = new ArrayList<>();
            for (var entry : set.structures()) {
                var holder = entry.structure();
                var key = holder.unwrapKey();
                if (key.isEmpty()) continue;
                var id = key.get().location();
                if (!whitelist.isEmpty() && whitelist.stream().noneMatch(p -> matchesPattern(holder, id, p))) continue;
                if (blacklist.stream().noneMatch(p -> matchesPattern(holder, id, p))) matched.add(holder);
            }
            return matched;
        }

        private boolean matchesPattern(Holder<Structure> holder, ResourceLocation id, String pattern) {
            if (pattern.startsWith("#")) {
                var tagId = ResourceLocation.tryParse(pattern.substring(1));
                return tagId != null && holder.is(TagKey.create(Registries.STRUCTURE, tagId));
            }
            String idStr = id.toString().toLowerCase(Locale.ROOT);
            if (pattern.endsWith("/*")) {
                String base = pattern.substring(0, pattern.length() - 2);
                return idStr.startsWith(base + "/") || idStr.startsWith(base + "_")
                        || idStr.startsWith(base + "-") || idStr.startsWith(base + ".");
            }
            if (pattern.endsWith(":*")) {
                String ns = pattern.substring(0, pattern.length() - 2);
                int idx = ns.indexOf(':');
                if (idx > 0) ns = ns.substring(0, idx);
                return id.getNamespace().equalsIgnoreCase(ns);
            }
            return idStr.equals(pattern);
        }

        private static List<String> normalize(List<String> src) {
            List<String> out = new ArrayList<>();
            if (src == null) return out;
            for (String s : src) {
                if (s == null) continue;
                String v = s.trim().toLowerCase(Locale.ROOT);
                if (!v.isEmpty()) out.add(v);
            }
            return out;
        }
    }
}
