/* 文件职责：从历史村庄的结构起点重放模板替换，再按世界坐标核对已保存的方块状态。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.GsonBuilder;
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
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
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
    private record Village(String save, int chunkX, int chunkZ, String id) {}
    private static final List<Village> VILLAGES = List.of(
            new Village("09250", 66, -75, "minecraft:village_plains"),
            new Village("09278", -102, 72, "ctov:medium/village_beach"),
            new Village("09278", 115, 29, "ctov:medium/village_plains_fortified"),
            new Village("09278", 133, -83, "ctov:small/village_mountain_alpine"),
            new Village("09278", 52, 19, "ctov:small/village_mountain"));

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

        PieceComparison(int index, String template, String processors) {
            this.index = index;
            this.template = template;
            this.processors = processors;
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

    private SavedVillageTemplateReplay(ZipFile ctov, List<Path> extraPacks, Path server, Map<String, String> digests) {
        this.ctov = ctov;
        this.extraPacks = extraPacks;
        this.regionDirectory = server.resolve("world/region");
        this.digests = digests;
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
                result.put(village.id(), replay.run(village));
            }
        }
        var output = new GsonBuilder().setPrettyPrinting().create().toJson(
                new Report(digests, result));
        Files.writeString(Path.of(args[2]), output + "\n");
        System.out.println(output);
    }

    private record Report(Map<String, String> sha256, Map<String, Counts> villages) {}

    private static String sha256(byte[] bytes) throws Exception {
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

    private Counts run(Village village) throws Exception {
        int x = village.chunkX(), z = village.chunkZ();
        var root = SavedTerrainExport.readRoot(region(x, z), x, z);
        var start = root.getCompound("structures").getCompound("starts").getCompound(village.id());
        var pieces = start.getList("Children", 10);
        if (pieces.isEmpty()) throw new IOException("未找到村庄 " + village);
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
                var chain = new Chain();
                String processors = pool.getString("processors");
                if (!processors.isEmpty()) chain.read(processors);
                else if (!pool.getCompound("processors").getList("processors", 10).isEmpty()) chain.skip("内联");
                if (!projected) {
                    counts.rigid++;
                    if (chain.partial) counts.partial++;
                }
                var comparison = new PieceComparison(i, id, processors);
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
        final List<StructureProcessor> rules = new ArrayList<>();
        final Map<String, String> swap = new HashMap<>();
        final Map<String, Set<String>> roadMaterials = new TreeMap<>();
        BlockState thatchInput;
        CompoundTag thatchOutput;
        boolean partial;

        void skip(String reason) {
            partial = true;
            counts.incomplete.merge(reason, 1, Integer::sum);
        }

        void read(String id) throws IOException {
            if (id.equals("minecraft:empty")) return;
            try (var stream = resource(id, "worldgen/processor_list", ".json")) {
                if (stream == null) {
                    skip(id);
                    return;
                }
                var reader = new InputStreamReader(stream, StandardCharsets.UTF_8);
                var processors = JsonParser.parseReader(reader).getAsJsonObject().getAsJsonArray("processors");
                for (var processor : processors) {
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
                            json.getAsJsonObject("blocks").entrySet().forEach(e -> swap.put(e.getKey(), e.getValue().getAsString()));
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
        }

        /** 五村的道路条件先匹配输入圆石，水面铺木板，陆地从带权列表取材。只记录可能的输出名称。 */
        private void roadCondition(JsonObject condition) {
            var input = condition.getAsJsonObject("if_true").getAsJsonArray("conditions").get(0).getAsJsonObject();
            var names = roadMaterials.computeIfAbsent(input.get("blocks").getAsString(), k -> new TreeSet<>());
            var water = condition.getAsJsonObject("then");
            var boards = water.getAsJsonObject("then").getAsJsonObject("state_provider").getAsJsonObject("state");
            names.add(boards.get("Name").getAsString());
            var land = water.getAsJsonObject("else").getAsJsonObject("state_provider");
            for (var item : land.getAsJsonArray("entries")) {
                names.add(item.getAsJsonObject().getAsJsonObject("data").get("Name").getAsString());
            }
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
    private void recordDifference(Village village, int index, String id, BlockPos world, Placement placement)
            throws Exception {
        var target = placement.target();
        var seen = placement.seen();
        var context = new TreeMap<String, String>();
        compareCoveringTemplates(village, world, seen, context);
        var chunk = chunks.get(ChunkPos.asLong(world));
        int x = world.getX(), y = world.getY(), z = world.getZ();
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
        counts.details.add(new Difference(index, id, world.toShortString(), target.toString(), seen.toString(), context));
    }

    /** 只访问差异区块实际引用的结构起点，按包围盒筛选后逐格核对。 */
    private void compareCoveringTemplates(Village village, BlockPos pos, CompoundTag seen,
                                          Map<String, String> context) throws Exception {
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
                    if (state == null) continue;
                    counts.coveringTemplates.merge(id, 1, Integer::sum);
                    if (seen.equals(state)) counts.coveringMatches.merge(id, 1, Integer::sum);
                    context.put(id, state.toString());
                }
            }
        }
    }

    /** 按游戏加载后的顺序处理同一片内的重复位置，结构空位不会覆盖此前的落块。 */
    private void replay(Village village, CompoundTag piece, CompoundTag template, Chain chain,
                        PieceComparison comparison, boolean projected) throws Exception {
        int index = comparison.index;
        String templateId = comparison.template;
        var origin = new BlockPos(piece.getInt("PosX"), piece.getInt("PosY"), piece.getInt("PosZ"));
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
                if (replacement != null) {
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
                var placement = entry.getValue();
                boolean shifted = !entry.getKey().equals(placement.landing());
                var candidates = chain.roadMaterials.getOrDefault(placement.target().getString("Name"), Set.of());
                comparison.compare(placement, shifted ? actual(placement.landing()) : placement.seen(), shifted, candidates);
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
                recordDifference(village, index, templateId, entry.getKey(), placement);
            }
            if (placement.changedByRule()) {
                counts.changedByRule++;
                if (seen.equals(target)) counts.changedRuleMatches++;
            }
        }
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
