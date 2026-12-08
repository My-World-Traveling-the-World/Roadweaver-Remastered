/* 文件职责：核对道路规格诊断视图的站点、高程和跨度索引。 */
/**
 * 道路规格诊断视图，检查站点、高程和跨度索引的结构一致性。
 * <p>RoadSpec构造时检查剖面长度、跨度边界、区间顺序及重叠。
 * RoadBuildEvidence.logSpecIntegrity消费该视图，异常仅形成限流诊断。</p>
 * <p>RoadSpec直接构造器沿用站点列表与高程数组引用，调用方负责保持它们稳定。
 * from适配RoadData，of接受对应列表。两者复制高程数组并借用站点列表，道路修改后需重新创建。</p>
 */
package net.shiroha233.roadweaver.spec;
