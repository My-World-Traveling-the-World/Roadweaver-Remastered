/* 文件职责：地图网络和客户端共同使用的闭区间请求矩形。 */
package net.shiroha233.roadweaver.map.snapshot;

public record MapRequestRect(int minX, int minZ, int maxX, int maxZ) {
    public MapRequestRect {
        if (maxX < minX || maxZ < minZ) {
            throw new IllegalArgumentException("invalid request rect");
        }
    }

    public boolean contains(MapRequestRect other) {
        return other != null
                && other.minX >= minX
                && other.maxX <= maxX
                && other.minZ >= minZ
                && other.maxZ <= maxZ;
    }

    public boolean intersects(MapRequestRect other) {
        return other != null
                && maxX >= other.minX
                && minX <= other.maxX
                && maxZ >= other.minZ
                && minZ <= other.maxZ;
    }
}

