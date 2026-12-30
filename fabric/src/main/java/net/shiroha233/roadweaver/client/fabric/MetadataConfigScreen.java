/* 文件职责：道路的常用设置和完整配置共用限定键、范围、读写绑定和草稿。 */
package net.shiroha233.roadweaver.client.fabric;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.shiroha233.roadweaver.client.config.MaterialPresetEditorScreen;
import net.shiroha233.roadweaver.client.config.StructureSelectionScreen;
import net.shiroha233.roadweaver.client.render.RoadWeaverScreen;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.meta.ConfigCategory;
import net.shiroha233.roadweaver.config.meta.ConfigEdits;
import net.shiroha233.roadweaver.config.meta.ConfigOption;
import net.shiroha233.roadweaver.config.meta.ConfigTier;
import net.shiroha233.roadweaver.config.meta.ConfigType;
import org.lwjgl.glfw.GLFW;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static net.shiroha233.roadweaver.client.fabric.RoadConfigStyle.*;

final class MetadataConfigScreen extends RoadWeaverScreen {
    private static final int[] ICON = {27, 5, 8, 1, 7, 4, 6, 10, 12};
    private static final List<String> TIERS = List.of("all", "BASIC", "ADVANCED", "EXPERT");
    private static final int HEADER = 28;
    private final Screen parent;
    private final ConfigEdits edits = new ConfigEdits();
    private final List<Page> pages = new ArrayList<>();
    private List<ConfigOption> options;
    private List<ConfigOption> visible;
    private int page, tier, offset, slots, rowHeight;
    private int x, y, w, h, hero, rail, mainX, mainW, listTop, listBottom, controlsX;
    private String query = "";
    private EditBox search;
    private Control save;
    private boolean refresh, failed, draggingBar;
    private int grabY;

    private record Page(Component title, ConfigCategory category, List<ConfigOption> rows) {}

