/* 文件职责：从历史村庄的结构起点重放模板替换，再按世界坐标核对已保存的方块状态。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipFile;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.levelgen.structure.templatesystem.JigsawReplacementProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessorType;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;

/** 只读五个既有存档截面。忽略实体与方块实体数据，比较方块名称和全部状态属性。 */
public final class SavedVillageTemplateReplay {
    private record Village(String save, int chunkX, int chunkZ, String id, String... copies) {}
    private static final List<Village> VILLAGES = List.of(
            new Village("09250", 66, -75, "minecraft:village_plains", "server-natural-09284"),
            new Village("09278", -102, 72, "ctov:medium/village_beach",
                    "server-bridge-seam-09233", "../run-20261202/verify-09183-physical/server",
                    "server-bridge-seam-09233-focus", "server-bridge-seam-09234",
                    "server-bridge-seam-09235", "server-full-bridge-09229"),
            new Village("09278", 115, 29, "ctov:medium/village_plains_fortified",
                    "server-e18-water-09244", "_fresh_route_09284/server", "server-e18-water-09246",
                    "server-e18-water-09247", "server-graded-seams-09240"),
            new Village("09278", 133, -83, "ctov:small/village_mountain_alpine",
                    "server-e18-water-09246", "server-e18-water-09244", "_fresh_route_09284/server",
                    "server-e18-water-09247", "server-natural-09250"),
            new Village("09278", 52, 19, "ctov:small/village_mountain",
                    "server-e18-water-09244", "server-loaded-lava-09247", "../run-20261202/server-natural-09198",
                    "../run-20261202/verify-09197-northern-fill", "server-e18-water-09246", "server-e18-water-09247"));

    /** 完工高度图只供判断树冠遮挡，不能用来补写缺失的生成期地表。 */
    private record UnpairedSurface(int piece, String position, Map<String, List<Integer>> heights,
                                   String land, String boards, int finalY, String surface,
                                   int noLeavesY, String noLeaves) {}

    private record WaterChange(int piece, String position, int landingY, int copies, boolean waterBefore,
                               String land, String boards, String finished) {}

    /** 固定投影前的选材随机数，仅改变观水位置。每个阶段分别使用同高度、同水陆的副本。 */
    private static final class RoadWater {
        int compared, conflicts, beforeMatches, afterMatches, beforeWater, waterMatches;
        final List<WaterChange> changes = new ArrayList<>();

        void compare(int piece, BlockPos pos, SavedVillageSurfaces.Sample sample,
                     String land, String boards, String finished) {
            Boolean before = sample.water(pos);
            Boolean after = sample.water(sample.landing());
            if (before == null || after == null) {
                conflicts++;
                return;
            }
            compared++;
            if (before) {
                beforeWater++;
                if (boards.equals(finished)) waterMatches++;
            }
            if ((before ? boards : land).equals(finished)) beforeMatches++;
            if ((after ? boards : land).equals(finished)) afterMatches++;
            if (!before.equals(after)) {
                changes.add(new WaterChange(piece, pos.toShortString(), sample.landing().getY(),
                        sample.copies().size(), before, land, boards, finished));
            }
        }
    }

    private static final class Counts {
        int pieces, terrainFollowing, unsupported, missingTemplates, rigid, partial;
        int compared, nameMatches, exactMatches, changedByRule, changedRuleMatches;
        int swapped, swappedNames, swappedStates, swappedWithLogDefaults;
        int jigsaws, jigsawReplaced, jigsawNameMatches, jigsawStateMatches;
        int incompleteChunks, skippedBlocks, overwritten;
        final Map<String, Integer> replacements = new TreeMap<>();
        final Map<String, Integer> incomplete = new TreeMap<>();
        final Map<String, Integer> absent = new TreeMap<>();
        final Map<String, Integer> unregistered = new TreeMap<>();
        final Map<String, Integer> differences = new TreeMap<>();
        final Map<String, Integer> comparedByTemplate = new TreeMap<>();
        final Map<String, Integer> mismatchesByTemplate = new TreeMap<>();
        final Map<String, String> examples = new TreeMap<>();
        final Map<String, Integer> coveringTemplates = new TreeMap<>();
        final Map<String, Integer> coveringMatches = new TreeMap<>();
        final List<Difference> details = new ArrayList<>();
        final List<Difference> partialDetails = new ArrayList<>();
        final List<SurfaceDifference> surfaceDetails = new ArrayList<>();
        final List<UnpairedSurface> unpairedSurfaces = new ArrayList<>();
        final RoadWater noiseWater = new RoadWater();
        final RoadWater carvedWater = new RoadWater();
        final List<PieceComparison> partialPieces = new ArrayList<>();
        final List<PieceComparison> projectedPieces = new ArrayList<>();
    }

