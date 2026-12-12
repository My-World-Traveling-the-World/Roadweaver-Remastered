/* 文件职责：组装地图结构菜单，打开别名和笔记编辑器。 */
package net.shiroha233.roadweaver.client.map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import net.shiroha233.roadweaver.client.map.data.ClientMapNotes;
import net.shiroha233.roadweaver.client.map.ui.ContextMenu;
import net.shiroha233.roadweaver.client.map.ui.NoteEditScreen;
import net.shiroha233.roadweaver.client.map.ui.SimpleTextInputScreen;

/** 显式传入地图作为父界面，编辑结束后回到原地图。 */
public final class MapScreenDialogs {
    private static final Component MENU_TELEPORT = Component.translatable("gui.roadweaver.map.menu.teleport");
    private static final Component MENU_SET_ALIAS = Component.translatable("gui.roadweaver.map.menu.set_alias");
    private static final Component MENU_EDIT_NOTE = Component.translatable("gui.roadweaver.map.menu.edit_note");

    private MapScreenDialogs() {}

    /** 每次打开都重新绑定目标结构，避免沿用上次右键选中的坐标。 */
    public static void openContextMenu(ContextMenu menu, int x, int y,
                                       Runnable onTeleport, Runnable onAlias, Runnable onNote) {
        menu.clearItems();
        menu.addItem(MENU_TELEPORT, onTeleport);
        menu.addSeparator();
        menu.addItem(MENU_SET_ALIAS, onAlias);
        menu.addItem(MENU_EDIT_NOTE, onNote);
        menu.open(x, y);
    }

    private static boolean notesAvailable(Minecraft mc) {
        if (mc == null || mc.player == null) return false;
        if (ClientMapNotes.available()) return true;
        mc.player.displayClientMessage(Component.translatable("gui.roadweaver.map.note.no_world"), true);
        return false;
    }

    /** 打开别名设置对话框（预填当前别名）。 */
    public static void openAliasEditor(Minecraft mc, Screen parent, BlockPos target, Component title) {
        if (!notesAvailable(mc)) return;
        String currentAlias = ClientMapNotes.getAlias(target);
        mc.setScreen(new SimpleTextInputScreen(
                title,
                currentAlias != null ? currentAlias : "",
                alias -> ClientMapNotes.setAlias(target, alias),
                parent));
    }

    /** 打开笔记编辑器（书与笔风格）。 */
    public static void openNoteEditor(Minecraft mc, Screen parent, BlockPos target) {
        if (!notesAvailable(mc)) return;
        mc.setScreen(new NoteEditScreen(target, parent));
    }
}
