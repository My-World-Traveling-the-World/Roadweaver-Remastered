/* 文件职责：定义道路地图读取外部底图的绘制边界。 */
package net.shiroha233.roadweaver.client.map;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import java.util.concurrent.CompletableFuture;

/** 可选底图提供相机参数与地形拾取，道路地图负责路线和编辑状态。 */
public interface MapTerrainBackground {
    MapTerrainBackground NONE = (graphics, view, width, height) -> false;

    /** 能绘制有效底图才返回 true，让未安装或未探索时的现有底图仍可用。 */
    boolean render(GuiGraphics graphics, MapView view, int width, int height);

    /** 原生视口可将道路层安排在迷雾下，其他底图沿用画完底图再画道路的顺序。 */
    default boolean render(GuiGraphics graphics, MapView view, int width, int height, Runnable layers) {
        if (!render(graphics, view, width, height)) return false;
        layers.run();
        return true;
    }

    /** 在初次定位、发出快照请求前同步相机状态。 */
    default void prepare(MapView view, int width, int height) {}

    /** 返回已探索地形上的落脚点，未知区域返回空值，不触发服务端生成。 */
    default CompletableFuture<BlockPos> pick(double u, double v) {
        return CompletableFuture.completedFuture(null);
    }

    /** 俯视底图没有深度时，整条线直接绘制，不逐像素尝试遮挡。 */
    default boolean hasSurfaceDepth() { return false; }

    /** 已缓存表面的相机深度，未知返回 NaN；调用不得同步加载世界。 */
    default double surfaceDepth(double u, double v) { return Double.NaN; }

    default void reset() {}
}