    /** 部分处理只比较已执行的规则。投影和固定落点始终取同一组模板位置。 */
    private static final class PieceComparison {
        final int index;
        final String template, processors;
        final Map<String, Integer> differences = new TreeMap<>();
        int compared, fixedMatches, matches, moved, gained, lost, skipped, unregistered;
        int thatch, thatchNames, thatchStates;
        int fixedMaterial, projectedMaterial;
        int paired, pairedFinalMaterial, pairedNoiseMaterial;
        int carved, carvedFinalMaterial, carvedMaterial, carvedOnly, carvedOnlyMaterial;
        int landSamples, landNames, landStates;
        final Map<String, Integer> noiseMisses = new TreeMap<>();
        String woodBranch;
        int woodChanges, woodMatches;
        final Map<String, Integer> crops = new TreeMap<>();
        int cropMatches;
        final Map<String, Integer> randomDifferences = new TreeMap<>();

        PieceComparison(int index, String template, String processors) {
            this.index = index;
            this.template = template;
            this.processors = processors;
        }

        void compareLand(CompoundTag land, CompoundTag observed) {
            if (land == null) return;
            landSamples++;
            if (land.getString("Name").equals(observed.getString("Name"))) landNames++;
            if (land.equals(observed)) landStates++;
        }

        void compare(Placement placement, CompoundTag observed, boolean shifted, Set<String> candidates) {
            compared++;
            if (shifted) moved++;
            String name = placement.target().getString("Name");
            String fixedName = placement.seen().getString("Name");
            String observedName = observed.getString("Name");
            if (name.equals(fixedName) || candidates.contains(fixedName)) fixedMaterial++;
            if (name.equals(observedName) || candidates.contains(observedName)) projectedMaterial++;
            boolean fixed = placement.target().equals(placement.seen());
            boolean matched = placement.target().equals(observed);
            if (fixed) fixedMatches++;
            if (matched) matches++;
            if (matched && !fixed) gained++;
            if (!matched && fixed) lost++;
            if (!matched) differences.merge(name + " -> " + observedName, 1, Integer::sum);
        }
    }

    private final ZipFile ctov;
    private final List<Path> extraPacks;
    private final Path regionDirectory;
    private final Map<String, String> digests;
    private final Map<String, byte[]> regions = new HashMap<>();
    private final Map<Long, SavedTerrainExport.Chunk> chunks = new HashMap<>();
    private final Map<Long, CompoundTag> references = new HashMap<>();
    private final Map<Long, CompoundTag> starts = new HashMap<>();
    private final Map<CompoundTag, Map<BlockPos, CompoundTag>> overlaps = new HashMap<>();
    private final Counts counts = new Counts();
    private final LevelReader input;
    private final PositionalRandomFactory random;
    private final long seed;
    private final SavedVillageSurfaces surfaces = new SavedVillageSurfaces();
    private final PositionalRandomFactory roadRandom;

    private SavedVillageTemplateReplay(ZipFile ctov, List<Path> extraPacks, Path server, Map<String, String> digests)
            throws Exception {
        this.ctov = ctov;
        this.extraPacks = extraPacks;
        this.regionDirectory = server.resolve("world/region");
        this.digests = digests;
        var level = regionDirectory.resolveSibling("level.dat");
        seed = SavedVillageSurfaces.seed(level);
        digests.put(server.getFileName() + "/level.dat", sha256(Files.readAllBytes(level)));
        random = RandomSource.create(seed + ResourceLocation.parse("lithostitched:default").hashCode()).forkPositional();
        // Lithostitched 的 set_block 用世界种子直接派生位置随机源，apply_random 另加资源标识哈希。
        roadRandom = RandomSource.create(seed).forkPositional();
        // 原版规则仅使用与原地块无关的判据。投影以已落块存档的地表作近似输入。
        input = (LevelReader) Proxy.newProxyInstance(LevelReader.class.getClassLoader(),
                new Class<?>[]{LevelReader.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "holderLookup" -> BuiltInRegistries.BLOCK.asLookup();
                    case "getBlockState" -> Blocks.AIR.defaultBlockState();
                    case "getHeight" -> {
                        if (args[0] != Heightmap.Types.WORLD_SURFACE_WG) {
                            throw new UnsupportedOperationException(args[0].toString());
                        }
                        int x = (int) args[1], z = (int) args[2];
                        var chunk = chunks.get(ChunkPos.asLong(x >> 4, z >> 4));
                        yield chunk.height("WORLD_SURFACE", (x & 15) + (z & 15) * 16) + 1;
                    }
                    default -> throw new UnsupportedOperationException(method.toString());
                });
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException("需要历史服根目录、CTOV 模组包、输出 JSON，可追加模板资源包");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var result = new TreeMap<String, Counts>();
        var digests = new TreeMap<String, String>();
        digests.put("ctov", sha256(Files.readAllBytes(Path.of(args[1]))));
        var extraPacks = new ArrayList<Path>();
        for (int i = 3; i < args.length; i++) {
            var pack = Path.of(args[i]);
            digests.put(pack.getFileName().toString(), sha256(Files.readAllBytes(pack)));
            extraPacks.add(pack);
        }
        try (var mod = new ZipFile(args[1])) {
            for (var village : VILLAGES) {
                Path server = Path.of(args[0], "server-natural-" + village.save());
                var replay = new SavedVillageTemplateReplay(mod, extraPacks, server, digests);
                result.put(village.id(), replay.run(village, server.getParent()));
            }
        }
        var output = new GsonBuilder().setPrettyPrinting().create().toJson(
                new Report(digests, result));
        Files.writeString(Path.of(args[2]), output + "\n");
        System.out.println(output);
    }

