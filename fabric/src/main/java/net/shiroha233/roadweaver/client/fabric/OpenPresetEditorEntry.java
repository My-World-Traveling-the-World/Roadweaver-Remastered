/* 文件职责：在配置菜单中提供材料预设编辑入口。 */
package net.shiroha233.roadweaver.client.fabric;

import net.shiroha233.roadweaver.client.config.MaterialPresetEditorScreen;

/** 材料预设编辑页的现有菜单入口。 */
public class OpenPresetEditorEntry extends OpenScreenEntry {
    public OpenPresetEditorEntry() {
        super("config.roadweaver.open_preset_editor", MaterialPresetEditorScreen::new);
    }
}
