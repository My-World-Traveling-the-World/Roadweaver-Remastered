/* 文件职责：维护地图世界范围，换算方块坐标与屏幕像素。 */
package net.shiroha233.roadweaver.client.map;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import java.util.concurrent.CompletableFuture;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;

/** 以地图平面范围管理相机，世界投影、屏幕绘制和鼠标反投影共用同一状态。 */
public final class MapView {
    /** 斜视时依次表示 U、V 范围，世界请求边界由反投影另外计算。 */
    private double minX, maxX, minZ, maxZ;
    private boolean initialized;
    private MapProjection projection = MapProjection.TOP_DOWN;
    private double referenceY = 64;
    private int minY = -64, maxY = 320;
    private double minimumScale;
    private MapTerrainBackground terrain = MapTerrainBackground.NONE;
    private double[] worldBounds;

    public MapProjection projection() { return projection; }
    public boolean hasSurfaceDepth() { return terrain.hasSurfaceDepth(); }

    /** 半格铺面略抬深度偏置，避免底图像素边缘把同一铺面自遮挡。 */
    public boolean terrainOccludes(double x, double y, double z) {
        double near = terrain.surfaceDepth(projection.u(x, z), projection.v(x, y, z));
        return Double.isFinite(near) && projection.depth(x, y, z) > near + 0.5;
    }

    public double referenceY() { return referenceY; }
    public double centerU() { return (minX + maxX) * 0.5; }
    public double centerV() { return (minZ + maxZ) * 0.5; }
    public double mapU(double x, int width) { return minX + x / Math.max(1, width) * (maxX - minX); }
    public double mapV(double y, int height) { return minZ + y / Math.max(1, height) * (maxZ - minZ); }

    /** 朝向或样式变化时保留视口中心所指的世界位置。 */
    public void configure(MapProjection next, MapTerrainBackground terrain, int minY, int maxY, double minimumScale) {
        if (!projection.equals(next) || this.minY != minY || this.maxY != maxY) worldBounds = null;
        if (!projection.equals(next)) {
            Vec3 center = projection.atHeight(centerU(), centerV(), referenceY);
            projection = next;
            centerOn(center.x, center.y, center.z, 0, 0);
        }
        this.terrain = terrain;
        this.minY = minY;
        this.maxY = maxY;
        this.minimumScale = minimumScale;
    }

    public int screenX(double x, double z, int origin, int pad, int width) {
        return origin + pad + (int) Math.round((projection.u(x, z) - minX) * pxPerBlockX(width));
    }

    public int screenY(double x, double y, double z, int origin, int pad, int height) {
        return origin + pad + (int) Math.round((projection.v(x, y, z) - minZ) * pxPerBlockZ(height));
    }

    public Vec3 worldAt(double sx, double sy, double y, int x, int z, int pad, int width, int height) {
        double u = mapU(sx - x - pad, width);
        double v = mapV(sy - z - pad, height);
        return projection.atHeight(u, v, y);
    }

    public CompletableFuture<BlockPos> pick(double sx, double sy, int x, int z, int pad, int width, int height) {
        return terrain.pick(mapU(sx - x - pad, width), mapV(sy - z - pad, height));
    }

    public void zoomAtScreen(double sx, double sy, double factor, int width, int height, int grid) {
        applyZoomAround(mapU(sx, width), mapV(sy, height), factor, width, height, grid);
    }

    public void centerOn(double x, double y, double z, int width, int height) {
        referenceY = y;
        centerOnMap(projection.u(x, z), projection.v(x, y, z), width, height);
    }


    boolean isInitialized() { return initialized; }

    void resetFromSnapshot(MapSnapshot snapshot) {
        this.minX = snapshot.minX();
        this.maxX = snapshot.maxX();
        this.minZ = snapshot.minZ();
        this.maxZ = snapshot.maxZ();
        if (maxX - minX < 1) maxX = minX + 1;
        if (maxZ - minZ < 1) maxZ = minZ + 1;
        initialized = false;
    }

