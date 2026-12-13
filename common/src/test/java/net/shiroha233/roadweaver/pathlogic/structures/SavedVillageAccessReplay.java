/* 文件职责：从同一主世界区域文件读取村庄、地表和实物，离线回放村口裁切、接驳与路口接坡。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.junction.AttachmentSeamProfile;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathWidthRasterizer;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.tuning.SavedTerrainExport;
import net.shiroha233.roadweaver.tuning.SharedRouteObjectiveReplay;

import static org.junit.jupiter.api.Assertions.*;

/** 堡垒村三路取同一存档实物，平原村支路和横向主路为对照输入。生成前地表与写块顺序由实机验证。 */
public final class SavedVillageAccessReplay {
    private final Path world;
    private final Map<Path, byte[]> regions = new HashMap<>();
    private final Map<Long, SavedTerrainExport.Chunk> chunks = new HashMap<>();
    private final Map<CompoundTag, BlockState> paletteStates = new IdentityHashMap<>();
    private final Map<BlockPos, BlockState> repaved = new HashMap<>();
    private final List<OwnedStructureBox> boxes = new ArrayList<>();
    private final BlockPos origin;
    private final Set<String> unknown = new HashSet<>();

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Path root = Path.of(args[0]);
        var plains = new SavedVillageAccessReplay(root.resolve("server-natural-09250"), 66, -75,
                "minecraft:village_plains", Set.of(0, 14, 131));
        plains.plainsAccess();
        Path roads = root.resolve("server-natural-09278");
        var fort = new SavedVillageAccessReplay(roads, 115, 29, "ctov:medium/village_plains_fortified", Set.of(117));
        fort.wallApproach(1862, 403, -1);
        fort.threeRoads(args.length > 1 && args[1].equals("--require-connected"));
        new SavedVillageAccessReplay(roads, 133, -83, "ctov:small/village_mountain_alpine", Set.of(74))
                .wallApproach(2145, -1281, 1);
    }

    private SavedVillageAccessReplay(Path server, int cx, int cz, String id, Set<Integer> pieces) throws Exception {
        world = server.resolve("world");
        byte[] region = region(cx, cz);
        origin = new ChunkPos(cx, cz).getWorldPosition();
        var owner = new StructureOwnerKey(ChunkPos.asLong(cx, cz), id);
        var start = SavedTerrainExport.readRoot(region, cx, cz).getCompound("structures")
                .getCompound("starts").getCompound(id);
        var children = start.getList("Children", 10);
        assertTrue(children.size() > Collections.max(pieces), id);
        for (int i = 0; i < children.size(); i++) {
            int[] b = children.getCompound(i).getIntArray("BB");
            var box = new BoundingBox(b[0], b[1], b[2], b[3], b[4], b[5]);
            boxes.add(pieces.contains(i) ? new OwnedStructureBox(owner, box, blocks(box))
                    : new OwnedStructureBox(owner, box));
        }
        System.out.printf("VILLAGE input=%s pieces=%d sampled=%s unknown=%s sha256=%s%n", id, boxes.size(),
                pieces, unknown, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(region)));
    }

    private byte[] region(int cx, int cz) throws IOException {
        var file = world.resolve("region/r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
        if (!regions.containsKey(file)) regions.put(file, Files.readAllBytes(file));
        return regions.get(file);
    }

    private SavedTerrainExport.Chunk chunk(int x, int z) throws IOException {
        long key = ChunkPos.asLong(x >> 4, z >> 4);
        var chunk = chunks.get(key);
        if (chunk == null) {
            chunk = SavedTerrainExport.readChunk(region(x >> 4, z >> 4), x >> 4, z >> 4);
            chunks.put(key, chunk);
        }
        return chunk;
    }

    /** 逐路从同一存档的定稿站定位到实物，再从村内土径按四邻域检查三端是否互通。 */
    private void threeRoads(boolean requireConnected) throws IOException {
        var directory = world.resolve("data/roadweaver/persistence/roads/minecraft_overworld/roads");
        var path = new BlockPos(1862, 135, 461);
        assertEquals("minecraft:dirt_path", chunk(1862, 461).blockState(1862, 135, 461).getString("Name"));
        var distances = walkingDistances(path, (x, z) -> x >= 1740 && x <= 1900 && z >= 390 && z <= 550);
        var unresolved = new ArrayList<String>();
        for (String name : List.of("15251814224957347649.g1.nbt", "1908816326522280341.g9.nbt",
                "4467319966762273536.g13.nbt")) {
            var road = SharedRouteObjectiveReplay.readRoad(directory.resolve(name));
            long owner = CoordKeys.blockXz(origin);
            assertTrue(road.containsOwner(owner));
            int index = road.ownerA2dKey() == owner ? 0 : road.targetY().size() - 1;
            var end = road.roadSegmentList().get(index).middlePos();
            int x = end.getX(), z = end.getZ();
            var floor = end.atY(stationY(x, z) - 1);
            assertTrue(Math.abs(floor.getY() + 1 - road.targetY().get(index)) <= 1);
            var material = chunk(x, z).blockState(x, floor.getY(), z).getString("Name");
            System.out.printf("VILLAGE road=%s stations=%d floor=%s material=%s steps=%s%n",
                    name, road.targetY().size(), floor, material, distances.get(floor));
            assertNotNull(distances.get(floor), name);
            if (!verifyFarEnd(name, road, floor, index)) unresolved.add(name);
        }
        // 旧档西线有熔岩和模组植被，默认只固化已证实的两条路线；严格回放要求三路全通。
        System.out.println("VILLAGE unresolved=" + unresolved);
        if (!requireConnected) unresolved.remove("15251814224957347649.g1.nbt");
        assertTrue(unresolved.isEmpty(), unresolved.toString());
    }

    /** 从已接通的村口沿各自原路的区块及一圈邻区块绕行，避免走另一条远路替代证据。 */
    private boolean verifyFarEnd(String name, RoadData road, BlockPos start, int startIndex) throws IOException {
        var corridor = new HashSet<Long>();
        for (var station : road.roadSegmentList()) {
            var pos = station.middlePos();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    corridor.add(ChunkPos.asLong((pos.getX() >> 4) + dx, (pos.getZ() >> 4) + dz));
                }
            }
        }
        int index = road.targetY().size() - 1 - startIndex;
        var end = road.roadSegmentList().get(index).middlePos();
        var floor = end.atY(stationY(end.getX(), end.getZ()) - 1);
        assertTrue(Math.abs(floor.getY() + 1 - road.targetY().get(index)) <= 1);
        WalkArea area = (x, z) -> corridor.contains(ChunkPos.asLong(x >> 4, z >> 4));
        var distances = walkingDistances(start, area);
        System.out.printf("VILLAGE far=%s end=%s steps=%s reached=%d%n",
                name, floor, distances.get(floor), distances.size());
        if (!distances.containsKey(floor)) {
            var other = walkingDistances(floor, area);
            System.out.printf("VILLAGE unresolved=%s fromVillage=%s fromFar=%s%n", name,
                    lastReached(road, distances, index), lastReached(road, other, startIndex));
            if (name.equals("15251814224957347649.g1.nbt")) {
                try {
                    repaveShoulder(road, 231, false);
                    repaveShoulder(road, 465, true);
                    repaveShoulder(road, 279, false);
                    repaveShoulder(road, 280, false);
                    var forward = walkingDistances(start, area);
                    var reverse = walkingDistances(floor, area);
                    assertTrue(forward.containsKey(road.roadSegmentList().get(425).middlePos().atY(404)));
                    assertTrue(reverse.containsKey(road.roadSegmentList().get(280).middlePos().atY(365)));
                    assertTrue(reverse.containsKey(road.roadSegmentList().get(281).middlePos().atY(366)));
                    assertTrue(reverse.containsKey(road.roadSegmentList().get(412).middlePos().atY(405)));
                    assertFalse(repaved.keySet().stream().anyMatch(pos -> pos.getX() == 1141 && pos.getZ() == 315),
                            "第 279 站的岩浆列不能动");
                    System.out.printf("VILLAGE overlay steps=%s fromVillage=%s fromFar=%s%n",
                            forward.get(floor), lastReached(road, forward, index), lastReached(road, reverse, startIndex));
                    var worldView = replayWorld(413);
                    SavedWestTunnelReplay.rebuild(road, worldView);
                    var after = walkingDistances(start, area);
                    System.out.printf("VILLAGE underpass steps=%s fromVillage=%s fromFar=%s%n", after.get(floor),
                            lastReached(road, after, index), lastReached(road, walkingDistances(floor, area), startIndex));
                    assertNotNull(after.get(floor), "西路下穿后应能抵达远端");
                } finally {
                    repaved.clear();
                }
            }
            return false;
        }
        return true;
    }

    /** 高度图和路幅来自同一存档，补铺只供第二轮步行检查。 */
    private void repaveShoulder(RoadData road, int index, boolean portal) {
        var segment = road.roadSegmentList().get(index);
        int y = road.targetY().get(index);
        var worldView = replayWorld(index);
        var refusals = new HashMap<Integer, String>();
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var grade = SegmentPaver.planGrade(worldView, segment, index, centers, profile, portal);
        SegmentPaver.paveSegment(worldView, new SegmentPaver.PaveRequest(road, segment, index, centers,
                profile, grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()),
                RandomSource.create(8), new ModConfig(), refusals, portal, portal, null));
        System.out.printf("VILLAGE repave=%d terrain=%s heights=%s result=%s center=%s%n", index,
                java.util.Arrays.toString(grade.terrain()), java.util.Arrays.toString(grade.heights()), refusals,
                repaved.get(segment.middlePos().atY(y - 1)));
        assertEquals("non_water_fluid_in_clearance", refusals.get(index));
        assertTrue(repaved.containsKey(segment.middlePos().atY(y - 1)), "未写入中线 " + index);
        var shoulder = switch (index) {
            case 231 -> new BlockPos(1096, 366, 312);
            case 279 -> new BlockPos(1141, 365, 316);
            case 280 -> new BlockPos(1142, 366, 315);
            case 465 -> new BlockPos(1325, 416, 322);
            default -> throw new AssertionError(index);
        };
        assertFalse(repaved.keySet().stream().anyMatch(pos -> pos.atY(y).equals(shoulder)), "破坏岩浆隔挡");
    }

    /** 以存档方块为底，所有施工只写入本次可丢弃的内存覆盖层。 */
    private WorldGenLevel replayWorld(int index) {
        var biome = VanillaRegistries.createLookup().lookupOrThrow(Registries.BIOME)
                .getOrThrow(index == 231 ? Biomes.FROZEN_PEAKS : Biomes.STONY_PEAKS);
        return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getLevel" -> null;
                    case "getBiome" -> biome;
                    case "getMinBuildHeight" -> -64;
                    case "getMaxBuildHeight" -> 2048;
                    case "getSeaLevel" -> 63;
                    case "getHeight" -> {
                        int x = (int) args[1], z = (int) args[2];
                        String type = args[0].toString().replace("_WG", "");
                        yield chunk(x, z).height(type, (x & 15) + 16 * (z & 15)) + 1;
                    }
                    case "hasChunk" -> true;
                    case "getBlockState", "getFluidState", "isEmptyBlock" -> {
                        var pos = (BlockPos) args[0];
                        var block = state(chunk(pos.getX(), pos.getZ()), pos);
                        if (block == null) {
                            var tag = chunk(pos.getX(), pos.getZ()).blockState(pos.getX(), pos.getY(), pos.getZ());
                            // 模组草芽缺少离线注册表，按实心障碍处理，只有实际清理后才算净空。
                            assertEquals("regions_unexplored:grass_sprouts", tag.getString("Name"));
                            block = Blocks.BARRIER.defaultBlockState();
                        }
                        if (method.getName().equals("getFluidState")) yield block.getFluidState();
                        if (method.getName().equals("isEmptyBlock")) yield block.isAir();
                        yield block;
                    }
                    case "setBlock" -> {
                        var pos = ((BlockPos) args[0]).immutable();
                        assertNotEquals("minecraft:lava", chunk(pos.getX(), pos.getZ())
                                .blockState(pos.getX(), pos.getY(), pos.getZ()).getString("Name"), "施工改写岩浆 " + pos);
                        repaved.put(pos, (BlockState) args[1]);
                        yield true;
                    }
                    default -> throw new AssertionError(method.getName());
                });
    }

    /** 从目的端倒查最远可达中心站，允许实物路面比定稿值上下偏一格。 */
    private String lastReached(RoadData road, Map<BlockPos, Integer> distances, int destination) throws IOException {
        int count = road.targetY().size();
        for (int i = destination; i >= 0 && i < count; i += destination == 0 ? 1 : -1) {
            var point = road.roadSegmentList().get(i).middlePos().atY(road.targetY().get(i) - 1);
            for (var floor : List.of(point, point.above(), point.below())) {
                if (!distances.containsKey(floor)) continue;
                int next = i + (destination == 0 ? -1 : 1);
                if (next >= 0 && next < count) reportNextColumn(road, next);
                return i + "@" + floor;
            }
        }
        return "unknown";
    }

    /** 只记录可达边界外第一站的实物，不能据此推断整段都未铺设。 */
    private void reportNextColumn(RoadData road, int index) throws IOException {
        var center = road.roadSegmentList().get(index).middlePos();
        int x = center.getX(), z = center.getZ(), y = road.targetY().get(index) - 1;
        var column = chunk(x, z);
        var blocks = new ArrayList<String>();
        for (int dy = 0; dy <= 2; dy++) {
            blocks.add(column.sections().containsKey((y + dy) >> 4)
                    ? column.blockState(x, y + dy, z).getString("Name") : "unknown");
        }
        var stations = net.shiroha233.roadweaver.core.model.RoadSpanStationIndex.lastMatch(
                road.roadSegmentList().stream().map(s -> s.middlePos()).toList());
        var types = new ArrayList<String>();
        for (var span : road.spans()) {
            var start = stations.find(span.start());
            var end = stations.find(span.end());
            if (start != null && end != null && index >= Math.min(start, end) && index <= Math.max(start, end)) {
                types.add(span.type().name());
            }
        }
        System.out.printf("VILLAGE boundary=%d floor=%s spans=%s blocks=%s%n", index, center.atY(y), types, blocks);
    }

    @FunctionalInterface
    private interface WalkArea {
        boolean contains(int x, int z);
    }

    /** 仅统计有两格净空、相邻地表相差至多一层的干地，草地允许绕行。 */
    private Map<BlockPos, Integer> walkingDistances(BlockPos path, WalkArea area) throws IOException {
        var distances = new HashMap<BlockPos, Integer>();
        var incomplete = new HashSet<Long>();
        var queue = new ArrayDeque<BlockPos>();
        var start = chunk(path.getX(), path.getZ());
        assertTrue(Double.isFinite(floorTop(start, path)) && clear(start, path.above())
                && clear(start, path.above(2)), path.toString());
        distances.put(path, 0);
        queue.add(path);
        while (!queue.isEmpty()) {
            var current = queue.remove();
            var here = chunk(current.getX(), current.getZ());
            double top = floorTop(here, current);
            for (var adjacent : List.of(current.north(), current.south(), current.east(), current.west())) {
                int x = adjacent.getX(), z = adjacent.getZ();
                if (!area.contains(x, z)) continue;
                long key = ChunkPos.asLong(x >> 4, z >> 4);
                if (incomplete.contains(key)) continue;
                // 南口跨区域文件，沿途尚未生成完的区块不能提供通行证据。
                if (!chunks.containsKey(key)) {
                    int cx = x >> 4, cz = z >> 4;
                    byte[] data = region(cx, cz);
                    int slot = ((cx & 31) + (cz & 31) * 32) * 4;
                    if (ByteBuffer.wrap(data).getInt(slot) == 0 || !"minecraft:full".equals(
                            SavedTerrainExport.readRoot(data, cx, cz).getString("Status"))) {
                        incomplete.add(key);
                        continue;
                    }
                }
                var column = chunk(x, z);
                for (var next : List.of(adjacent, adjacent.above(), adjacent.below())) {
                    if (distances.containsKey(next)) break;
                    double nextTop = floorTop(column, next);
                    if (!Double.isFinite(nextTop) || Math.abs(nextTop - top) > 1) continue;
                    if (!clear(column, next.above()) || !clear(column, next.above(2))) continue;
                    distances.put(next, distances.get(current) + 1);
                    queue.add(next);
                    break;
                }
            }
        }
        return distances;
    }

    private double floorTop(SavedTerrainExport.Chunk chunk, BlockPos pos) {
        var state = state(chunk, pos);
        if (state == null || !state.getFluidState().isEmpty()) return Double.NaN;
        if (state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, pos)) return pos.getY() + 1;
        if (state.is(Blocks.DIRT_PATH) || state.getBlock() instanceof SlabBlock) {
            return pos.getY() + state.getCollisionShape(EmptyBlockGetter.INSTANCE, pos).max(net.minecraft.core.Direction.Axis.Y);
        }
        return Double.NaN;
    }

    private BlockState state(SavedTerrainExport.Chunk chunk, BlockPos pos) {
        if (!repaved.isEmpty() && repaved.containsKey(pos)) return repaved.get(pos);
        if (!chunk.sections().containsKey(pos.getY() >> 4)) return null;
        var tag = chunk.blockState(pos.getX(), pos.getY(), pos.getZ());
        if (!paletteStates.containsKey(tag)) {
            var known = BuiltInRegistries.BLOCK.containsKey(ResourceLocation.parse(tag.getString("Name")));
            paletteStates.put(tag, known ? NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), tag) : null);
        }
        return paletteStates.get(tag);
    }

    private boolean clear(SavedTerrainExport.Chunk chunk, BlockPos pos) {
        var state = state(chunk, pos);
        return state != null && state.getFluidState().isEmpty()
                && state.getCollisionShape(EmptyBlockGetter.INSTANCE, pos).isEmpty();
    }

    private Map<BlockPos, BlockState> blocks(BoundingBox box) throws IOException {
        var material = new HashMap<BlockPos, BlockState>();
        for (var pos : BlockPos.betweenClosed(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())) {
            int x = pos.getX(), z = pos.getZ();
            var name = chunk(x, z).blockState(x, pos.getY(), z).getString("Name");
            var block = BuiltInRegistries.BLOCK.getOptional(ResourceLocation.parse(name));
            if (block.isEmpty()) unknown.add(name);
            else if (!block.get().defaultBlockState().isAir()) material.put(pos.immutable(), block.get().defaultBlockState());
        }
        return material;
    }

    private int stationY(int x, int z) throws IOException {
        return 1 + chunk(x, z).height("MOTION_BLOCKING_NO_LEAVES", (x & 15) + (z & 15) * 16);
    }

    private void plainsAccess() throws IOException {
        var path = new BlockPos(1073, 67, -1158);
        var entry = path.above().south(8);
        var anchor = entry.south(8);
        var route = new StructureConnection(origin, anchor.atY(0));
        var snapshot = PlanningSnapshot.forRoute(route, boxes);
        assertTrue(boxes.get(131).occupancy().isVillagePath(path.getX(), path.getY(), path.getZ()));
        assertNotNull(snapshot.findConstructionCollision(1047, -1213, 68, 72, 68), "灯柱");
        assertTrue(boxes.getFirst().occupancy().isVillagePath(1056, 67, -1206), "喷泉土径");
        assertNull(snapshot.findConstructionCollision(1056, -1206, 67, 72, 68));
        var heights = new HashMap<BlockPos, Integer>();
        for (int x = 1070; x <= 1076; x++) {
            for (int z = -1158; z <= -1150; z++) {
                int height = stationY(x, z);
                assertEquals(entry.getY(), height);
                assertFalse(chunk(x, z).water(x, height - 1, z));
                heights.put(new BlockPos(x, 0, z), height);
            }
        }
        for (int width : List.of(3, 5, 7)) {
            var trunk = IntStream.rangeClosed(-5, 5).mapToObj(anchor::east).toList();
            for (var pos : trunk) assertEquals(anchor.getY(), stationY(pos.getX(), pos.getZ()));
            var donor = road(PathWidthRasterizer.rasterizeStations(trunk, width), width, anchor.getY());
            var centers = IntStream.rangeClosed(-10, 8).mapToObj(entry::south).toList();
            for (boolean reverse : List.of(false, true)) {
                var raw = PathWidthRasterizer.rasterizeStations(reverse ? centers.reversed() : centers, width);
                var clipped = snapshot.stopAtVillageBuilding(route, raw);
                assertEquals(9, clipped.size());
                var branch = VillagePathConnector.connect(road(clipped, width, entry.getY()), route, !reverse, snapshot,
                        (x, z) -> heights.get(new BlockPos(x, 0, z)), (x, z) -> Water.dry(),
                        candidate -> RoadDataValidator.validateForPublication(candidate).valid());
                assertEquals(16, branch.roadSegmentList().size());
                assertNull(AttachmentSeamProfile.rejection(branch, donor, 5, anchor));
                var pavement = pavement(branch);
                assertFalse(pavement.contains(path));
                for (int row = 1; row <= 7; row++) {
                    for (int side = -width / 2; side <= width / 2; side++) {
                        assertTrue(pavement.contains(path.offset(side, 0, row)));
                    }
                }
                assertTrue(pavement.contains(anchor.below()) && pavement(donor).contains(anchor.below()));
                System.out.printf("VILLAGE plains width=%d reverse=%s connected=%d seam=ok%n", width, reverse, width * 7);
            }
        }
    }

    private static RoadData road(List<RoadSegmentPlacement> stations, int width, int y) {
        return new RoadData(width, 1, List.of(), List.of(), stations, List.of(),
                Collections.nCopies(stations.size(), y), 0, 0);
    }

    private static Set<BlockPos> pavement(RoadData road) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var mask = ConstructionSpanMasks.of(road, 0);
        var covered = new HashSet<BlockPos>();
        for (int i = 0; i < centers.size(); i++) {
            for (var cell : SegmentPaver.plannedOrdinaryPavement(road, i, centers, profile, mask)) {
                assertTrue(covered.add(cell.position()), "重复铺面 " + cell.position());
            }
        }
        return covered;
    }

    private void wallApproach(int x, int z, int direction) throws IOException {
        int narrowed = 0;
        for (int offset = -2; offset <= 2; offset++) {
            var entry = new BlockPos(x + offset, stationY(x + offset, z), z);
            var route = new StructureConnection(origin, entry.south(100 * direction));
            var snapshot = PlanningSnapshot.forRoute(route, boxes);
            var centers = IntStream.range(0, 12).mapToObj(i -> entry.south(direction * i)).toList();
            for (int width : List.of(3, 5, 7)) {
                for (var line : List.of(centers, centers.reversed())) {
                    var raw = PathWidthRasterizer.rasterizeStations(line, width);
                    var clipped = snapshot.stopAtVillageBuilding(route, raw);
                    assertEquals(raw.size(), clipped.size());
                    if (!clipped.equals(raw)) narrowed++;
                    for (var station : clipped) {
                        assertTrue(station.positions().contains(station.middlePos().atY(0)));
                        assertFalse(snapshot.blocksEndpointBuildingSegmentFootprint(station));
                    }
                }
            }
        }
        assertTrue(narrowed > 0);
        System.out.printf("VILLAGE entry=%d,%d cases=30 narrowed=%d%n", x, z, narrowed);
    }
}
