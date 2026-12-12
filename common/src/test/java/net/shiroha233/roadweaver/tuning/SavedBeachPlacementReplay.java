/* 文件职责：用海滩村实际模板和原版落块入口，核查四个区块的生成顺序对相接村道的影响。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipFile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.WorldGenLevel;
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

/** 由峡谷回放传入雕刻结果。另用全水与全沙的路面层对照，枚举四个区块的生成顺序。 */
public final class SavedBeachPlacementReplay {
    private static final String VILLAGE = "ctov:medium/village_beach";
    private static final BoundingBox ROAD = new BoundingBox(-1601, 62, 1189, -1599, 63, 1200);
    private record Piece(int index, BlockPos origin, Rotation rotation, BoundingBox bounds, StructureTemplate template) {}

    private final List<Piece> pieces = new ArrayList<>();
    private final Map<BlockPos, String> expected = new HashMap<>();
    private final PositionalRandomFactory random;
    private final BlockStateProvider land;

    static void run(Path world, Path ctov, Map<BlockPos, BlockState> carved) throws IOException {
        try (var pack = new ZipFile(ctov.toFile())) {
            var replay = new SavedBeachPlacementReplay(world, pack);
            replay.run("实服配置雕刻", carved);
            for (var surface : List.of(Blocks.WATER, Blocks.SAND)) {
                var variant = new HashMap<>(carved);
                variant.replaceAll((pos, state) -> pos.getY() == 62 ? surface.defaultBlockState() : state);
                replay.run(surface.toString(), variant);
            }
        }
    }

    private SavedBeachPlacementReplay(Path world, ZipFile pack) throws IOException {
        random = RandomSource.create(SavedVillageSurfaces.seed(world.resolve("level.dat"))).forkPositional();
        var rules = pack.getEntry("data/ctov/worldgen/processor_list/village/beach/road_natures_spirit.json");
        try (var reader = new InputStreamReader(pack.getInputStream(rules), StandardCharsets.UTF_8)) {
            var condition = JsonParser.parseReader(reader).getAsJsonObject().getAsJsonArray("processors")
                    .get(1).getAsJsonObject().getAsJsonObject("then");
            var provider = condition.getAsJsonObject("else").get("state_provider");
            land = BlockStateProvider.CODEC.parse(JsonOps.INSTANCE, provider).getOrThrow();
        }
        var region = Files.readAllBytes(world.resolve("region/r.-4.2.mca"));
        var start = SavedTerrainExport.readRoot(region, -102, 72).getCompound("structures")
                .getCompound("starts").getCompound(VILLAGE);
        var children = start.getList("Children", 10);
        for (int i = 0; i < children.size(); i++) {
            var piece = children.getCompound(i);
            var box = BoundingBox.CODEC.parse(NbtOps.INSTANCE, piece.get("BB")).getOrThrow();
            if (!box.intersects(ROAD.minX(), ROAD.minZ(), ROAD.maxX(), ROAD.maxZ())) continue;
            var pool = piece.getCompound("pool_element");
            if (!pool.getString("projection").equals("terrain_matching")
                    || !pool.getString("processors").equals("ctov:village/beach/road")) {
                throw new IOException("研究段含其他处理链 " + pool);
            }
            var origin = new BlockPos(piece.getInt("PosX"), piece.getInt("PosY"), piece.getInt("PosZ"));
            var template = new StructureTemplate();
            String id = pool.getString("location").replace(":", "/structure/");
            try (var stream = pack.getInputStream(pack.getEntry("data/" + id + ".nbt"))) {
                template.load(BuiltInRegistries.BLOCK.asLookup(), NbtIo.readCompressed(stream, NbtAccounter.unlimitedHeap()));
            }
            pieces.add(new Piece(i, origin, Rotation.valueOf(piece.getString("rotation")), box, template));
        }
        for (var chunk : chunks()) {
            var tag = SavedTerrainExport.readRoot(region, chunk.x, chunk.z);
            var refs = tag.getCompound("structures").getCompound("References");
            if (refs.size() != 1 || !Arrays.equals(refs.getLongArray(VILLAGE), new long[]{ChunkPos.asLong(-102, 72)})) {
                throw new IOException("研究段结构引用发生变化 " + chunk);
            }
            var saved = SavedTerrainExport.decodeChunk(tag);
            for (var pos : BlockPos.betweenClosed(ROAD.minX(), ROAD.minY(), ROAD.minZ(),
                    ROAD.maxX(), ROAD.maxY(), ROAD.maxZ())) {
                if (chunk.equals(new ChunkPos(pos))) {
                    expected.put(pos.immutable(), saved.blockState(pos.getX(), pos.getY(), pos.getZ()).getString("Name"));
                }
            }
        }
    }

    private static List<ChunkPos> chunks() {
        return ChunkPos.rangeClosed(new ChunkPos(ROAD.minX() >> 4, ROAD.minZ() >> 4),
                new ChunkPos(ROAD.maxX() >> 4, ROAD.maxZ() >> 4)).toList();
    }

