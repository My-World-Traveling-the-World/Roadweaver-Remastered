/* 文件职责：只在 ModMenu 请求配置时加载适配器，复用创建世界与地图的配置页。 */
package net.shiroha233.roadweaver.client.fabric;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

public final class RoadModMenu implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return ConfigScreenFactoryImpl::createConfigScreen;
    }
}