    private record Report(Map<String, String> sha256, Map<String, Counts> villages) {}

    static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private byte[] region(int chunkX, int chunkZ) throws Exception {
        String file = "r." + (chunkX >> 5) + "." + (chunkZ >> 5) + ".mca";
        var bytes = regions.get(file);
        if (bytes == null) {
            bytes = Files.readAllBytes(regionDirectory.resolve(file));
            digests.put(regionDirectory.getParent().getParent().getFileName() + "/" + file, sha256(bytes));
            regions.put(file, bytes);
        }
        return bytes;
    }

    private CompoundTag actual(BlockPos pos) throws Exception {
        int x = pos.getX() >> 4, z = pos.getZ() >> 4;
        long key = ChunkPos.asLong(x, z);
        var chunk = chunks.get(key);
        if (!chunks.containsKey(key)) {
            var root = SavedTerrainExport.readRoot(region(x, z), x, z);
            if (root.getString("Status").equals("minecraft:full")) {
                chunk = SavedTerrainExport.decodeChunk(root);
                references.put(key, root.getCompound("structures").getCompound("References"));
            } else counts.incompleteChunks++;
            chunks.put(key, chunk);
        }
        if (chunk == null) {
            counts.skippedBlocks++;
            return null;
        }
        return chunk.blockState(pos.getX(), pos.getY(), pos.getZ());
    }

    private Counts run(Village village, Path archive) throws Exception {
        int x = village.chunkX(), z = village.chunkZ();
        var root = SavedTerrainExport.readRoot(region(x, z), x, z);
        var start = root.getCompound("structures").getCompound("starts").getCompound(village.id());
        var pieces = start.getList("Children", 10);
        if (pieces.isEmpty()) throw new IOException("未找到村庄 " + village);
        for (String copy : village.copies()) {
            var server = archive.resolve(copy);
            var level = server.resolve("world/level.dat");
            if (!Files.isRegularFile(level) || SavedVillageSurfaces.seed(level) != seed) continue;
            digests.put(copy + "/level.dat", sha256(Files.readAllBytes(level)));
            surfaces.load(archive, copy, village.id(), new ChunkPos(x, z), pieces, digests);
        }
        counts.pieces = pieces.size();
        for (int i = 0; i < pieces.size(); i++) {
            var piece = pieces.getCompound(i);
            var pool = piece.getCompound("pool_element");
            String id = pool.getString("location");
            if (id.isEmpty()) {
                counts.unsupported++;
                continue;
            }
            boolean projected = "terrain_matching".equals(pool.getString("projection"));
            if (projected) counts.terrainFollowing++;
            try (var stream = resource(id, "structure", ".nbt")) {
                if (stream == null) {
                    counts.missingTemplates++;
                    counts.absent.merge(id, 1, Integer::sum);
                    continue;
                }
                var template = NbtIo.readCompressed(stream, NbtAccounter.unlimitedHeap());
                var origin = new BlockPos(piece.getInt("PosX"), piece.getInt("PosY"), piece.getInt("PosZ"));
                var chain = new Chain(origin);
                String processors = pool.getString("processors");
                if (!processors.isEmpty()) chain.read(processors);
                else if (!pool.getCompound("processors").getList("processors", 10).isEmpty()) chain.skip("内联");
                if (!projected) {
                    counts.rigid++;
                    if (chain.partial) counts.partial++;
                }
                var comparison = new PieceComparison(i, id, processors);
                comparison.woodBranch = chain.woodBranch;
                if (projected) counts.projectedPieces.add(comparison);
                else if (chain.partial) counts.partialPieces.add(comparison);
                replay(village, piece, template, chain, comparison, projected);
            }
        }
        return counts;
    }

    private InputStream resource(String id, String folder, String suffix) throws IOException {
        var parts = id.split(":", 2);
        String path = "data/" + parts[0] + "/" + folder + "/" + parts[1] + suffix;
        var entry = ctov.getEntry(path);
        if (entry != null) return ctov.getInputStream(entry);
        var bundled = getClass().getResourceAsStream("/" + path);
        if (bundled != null) return bundled;
        // 补充模组仅作为数据包读取，避免其类参与离线原版注册。
        for (var pack : extraPacks) {
            try (var zip = new ZipFile(pack.toFile())) {
                var extra = zip.getEntry(path);
                if (extra != null) return new ByteArrayInputStream(zip.getInputStream(extra).readAllBytes());
            }
        }
        return null;
    }

