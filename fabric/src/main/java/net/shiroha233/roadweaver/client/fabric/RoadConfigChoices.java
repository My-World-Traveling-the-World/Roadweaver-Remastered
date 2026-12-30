/* 文件职责：窄屏分类导航、结构 ID 列表和暂停原因复选。 */
package net.shiroha233.roadweaver.client.fabric;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.shiroha233.roadweaver.client.render.RoadWeaverScreen;
import net.shiroha233.roadweaver.config.meta.ConfigEdits;
import net.shiroha233.roadweaver.config.meta.ConfigOption;
import net.shiroha233.roadweaver.config.meta.ConfigType;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.IntConsumer;

import static net.shiroha233.roadweaver.client.fabric.RoadConfigStyle.*;

final class RoadConfigChoices extends RoadWeaverScreen {
    private static final List<String> REASONS = List.of("PLAYER_INTERACTION", "RECOVERY", "PLAYER_TRAVEL", "CHUNKY", "SYSTEM_PRESSURE");
    private final Screen parent;
    private final ConfigOption option;
    private final ConfigEdits edits;
    private final LinkedHashSet<String> reasons = new LinkedHashSet<>();
    private String entries;
    private int left, top, size;

    RoadConfigChoices(Screen parent, ConfigOption option, ConfigEdits edits) {
        super(Component.translatable(option.labelKey()));
        this.parent = parent;
        this.option = option;
        this.edits = edits;
        if (option.key().type() == ConfigType.LIST) {
            List<?> list = (List<?>) edits.value(option);
            entries = String.join(", ", list.stream().map(Object::toString).toList());
        } else {
            reasons.addAll(split(edits.value(option).toString()));
        }
    }

    static List<String> split(String text) {
        return Arrays.stream(text.split("[,，\\n]")).map(String::trim).filter(v -> !v.isBlank()).toList();
    }

    @Override
    protected void init() {
        size = Math.min(width - 24, 390);
        left = (width - size) / 2;
        top = height / 2 - 88;
        if (entries != null) {
            var input = new EditBox(font, left + 8, top + 76, size - 16, 20, title);
            input.setMaxLength(Math.max(32767, entries.length()));
            input.setValue(entries);
            input.setResponder(value -> entries = value);
            addRenderableWidget(input);
            setInitialFocus(input);
        } else {
            int y = top + 28;
            for (var reason : REASONS) {
                var label = Component.translatable(option.labelKey() + ".reason." + reason);
                var control = new Control(left + size - 61, y, 52, 18, label, Kind.SWITCH, -1, "", button -> {
                    if (!reasons.remove(reason)) reasons.add(reason);
                    ((Control) button).checked(reasons.contains(reason));
                });
                control.checked(reasons.contains(reason));
                addRenderableWidget(control);
                y += 22;
            }
        }
        addRenderableWidget(new Control(width / 2 - 92, top + 147, 89, 20,
                Component.translatable("gui.cancel"), Kind.NORMAL, -1, "", b -> onClose()));
        addRenderableWidget(new Control(width / 2 + 3, top + 147, 89, 20,
                Component.translatable("gui.done"), Kind.SAVE, 19, "", b -> {
            edits.set(option, entries != null ? split(entries) : String.join(",", reasons));
            onClose();
        }));
    }

    @Override public void onClose() { minecraft.setScreen(parent); }

    @Override
    public void render(GuiGraphics g, int mx, int my, float delta) {
        g.fill(0, 0, width, height, 0xb5080e16);
        g.fill(left, top, left + size, top + 176, 0xff17212a);
        g.renderOutline(left, top, size, 176, LINE);
        g.drawCenteredString(font, title, width / 2, top + 9, GOLD);
        if (entries != null) {
            g.drawWordWrap(font, tr("list_help"), left + 9, top + 39, size - 18, MUTED);
            g.drawString(font, tr("entries", split(entries).size()), left + 9, top + 107, TEXT);
        } else {
            int y = top + 33;
            for (var reason : REASONS) {
                String label = Component.translatable(option.labelKey() + ".reason." + reason).getString();
                g.drawString(font, fit(font, label, size - 76), left + 9, y, TEXT);
                y += 22;
            }
        }
        super.render(g, mx, my, delta);
    }

    /** 竖向像素不足时也让所有九个分类可直接访问。 */
    static final class Categories extends RoadWeaverScreen {
        private final Screen parent;
        private final List<Component> pages;
        private final IntConsumer select;

        Categories(Screen parent, List<Component> pages, IntConsumer select) {
            super(tr("categories"));
            this.parent = parent;
            this.pages = pages;
            this.select = select;
        }

        @Override
        protected void init() {
            int w = Math.min(148, (width - 26) / 2);
            for (int index = 0; index < pages.size(); index++) {
                int i = index;
                addRenderableWidget(new Control(width / 2 - w - 2 + (i % 2) * (w + 4), height / 2 - 58 + i / 2 * 23,
                        w, 20, pages.get(i), Kind.NORMAL, -1, "", b -> {
                    select.accept(i);
                    onClose();
                }));
            }
            addRenderableWidget(new Control(width / 2 - 43, height / 2 + 64, 86, 20,
                    Component.translatable("gui.back"), Kind.SAVE, -1, "", b -> onClose()));
        }

        @Override public void onClose() { minecraft.setScreen(parent); }

        @Override
        public void render(GuiGraphics g, int mx, int my, float delta) {
            g.fill(0, 0, width, height, 0xee111c25);
            g.drawCenteredString(font, title, width / 2, height / 2 - 80, GOLD);
            super.render(g, mx, my, delta);
        }
    }
}
