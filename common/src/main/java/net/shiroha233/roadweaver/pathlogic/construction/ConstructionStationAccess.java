/* 文件职责：单站编排的世界操作边界，施工请求由对应构件定义。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import net.shiroha233.roadweaver.decoration.system.DecorationPlanner;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew.PlacementResult;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew.PlacementRequest;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelPlan;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** 台账和租约由外层事务在所有站及装饰结案后处理。 */
public interface ConstructionStationAccess {
    int seaLevel();
    int height(Heightmap.Types type, int x, int z);
    void buoy(BlockPos middle, int sea, RandomSource random, ModConfig cfg);

    /** 缺甲板可以换工法，保护拒建交回上层保留为未完成站。 */
    PlacementResult templateBridge(PlacementRequest request);
    boolean proceduralBridge(BridgeSegmentPlanner.SegmentRequest request);

    /** 旧端口无法说明失败原因时等待重试，只有生产预检能确认保护拒建。 */
    default BridgeSegmentPlanner.ConstructionResult proceduralBridgeResult(BridgeSegmentPlanner.SegmentRequest request) {
        return proceduralBridge(request) ? BridgeSegmentPlanner.ConstructionResult.PLACED
                : BridgeSegmentPlanner.ConstructionResult.RETRY;
    }

    /** 同步消费隧道计划，只读定稿高程，返回前完成本站回调或向外传播异常。 */
    void tunnel(RoadData data, RoadSegmentPlacement seg, int index, List<BlockPos> centers,
            int[] profile, boolean junction, Consumer<TunnelPlan> consumer, ChunkPos chunk);
    int terrain(int x, int z);
    SegmentPaver.SegmentGrade grade(RoadSegmentPlacement seg, int index, List<BlockPos> centers,
            int[] profile, boolean tunnel, boolean crossing, ChunkPos chunk);
    boolean pave(SegmentPaver.PaveRequest request);
    void apply(TunnelPlan plan, ChunkPos chunk);

    void bankSign(Set<Decoration> decorations, BlockPos averaged, BlockPos next, BlockPos prev,
            int width, boolean[] skipped, int index);
    void decorate(DecorationPlanner.PlacementRequest request);
}