    /** 未注册的模组方块只对照映射目标及同名属性，超出可执行范围的处理器按片记账。 */
    private final class Chain {
        final BlockPos origin;
        final List<StructureProcessor> rules = new ArrayList<>();
        final Map<String, String> swap = new HashMap<>();
        final Map<String, Set<String>> roadMaterials = new TreeMap<>();
        final Map<String, BlockStateProvider> landProviders = new HashMap<>();
        final Map<String, String> waterBoards = new HashMap<>();
        final List<String> cropChoices = new ArrayList<>();
        String woodBranch;
        BlockState thatchInput;
        CompoundTag thatchOutput;
        boolean partial;

        Chain(BlockPos origin) {
            this.origin = origin;
        }

        void skip(String reason) {
            partial = true;
            counts.incomplete.merge(reason, 1, Integer::sum);
        }

        private JsonArray processors(String id) throws IOException {
            try (var stream = resource(id, "worldgen/processor_list", ".json")) {
                if (stream == null) {
                    skip(id);
                    return new JsonArray();
                }
                var reader = new InputStreamReader(stream, StandardCharsets.UTF_8);
                return JsonParser.parseReader(reader).getAsJsonObject().getAsJsonArray("processors");
            }
        }

        void read(String id) throws IOException {
            if (id.equals("minecraft:empty")) return;
            for (var processor : processors(id)) {
                var json = processor.getAsJsonObject();
                switch (json.get("processor_type").getAsString()) {
                    case "minecraft:rule" -> rule(json, id);
                    case "lithostitched:reference" -> {
                        for (var next : json.getAsJsonArray("processor_lists")) read(next.getAsString());
                    }
                    case "ctov:modular_compat" -> {
                        if ("natures_spirit".equals(json.get("modid").getAsString())) {
                            read(json.get("reference").getAsString());
                        } else skip(id);
                    }
                    case "lithostitched:block_swap" -> {
                        json.getAsJsonObject("blocks").entrySet().forEach(e -> swap.put(
                                ResourceLocation.parse(e.getKey()).toString(),
                                ResourceLocation.parse(e.getValue().getAsString()).toString()));
                        skip(id);
                    }
                    case "lithostitched:apply_random" -> {
                        if (id.equals("ctov:village/common/farm")) readCrops(json);
                        else if (id.equals("ctov:village/mountain/house")
                                || id.equals("ctov:village/mountain_alpine/house")) readWood(json);
                        skip(id);
                    }
                    case "lithostitched:condition" -> {
                        if (id.endsWith("/road") || id.endsWith("/road_natures_spirit")) roadCondition(json);
                        skip(id);
                    }
                    default -> skip(id);
                }
            }
        }

        /** 按资源声明的顺序和权重抽取。每片重置木材选择，每个世界坐标独立抽取作物。 */
        private void readWood(JsonObject json) throws IOException {
            var choices = new ArrayList<String>();
            for (var item : json.getAsJsonArray("processor_lists")) {
                var entry = item.getAsJsonObject();
                var data = entry.get("data");
                String id = data.isJsonPrimitive() ? data.getAsString()
                        : data.getAsJsonObject().getAsJsonArray("processors").get(0).getAsJsonObject()
                                .get("reference").getAsString();
                choices.addAll(java.util.Collections.nCopies(entry.get("weight").getAsInt(), id));
            }
            woodBranch = choices.get(random.at(origin).nextInt(choices.size()));
            read(woodBranch);
        }

        private void readCrops(JsonObject json) throws IOException {
            for (var item : json.getAsJsonArray("processor_lists")) {
                var entry = item.getAsJsonObject();
                var branch = processors(entry.get("data").getAsString());
                if (branch.size() != 1 || !branch.get(0).getAsJsonObject().has("blocks")) {
                    throw new IOException("无法解析农田替换 " + entry);
                }
                var blocks = branch.get(0).getAsJsonObject().getAsJsonObject("blocks");
                String crop = blocks.get("minecraft:wheat").getAsString();
                cropChoices.addAll(java.util.Collections.nCopies(entry.get("weight").getAsInt(), crop));
            }
        }

        /** 保留水陆两类候选名称。陆地分支独立复算，落块前的水体状态仍需单独取证。 */
        private void roadCondition(JsonObject condition) {
            var input = condition.getAsJsonObject("if_true").getAsJsonArray("conditions").get(0).getAsJsonObject();
            var block = input.get("blocks").getAsString();
            var names = roadMaterials.computeIfAbsent(block, k -> new TreeSet<>());
            var water = condition.getAsJsonObject("then");
            var boards = water.getAsJsonObject("then").getAsJsonObject("state_provider").getAsJsonObject("state");
            names.add(boards.get("Name").getAsString());
            waterBoards.putIfAbsent(block, boards.get("Name").getAsString());
            var land = water.getAsJsonObject("else").getAsJsonObject("state_provider");
            landProviders.putIfAbsent(block, BlockStateProvider.CODEC.parse(JsonOps.INSTANCE, land).getOrThrow());
            for (var item : land.getAsJsonArray("entries")) {
                names.add(item.getAsJsonObject().getAsJsonObject("data").get("Name").getAsString());
            }
        }

