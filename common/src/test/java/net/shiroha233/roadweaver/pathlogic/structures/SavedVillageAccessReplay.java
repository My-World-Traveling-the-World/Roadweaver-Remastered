/* 文件职责：从同一主世界区域文件读取村庄、地表和实物，离线回放村口裁切、接驳与路口接坡。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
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

import static org.junit.jupiter.api.Assertions.*;

/** 实物取完工存档，村外支路和横向主路为对照输入。生成前地表与写块顺序由实机验证。 */
public final class SavedVillageAccessReplay {
    private final byte[] region;
    private final Map<Long, SavedTerrainExport.Chunk> chunks = new HashMap<>();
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
        new SavedVillageAccessReplay(roads, 115, 29, "ctov:medium/village_plains_fortified", Set.of(117))
                .wallApproach(1862, 403, -1);
        new SavedVillageAccessReplay(roads, 133, -83, "ctov:small/village_mountain_alpine", Set.of(74))
                .wallApproach(2145, -1281, 1);
    }

    private SavedVillageAccessReplay(Path server, int cx, int cz, String id, Set<Integer> pieces) throws Exception {
        var file = server.resolve("world/region/r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
        region = Files.readAllBytes(file);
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

    private SavedTerrainExport.Chunk chunk(int x, int z) throws IOException {
        long key = ChunkPos.asLong(x >> 4, z >> 4);
        var chunk = chunks.get(key);
        if (chunk == null) {
            chunk = SavedTerrainExport.readChunk(region, x >> 4, z >> 4);
            chunks.put(key, chunk);
        }
        return chunk;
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
