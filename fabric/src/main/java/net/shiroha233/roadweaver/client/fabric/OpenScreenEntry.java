/* 文件职责：共用配置菜单的子屏幕入口渲染、命中区域与点击跳转。 */
package net.shiroha233.roadweaver.client.fabric;

import me.shedaniel.clothconfig2.api.AbstractConfigListEntry;
import me.shedaniel.math.Rectangle;
import net.minecraft.network.chat.Component;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.screens.Screen;
import java.util.function.Function;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * 通过父屏幕工厂打开配置子页的共用条目。
 */
abstract class OpenScreenEntry extends AbstractConfigListEntry<Void> {
    private Rectangle lastArea;
    private final Function<Screen, Screen> screenFactory;

    protected OpenScreenEntry(String translationKey, Function<Screen, Screen> screenFactory) {
        super(Component.translatable(translationKey), false);
        this.screenFactory = screenFactory;
    }

    @Override
    public Void getValue() {
        return null;
    }

    public void setValue(Void value) {}

    @Override
    public Optional<Void> getDefaultValue() {
        return Optional.empty();
    }

    @Override
    public void render(GuiGraphics g, int index, int y, int x, int entryWidth, int entryHeight,
                       int mouseX, int mouseY, boolean isHovered, float delta) {
        super.render(g, index, y, x, entryWidth, entryHeight, mouseX, mouseY, isHovered, delta);
        this.lastArea = getEntryArea(x, y, entryWidth, entryHeight);

        Font font = Minecraft.getInstance().font;
        Component label = getDisplayedFieldName();
        int color = getPreferredTextColor();
        int textY = y + (entryHeight - font.lineHeight) / 2;
        g.drawString(font, label, x + 4, textY, color, false);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0 && lastArea != null && lastArea.contains(mouseX, mouseY)) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                mc.setScreen(screenFactory.apply(mc.screen));
            }
            return true;
        }
        return false;
    }

    @Override
    public List<? extends GuiEventListener> children() {
        return Collections.emptyList();
    }

    @Override
    public List<? extends NarratableEntry> narratables() {
        return Collections.emptyList();
    }
}
