/* 文件职责：施工前**确认框**（★ UX-7，用户 2026-09-25 要求「弹确认框」）。 */
package net.shiroha233.roadweaver.client.map.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.shiroha233.roadweaver.client.render.RoadWeaverScreen;
import net.shiroha233.roadweaver.client.render.ScreenBackgrounds;

/** 展示路线和区块加载估算，确认后回调施工提交，取消返回原地图。 */
public class RouteBuildConfirmScreen extends RoadWeaverScreen {

    /** 客户端捕获草稿，服务端统计加载状态，再返回原界面展示确认。 */
    public static void request(Minecraft client, Screen parent,
            java.util.function.Supplier<net.shiroha233.roadweaver.route.PlayerRoute> currentRoute,
            Runnable submit) {
        var route = currentRoute.get();
        if (route == null || route.pointCount() < 2) {
            submit.run();
            return;
        }
        var estimate = net.shiroha233.roadweaver.client.map.MapRoutePreloadEstimator.estimate(route.points());
        var clientLevel = client.level;
        var server = client.getSingleplayerServer();
        var counts = server == null ? java.util.concurrent.CompletableFuture.completedFuture(-1)
                : java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    var level = server.overworld();
                    int unloaded = 0;
                    for (long key : estimate.chunkKeys()) {
                        if (level.getChunkSource().getChunkNow(net.minecraft.world.level.ChunkPos.getX(key),
                                net.minecraft.world.level.ChunkPos.getZ(key)) == null) unloaded++;
                    }
                    return unloaded;
                }, server);
        counts.thenAccept(unloaded -> client.execute(() -> {
            if (client.level != clientLevel || client.screen != parent || currentRoute.get() != route) return;
            var lines = describe(estimate.segments(), estimate.roads(), estimate.bridges(), estimate.tunnels(),
                    estimate.lengthBlocks(), estimate.chunkKeys().size(), unloaded);
            client.setScreen(new RouteBuildConfirmScreen(parent, lines, confirmed -> {
                if (confirmed && client.level == clientLevel && currentRoute.get() == route) submit.run();
            }));
        }));
    }

    /** 一行要显示的信息（文字 + 颜色）。 */
    public record Line(String text, int color) {
    }

    /** 确认回调；取消时不调用。 */
    private final Consumer<Boolean> onResult;
    private final Screen parent;
    private final List<Line> lines;

    public RouteBuildConfirmScreen(Screen parent,
                                   List<Line> lines,
                                   Consumer<Boolean> onResult) {
        super(Component.translatable("roadweaver.route.confirm.title"));
        this.parent = parent;
        this.lines = lines == null ? List.of() : lines;
        this.onResult = onResult;
    }

    @Override
    protected void init() {
        int bw = 100;
        int gap = 12;
        int totalW = bw * 2 + gap;
        int x = (this.width - totalW) / 2;
        int y = this.height / 2 + (Math.max(4, lines.size()) * 11) / 2 + 16;

        this.addRenderableWidget(Button.builder(
                        Component.translatable("roadweaver.route.confirm.ok"), b -> finish(true))
                .bounds(x, y, bw, 20).build());
        this.addRenderableWidget(Button.builder(
                        Component.translatable("gui.roadweaver.common.cancel"), b -> finish(false))
                .bounds(x + bw + gap, y, bw, 20).build());
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        ScreenBackgrounds.render(graphics, this.width, this.height);
        super.render(graphics, mouseX, mouseY, partialTick);

        int cx = this.width / 2;
        int top = this.height / 2 - (Math.max(4, lines.size()) * 11) / 2;

        graphics.drawCenteredString(this.font,
                Component.translatable("roadweaver.route.confirm.title"),
                cx, top - 24, 0xFFFFEE88);

        int y = top;
        for (Line line : lines) {
            graphics.drawCenteredString(this.font, Component.literal(line.text()), cx, y, line.color());
            y += 11;
        }
    }

    private void finish(boolean confirmed) {
        // 先切回父界面，再回调 —— 避免回调里再 setScreen 造成闪烁
        Minecraft.getInstance().setScreen(parent);
        if (onResult != null) {
            onResult.accept(confirmed);
        }
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == 257 || keyCode == 335) {     // 回车确认
            finish(true);
            return true;
        }
        if (keyCode == 256) {                        // 取消
            finish(false);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void onClose() {
        finish(false);
    }

    // ─────────────────── 便于组装的工厂方法 ───────────────────

    /**
     * 按路线参数展示工作量，加载状态未知时不显示耗时估算。
     *
     * <p>采样上限：为避免卡界面，只对**控制点**计数区块（不跑完整平滑）；
     * 真正的预加载区块数由 {@code RouteChunkPreloader} 在服务端精算。</p>
     */
    public static List<Line> describe(int points,
                                      int roadSegments,
                                      int bridgeSegments,
                                      int tunnelSegments,
                                      double lengthBlocks,
                                      int approxChunks,
                                      int unloadedChunks) {
        List<Line> out = new ArrayList<>();
        out.add(new Line(txt("points", "控制点") + ": " + points, 0xFFFFFFFF));
        out.add(new Line(txt("length", "路线长度") + ": " + Math.round(lengthBlocks) + " m", 0xFFCCCCCC));
        out.add(new Line(txt("segments", "分段") + ": " + roadSegments
                + "  " + txt("bridge", "桥") + ": " + bridgeSegments
                + "  " + txt("tunnel", "隧道") + ": " + tunnelSegments, 0xFFCCCCCC));
        // ★ UX-1：将加载的区块数（预加载 footprint 的近似）
        out.add(new Line(txt("chunks", "将加载区块") + ": ~" + approxChunks, 0xFF99CCFF));
        // 未加载只反映内存状态，读盘与新生成的耗时可能不同。
        if (unloadedChunks > 0) {
            out.add(new Line("⚠ " + txt("unexplored_warn",
                            "含约 " + unloadedChunks + " 个未加载区块，加载时可能需要生成地形")
                    , 0xFFFFAA33));
        }
        if (unloadedChunks >= 0) out.add(new Line(txt("eta", "预计")
                + ": " + estimate(unloadedChunks, approxChunks), 0xFFBBBBBB));
        return out;
    }

    /** 按未加载区块估算耗时，实际耗时仍取决于磁盘和地形生成。 */
    private static String estimate(int unloaded, int total) {
        long ms = (long) unloaded * 2000L + (long) Math.max(0, total - unloaded) * 20L;
        if (ms < 3000) {
            return txt("eta_fast", "几秒（都是已生成区块）");
        }
        long sec = ms / 1000;
        if (sec < 60) {
            return txt("eta_sec", "约 " + sec + " 秒");
        }
        return txt("eta_min", "约 " + (sec / 60) + " 分 " + (sec % 60) + " 秒");
    }

    private static String txt(String key, String fallback) {
        return net.shiroha233.roadweaver.client.route.editor.RouteText
                .get("roadweaver.route.confirm." + key, fallback);
    }
}
