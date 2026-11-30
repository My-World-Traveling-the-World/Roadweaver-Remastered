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

    private static PlanningSnapshot buildings(List<BlockPos> buildingBlocks, BlockState state) {
        var connection = new StructureConnection(new BlockPos(-50, 64, 20), new BlockPos(50, 64, 20));
        // 每个碰撞点都经过实际体积查询，不能以假碰撞回调替代。
        return PlanningSnapshot.forRoute(connection, buildingBlocks.stream().map(buildingBlock ->
                new OwnedStructureBox(new StructureOwnerKey(0L, "test:remote"),
                BoundingBox.fromCorners(buildingBlock, buildingBlock),
                Map.of(buildingBlock, state))).toList());
    }
}
