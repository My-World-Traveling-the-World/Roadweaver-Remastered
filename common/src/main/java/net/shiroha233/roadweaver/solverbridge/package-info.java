/* 文件职责：把真实地形、结构避让和配置转换为度量与带状求解器的输入。 */
/**
 * 求解适配层统一连接采样、结构避让、配置及纯算法端口。
 * <p>地形实现 TerrainField，障碍实现 ObstacleField，求解结果转换为道路中心线。
 * 规划和单路寻路共用这些输入规则，算法层通过抽象端口接收数据。</p>
 */
package net.shiroha233.roadweaver.solverbridge;
