/* 文件职责：道路设置界面的图集、画框和按钮样式。 */
package net.shiroha233.roadweaver.client.fabric;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

final class RoadConfigStyle {
    static final int GOLD = 0xfff4cf79;
    static final int TEXT = 0xfff3f4ef;
    static final int MUTED = 0xffafc0ca;
    static final int ERROR = 0xffff9186;
    static final int LINE = 0xff384957;
    private static final ResourceLocation BANNER = ResourceLocation.fromNamespaceAndPath(
            "roadweaver", "textures/gui/config_banner.png");
    private static final ResourceLocation ICONS = ResourceLocation.fromNamespaceAndPath(
            "roadweaver", "textures/gui/config_icons.png");

    private RoadConfigStyle() {}

    static Component tr(String name, Object... args) {
        return Component.translatable("config.roadweaver.menu." + name, args);
    }

    static String fit(Font font, String text, int width) {
        return font.width(text) <= width ? text : font.plainSubstrByWidth(text, Math.max(0, width - font.width("…"))) + "…";
    }

    static void icon(GuiGraphics g, int index, int x, int y, int size, int color) {
        RenderSystem.enableBlend();
        g.setColor((color >> 16 & 255) / 255f, (color >> 8 & 255) / 255f, (color & 255) / 255f, 1);
        g.blit(ICONS, x, y, size, size, index % 16 * 20f, index / 16 * 20f, 20, 20, 320, 40);
        g.setColor(1, 1, 1, 1);
        RenderSystem.disableBlend();
    }

    static void banner(GuiGraphics g, Font font, int x, int y, int w, int h, Component title) {
        int scaled = Math.max(h, w * 104 / 560);
        int imageWidth = Math.max(w, h * 560 / 104);
        g.enableScissor(x, y, x + w, y + h);
        g.blit(BANNER, x + w - imageWidth, y + (h - scaled) / 2, imageWidth, scaled,
                0, 0, 560, 104, 560, 104);
        int fade = w * 2 / 3;
        for (int i = 0; i < fade; i++) {
            int opacity = 224 - 224 * i / fade;
            g.fill(x + i, y, x + i + 1, y + h, opacity << 24 | 0x0b151c);
        }
        icon(g, 31, x + 10, y + h / 2 - 10, 20, GOLD);
        g.pose().pushPose();
        g.pose().translate(x + 36, y + h / 2f - 12, 0);
        g.pose().scale(1.45f, 1.45f, 1);
        g.drawString(font, title, 0, 0, GOLD);
        g.pose().popPose();
        g.drawString(font, "ROADWEAVER REMASTERED", x + 36, y + h / 2 + 4, TEXT);
        g.disableScissor();
        g.fill(x, y + h - 1, x + w, y + h, GOLD);
    }

    enum Kind { NORMAL, NAV, SELECTED, SAVE, RESET, SWITCH }

    static final class Control extends Button {
        private final Kind kind;
        private final int sprite;
        private final String count;
        private boolean checked;

        Control(int x, int y, int w, int h, Component label, Kind kind, int sprite, String count, OnPress press) {
            super(x, y, w, h, label, press, DEFAULT_NARRATION);
            this.kind = kind;
            this.sprite = sprite;
            this.count = count;
        }

        void checked(boolean value) {
            checked = value;
            setMessage(Component.translatable(value ? "options.on" : "options.off"));
        }

        @Override
        public void renderWidget(GuiGraphics g, int mx, int my, float partialTick) {
            Font font = Minecraft.getInstance().font;
            boolean hover = active && isHoveredOrFocused();
            int x = getX(), y = getY(), center = y + height / 2;
            int text = !active ? 0xff80909b : hover ? GOLD : TEXT;
            if (kind == Kind.RESET) {
                if (hover) g.fill(x, y, x + width, y + height, 0xff394855);
                icon(g, 18, x + (width - 10) / 2, center - 5, 10, active ? GOLD : MUTED);
                return;
            }
            if (kind == Kind.SWITCH) {
                int end = x + width;
                int track = checked ? 0xffa47b32 : 0xff40515e;
                g.fill(end - 24, center - 6, end, center + 6, track);
                if (hover) g.renderOutline(end - 25, center - 7, 26, 14, GOLD);
                int left = end - (checked ? 10 : 22);
                g.fill(left, center - 4, left + 8, center + 4, checked ? GOLD : TEXT);
                g.drawString(font, getMessage(), end - 29 - font.width(getMessage()), center - 4, checked ? GOLD : MUTED, false);
                return;
            }
            if (kind == Kind.NAV || kind == Kind.SELECTED) {
                boolean chosen = kind == Kind.SELECTED;
                if (chosen || hover) g.fill(x, y, x + width, y + height, chosen ? 0xff493b21 : 0xff293743);
                if (chosen) g.fill(x, y, x + 2, y + height, GOLD);
                int color = chosen ? GOLD : text;
                icon(g, sprite, x + 6, center - 5, 10, color);
                g.drawString(font, fit(font, getMessage().getString(), width - 26 - font.width(count)),
                        x + 20, center - 4, color, false);
                g.drawString(font, count, x + width - 5 - font.width(count), center - 4, chosen ? GOLD : MUTED, false);
                return;
            }
            boolean primary = kind == Kind.SAVE && active;
            int bg = primary ? (hover ? 0xffffdf97 : GOLD) : (hover ? 0xff344755 : 0xff24323f);
            g.fill(x, y, x + width, y + height, bg);
            g.renderOutline(x, y, width, height, hover ? TEXT : primary ? 0xffbe9449 : LINE);
            int color = primary ? 0xff33240e : text;
            int pad = sprite < 0 ? 0 : 13;
            String label = fit(font, getMessage().getString(), width - 6 - pad);
            int left = x + (width - font.width(label) - pad) / 2;
            if (sprite >= 0) icon(g, sprite, left, center - 5, 10, color);
            g.drawString(font, label, left + pad, center - 4, color, false);
        }
    }
}
