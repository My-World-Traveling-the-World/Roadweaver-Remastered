/* 文件职责：固定端点并平滑中心线曲率，按障碍判据检查候选曲线。 */
/**
 * 弹性带几何层，在固定端点下求解曲率与保形项形成的五对角系统。
 * <p>依赖topology与共用模型，由pipeline调用。</p>
 * @see net.shiroha233.roadweaver.topology
 */
package net.shiroha233.roadweaver.band;