    MetadataConfigScreen(Screen parent) {
        super(tr("title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        // 从另行保存的材料/结构编辑页返回时刷新基准值；本页的编辑保存在 edits。
        var draft = ConfigService.get().snapshot();
        var options = ConfigOption.bind(draft);
        this.options = options;
        pages.clear();
        List<ConfigOption> quick = ConfigEdits.QUICK.stream().map(id -> options.stream()
                .filter(o -> o.id().equals(id)).findFirst().orElseThrow()).toList();
        pages.add(new Page(tr("quick"), null, quick));
        for (var category : ConfigCategory.values()) {
            var rows = options.stream().filter(o -> o.key().category() == category).toList();
            pages.add(new Page(Component.translatable("config.roadweaver.page." + category.name()), category, rows));
        }
        w = Math.min(820, width - 12);
        h = Math.min(500, height - 12);
        x = (width - w) / 2;
        y = (height - h) / 2;
        hero = Math.clamp(h * 18 / 100, 36, 90);
        rail = width <= 400 ? 0 : Math.clamp(w / 5, 104, 155);
        mainX = x + rail;
        mainW = w - rail;
        controlsX = x + w - Math.clamp(mainW * 34 / 100, 116, 151);
        listBottom = y + h - 31;
        build(false);
    }

    private void build(boolean focusSearch) {
        refresh = false;
        clearWidgets();
        setFocused(null);
        if (rail > 0) {
            int step = Math.min(29, (listBottom - y - hero - 6) / pages.size());
            for (int i = 0; i < pages.size(); i++) {
                int index = i;
                Page group = pages.get(i);
                var tab = new Control(x + 3, y + hero + 3 + i * step, rail - 6, step - 1,
                        group.title, !searching() && i == page ? Kind.SELECTED : Kind.NAV,
                        ICON[i], Integer.toString(group.rows.size()), b -> choose(index));
                tab.setTooltip(Tooltip.create(group.title));
                addRenderableWidget(tab);
            }
        }
        boolean levels = page != 0 || searching();
        int barY = y + hero + 5;
        int searchWidth = Math.min(mainW / 3, 152);
        int searchLeft = x + w - searchWidth - 7;
        if (rail == 0) {
            int tabWidth = searchLeft - mainX - 12 - (levels ? 61 : 0);
            var tab = control(mainX + 5, barY, tabWidth, pages.get(page).title, b -> openCategories());
            tab.setTooltip(Tooltip.create(tr("categories")));
        }
        if (levels) {
            control(searchLeft - 61, barY, 57, tr(TIERS.get(tier)), b -> {
                tier = (tier + 1) % TIERS.size();
                offset = 0;
                refresh = true;
            });
        }
        int cursor = search == null ? query.length() : search.getCursorPosition();
        search = new EditBox(font, searchLeft + 13, barY, searchWidth - 26, 18, tr("search"));
        search.setBordered(false);
        search.setY(barY + 5);
        search.setHeight(11);
        search.setMaxLength(120);
        search.setHint(tr("search"));
        search.setValue(query);
        if (focusSearch) search.moveCursorTo(Math.min(cursor, query.length()), false);
        search.setResponder(value -> {
            query = value;
            if (!searching() && page == 0) tier = 0;
            offset = 0;
            refresh = true;
        });
        addRenderableWidget(search);
        if (focusSearch) setFocused(search);
        if (!query.isEmpty()) control(x + w - 20, barY, 14, Component.literal("×"), b -> search.setValue(""));

        String needle = query.strip().toLowerCase(Locale.ROOT);
        visible = (searching() ? options : pages.get(page).rows).stream()
                .filter(o -> tier == 0 || o.key().tier().name().equals(TIERS.get(tier)))
                .filter(o -> needle.isEmpty() || matches(o, needle)).toList();
        listTop = y + hero + HEADER;
        if (!searching()) addPageAction(pages.get(page).category);
        int available = listBottom - listTop;
        slots = Math.max(1, available / (h < 285 ? 30 : 36));
        rowHeight = Math.min(45, available / slots);
        offset = Math.clamp(offset, 0, maxOffset());
        for (int i = 0; i < slots && i + offset < visible.size(); i++) {
            addRow(visible.get(i + offset), listTop + i * rowHeight);
        }
        int bottom = listBottom + 6;
        var reset = new Control(x + 7, bottom, w < 370 ? 84 : 109, 19,
                tr(searching() || tier != 0 ? "filtered_reset" : "reset"), Kind.NORMAL, 18, "", b -> resetPage());
        reset.active = !visible.isEmpty();
        addRenderableWidget(reset);
        control(x + w - 120, bottom, 49, Component.translatable("gui.roadweaver.common.cancel"), b -> onClose());
        save = addRenderableWidget(new Control(x + w - 67, bottom, 60, 19,
                Component.translatable("gui.roadweaver.common.save"), Kind.SAVE, 19, "", b -> save()));
        save.active = edits.valid();
        save.setTooltip(Tooltip.create(Component.translatable("config.roadweaver.apply_scope")));
    }

    private void addPageAction(ConfigCategory category) {
        if (category == ConfigCategory.PERFORMANCE) {
            listTop += 16;
        } else if (category == ConfigCategory.STRUCTURE || category == ConfigCategory.BUILD) {
            boolean structure = category == ConfigCategory.STRUCTURE;
            var action = control(mainX + 7, listTop + 2, mainW - 14, Component.translatable(structure
                    ? "config.roadweaver.open_structure_selection" : "config.roadweaver.open_preset_editor"),
                    b -> minecraft.setScreen(structure ? new StructureSelectionScreen(this) : new MaterialPresetEditorScreen(this)));
            action.setTooltip(Tooltip.create(tr("independent")));
            listTop += 22;
        }
    }

    private boolean matches(ConfigOption option, String needle) {
        String label = option.id() + " " + Component.translatable(option.labelKey()).getString()
                + " " + Component.translatable(option.labelKey() + ".tooltip").getString();
        return label.toLowerCase(Locale.ROOT).contains(needle);
    }

    private Control control(int left, int top, int width, Component label, Button.OnPress action) {
        return addRenderableWidget(new Control(left, top, width, 18, label, Kind.NORMAL, -1, "", action));
    }

    private void addRow(ConfigOption option, int top) {
        int left = controlsX;
        int right = x + w - 29;
        int y = top + (rowHeight - 18) / 2;
        Component title = Component.translatable(option.labelKey());
        switch (option.key().type()) {
            case BOOLEAN -> {
                var toggle = new Control(right - 52, y, 52, 18, title, Kind.SWITCH, -1, "", btn -> {
                    boolean next = !(Boolean) edits.value(option);
                    edits.set(option, next);
                    ((Control) btn).checked(next);
                });
                toggle.checked((Boolean) edits.value(option));
                toggle.setTooltip(Tooltip.create(title));
                addRenderableWidget(toggle);
            }
            case INT, DOUBLE -> {
                EditBox input = new EditBox(font, left + 17, y, right - left - 34, 18, title);
                input.setMaxLength(32);
                input.setValue(edits.input(option));
                input.setTextColor(edits.invalid(option) ? ERROR : TEXT);
                input.setResponder(text -> {
                    edits.number(option, text);
                    input.setTextColor(edits.invalid(option) ? ERROR : TEXT);
                    save.active = edits.valid();
                });
                input.setTooltip(Tooltip.create(description(option)));
                addRenderableWidget(input);
                control(left, y, 15, Component.literal("-"), b -> step(option, -1));
                control(right - 15, y, 15, Component.literal("+"), b -> step(option, 1));
            }
            case ENUM, STRING, LIST -> {
                var label = display(option, edits.value(option));
                var chooser = control(left, y, right - left, label, b -> chooseValue(option));
                chooser.setTooltip(Tooltip.create(title.copy().append("\n").append(label)));
            }
        }
        var reset = new Control(right + 2, y, 17, 18, tr("reset_one"), Kind.RESET, 18, "", b -> {
            edits.set(option, option.defaultValue());
            refresh = true;
        });
        reset.setTooltip(Tooltip.create(tr("default", display(option, option.defaultValue()))));
        addRenderableWidget(reset);
    }

    private void step(ConfigOption option, int direction) {
        edits.step(option, direction);
        refresh = true;
    }

    private static Component display(ConfigOption option, Object value) {
        if (value instanceof Enum<?> e) {
            return Component.translatable(option.labelKey() + ".value." + e.name().toLowerCase(Locale.ROOT));
        }
        if (value instanceof List<?> list) return tr("entries", list.size());
        if (option.id().equals("performance.playerRoutePriorityExemptPauseReasons")) {
            return tr("entries", RoadConfigChoices.split(value.toString()).size());
        }
        if (value instanceof Boolean on) return Component.translatable(on ? "options.on" : "options.off");
        return Component.literal(value.toString());
    }

    private void chooseValue(ConfigOption option) {
        if (option.key().type() == ConfigType.LIST || option.id().equals("performance.playerRoutePriorityExemptPauseReasons")) {
            minecraft.setScreen(new RoadConfigChoices(this, option, edits));
            return;
        }
        List<?> choices = option.valueType().isEnum()
                ? Arrays.asList(option.valueType().getEnumConstants()) : List.of("AUTO", "GPU", "CPU");
        int index = choices.indexOf(edits.value(option));
        edits.set(option, choices.get((index + 1) % choices.size()));
        refresh = true;
    }

    private static Component description(ConfigOption option) {
        var text = Component.translatable(option.labelKey() + ".tooltip");
        var key = option.key();
        if (key.min() != null) {
            text.append("\n").append(Component.translatable("config.roadweaver.value_range",
                    key.min(), key.max(), Component.translatable("config.roadweaver.unit." + key.unit())));
        }
        return text.append("\n").append(option.id());
    }

    private boolean searching() { return !query.isBlank(); }

    private void choose(int index) {
        page = index;
        query = "";
        tier = 0;
        offset = 0;
        refresh = true;
    }

    private void openCategories() {
        minecraft.setScreen(new RoadConfigChoices.Categories(this, pages.stream().map(Page::title).toList(), this::choose));
    }

    private void resetPage() {
        var targets = visible;
        minecraft.setScreen(new ConfirmScreen(accept -> {
            if (accept) for (var option : targets) edits.set(option, option.defaultValue());
            minecraft.setScreen(this);
        }, tr("reset_one"), tr("reset_confirm", targets.size())));
    }

    private void save() {
        if (!edits.valid()) return;
        if (edits.size() > 0) {
            try {
                var latest = ConfigService.get().snapshot();
                edits.apply(ConfigOption.bind(latest));
                ConfigService.applyAndSave(latest);
            } catch (RuntimeException failure) {
                LoggerFactory.getLogger("RoadWeaver").warn("道路设置未能保存", failure);
                failed = true;
                return;
            }
        }
        minecraft.setScreen(parent);
    }

    @Override
    public void onClose() {
        if (edits.size() == 0) minecraft.setScreen(parent);
        else minecraft.setScreen(new ConfirmScreen(accept -> minecraft.setScreen(accept ? parent : this),
                tr("discard"), tr("discard_confirm", edits.size())));
    }

    private int maxOffset() { return Math.max(0, visible.size() - slots); }
    private int thumbHeight() { return Math.max(10, (listBottom - listTop) * slots / visible.size()); }
    private int travel() { return listBottom - listTop - thumbHeight(); }
    private int thumbY() { return listTop + travel() * offset / maxOffset(); }

    private void scroll(int row) {
        int target = Math.clamp(row, 0, maxOffset());
        if (target != offset) {
            offset = target;
            refresh = true;
        }
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double dx, double dy) {
        if (my < listTop || my >= listBottom || mx < mainX || mx >= x + w || dy == 0) return false;
        scroll(offset - (int) Math.copySign(Math.max(1, Math.abs(dy)), dy));
        return true;
    }

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        if (button == 0 && maxOffset() > 0 && mx >= x + w - 9 && mx < x + w && my >= listTop && my < listBottom) {
            draggingBar = true;
            grabY = my >= thumbY() && my < thumbY() + thumbHeight() ? (int) my - thumbY() : thumbHeight() / 2;
            return mouseDragged(mx, my, button, 0, 0);
        }
        return super.mouseClicked(mx, my, button);
    }

    @Override
    public boolean mouseDragged(double mx, double my, int button, double dx, double dy) {
        if (!draggingBar || maxOffset() == 0) return super.mouseDragged(mx, my, button, dx, dy);
        scroll((int) Math.round((my - listTop - grabY) * maxOffset() / travel()));
        return true;
    }

    @Override
    public boolean mouseReleased(double mx, double my, int button) {
        draggingBar = false;
        return super.mouseReleased(mx, my, button);
    }

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (key == GLFW.GLFW_KEY_F && hasControlDown()) {
            setFocused(search);
            search.setHighlightPos(0);
            return true;
        }
        if (key == GLFW.GLFW_KEY_ESCAPE && !query.isEmpty()) {
            search.setValue("");
            return true;
        }
        if (key == GLFW.GLFW_KEY_PAGE_UP || key == GLFW.GLFW_KEY_PAGE_DOWN) {
            scroll(offset + (key == GLFW.GLFW_KEY_PAGE_DOWN ? slots : -slots));
            return true;
        }
        return super.keyPressed(key, scanCode, modifiers);
    }

