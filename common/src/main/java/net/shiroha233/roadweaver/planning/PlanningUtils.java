/* 文件职责：路径规划相关的工具方法集合。 */
package net.shiroha233.roadweaver.planning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;

/**
 * 路径规划相关的工具方法集合
 */
public final class PlanningUtils {
    private PlanningUtils() {}

    public static long pos2dKey(BlockPos p) {
        return CoordKeys.blockXz(p);
    }

    public static BlockPos posFrom2dKey(long key) {
        return new BlockPos((int) (key >> 32), 0, (int) key);
    }

    /** 拓扑连接按水平端点去重，路径缓存仍使用完整三维PlannedPathKey。 */
    public static PlannedPathKey topologyKey(StructureConnection connection) {
        return PlannedPathKey.of(connection.from().atY(0), connection.to().atY(0));
    }

    public static long edgeKey(BlockPos a, BlockPos b) {
        return CoordKeys.edgeKey(a, b);
    }

    public static long edgeKey(long ka, long kb) {
        return CoordKeys.edgeKey(ka, kb);
    }

    public static boolean sameEdge(StructureConnection a, StructureConnection b) {
        BlockPos af = a.from(), at = a.to();
        BlockPos bf = b.from(), bt = b.to();
        return (af.equals(bf) && at.equals(bt)) || (af.equals(bt) && at.equals(bf));
    }

    public static boolean sameEdge(StructureConnection c, BlockPos a, BlockPos b) {
        BlockPos cf = c.from();
        BlockPos ct = c.to();
        return (cf.equals(a) && ct.equals(b)) || (cf.equals(b) && ct.equals(a));
    }
}