    void calibrateInitialToPlayer(Minecraft mc, int contentW, int contentH, int gridTargetPx) {
        if (mc == null || mc.player == null) return;
        referenceY = mc.player.getY();
        double px = projection.u(mc.player.getX(), mc.player.getZ());
        double pz = projection.v(mc.player.getX(), referenceY, mc.player.getZ());
        double desiredBlocksPerCell = 64.0;
        double desiredPxPerBlock = gridTargetPx / desiredBlocksPerCell;
        if (desiredPxPerBlock <= 0) return;
        double rangeX = contentW / desiredPxPerBlock;
        double rangeZ = contentH / desiredPxPerBlock;
        this.minX = px - rangeX * 0.5;
        this.maxX = px + rangeX * 0.5;
        this.minZ = pz - rangeZ * 0.5;
        this.maxZ = pz + rangeZ * 0.5;
        lockAspect(contentW, contentH);
        clampZoom(contentW, contentH, gridTargetPx);
        initialized = true;
    }

    public int toScreenX(BlockPos point, int origin, int pad, int width) {
        double offset = projection.oblique() ? 0.5 : 0;
        return screenX(point.getX() + offset, point.getZ() + offset, origin, pad, width);
    }

    public int toScreenY(BlockPos point, int origin, int pad, int height) {
        double offset = projection.oblique() ? 0.5 : 0;
        return screenY(point.getX() + offset, point.getY(), point.getZ() + offset, origin, pad, height);
    }

    public int toScreenX(int blockX, int mapX, int innerPad, int contentW) {
        double rangeX = Math.max(1.0, maxX - minX);
        double nx = (blockX - minX) / rangeX;
        return mapX + innerPad + (int) Math.round(nx * contentW);
    }

    public int toScreenY(int blockZ, int mapY, int innerPad, int contentH) {
        double rangeZ = Math.max(1.0, maxZ - minZ);
        double nz = (blockZ - minZ) / rangeZ;
        return mapY + innerPad + (int) Math.round(nz * contentH);
    }

    public double screenToWorldX(double sx, int mapX, int innerPad, int contentW) {
        double nx = (sx - (mapX + innerPad)) / Math.max(1.0, contentW);
        return minX + nx * Math.max(1.0, maxX - minX);
    }

    public double screenToWorldZ(double sy, int mapY, int innerPad, int contentH) {
        double ny = (sy - (mapY + innerPad)) / Math.max(1.0, contentH);
        return minZ + ny * Math.max(1.0, maxZ - minZ);
    }

    public boolean isInViewWorld(int x, int z) {
        return segmentInViewWorld(x, z, x, z);
    }

    public boolean segmentInViewWorld(int x1, int z1, int x2, int z2) {
        return segmentInViewWorld((double) x1, z1, x2, z2);
    }

    /** 与绘制共用方块中心偏移，粗筛时保留桥隧交界的半格端点和跨屏线。 */
    public boolean segmentInViewWorld(double x1, double z1, double x2, double z2) {
        double offset = projection.oblique() ? 0.5 : 0;
        return Math.max(x1, x2) + offset >= getMinX() && Math.min(x1, x2) + offset <= getMaxX()
                && Math.max(z1, z2) + offset >= getMinZ() && Math.min(z1, z2) + offset <= getMaxZ();
    }

    public double pxPerBlockX(int contentW) {
        return contentW / Math.max(1.0, (maxX - minX));
    }

    public double pxPerBlockZ(int contentH) {
        return contentH / Math.max(1.0, (maxZ - minZ));
    }

    void lockAspect(int contentW, int contentH) {
        if (contentW <= 0 || contentH <= 0) return;
        double aspect = contentW / (double) contentH;
        double rx = Math.max(1.0, maxX - minX);
        double rz = Math.max(1.0, maxZ - minZ);
        double r = rx / rz;
        if (Math.abs(r - aspect) < 1e-6) return;
        double cx = (minX + maxX) * 0.5;
        double cz = (minZ + maxZ) * 0.5;
        if (r > aspect) {
            double nrz = rx / aspect;
            minZ = cz - nrz * 0.5;
            maxZ = cz + nrz * 0.5;
        } else {
            double nrx = rz * aspect;
            minX = cx - nrx * 0.5;
            maxX = cx + nrx * 0.5;
        }
    }

    public void limitZoom(int width, int height) {
        clampZoom(width, height, MapTheme.GRID_TARGET_PX);
    }

