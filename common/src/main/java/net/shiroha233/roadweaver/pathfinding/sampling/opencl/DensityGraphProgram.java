/* 文件职责：保存粗采根节点及其噪声、样条和按依赖排序的节点表。 */
package net.shiroha233.roadweaver.pathfinding.sampling.opencl;

import java.util.List;

/**
 * OpenCL密度图编译结果。
 */
public record DensityGraphProgram(
        int rootNode,
        List<DensityGraphNode> nodes,
        OpenCLNoiseTables noiseTables,
        List<OpenCLSpline> splines
) {
    public DensityGraphProgram {
        nodes = List.copyOf(nodes);
        splines = List.copyOf(splines);
    }

    public boolean isEmpty() {
        return rootNode < 0 || nodes.isEmpty();
    }
}