        CompoundTag landState(String input, BlockPos pos) {
            var provider = landProviders.get(input);
            if (provider == null) return null;
            return NbtUtils.writeBlockState(provider.getState(roadRandom.at(pos), pos));
        }

        void rule(JsonObject json, String id) {
            if (id.equals("minecraft:street_plains")) {
                for (var item : json.getAsJsonArray("rules")) {
                    var rule = item.getAsJsonObject();
                    String block = rule.getAsJsonObject("input_predicate").get("block").getAsString();
                    roadMaterials.computeIfAbsent(block, k -> new TreeSet<>())
                            .add(rule.getAsJsonObject("output_state").get("Name").getAsString());
                }
            }
            // 海滩兼容分支先替换熄灭营火，再运行外层随机树叶规则。目标模组方块未注册，保留原始状态。
            if (id.equals("ctov:village/beach/house_natures_spirit")) {
                var rule = json.getAsJsonArray("rules").get(0).getAsJsonObject();
                var state = rule.getAsJsonObject("input_predicate").get("block_state");
                thatchInput = BlockState.CODEC.parse(JsonOps.INSTANCE, state).getOrThrow();
                // Nature’s Spirit 2.2.6 将椰叶茅草注册为普通方块，树叶的距离与持久属性不落盘。
                var name = rule.getAsJsonObject("output_state").get("Name").getAsString();
                if (!name.equals("natures_spirit:coconut_thatch")) throw new IllegalArgumentException(name);
                thatchOutput = new CompoundTag();
                thatchOutput.putString("Name", name);
                skip(id);
                return;
            }
            for (var element : json.getAsJsonArray("rules")) {
                var rule = element.getAsJsonObject();
                var predicate = rule.getAsJsonObject("location_predicate").get("predicate_type").getAsString();
                if (!predicate.equals("minecraft:always_true") && !predicate.equals("always_true")) {
                    skip(id);
                    return;
                }
            }
            var processor = StructureProcessorType.SINGLE_CODEC.parse(JsonOps.INSTANCE, json).result();
            if (processor.isEmpty()) skip(id);
            else rules.add(processor.get());
        }
    }

    private record Placement(CompoundTag target, CompoundTag seen, boolean changedByRule, BlockPos landing) {}

    private record Difference(int index, String template, String pos, String expected, String saved,
                              Map<String, String> context) {}

    private record SurfaceDifference(int index, String pos, int noiseY, int finalY, Integer carversY,
                                     List<String> noiseColumn, List<String> finalColumn,
                                     String landBeforeProjection, String landAfterProjection,
                                     Map<String, String> context) {}

    private static List<StructureBlockInfo> orderedBlocks(CompoundTag template) throws ReflectiveOperationException {
        var loaded = new StructureTemplate();
        loaded.load(BuiltInRegistries.BLOCK.asLookup(), template);
        // 离线环境没有模板访问混入，直接读取原版排序后的唯一调色板。
        var field = StructureTemplate.class.getDeclaredField("palettes");
        field.setAccessible(true);
        var palette = (StructureTemplate.Palette) ((List<?>) field.get(loaded)).getFirst();
        return palette.blocks();
    }

    /** 外部刚性模板只核对原始状态，保留其中可挖空村庄的空气。 */
    private Map<BlockPos, CompoundTag> coveringBlocks(CompoundTag piece, String id) throws Exception {
        var origin = new BlockPos(piece.getInt("PosX"), piece.getInt("PosY"), piece.getInt("PosZ"));
        var rotation = Rotation.valueOf(piece.getString("rotation"));
        var blocks = new HashMap<BlockPos, CompoundTag>();
        try (var stream = resource(id, "structure", ".nbt")) {
            if (stream == null) return blocks;
            var template = NbtIo.readCompressed(stream, NbtAccounter.unlimitedHeap());
            var palette = template.getList("palette", 10);
            if (palette.isEmpty()) return blocks;
            for (var item : palette) {
                var name = ((CompoundTag) item).getString("Name");
                if (!BuiltInRegistries.BLOCK.containsKey(ResourceLocation.parse(name))) return blocks;
            }
            for (var block : orderedBlocks(template)) {
                var state = block.state();
                if (state.is(Blocks.STRUCTURE_VOID) || state.is(Blocks.STRUCTURE_BLOCK) || state.is(Blocks.JIGSAW)) {
                    continue;
                }
                blocks.put(block.pos().rotate(rotation).offset(origin), NbtUtils.writeBlockState(state.rotate(rotation)));
            }
        }
        return blocks;
    }

