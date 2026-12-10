/* 文件职责：**地图端点标记开关**。 */
package net.shiroha233.roadweaver.client.map.data;

import net.shiroha233.roadweaver.config.ConfigService;

/**
 * 从客户端配置读取、切换并持久化地图连接端点标记的显示状态。
 * 默认隐藏端点图标，连接线与实际结构仍由各自渲染入口控制。
 */
public final class MapMarkersVisible {

    private MapMarkersVisible() {
    }

    /** 端点图标是否显示，默认关闭。 */
    public static boolean enabled() {
        var cfg = ConfigService.get();
        if (cfg == null) {
            return false;   // 配置不可用时按默认（隐藏）
        }
        try {
            return cfg.client().mapEndpointMarkersEnabled();
        } catch (RuntimeException | LinkageError e) {
            return false;
        }
    }

    public static void set(boolean value) {
        var cfg = ConfigService.get();
        if (cfg == null) {
            return;
        }
        try {
            cfg.client().setMapEndpointMarkersEnabled(value);
            ConfigService.save();
        } catch (RuntimeException | LinkageError e) {
            // 保存失败不影响本次会话
        }
    }

    /** 切换，返回切换后的状态。 */
    public static boolean toggle() {
        boolean next = !enabled();
        set(next);
        return next;
    }
}