    @Override
    public void render(GuiGraphics g, int mx, int my, float partialTick) {
        if (refresh) build(search.isFocused());
        g.fill(0, 0, width, height, 0xa5091019);
        g.fill(x - 2, y - 2, x + w + 2, y + h + 3, 0xff080f16);
        g.fill(x, y, x + w, y + h, 0xff17212a);
        banner(g, font, x, y, w, hero, title);
        g.fill(x, y + hero, mainX, listBottom, 0xff111c25);
        g.fill(mainX, y + hero, mainX + 1, listBottom, LINE);
        if (rail > 0) {
            String group = (searching() ? tr("results") : pages.get(page).title).getString();
            int end = search.getX() - 39 - (page != 0 || searching() ? 61 : 0);
            g.drawString(font, fit(font, group + "  " + visible.size(), end - mainX), mainX + 8, y + hero + 10, GOLD, false);
        }
        g.fill(search.getX() - 14, y + hero + 5, x + w - 6, y + hero + 23, 0xff101922);
        g.renderOutline(search.getX() - 14, y + hero + 5, search.getWidth() + 28, 18, search.isFocused() ? GOLD : LINE);
        icon(g, 20, search.getX() - 12, y + hero + 9, 10, MUTED);
        if (!searching() && pages.get(page).category == ConfigCategory.PERFORMANCE) {
            var notice = Component.translatable("config.roadweaver.accurate_cpu_fixed");
            g.drawString(font, fit(font, notice.getString(), mainW - 16), mainX + 8, listTop - 13, GOLD, false);
            if (my >= listTop - 16 && my < listTop && mx > mainX) setTooltipForNextRenderPass(notice);
        }
        for (int i = 0; i < slots && i + offset < visible.size(); i++) {
            drawRow(g, visible.get(offset + i), listTop + i * rowHeight, mx, my);
        }
        if (visible.isEmpty()) g.drawCenteredString(font, tr("empty"), mainX + mainW / 2, listTop + 14, MUTED);
        if (maxOffset() > 0) {
            g.fill(x + w - 6, listTop, x + w - 3, listBottom, 0xff0f1922);
            g.fill(x + w - 6, thumbY(), x + w - 3, thumbY() + thumbHeight(), GOLD);
        }
        g.fill(x, listBottom, x + w, y + h, 0xff111b24);
        g.fill(x, listBottom, x + w, listBottom + 1, LINE);
        Component status = failed ? tr("failed") : !edits.valid() ? tr("invalid")
                : edits.size() > 0 ? tr("changed", edits.size()) : tr("clean");
        int left = x + (w < 370 ? 96 : 123);
        g.drawString(font, fit(font, status.getString(), x + w - 126 - left), left, listBottom + 11,
                failed || !edits.valid() ? ERROR : edits.size() > 0 ? GOLD : MUTED, false);
        super.render(g, mx, my, partialTick);
    }

