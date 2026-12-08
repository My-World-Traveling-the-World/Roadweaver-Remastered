/* 文件职责：地图增量加载阶段。 */
package net.shiroha233.roadweaver.map.snapshot;

/**
 * 地图增量加载阶段。
 */
public enum MapLoadPhase {
    STRUCTURES,
    ROADS,
    CONNECTIONS
}