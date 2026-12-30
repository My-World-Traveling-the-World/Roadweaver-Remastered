/* 文件职责：用已知建筑方块或历史存档片段重建供寻路和施工共用的保护快照。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import com.google.gson.Gson;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.StructureInfo;
import net.shiroha233.roadweaver.core.model.StructureLocationData;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;

public final class FootprintStructureFixture {
    private FootprintStructureFixture() {
    }

    /** 离线粗搜和生产线程一样读取这份快照，保留真实的体积碰撞判断。 */
    public static <T> T withSnapshot(PlanningSnapshot snapshot, Supplier<T> work) {
        try (var ignored = PlanningSnapshotActivation.activate(snapshot, 0)) {
            return work.get();
        }
    }

    public static PlanningSnapshot snapshot(BlockPos buildingBlock) {
        return buildings(buildingBlock == null ? List.of() : List.of(buildingBlock));
    }

    public static PlanningSnapshot buildings(List<BlockPos> buildingBlocks) {
        return buildings(buildingBlocks, Blocks.OAK_PLANKS.defaultBlockState());
    }

    public static PlanningSnapshot snapshot(BlockPos buildingBlock, BlockState state) {
        // 实心块会中止落块扫描，沙砾类在同一位置会触发保护。
        return buildings(List.of(buildingBlock), state);
    }

    /** 走存档登记和端点解析入口。相同的谷仓模板可以是目的建筑，也可以只是沿途建筑。 */
    public static PlanningSnapshot barnEntrance(StructureConnection connection, BlockPos floor, BlockPos wall,
                                                boolean registered) {
        var owner = new StructureOwnerKey(new ChunkPos(floor).toLong(), "mvs:barn");
        var piece = new OwnedStructureBox(owner, BoundingBox.fromCorners(floor, wall),
                Map.of(floor, Blocks.DIRT_PATH.defaultBlockState(), wall, Blocks.STONE_BRICKS.defaultBlockState()));
        var infos = List.of(new StructureInfo(connection.from(), registered ? owner.structureId() : "test:marker"),
                new StructureInfo(connection.to(), "test:destination"));
        var locations = new StructureLocationData(List.of(connection.from(), connection.to()), infos);
        var storage = new StructureFileStorage.StructureSnapshot(locations,
                Map.of(CoordKeys.blockXz(connection.from()), StructureFileStorage.SOURCE_MANUAL));
        var owners = EndpointOwnerResolver.resolveEndpointOwners(connection, storage, List.of(piece));
        return PlanningSnapshot.forRoute(connection, List.of(piece), Set.of(), Set.of(), owners);
    }

    /** 端点模板会把原始空气填成落块链，上方另一座建筑仍需保护。 */
    public static PlanningSnapshot unplacedEndpointFallingChain() {
        var endpoint = new StructureOwnerKey(0L, "minecraft:village_plains");
        var other = new StructureOwnerKey(1L, "test:roof");
        var blocks = new HashMap<BlockPos, BlockState>();
        for (int y = 69; y <= 72; y++) blocks.put(new BlockPos(10, y, 0), Blocks.GRAVEL.defaultBlockState());
        var above = new BlockPos(10, 73, 0);
        var connection = new StructureConnection(new BlockPos(-50, 64, 20), new BlockPos(50, 64, 20));
        return PlanningSnapshot.forRoute(connection, List.of(
                new OwnedStructureBox(endpoint, new BoundingBox(10, 69, 0, 10, 72, 0), blocks),
                new OwnedStructureBox(other, BoundingBox.fromCorners(above, above),
                        Map.of(above, Blocks.GRAVEL.defaultBlockState()))),
                java.util.Set.of(), java.util.Set.of(), java.util.Set.of(endpoint));
    }

    /** 城堡村北缘取自09278存档，只留墙脚一格，防止上层墙掩盖净空起算高度错误。 */
    public static PlanningSnapshot fortEntrance() {
        var owner = new StructureOwnerKey(ChunkPos.asLong(115, 29),
                "ctov:medium/village_plains_fortified");
        var connection = new StructureConnection(new BlockPos(1840, 0, 464), new BlockPos(1862, 0, 300));
        var wall = new BlockPos(1862, 171, 405);
        var house = new OwnedStructureBox(owner, new BoundingBox(1858, 171, 404, 1866, 181, 414),
                Map.of(wall, Blocks.STONE_BRICKS.defaultBlockState()));
        var bounds = new OwnedStructureBox(owner, new BoundingBox(1757, 127, 404, 1889, 181, 535));
        return PlanningSnapshot.forRoute(connection, List.of(bounds, house));
    }

    private record Structure(String id, int cx, int cz, int[] box, List<Piece> pieces) {}
    private record Piece(int[] box, Map<String, int[][]> blocks) {}

    /**
     * 从 09284 主世界存档截取 1056 两端村道、灯柱、石英井和塔底附近的实物。
     * 聚合盒保留整村范围，只有片段内按材料记录的方块参与施工碰撞。
     */
    public static PlanningSnapshot mountainVillage() {
        var input = FootprintStructureFixture.class.getResourceAsStream("/construction/1056-structures.json.gz");
        if (input == null) throw new AssertionError("缺少 1056 村口结构夹具");
        var boxes = new ArrayList<OwnedStructureBox>();
        try (input; var reader = new InputStreamReader(new GZIPInputStream(input), StandardCharsets.UTF_8)) {
            for (var structure : new Gson().fromJson(reader, Structure[].class)) {
                var owner = new StructureOwnerKey(ChunkPos.asLong(structure.cx(), structure.cz()), structure.id());
                boxes.add(new OwnedStructureBox(owner, bounds(structure.box())));
                for (var piece : structure.pieces()) {
                    var blocks = new HashMap<BlockPos, BlockState>();
                    piece.blocks().forEach((name, positions) -> {
                        var state = BuiltInRegistries.BLOCK.getOptional(ResourceLocation.parse(name))
                                .orElseThrow(() -> new AssertionError("未知村口夹具方块 " + name)).defaultBlockState();
                        for (var pos : positions) blocks.put(new BlockPos(pos[0], pos[1], pos[2]), state);
                    });
                    boxes.add(new OwnedStructureBox(owner, bounds(piece.box()), blocks));
                }
            }
        } catch (IOException failure) {
            throw new AssertionError("读取 1056 村口结构失败", failure);
        }
        return PlanningSnapshot.forRoute(mountainConnection(), boxes);
    }

    public static StructureConnection mountainConnection() {
        return new StructureConnection(new BlockPos(1056, 0, -1200), new BlockPos(2016, 0, -816));
    }

    private static BoundingBox bounds(int[] box) {
        return new BoundingBox(box[0], box[1], box[2], box[3], box[4], box[5]);
    }

    private static PlanningSnapshot buildings(List<BlockPos> buildingBlocks, BlockState state) {
        var connection = new StructureConnection(new BlockPos(-50, 64, 20), new BlockPos(50, 64, 20));
        // 每个碰撞点都经过实际体积查询，不能以假碰撞回调替代。
        return PlanningSnapshot.forRoute(connection, buildingBlocks.stream().map(buildingBlock ->
                new OwnedStructureBox(new StructureOwnerKey(0L, "test:remote"),
                BoundingBox.fromCorners(buildingBlock, buildingBlock),
                Map.of(buildingBlock, state))).toList());
    }
}
