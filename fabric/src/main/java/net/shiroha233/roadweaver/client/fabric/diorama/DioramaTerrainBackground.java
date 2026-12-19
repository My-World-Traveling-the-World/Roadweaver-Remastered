/* 文件职责：在道路地图内嵌入 Diorama 原生斜视视口，并复用其地形拾取。 */
package net.shiroha233.roadweaver.client.fabric.diorama;

import dev.diorama.MapSession;
import dev.diorama.Projection;
import dev.diorama.ServerRules;
import dev.diorama.bake.BlockLooks;
import dev.diorama.bake.MapPick;
import dev.diorama.bake.TileKey;
import dev.diorama.bake.TileSpots;
import dev.diorama.render.MapLevel;
import dev.diorama.render.MapViewport;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.client.map.MapProjection;
import net.shiroha233.roadweaver.client.map.MapTerrainBackground;
import net.shiroha233.roadweaver.client.map.MapView;

/** 独占本屏幕的雾纹理，共享 Diorama 管理的地图数据和瓦片缓存。 */
final class DioramaTerrainBackground implements MapTerrainBackground {
    private final DioramaSurfaceDepth depth = new DioramaSurfaceDepth();
    private MapViewport viewport;
    private ClientLevel level;
    private MapLevel map;
    private MapProjection projection;
    private boolean fogOfWar;
    private long epoch;

    @Override
    public void prepare(MapView view, int width, int height) {
        var mc = Minecraft.getInstance();
        var session = MapSession.get();
        MapLevel current = mc.level != null && session != null && ServerRules.minimapAllowed()
                && !ServerRules.mapOff(mc.level.dimension().location().toString()) ? session.map() : null;
        if (current == null || current.roofless()) {
            reset();
            view.configure(MapProjection.TOP_DOWN, MapTerrainBackground.NONE, -64, 320, 0);
            return;
        }
        var next = new MapProjection(Projection.facing().turns, Projection.sin(), Projection.cos());
        if (mc.level != level || current != map || fogOfWar != current.fogOfWar() || !next.equals(projection)) {
            reset();
            level = mc.level;
            map = current;
            projection = next;
            fogOfWar = current.fogOfWar();
            viewport = new MapViewport();
        }
        // 无磁盘概览时，每边最多显示十二块详细瓦片，给视口边缘预取保留缓存余量。
        double minimum = current.hasOverviews() ? (1.0 / 512.0) / mc.getWindow().getGuiScale()
                : Math.max(0.5, Math.max(width, height) / (128.0 * 12));
        view.configure(next, this, current.minY(), current.maxY(), minimum);
    }

    @Override
    public boolean render(GuiGraphics graphics, MapView view, int width, int height) {
        return render(graphics, view, width, height, null);
    }

    @Override
    public boolean render(GuiGraphics graphics, MapView view, int width, int height, Runnable layers) {
        prepare(view, width, height);
        if (map == null || width <= 0 || height <= 0) return false;
        view.limitZoom(width, height);
        viewport.draw(graphics, map, new MapViewport.View(0, 0, width, height,
                view.centerU(), view.centerV(), view.pxPerBlockX(width), TileKey.SURFACE), 0, false, () -> {
                    depth.beginFrame(map);
                    if (layers != null) layers.run();
                });
        return true;
    }

    @Override
    public CompletableFuture<BlockPos> pick(double u, double v) {
        var looks = BlockLooks.get();
        if (map == null || looks == null) return CompletableFuture.completedFuture(null);
        MapLevel expectedMap = map;
        long expectedEpoch = epoch;
        var facing = Projection.facing();
        double row = TileSpots.rowMiddle(v);
        var tile = new TileKey(TileKey.SURFACE, (int) Math.floor(u / Projection.TILE_UNITS),
                (int) Math.floor(row / Projection.TILE_UNITS));
        var pick = new MapPick(map, looks, tile, fogOfWar);
        int result = pick.pick(u, row);
        if (result == MapPick.FOUND) {
            return CompletableFuture.completedFuture(facing.worldPos(new BlockPos((int) Math.floor(u), pick.y, pick.z)));
        }
        if (result == MapPick.NOTHING) return CompletableFuture.completedFuture(null);
        // 只读已有地图瓦片。完成结果统一回到客户端线程，关闭或换世界后旧结果作废。
        return map.savedSpot(TileKey.SURFACE, u, row, looks, false)
                .thenApplyAsync(spot -> expectedEpoch == epoch && map == expectedMap ? spot.pos() : null,
                        Minecraft.getInstance()::execute);
    }

    @Override
    public boolean hasSurfaceDepth() { return map != null; }

    @Override
    public double surfaceDepth(double u, double v) {
        return map == null ? Double.NaN : depth.near(u, v);
    }

    @Override
    public void reset() {
        epoch++;
        depth.reset();
        if (viewport != null) viewport.close();
        viewport = null;
        level = null;
        map = null;
        projection = null;
    }
}
