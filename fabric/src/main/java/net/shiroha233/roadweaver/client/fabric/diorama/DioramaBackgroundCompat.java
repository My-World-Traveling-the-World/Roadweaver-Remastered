/* 文件职责：按已安装版本选择可选的 Diorama 底图实现。 */
package net.shiroha233.roadweaver.client.fabric.diorama;

import net.fabricmc.loader.api.FabricLoader;
import net.shiroha233.roadweaver.client.map.MapTerrainBackground;

/** 对接 Diorama 0.11 系列的 Minecraft 1.21/1.21.1 底图接口。 */
public final class DioramaBackgroundCompat {
    private DioramaBackgroundCompat() {}

    public static MapTerrainBackground create() {
        var version = FabricLoader.getInstance().getModContainer("diorama")
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse(null);
        return supports(version) ? new DioramaTerrainBackground() : MapTerrainBackground.NONE;
    }

    static boolean supports(String version) {
        return version != null && version.matches("0\\.11\\.\\d+\\+1\\.21(?:\\.1|-1\\.21\\.1)?");
    }
}
