/* 文件职责：寻路算法共享常量。 */
package net.shiroha233.roadweaver.core.constants;

/** 道路搜索使用的基础代价、启发式参数与走廊量化常量。 */
public final class PathfindingConstants {

    private PathfindingConstants() {}

    /** 水域群系的单边基础代价。 */
    public static final int WATER_BIOME_BASE_COST = 12;

    /** A* 启发式放大系数（轻微不可采纳换速度，0 = 精确可采纳）。 */
    public static final double HEURISTIC_EPSILON = 0.2D;

    /** 搜索穿过预测建筑占地时的软惩罚。 */
    public static final double PLANNING_OBSTACLE_COST = 25_000.0D;

    /**
     * 禁行与吸引走廊共用的格点量化位移，覆盖半径按此粒度向外取整。
     */
    public static final int CORRIDOR_QUANT_SHIFT = 2;

    /** {@code 1 << CORRIDOR_QUANT_SHIFT} = 4 格粒度。 */
    public static final int CORRIDOR_QUANT = 1 << CORRIDOR_QUANT_SHIFT;
}
