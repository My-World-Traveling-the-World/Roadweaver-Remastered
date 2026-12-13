/* 文件职责：依据精采方块和正式断面，枚举观景玻璃、含水底封及四邻封水的条件施工体积。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.decoration.ScenicGlassShell;

/** 潜在二维索引不能代替本次干湿条件下的三维施工终验。 */
public final class TunnelConstructionVolumes {
    @FunctionalInterface
    public interface BlockLookup {
        BlockState get(BlockPos position);

        default boolean water(BlockState state) {
            return state.is(Blocks.WATER) || state.getFluidState().is(FluidTags.WATER);
        }

        default boolean optionalBlocked(RoadData road, BlockPos position) {
            var state = get(position);
            return state.hasBlockEntity() || state.is(Blocks.BEDROCK) || state.is(BlockTags.FEATURES_CANNOT_REPLACE);
        }
    }

    private TunnelConstructionVolumes() {}

    /** 顶板覆土范围内的水与既有玻璃壳决定观景角色。完整岩盖外的水不改变洞体。 */
    public static boolean scenic(PlannedSection section, BlockLookup blocks) {
        return scenic(section, blocks, true);
    }

    public static boolean scenic(PlannedSection section, BlockLookup blocks, boolean retainGlass) {
        return scenic(section, blocks, retainGlass, RoadTunnelBuilder.roofOffset());
    }

    public static boolean scenic(PlannedSection section, BlockLookup blocks, boolean retainGlass, int roof) {
        if (containsWater(section.interior(), blocks, roof) || containsWater(section.walls(), blocks, roof)) return true;
        if (!retainGlass) return false;
        for (var column : section.interior()) {
            if (blocks.get(column.above(roof)).getBlock() instanceof StainedGlassBlock) return true;
        }
        for (var wall : section.walls()) {
            if (blocks.get(wall.above()).getBlock() instanceof StainedGlassBlock) return true;
        }
        return false;
    }

    private static boolean containsWater(List<BlockPos> columns, BlockLookup blocks, int roof) {
        for (var column : columns) {
            for (int dy = 0; dy <= roof + RoadTunnelBuilder.ROCKS_ABOVE_ROOF; dy++) {
                if (blocks.water(blocks.get(column.above(dy)))) return true;
            }
        }
        return false;
    }

    /** 先虚拟本断面的开挖与封顶，再运行真实封水内核，避免把原岩中不存在的水墙算成必建。 */
    public static boolean visit(RoadData road, PlannedSection section, boolean portal, boolean junction,
            boolean halfOpen, boolean scenic, boolean drySeal, BlockLookup blocks, Predicate<BlockPos> visitor) {
        var config = ConfigService.routeSettings().snapshot();
        return visit(road, section, portal, junction, halfOpen, scenic, drySeal, blocks, visitor,
                TunnelBuildSettings.from(config).roofOffset(), config);
    }

    /** 体积枚举使用调用方的配置快照，壳层、洞内避让和封水保持同一净空。 */
    public static boolean visit(RoadData road, PlannedSection section, boolean portal, boolean junction,
            boolean halfOpen, boolean scenic, boolean drySeal, BlockLookup blocks, Predicate<BlockPos> visitor,
            int roof, ModConfig config) {
        if (halfOpen && scenic) return false;
        var settings = TunnelBuildSettings.from(config);
        var plan = new TunnelPlan(section.interior(), section.walls(), section.lantern(), false,
                road, portal, junction, scenic, false, false, halfOpen, null, settings);
        return visit(plan, blocks, visitor, roof, drySeal);
    }

    /** 正式入口沿用计划中的断面、角色和冻结尺寸，后续配置变化不影响本次体积。 */
    public static boolean visit(TunnelPlan plan, BlockLookup blocks, Predicate<BlockPos> visitor) {
        return visit(plan, blocks, visitor, plan.settings().roofOffset(), plan.settings().drySeal());
    }

