/* 文件职责：用两张世界生成高度图（地表 / 海底）判定地表水列。 */
package net.shiroha233.roadweaver.pathfinding.terrain;

/** 由世界生成高度图判别表面水列，避免以群系名称代替实际水深。 */
public final class SurfaceWaterClassifier {
    private SurfaceWaterClassifier() {}

    public static boolean isWaterColumn(int worldSurfaceY,
                                        int oceanFloorY,
                                        boolean waterBiome,
                                        int seaLevel) {
        return worldSurfaceY > oceanFloorY || (waterBiome && oceanFloorY < seaLevel);
    }

    public static int waterSurfaceY(int worldSurfaceY,
                                    int oceanFloorY,
                                    boolean waterBiome,
                                    int seaLevel,
                                    boolean waterColumn) {
        if (!waterColumn) return Integer.MIN_VALUE;
        if (waterBiome && oceanFloorY < seaLevel) {
            // 海洋桥沿用既定海平面坐标，避免WORLD_SURFACE_WG高出一格将桥整体抬高；高山湖使用自身采样水面。

            return seaLevel;
        }
        return worldSurfaceY;
    }

    public static int waterDepth(int worldSurfaceY,
                                 int oceanFloorY,
                                 boolean waterBiome,
                                 int seaLevel,
                                 boolean waterColumn) {
        int surfaceY = waterSurfaceY(worldSurfaceY, oceanFloorY, waterBiome, seaLevel, waterColumn);
        return surfaceY == Integer.MIN_VALUE ? 0 : Math.max(0, surfaceY - oceanFloorY);
    }
}
