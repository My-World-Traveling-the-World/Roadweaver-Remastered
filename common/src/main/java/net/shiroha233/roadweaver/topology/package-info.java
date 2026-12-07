/* 文件职责：决定「哪些节点相连」——在测地距离矩阵上求最省连接集，保证边不相交。 */
/**
 * 根据度量层的测地距离选择最小生成森林、Steiner连接及可选环路边，输出拓扑连接与孤立节点。
 * <p>依赖metric与foundation，供后续几何与编排层使用。</p>
 * @see net.shiroha233.roadweaver.metric
 */
package net.shiroha233.roadweaver.topology;