    private void compareSwap(int index, String id, BlockPos pos, BlockState source, String replacement,
                             CompoundTag target, CompoundTag seen) {
        counts.swapped++;
        if (replacement.equals(seen.getString("Name"))) counts.swappedNames++;
        if (seen.equals(target)) {
            counts.swappedStates++;
            return;
        }
        var context = new TreeMap<String, String>();
        context.put("source", source.toString());
        // 椰木采用原版原木工厂。沿用同一属性复制规则，独立验证源方块缺少轴向时的默认值。
        if (replacement.equals("natures_spirit:stripped_coconut_log")) {
            var log = coconutLog(source, replacement);
            context.put("logDefaults", log.toString());
            if (seen.equals(log)) counts.swappedWithLogDefaults++;
        }
        counts.details.add(new Difference(index, id, pos.toShortString(), target.toString(), seen.toString(), context));
    }

    /** 单列群系、上方积雪和同区块内改变连接状态的相邻方块，不改写原始匹配计数。 */
    private Difference difference(Village village, PieceComparison piece, BlockPos world, Placement placement,
                                  boolean partial)
            throws Exception {
        var target = placement.target();
        var seen = placement.seen();
        var context = new TreeMap<String, String>();
        var covering = coveringTemplates(village, world);
        covering.forEach((id, state) -> {
            context.put(id, state.toString());
            if (partial) return;
            counts.coveringTemplates.merge(id, 1, Integer::sum);
            if (seen.equals(state)) counts.coveringMatches.merge(id, 1, Integer::sum);
        });
        if (partial) surfaces.compareCopies(world, seen, context);
        var chunk = chunks.get(ChunkPos.asLong(world));
        int x = world.getX(), y = world.getY(), z = world.getZ();
        if (y > chunk.range().minY()) context.put("below", chunk.blockState(x, y - 1, z).toString());
        if (y + 1 < chunk.range().maxYExclusive()) context.put("above", chunk.blockState(x, y + 1, z).toString());
        context.put("biome", chunk.biome(x, y, z));
        for (var direction : Direction.Plane.HORIZONTAL) {
            String side = direction.getName();
            if (target.getCompound("Properties").getString(side).equals(seen.getCompound("Properties").getString(side))) {
                continue;
            }
            var neighbour = world.relative(direction);
            if (ChunkPos.asLong(world) == ChunkPos.asLong(neighbour)) {
                context.put(side, chunk.blockState(neighbour.getX(), y, neighbour.getZ()).toString());
            }
        }
        return new Difference(piece.index, piece.template, world.toShortString(), target.toString(), seen.toString(), context);
    }

    /** 只访问差异区块实际引用的结构起点，按包围盒筛选后逐格核对。 */
    private Map<String, CompoundTag> coveringTemplates(Village village, BlockPos pos) throws Exception {
        var result = new TreeMap<String, CompoundTag>();
        var refs = references.get(ChunkPos.asLong(pos));
        for (var structure : refs.getAllKeys()) {
            if (structure.equals(village.id())) continue;
            for (long key : refs.getLongArray(structure)) {
                if (!starts.containsKey(key)) {
                    var chunk = new ChunkPos(key);
                    var root = SavedTerrainExport.readRoot(region(chunk.x, chunk.z), chunk.x, chunk.z);
                    starts.put(key, root.getCompound("structures").getCompound("starts"));
                }
                var pieces = starts.get(key).getCompound(structure).getList("Children", 10);
                for (int i = 0; i < pieces.size(); i++) {
                    var piece = pieces.getCompound(i);
                    var pool = piece.getCompound("pool_element");
                    String id = pool.getString("location");
                    if (id.isEmpty() || !"rigid".equals(pool.getString("projection"))) continue;
                    var bounds = BoundingBox.CODEC.parse(NbtOps.INSTANCE, piece.get("BB")).result();
                    if (bounds.isEmpty() || !bounds.get().isInside(pos)) continue;
                    if (!overlaps.containsKey(piece)) overlaps.put(piece, coveringBlocks(piece, id));
                    var state = overlaps.get(piece).get(pos);
                    if (state != null) result.put(id, state);
                }
            }
        }
        return result;
    }

