/* 文件职责：按顺序编排求解阶段，并用质量门守住每一步不许比上一步差。 */
/**
 * 编排求解阶段并比较候选质量，依次协调结构与端点、度量、拓扑、曲率平滑及纵断面。
 * <p>本包调用求解层，求解层保持独立于编排实现。</p>
 * @see net.shiroha233.roadweaver.band
 */
package net.shiroha233.roadweaver.pipeline;