    void clampZoom(int contentW, int contentH, int gridTargetPx) {
        if (contentW <= 0 || contentH <= 0) return;
        double minPpb = Math.max(minimumScale, gridTargetPx / (512.0 * 16.0));
        double maxPpb = gridTargetPx / 2.0;
        double rx = Math.max(1.0, maxX - minX);
        double rz = Math.max(1.0, maxZ - minZ);
        double ppbX = contentW / rx;
        double ppbZ = contentH / rz;
        double cx = (minX + maxX) * 0.5;
        double cz = (minZ + maxZ) * 0.5;
        boolean changed = false;
        if (ppbX > maxPpb) { rx = contentW / maxPpb; changed = true; }
        else if (ppbX < minPpb) { rx = contentW / minPpb; changed = true; }
        if (ppbZ > maxPpb) { rz = contentH / maxPpb; changed = true; }
        else if (ppbZ < minPpb) { rz = contentH / minPpb; changed = true; }
        if (changed) {
            minX = cx - rx * 0.5; maxX = cx + rx * 0.5;
            minZ = cz - rz * 0.5; maxZ = cz + rz * 0.5;
            lockAspect(contentW, contentH);
        }
    }

    void applyZoomAround(double cx, double cz, double factor, int contentW, int contentH, int gridTargetPx) {
        double rx = maxX - minX;
        double rz = maxZ - minZ;
        double nrx = Math.max(1.0, rx * factor);
        double nrz = Math.max(1.0, rz * factor);
        double ax = (cx - minX) / rx;
        double az = (cz - minZ) / rz;
        minX = cx - ax * nrx;
        maxX = minX + nrx;
        minZ = cz - az * nrz;
        maxZ = minZ + nrz;
        lockAspect(contentW, contentH);
        clampZoom(contentW, contentH, gridTargetPx);
    }

    void panByScreenDelta(double dx, double dy, int contentW, int contentH) {
        double rx = maxX - minX;
        double rz = maxZ - minZ;
        double wx = -dx / Math.max(1.0, contentW) * rx;
        double wz = -dy / Math.max(1.0, contentH) * rz;
        minX += wx; maxX += wx;
        minZ += wz; maxZ += wz;
    }

    void centerOn(double worldX, double worldZ, int contentW, int contentH) {
        centerOn(worldX, referenceY, worldZ, contentW, contentH);
    }

    private void centerOnMap(double worldX, double worldZ, int contentW, int contentH) {
        double rx = maxX - minX;
        double rz = maxZ - minZ;
        minX = worldX - rx * 0.5;
        maxX = worldX + rx * 0.5;
        minZ = worldZ - rz * 0.5;
        maxZ = worldZ + rz * 0.5;
        lockAspect(contentW, contentH);
    }

    /** 请求范围涵盖可见视锥在整个世界高度内的投影，山顶和洞内线路不会被误裁掉。 */
    private double worldBound(boolean xAxis, boolean minimum) {
        if (!projection.oblique()) return xAxis ? (minimum ? minX : maxX) : (minimum ? minZ : maxZ);
        if (worldBounds == null || worldBounds[0] != minX || worldBounds[1] != maxX
                || worldBounds[2] != minZ || worldBounds[3] != maxZ) {
            double lowX = Double.POSITIVE_INFINITY, highX = Double.NEGATIVE_INFINITY;
            double lowZ = Double.POSITIVE_INFINITY, highZ = Double.NEGATIVE_INFINITY;
            for (double u : new double[]{minX, maxX}) {
                for (double v : new double[]{minZ, maxZ}) {
                    for (int y : new int[]{minY, maxY}) {
                        Vec3 point = projection.atHeight(u, v, y);
                        lowX = Math.min(lowX, point.x);
                        highX = Math.max(highX, point.x);
                        lowZ = Math.min(lowZ, point.z);
                        highZ = Math.max(highZ, point.z);
                    }
                }
            }
            worldBounds = new double[]{minX, maxX, minZ, maxZ, lowX, highX, lowZ, highZ};
        }
        return worldBounds[(xAxis ? 4 : 6) + (minimum ? 0 : 1)];
    }

    public double getMinX() { return worldBound(true, true); }
    public double getMaxX() { return worldBound(true, false); }
    public double getMinZ() { return worldBound(false, true); }
    public double getMaxZ() { return worldBound(false, false); }
}
