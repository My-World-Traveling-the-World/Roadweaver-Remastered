/* 文件职责：按施工横断面展开洞壳，保留每列继承高程的路面投影。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;

/** 路肩、侧墙与源路缘等高。弯道上，即使两列水平坐标重合，也可能来自不同的投影边。 */
public final class TunnelShellGeometry {
    private TunnelShellGeometry() {}

    public record Column(BlockPos position, int firstStation, int lastStation) {}

    /** 从任一路面列到其外侧净空或衬墙的最远水平偏移，供局修筛选可能相交的断面。 */
    public static int maxSideOffset() {
        return Math.max(RoadTunnelBuilder.SIDE_CLEARANCE, RoadTunnelBuilder.WALL_OFFSET);
    }

    /** 在求坡前收集支撑站。保留同列的所有来源，避免当前同高、末次修坡后分离。 */
    public static List<Column> projectedShell(RoadSegmentPlacement segment, int station, List<BlockPos> centers) {
        var columns = new ArrayList<Column>();
        var positions = segment.positions();
        if (positions == null || positions.isEmpty()) return columns;
        for (var position : positions) {
            var support = RoadHeightInterpolator.pavingProjection(position, station, centers);
            // 同一断面从中心连到取高站，防止两段共列的支撑之间留下单站凸起并沿长坡窗口重复。
            columns.add(new Column(position, Math.min(station, support.firstStation()),
                    Math.max(station, support.lastStation())));
        }
        expand(segment, station, centers, positions, (index, position, wall) -> {
            var support = columns.get(index);
            columns.add(new Column(position, support.firstStation(), support.lastStation()));
        });
        return columns;
    }

    @FunctionalInterface
    interface SideColumn {
        void add(int source, BlockPos position, boolean wall);
    }

    static boolean expand(RoadSegmentPlacement segment, int station, List<BlockPos> centers,
                          List<BlockPos> road, SideColumn side) {
        BlockPos before = centers.get(Math.max(0, station - 1));
        BlockPos after = centers.get(Math.min(centers.size() - 1, station + 1));
        int nx = -Integer.signum(after.getZ() - before.getZ());
        int nz = Integer.signum(after.getX() - before.getX());
        // 回头弯两邻站可以同列，仍按本站出弯方向展开断面。
        if (nx == 0 && nz == 0) {
            BlockPos middle = centers.get(station);
            nx = -Integer.signum(after.getZ() - middle.getZ());
            nz = Integer.signum(after.getX() - middle.getX());
        }
        if (nx == 0 && nz == 0) return false;
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (BlockPos pos : road) {
            int p = pos.getX() * nx + pos.getZ() * nz;
            min = Math.min(min, p);
            max = Math.max(max, p);
        }
        for (int index = 0; index < road.size(); index++) {
            BlockPos pos = road.get(index);
            int p = pos.getX() * nx + pos.getZ() * nz;
            if (p == min) expandSide(side, index, pos, -nx, -nz, segment.openTunnelSide() != -1);
            if (p == max) expandSide(side, index, pos, nx, nz, segment.openTunnelSide() != 1);
        }
        return true;
    }

    private static void expandSide(SideColumn side, int index, BlockPos pos, int nx, int nz, boolean closed) {
        offset(pos, nx, nz, RoadTunnelBuilder.SIDE_CLEARANCE, column -> side.add(index, column, false));
        if (closed) offset(pos, nx, nz, RoadTunnelBuilder.WALL_OFFSET, column -> side.add(index, column, true));
    }

    /** 斜向法线沿两轴各落一列，同步走两轴会跳过紧邻路缘的净空。 */
    private static void offset(BlockPos pos, int nx, int nz, int distance, Consumer<BlockPos> add) {
        if (nx != 0) add.accept(pos.offset(nx * distance, 0, 0));
        if (nz != 0) add.accept(pos.offset(0, 0, nz * distance));
    }
}