    /** 按游戏加载后的顺序处理同一片内的重复位置，结构空位不会覆盖此前的落块。 */
    private void replay(Village village, CompoundTag piece, CompoundTag template, Chain chain,
                        PieceComparison comparison, boolean projected) throws Exception {
        int index = comparison.index;
        String templateId = comparison.template;
        var origin = chain.origin;
        var rotation = Rotation.valueOf(piece.getString("rotation"));
        var settings = new StructurePlaceSettings().setRotation(rotation);
        var rawPalette = template.getList("palette", 10);
        if (rawPalette.isEmpty()) throw new IOException("当前对照仅支持单调色板结构片 " + index);
        // 原版加载器把未注册方块当作空气，加载前单独统计这些资源缺口。
        for (var item : template.getList("blocks", 10)) {
            String blockName = rawPalette.getCompound(((CompoundTag) item).getInt("state")).getString("Name");
            if (!BuiltInRegistries.BLOCK.containsKey(ResourceLocation.parse(blockName))) {
                comparison.unregistered++;
                if (!projected) counts.unregistered.merge(blockName, 1, Integer::sum);
            }
        }
        var placements = new LinkedHashMap<BlockPos, Placement>();
        for (var source : orderedBlocks(template)) {
            var state = source.state();
            if (state.isAir() || state.is(Blocks.STRUCTURE_VOID) || state.is(Blocks.STRUCTURE_BLOCK)) continue;
            var local = source.pos();
            var world = local.rotate(rotation).offset(origin);
            var seen = actual(world);
            if (seen == null) {
                comparison.skipped++;
                continue;
            }
            var result = new StructureBlockInfo(world, state, source.nbt());
            if (state.is(Blocks.JIGSAW)) {
                if (!projected) counts.jigsaws++;
                result = JigsawReplacementProcessor.INSTANCE.processBlock(input, origin, origin, source, result, settings);
                if (result == null || result.state().isAir() || result.state().is(Blocks.JIGSAW)
                        || result.state().is(Blocks.STRUCTURE_VOID)) continue;
                if (!projected) recordJigsaw(comparison, result.state().rotate(rotation), seen, local, rotation, origin, world);
            }
            var before = result.state();
            CompoundTag target;
            if (before == chain.thatchInput) {
                target = chain.thatchOutput;
                comparison.thatch++;
                if (target.getString("Name").equals(seen.getString("Name"))) comparison.thatchNames++;
                if (target.equals(seen)) comparison.thatchStates++;
            } else {
                for (var rule : chain.rules) result = rule.processBlock(input, origin, origin, source, result, settings);
                var rotated = result.state().rotate(rotation);
                target = NbtUtils.writeBlockState(rotated);
                String replacement = chain.swap.get(target.getString("Name"));
                if (!chain.cropChoices.isEmpty() && result.state().is(Blocks.WHEAT)) {
                    var choices = chain.cropChoices;
                    String crop = choices.get(random.at(world).nextInt(choices.size()));
                    var block = BuiltInRegistries.BLOCK.getOptional(ResourceLocation.parse(crop)).orElseThrow();
                    target = NbtUtils.writeBlockState(block.withPropertiesOf(result.state()).rotate(rotation));
                    comparison.crops.merge(crop, 1, Integer::sum);
                    if (target.equals(seen)) comparison.cropMatches++;
                    else comparison.randomDifferences.merge(target + " -> " + seen, 1, Integer::sum);
                } else if (replacement != null && chain.woodBranch != null) {
                    // 离线注册表仅含原版方块。模组同类木构件保留旋转后的共有属性。
                    target.putString("Name", replacement);
                    comparison.woodChanges++;
                    if (target.equals(seen)) comparison.woodMatches++;
                    else comparison.randomDifferences.merge(target + " -> " + seen, 1, Integer::sum);
                } else if (replacement != null) {
                    target.putString("Name", replacement);
                    if (!projected) compareSwap(index, templateId, world, rotated, replacement, target, seen);
                    if (replacement.equals("natures_spirit:stripped_coconut_log")) target = coconutLog(rotated, replacement);
                }
            }
            if (projected) {
                for (var processor : StructureTemplatePool.Projection.TERRAIN_MATCHING.getProcessors()) {
                    result = processor.processBlock(input, origin, origin, source, result, settings);
                }
            }
            var previous = placements.put(world, new Placement(target, seen, before != result.state(), result.pos()));
            if (previous != null && !projected && !chain.partial) counts.overwritten++;
        }
        if (projected || chain.partial) {
            for (var entry : placements.entrySet()) {
                comparePiece(village, chain, comparison, projected, entry.getKey(), entry.getValue());
            }
            return;
        }
        for (var entry : placements.entrySet()) {
            var placement = entry.getValue();
            var target = placement.target();
            var seen = placement.seen();
            counts.compared++;
            counts.comparedByTemplate.merge(templateId, 1, Integer::sum);
            if (target.getString("Name").equals(seen.getString("Name"))) counts.nameMatches++;
            else counts.differences.merge(target.getString("Name") + " -> " + seen.getString("Name"), 1, Integer::sum);
            if (seen.equals(target)) counts.exactMatches++;
            else {
                counts.mismatchesByTemplate.merge(templateId, 1, Integer::sum);
                counts.details.add(difference(village, comparison, entry.getKey(), placement, false));
            }
            if (placement.changedByRule()) {
                counts.changedByRule++;
                if (seen.equals(target)) counts.changedRuleMatches++;
            }
        }
    }