    private void drawRow(GuiGraphics g, ConfigOption option, int top, int mx, int my) {
        boolean hovered = mx >= mainX && mx < x + w && my >= top && my < top + rowHeight;
        if (hovered) g.fill(mainX + 1, top, x + w - 7, top + rowHeight, 0xff233440);
        g.fill(mainX + 7, top, x + w - 10, top + 1, LINE);
        if (edits.changed(option)) g.fill(mainX + 2, top + 4, mainX + 4, top + rowHeight - 3, edits.invalid(option) ? ERROR : GOLD);
        int left = mainX + 8;
        int allowed = controlsX - left - 6;
        int center = top + rowHeight / 2;
        Component label = Component.translatable(option.labelKey());
        String tip = !searching() && page == 0 ? tr("quick." + option.id()).getString()
                : Component.translatable(option.labelKey() + ".tooltip").getString();
        if (edits.invalid(option)) tip = Component.translatable("config.roadweaver.invalid_value").getString();
        g.drawString(font, fit(font, label.getString(), allowed), left, center - 10, TEXT, false);
        g.drawString(font, fit(font, tip, allowed), left, center + 2, edits.invalid(option) ? ERROR : MUTED, false);
        if (hovered && mx < controlsX) {
            setTooltipForNextRenderPass(label.copy().append("\n").append(description(option)));
        }
    }
}
