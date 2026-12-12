package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.model.StructureConnection;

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

    /** 城堡村北缘的村界和墙柱取自09278存档，保留端点村庄身份。 */
    public static PlanningSnapshot fortEntrance() {
        var owner = new StructureOwnerKey(net.minecraft.world.level.ChunkPos.asLong(115, 29),
                "ctov:medium/village_plains_fortified");
        var connection = new StructureConnection(new BlockPos(1840, 0, 464), new BlockPos(1862, 0, 300));
        var wall = new BlockPos(1862, 171, 405);
        var house = new OwnedStructureBox(owner, new BoundingBox(1858, 171, 404, 1866, 181, 414),
                Map.of(wall, Blocks.STONE_BRICKS.defaultBlockState(), wall.above(), Blocks.WHITE_TERRACOTTA.defaultBlockState()));
        var bounds = new OwnedStructureBox(owner, new BoundingBox(1757, 127, 404, 1889, 181, 535));
        return PlanningSnapshot.forRoute(connection, List.of(bounds, house));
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
