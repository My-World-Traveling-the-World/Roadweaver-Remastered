/* 文件职责：按道路真实法向量划分程序桥横断面，施工和体积枚举共用。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;

public final class BridgeCrossSection {
    private BridgeCrossSection() {}

    public static int[] projectionRange(RoadSegmentPlacement segment, BlockPos previous, BlockPos next) {
        int minimum = Integer.MAX_VALUE;
        int maximum = Integer.MIN_VALUE;
        for (BlockPos position : segment.positions()) {
            int value = projection(position, previous, next);
            minimum = Math.min(minimum, value);
            maximum = Math.max(maximum, value);
        }
        return new int[]{minimum, maximum};
    }

    /** 256倍定点精度保留斜路真实法向，避免把所有斜路当成四十五度。 */
    public static int projection(BlockPos position, BlockPos previous, BlockPos next) {
        double dx = next.getX() - previous.getX();
        double dz = next.getZ() - previous.getZ();
        double length = Math.hypot(dx, dz);
        if (length < 1e-6) return 0;
        double x = (double) position.getX() - previous.getX();
        double z = (double) position.getZ() - previous.getZ();
        return (int) Math.round((-x * dz + z * dx) / length * 256.0);
    }

    public static int widthSlot(int projection, int[] range) {
        if (range[0] >= range[1]) return 3;
        double normalized = (projection - range[0]) / (double) (range[1] - range[0]);
        return Math.max(0, Math.min(6, (int) Math.round(normalized * 6.0D)));
    }
}