    private void run(String name, Map<BlockPos, BlockState> initial) {
        var orders = new ArrayList<List<ChunkPos>>();
        permute(new ArrayList<>(chunks()), 0, orders);
        var first = new Trial(initial);
        first.place(orders.getFirst());
        for (var order : orders.subList(1, orders.size())) {
            var trial = new Trial(initial);
            trial.place(order);
            if (!first.placed.equals(trial.placed) || !first.writes.equals(trial.writes) || first.outside != trial.outside) {
                throw new IllegalStateException("区块顺序改变了研究段读写 " + order);
            }
        }
        System.out.println("初始顶层=" + name + " 区块顺序数=" + orders.size()
                + " 分片路面写入=" + first.writes + " 研究段跨块选材读取=" + first.outside
                + " 研究段写入=" + first.placed.size() + " 完工吻合=" + expected.size());
    }

    private static void permute(List<ChunkPos> chunks, int from, List<List<ChunkPos>> orders) {
        if (from == chunks.size()) orders.add(List.copyOf(chunks));
        for (int i = from; i < chunks.size(); i++) {
            Collections.swap(chunks, from, i);
            permute(chunks, from + 1, orders);
            Collections.swap(chunks, from, i);
        }
    }

    /** 本段输入只有圆石、空气和清为空气的拼图。按投影前位置选材，交由原版重力处理器和区块边界裁切。 */
    private final class Trial extends StructureProcessor {
        final Map<BlockPos, BlockState> initial;
        final Map<BlockPos, BlockState> placed = new HashMap<>();
        final Map<Integer, Integer> writes = new TreeMap<>();
        int outside;
        Piece current;
        ChunkPos target;

        Trial(Map<BlockPos, BlockState> initial) { this.initial = initial; }

        @Override
        public StructureBlockInfo processBlock(LevelReader level, BlockPos origin, BlockPos pivot,
                                               StructureBlockInfo source, StructureBlockInfo input,
                                               StructurePlaceSettings settings) {
            if (input.state().isAir()) return input;
            var pos = input.pos();
            if (!input.state().is(Blocks.COBBLESTONE) || level.getBlockState(pos).is(Blocks.WATER)) {
                throw new IllegalStateException("超出陆地圆石分支 " + pos);
            }
            if (ROAD.isInside(pos) && !target.equals(new ChunkPos(pos))) outside++;
            return new StructureBlockInfo(pos, land.getState(random.at(pos), pos), input.nbt());
        }

        @Override protected StructureProcessorType<?> getType() { throw new UnsupportedOperationException(); }

        void place(List<ChunkPos> order) {
            var world = world();
            for (var chunk : order) {
                target = chunk;
                var box = new BoundingBox(chunk.getMinBlockX(), -64, chunk.getMinBlockZ(),
                        chunk.getMaxBlockX(), 2047, chunk.getMaxBlockZ());
                for (var piece : pieces) {
                    if (!piece.bounds().intersects(box)) continue;
                    current = piece;
                    var settings = new StructurePlaceSettings().setRotation(piece.rotation()).setBoundingBox(box)
                            .setKnownShape(true).setIgnoreEntities(true)
                            .addProcessor(JigsawReplacementProcessor.INSTANCE).addProcessor(this);
                    StructureTemplatePool.Projection.TERRAIN_MATCHING.getProcessors().forEach(settings::addProcessor);
                    piece.template().placeInWorld(world, piece.origin(), piece.origin(), settings, RandomSource.create(0), 18);
                }
            }
            if (writes.values().stream().mapToInt(Integer::intValue).sum() != 36) {
                throw new IllegalStateException("路面缺少实际写入 " + writes);
            }
            for (var entry : expected.entrySet()) {
                var state = state(entry.getKey());
                if (!BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().equals(entry.getValue())) {
                    throw new IllegalStateException(order + " 落点不符 " + entry + " 实际=" + state);
                }
            }
        }

        private BlockState state(BlockPos pos) {
            var fallback = pos.getY() == 62 ? Blocks.SAND : Blocks.AIR;
            return placed.getOrDefault(pos, initial.getOrDefault(pos, fallback.defaultBlockState()));
        }

        private WorldGenLevel world() {
            return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                    new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "holderLookup" -> BuiltInRegistries.BLOCK.asLookup();
                        case "getHeight" -> {
                            if (args[0] != Heightmap.Types.WORLD_SURFACE_WG) throw new AssertionError(args[0]);
                            var top = new BlockPos((int) args[1], 63, (int) args[2]);
                            yield state(top).isAir() ? 63 : 64;
                        }
                        case "getBlockState" -> state((BlockPos) args[0]);
                        case "getFluidState" -> state((BlockPos) args[0]).getFluidState();
                        case "setBlock" -> {
                            var pos = ((BlockPos) args[0]).immutable();
                            if (!target.equals(new ChunkPos(pos))) throw new AssertionError("越界写入 " + pos);
                            if (ROAD.isInside(pos)) {
                                if (placed.put(pos, (BlockState) args[1]) != null) throw new AssertionError("重复写入 " + pos);
                                if (pos.getY() == 62) writes.merge(current.index(), 1, Integer::sum);
                            }
                            yield true;
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }
    }
}
