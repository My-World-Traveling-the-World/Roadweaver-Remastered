/* 文件职责：在配置菜单中提供结构选择入口。 */
package net.shiroha233.roadweaver.client.fabric;

import net.shiroha233.roadweaver.client.config.StructureSelectionScreen;

/** 结构选择页的现有菜单入口。 */
public class OpenStructureSelectionEntry extends OpenScreenEntry {
    public OpenStructureSelectionEntry() {
        super("config.roadweaver.open_structure_selection", StructureSelectionScreen::new);
    }
}