    /** 旧重载显式提供的顶板和封水开关继续生效，其余施工尺寸取计划。 */
    private static boolean visit(TunnelPlan plan, BlockLookup blocks, Predicate<BlockPos> visitor,
            int roof, boolean drySeal) {
        if (plan.halfOpen() && plan.scenic()) return false;
        var road = plan.road();
        var bore = road == null || road.targetY().size() != road.roadSegmentList().size()
                ? TunnelBoreFootprint.of(road, plan.settings()) : TunnelStationRoles.bore(road, roof, plan.settings());
        var state = new VirtualSection(blocks, visitor);
        boolean enclosed = plan.scenic() || !plan.portal() && !plan.junction();
        for (var interior : plan.interior()) {
            for (int dy = 1; dy <= roof; dy++) state.stage(interior.above(dy), Blocks.AIR.defaultBlockState());
            if (enclosed && !bore.contains(interior.above(roof)))
                state.stage(interior.above(roof), Blocks.STONE_BRICKS.defaultBlockState());
        }
        if (plan.scenic() && !visitScenic(plan, bore, blocks, state, roof)) return false;
        // 普通洞口与洞内路口不补封边，挂壁保留开放侧；有观景壳的口部仍需封水。
        if (drySeal && (plan.scenic() || !plan.portal() && !plan.junction() && !plan.halfOpen()))
            TunnelBoreSealer.seal(plan, roof, bore, state);
        return state.accepted;
    }

    private static boolean visitScenic(TunnelPlan plan, TunnelBoreFootprint bore,
            BlockLookup blocks, VirtualSection state, int roof) {
        for (var interior : plan.interior()) {
            var floor = interior.below();
            if (blocks.water(blocks.get(floor)) && !bore.containsClearance(floor)) {
                state.write(floor, Blocks.STONE_BRICKS.defaultBlockState());
                if (!state.accepted) return false;
            }
        }
        for (var wall : plan.walls()) {
            var nearest = RoadTunnelBuilder.nearestInterior(wall, plan.interior());
            if (nearest == null) continue;
            int dx = Integer.compare(wall.getX() - nearest.getX(), 0);
            int dz = Integer.compare(wall.getZ() - nearest.getZ(), 0);
            if (dx == 0 && dz == 0) dx = 1;
            for (int outward = 0; outward <= RoadTunnelBuilder.DOME_RADIUS; outward++) {
                var column = wall.offset(dx * outward, 0, dz * outward);
                int top = roof + 2 - RoadTunnelBuilder.DOME_RADIUS + ScenicGlassShell.archRise(outward);
                for (int dy = 0; dy <= top; dy++) {
                    var volume = column.above(dy);
                    if (bore.contains(volume) || outward > 0 && (bore.ordinaryStationAt(volume) >= 0
                            || blocks.optionalBlocked(plan.road(), volume))) continue;
                    if (ScenicDomeBuilder.preserveFluid(state.block(volume))) continue;
                    state.write(volume, ScenicDomeBuilder.scenicGlassState(0));
                    if (!state.accepted) return false;
                }
            }
        }
        return true;
    }

    private static final class VirtualSection implements TunnelBoreSealer.Port {
        private final BlockLookup source;
        private final Predicate<BlockPos> visitor;
        private final Map<BlockPos, BlockState> staged = new HashMap<>();
        private boolean accepted = true;

        private VirtualSection(BlockLookup source, Predicate<BlockPos> visitor) {
            this.source = source;
            this.visitor = visitor;
        }

        private void stage(BlockPos position, BlockState state) { staged.put(position, state); }
        @Override public BlockState block(BlockPos position) {
            var state = staged.get(position);
            return state == null ? source.get(position) : state;
        }
        @Override public int terrain(BlockPos column) { return 0; }
        // 保护是本次枚举的验收对象；不能在枚举前先跳过碰撞而得到假安全结论。
        @Override public boolean protectedVolume(BlockPos position, BlockState state, int terrain) { return false; }
        @Override public boolean wallOwned(BlockPos position) { return false; }
        @Override public boolean water(BlockState state) { return source.water(state); }
        @Override public void write(BlockPos position, BlockState state) {
            stage(position, state);
            if (accepted) accepted = visitor.test(position);
        }
    }
}
