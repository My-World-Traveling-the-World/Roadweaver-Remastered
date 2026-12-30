/* 文件职责：配置菜单的Fabric入口；持久配置只在确认保存后整份发布。 */
package net.shiroha233.roadweaver.client.fabric;

import net.minecraft.client.gui.screens.Screen;
import net.shiroha233.roadweaver.config.PresetService;

public final class ConfigScreenFactoryImpl {
    private ConfigScreenFactoryImpl() {}

    public static Screen createConfigScreen(Screen parent) {
        PresetService.reload();
        return new MetadataConfigScreen(parent);
    }
}
