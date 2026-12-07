/* 文件职责：按配置与世界生成器选择精确高度采样后端。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import net.minecraft.server.level.ServerLevel;

/**
 * 精确高度后端工厂。
 */
public final class AccurateHeightBackends {
    private AccurateHeightBackends() {}

    public static AccurateHeightBackend create(ServerLevel level, CpuAccurateHeightBackend cpu) {
        // 精确采样固定使用CPU；大型整合包密度图的单块OpenCL缓冲可能超过设备上限，避免重复失败与回退开销。

        return cpu;
    }
}
