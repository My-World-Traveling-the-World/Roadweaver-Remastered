/* 文件职责：定义结构连接的状态、待规划范围和合并优先级。 */
package net.shiroha233.roadweaver.core.model;

public enum ConnectionStatus {
    PLANNED,
    GENERATING,
    COMPLETED,
    FAILED,
    /** 两侧道路存在但仍有已确认建筑保护缺口，不能作为全路完工的同义词。 */
    PROTECTED_GAP,
    /**
     * 规划前过滤：一端是未知端点且落在村庄 V 的结构聚合盒内，另一端恰好是 V。
     * 该连接不进规划、不进施工、不进局部修复（B 阶段）。
     */
    FILTERED;

    /** 只有仍待生成或正在生成的连接需要提供规划路径。 */
    public boolean requiresPlannedPath() {
        return this == PLANNED || this == GENERATING;
    }

    /** 同一三维连接的存档、自动拓扑和地图合并共用优先级，同级的保留顺序由调用方决定。 */
    public static int mergePriority(ConnectionStatus status) {
        return switch (status) {
            case COMPLETED -> 4;
            case PROTECTED_GAP, GENERATING -> 3;
            case PLANNED -> 2;
            case FAILED -> 1;
            case FILTERED -> 0;
            case null -> 0;
        };
    }
}
