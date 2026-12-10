/* 文件职责：按测地权重选择结构连接并记录连通分量与孤立节点。 */
/**
 * 根据度量层的测地距离选择最小生成森林、Steiner连接及可选环路边，输出拓扑连接与孤立节点。
 * <p>依赖metric与共用模型，供后续几何与编排层使用。</p>
 * @see net.shiroha233.roadweaver.metric
 */
package net.shiroha233.roadweaver.topology;
