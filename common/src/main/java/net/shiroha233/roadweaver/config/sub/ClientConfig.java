/* 文件职责：客户端显示配置。 */
package net.shiroha233.roadweaver.config.sub;

import net.shiroha233.roadweaver.config.SubConfig;

/**
 * 客户端显示配置
 */
public final class ClientConfig implements SubConfig {
    private boolean loadingTipsEnabled = true;
    private boolean loadingProgressEnabled = true;

    /**
     * 持久化手绘编辑面板显示状态，重启游戏后恢复用户选择；该客户端配置独立于世界生成指纹。
     */
    private boolean routeEditorHudEnabled = true;

    /**
     * 地图上「连接端点标记」是否显示（★ 2026-09-26 任务 A）。
     *
     * <p>那些 `?` 图标 = 连接端点被当成结构点。手绘路线一条 5 点拆成 4 条连接
     * ⇒ 最多 8 个 `?`，很乱。用户要求「**默认全部隐藏**，玩家开关控制」。</p>
     *
     * <p>注意这与 {@code routeEditorHudEnabled} 不同：那个默认开（新玩家要看提示），
     * 这个**默认关**（默认画面干净）。</p>
     */
    private boolean mapEndpointMarkersEnabled = false;

    @Override
    public void sanitize() {
        // 布尔字段无需校验
    }

    @Override
    public ClientConfig snapshot() {
        ClientConfig copy = new ClientConfig();
        copy.loadingTipsEnabled = this.loadingTipsEnabled;
        copy.loadingProgressEnabled = this.loadingProgressEnabled;
        copy.routeEditorHudEnabled = this.routeEditorHudEnabled;
        copy.mapEndpointMarkersEnabled = this.mapEndpointMarkersEnabled;
        return copy;
    }

    public boolean loadingTipsEnabled() { return loadingTipsEnabled; }
    public void setLoadingTipsEnabled(boolean v) { this.loadingTipsEnabled = v; }
    public boolean loadingProgressEnabled() { return loadingProgressEnabled; }
    public void setLoadingProgressEnabled(boolean v) { this.loadingProgressEnabled = v; }
    public boolean routeEditorHudEnabled() { return routeEditorHudEnabled; }
    public void setRouteEditorHudEnabled(boolean v) { this.routeEditorHudEnabled = v; }
    public boolean mapEndpointMarkersEnabled() { return mapEndpointMarkersEnabled; }
    public void setMapEndpointMarkersEnabled(boolean v) { this.mapEndpointMarkersEnabled = v; }
}
