/* 文件职责：为路径代价提供软障碍势和独立的硬禁行查询。 */
package net.shiroha233.roadweaver.metric;

/**
 * 路径搜索使用的障碍输入契约。
 *
 * <p>{@link #potential(int, int)} 提供软代价信号；{@link #impassable(int, int)}
 * 单独回答该点是否硬禁行。两项可以同时存在，软势为零不代表该点一定可通行。</p>
 *
 * <p>具体实现自行定义势值范围和硬禁行来源。{@link FinslerMetric} 只把正势值乘入软代价，
 * 不会从势值推导硬禁行；搜索阶段按硬禁行结果排除不可达点。</p>
 *
 * @see FinslerMetric
 */
public interface ObstacleField {

    /**
     * 该点的软障碍势。正值会增加路径代价，零或负值不会增加软代价。
     *
     * <p>势值不表示硬通行状态；该状态由 {@link #impassable(int, int)} 提供。</p>
     */
    double potential(int x, int z);

    /**
     * 该点是否<b>绝对不可通行</b>（硬约束）。
     *
     * <p>该结果独立于软势。默认返回 {@code false}，实现方只在搜索阶段必须排除该点时覆写。</p>
     */
    default boolean impassable(int x, int z) {
        return false;
    }

    /** 软势恒为零且沿用默认硬通行规则的输入。 */
    ObstacleField NONE = (x, z) -> 0.0;
}
