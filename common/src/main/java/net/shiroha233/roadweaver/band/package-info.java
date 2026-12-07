/* 文件职责：把拓扑层给出的准测地线平滑成曲率受限的曲线（纯线性求解）。 */
/**
 * 弹性带几何层，在固定端点下求解曲率与保形项形成的五对角系统。
 * <p>依赖topology与foundation，由pipeline调用。</p>
 * @see net.shiroha233.roadweaver.topology
 */
package net.shiroha233.roadweaver.band;
