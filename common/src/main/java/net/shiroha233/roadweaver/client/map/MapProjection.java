/* 文件职责：在世界坐标与地图平面之间正反投影，保持高度和朝向一致。 */
package net.shiroha233.roadweaver.client.map;

import net.minecraft.world.phys.Vec3;

/** 地图平面坐标以格为单位，屏幕缩放由 MapView 统一处理。 */
public record MapProjection(int turns, double sin, double cos) {
    public static final MapProjection TOP_DOWN = new MapProjection(0, 1, 0);

    public MapProjection {
        turns = Math.floorMod(turns, 4);
        if (!Double.isFinite(sin) || !Double.isFinite(cos) || sin <= 0 || sin > 1
                || cos < 0 || cos > 1 || Math.abs(sin * sin + cos * cos - 1) > 1e-6) {
            throw new IllegalArgumentException("地图俯角必须形成有效的正交投影");
        }
    }

    public boolean oblique() { return cos != 0 || turns != 0; }

    public double u(double x, double z) {
        return switch (turns) {
            case 1 -> z;
            case 2 -> -x;
            case 3 -> -z;
            default -> x;
        };
    }

    public double v(double x, double y, double z) {
        return turnedZ(x, z) * sin - y * cos;
    }

    /** 与底图表面相同的相机深度，数值越小越靠近观察者。 */
    public double depth(double x, double y, double z) {
        return -(y * sin + turnedZ(x, z) * cos);
    }

    /** 已知高度平面的反投影用于拖动控制点，避免贴地拾取改变其原高度而造成视差。 */
    public Vec3 atHeight(double u, double v, double y) {
        double z = (v + y * cos) / sin;
        return switch (turns) {
            case 1 -> new Vec3(-z, y, u);
            case 2 -> new Vec3(-u, y, -z);
            case 3 -> new Vec3(z, y, -u);
            default -> new Vec3(u, y, z);
        };
    }

    private double turnedZ(double x, double z) {
        return switch (turns) {
            case 1 -> -x;
            case 2 -> -z;
            case 3 -> x;
            default -> z;
        };
    }
}
