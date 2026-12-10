/* 文件职责：封水施工的最小读写边界，便于离线对拍，保持原来的逐格写入顺序。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

final class TunnelBoreSealer {
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private TunnelBoreSealer() {}

    interface Port {
        BlockState block(BlockPos position);
        int terrain(BlockPos column);
        boolean protectedVolume(BlockPos position, BlockState state, int terrain);
        boolean wallOwned(BlockPos position);
        void write(BlockPos position, BlockState state);
        default boolean owns(BlockPos position) { return true; }

        default boolean water(BlockState state) {
            return state.getFluidState().is(FluidTags.WATER);
        }
    }

    static int[] seal(TunnelPlan plan, int roof, Port port) {
        return seal(plan, roof, plan == null ? null : TunnelBoreFootprint.of(plan.road(), plan.settings()), port);
    }

    /** 使用调用方已经冻结的洞内体积，封水期间不重新读取全局配置。 */
    static int[] seal(TunnelPlan plan, int roof, TunnelBoreFootprint bore, Port port) {
        if (plan == null || plan.interior().isEmpty()) return new int[]{0, 0};
        BlockState stone = plan.scenic() ? ScenicDomeBuilder.scenicGlassState(0) : Blocks.STONE_BRICKS.defaultBlockState();
        BlockState air = Blocks.AIR.defaultBlockState();
        // 观景洞口已有封闭玻璃壳，缺口侧或转弯凹面接触的水也须封护，洞内体积仍由 bore 排除。
        boolean sealShell = !plan.portal() || plan.scenic();
        int dried = 0;
        int sealed = 0;
        for (BlockPos interior : plan.interior()) {
            int terrain = port.terrain(interior);
            for (int dy = 1; dy <= roof; dy++) {
                BlockPos inside = interior.above(dy);
                // 同一次访问里没有写入前复用状态；不能跨循环缓存，否则会看不见刚封好的相邻墙体。
                BlockState insideState = port.block(inside);
                if (port.water(insideState)) {
                    if (port.owns(inside) && !port.wallOwned(inside)) {
                        port.write(inside, air);
                        dried++;
                    }
                    continue;
                }
                if (!sealShell) continue;
                if (!insideState.isAir()) continue;
                for (int[] side : SIDES) {
                    BlockPos shell = inside.offset(side[0], 0, side[1]);
                    if (!port.owns(shell)) continue;
                    BlockState shellState = port.block(shell);
                    if (!port.water(shellState)) continue;
                    // 两个断面之间的水要由下一站清走，封成石砖会堵住它的洞内净空。
                    if (bore.contains(shell) || port.protectedVolume(shell, shellState, terrain)
                            || port.wallOwned(shell)) continue;
                    port.write(shell, stone);
                    sealed++;
                }
            }
        }
        return new int[]{dried, sealed};
    }
}