    private void comparePiece(Village village, Chain chain, PieceComparison piece, boolean projected,
                              BlockPos pos, Placement placement) throws Exception {
        boolean shifted = !pos.equals(placement.landing());
        var observed = shifted ? actual(placement.landing()) : placement.seen();
        String name = placement.target().getString("Name");
        var candidates = chain.roadMaterials.getOrDefault(name, Set.of());
        piece.compare(placement, observed, shifted, candidates);
        // SinglePoolElement 先执行处理器列表，再将已选好的方块投影到地面。
        var land = chain.landState(name, pos);
        piece.compareLand(land, observed);
        if (!projected) {
            if (!placement.target().equals(observed)) {
                var detail = difference(village, piece, pos, placement, true);
                if (land != null) detail.context().put("land", land.toString());
                counts.partialDetails.add(detail);
            }
            return;
        }
        int localY = pos.getY() - chain.origin.getY();
        var noise = surfaces.noise(pos, localY);
        var carved = surfaces.carvers(pos, localY);
        String finished = observed.getString("Name");
        if (noise == null && carved == null) {
            var chunk = chunks.get(ChunkPos.asLong(pos));
            int column = (pos.getX() & 15) + (pos.getZ() & 15) * 16;
            int noLeavesY = chunk.height("MOTION_BLOCKING_NO_LEAVES", column) + localY;
            counts.unpairedSurfaces.add(new UnpairedSurface(piece.index, pos.toShortString(),
                    surfaces.unmatchedHeights(pos), land == null ? null : land.getString("Name"),
                    chain.waterBoards.get(name), placement.landing().getY(), finished, noLeavesY,
                    actual(pos.atY(noLeavesY)).getString("Name")));
            return;
        }
        boolean finalHit = name.equals(finished) || candidates.contains(finished);
        if (carved != null) {
            String block = actual(carved.landing()).getString("Name");
            if (land != null) counts.carvedWater.compare(piece.index, pos, carved, land.getString("Name"),
                    chain.waterBoards.get(name), block);
            boolean hit = name.equals(block) || candidates.contains(block);
            piece.carved++;
            if (finalHit) piece.carvedFinalMaterial++;
            if (hit) piece.carvedMaterial++;
            if (noise == null) {
                piece.carvedOnly++;
                if (hit) piece.carvedOnlyMaterial++;
            }
        }
        if (noise == null) return;
        piece.paired++;
        if (finalHit) piece.pairedFinalMaterial++;
        var saved = actual(noise.landing());
        String early = saved.getString("Name");
        if (land != null) counts.noiseWater.compare(piece.index, pos, noise, land.getString("Name"),
                chain.waterBoards.get(name), early);
        if (name.equals(early) || candidates.contains(early)) {
            piece.pairedNoiseMaterial++;
            return;
        }
        int y = noise.landing().getY();
        int finalY = placement.landing().getY();
        piece.noiseMisses.merge(name + " -> " + early + " ΔY=" + (y - finalY), 1, Integer::sum);
        var after = chain.landState(name, placement.landing());
        var context = new TreeMap<String, String>();
        surfaces.compareCopies(noise.landing(), saved, context);
        coveringTemplates(village, noise.landing()).forEach((id, state) -> context.put(id, state.toString()));
        counts.surfaceDetails.add(new SurfaceDifference(piece.index, pos.toShortString(), y, finalY,
                carved == null ? null : carved.landing().getY(), column(noise.chunk(), noise.landing()),
                column(chunks.get(ChunkPos.asLong(pos)), noise.landing()),
                land == null ? null : land.toString(), after == null ? null : after.toString(), context));
    }

    /** 两个阶段共用噪声投影位置作基准，由下至上记录其下三格、落点及上方一格。 */
    private static List<String> column(SavedTerrainExport.Chunk chunk, BlockPos pos) {
        var states = new ArrayList<String>();
        for (int y = pos.getY() - 3; y <= pos.getY() + 1; y++) {
            states.add(chunk.blockState(pos.getX(), y, pos.getZ()).getString("Name"));
        }
        return states;
    }

    private void recordJigsaw(PieceComparison piece, BlockState state, CompoundTag seen, BlockPos local,
                              Rotation rotation, BlockPos origin, BlockPos world) {
        counts.jigsawReplaced++;
        var target = NbtUtils.writeBlockState(state);
        var name = target.getString("Name");
        counts.replacements.merge(name, 1, Integer::sum);
        if (name.equals(seen.getString("Name"))) {
            counts.jigsawNameMatches++;
            if (seen.equals(target)) counts.jigsawStateMatches++;
            counts.examples.putIfAbsent(name, piece.index + " " + piece.template
                    + " " + local.toShortString() + " " + rotation + " " + origin.toShortString()
                    + " -> " + world.toShortString());
        }
    }

    private static CompoundTag coconutLog(BlockState source, String replacement) {
        var log = NbtUtils.writeBlockState(Blocks.STRIPPED_JUNGLE_LOG.withPropertiesOf(source));
        log.putString("Name", replacement);
        return log;
    }
}
