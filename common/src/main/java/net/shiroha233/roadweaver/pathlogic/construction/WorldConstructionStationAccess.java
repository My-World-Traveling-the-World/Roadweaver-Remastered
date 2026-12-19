/* 文件职责：把单站请求转发到世界施工构件，保留调用顺序及本片段配置。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import net.shiroha233.roadweaver.decoration.system.DecorationPlanner;
import net.shiroha233.roadweaver.decoration.system.SkippedBridgeBankSignPlanner;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew.PlacementResult;
import net.shiroha233.roadweaver.pathlogic.bridge.BuoyBuilder;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelBuildSettings;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelPlan;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** 仅在当前同步施工中使用，持有世界引用不代表跨tick加载或代次许可。 */
public record WorldConstructionStationAccess(WorldGenLevel world, ServerLevel server,
        TunnelBuildSettings tunnelSettings, ModConfig config) implements ConstructionStationAccess {
    public WorldConstructionStationAccess(WorldGenLevel world, ServerLevel server) {
        this(world, server, ConfigService.get().snapshot());
    }

    public WorldConstructionStationAccess(WorldGenLevel world, ServerLevel server, ModConfig config) {
        this(world, server, TunnelBuildSettings.from(config), config);
    }

    public WorldConstructionStationAccess(WorldGenLevel world, ServerLevel server, TunnelBuildSettings tunnelSettings) {
        this(world, server, tunnelSettings, ConfigService.get().snapshot());
    }

    @Override public int seaLevel() { return server.getSeaLevel(); }
    @Override public int height(Heightmap.Types type, int x, int z) { return world.getHeight(type, x, z); }

    @Override
    public void buoy(BlockPos middle, int sea, RandomSource random, ModConfig cfg) {
        BuoyBuilder.placeBuoy(world, middle, sea, random, cfg);
    }

    @Override
    public PlacementResult templateBridge(BridgeSegmentPlannerNew.PlacementRequest request) {
        return BridgeSegmentPlannerNew.processSegment(world, config, request);
    }

    @Override
    public boolean proceduralBridge(BridgeSegmentPlanner.SegmentRequest request) {
        return BridgeSegmentPlanner.processSegment(world, request);
    }

    @Override
    public BridgeSegmentPlanner.ConstructionResult proceduralBridgeResult(BridgeSegmentPlanner.SegmentRequest request) {
        return BridgeSegmentPlanner.processSegmentResult(world, request);
    }

    @Override
    public void tunnel(RoadData data, RoadSegmentPlacement seg, int index, List<BlockPos> centers,
            int[] profile, boolean junction, Consumer<TunnelPlan> consumer, ChunkPos chunk) {
        RoadTunnelBuilder.processSegment(world, new RoadTunnelBuilder.SegmentRequest(data, seg, index,
                centers, profile, junction, chunk, tunnelSettings), consumer);
    }

    @Override public int terrain(int x, int z) { return RoadConstructionSafety.terrainHeight(world, x, z); }

    @Override
    public SegmentPaver.SegmentGrade grade(RoadSegmentPlacement seg, int index, List<BlockPos> centers,
            int[] profile, boolean tunnel, boolean crossing, ChunkPos chunk) {
        return SegmentPaver.planGrade(world, seg, index, centers, profile, tunnel, crossing, chunk);
    }

    @Override
    public boolean pave(SegmentPaver.PaveRequest request) {
        return SegmentPaver.paveSegment(world, request);
    }

    @Override
    public void apply(TunnelPlan plan, ChunkPos chunk) {
        RoadTunnelBuilder.apply(world, plan, chunk);
    }

    @Override
    public void bankSign(Set<Decoration> decorations, BlockPos averaged, BlockPos next, BlockPos prev,
            int width, boolean[] skipped, int index) {
        SkippedBridgeBankSignPlanner.addIfSkippedBridgeBank(world, decorations, averaged, next, prev, width, skipped, index);
    }

    @Override
    public void decorate(DecorationPlanner.PlacementRequest request) {
        DecorationPlanner.addDecoration(world, request);
    }
}
