/* 文件职责：定义地图底部 Dock 的固定主操作。 */
package net.shiroha233.roadweaver.client.map.render;

public enum MapDockAction {
    SEARCH("gui.roadweaver.map.dock.search"),
    FILTER("gui.roadweaver.map.dock.filter"),
    REFRESH("gui.roadweaver.map.dock.refresh"),
    MANUAL_CONNECT("gui.roadweaver.map.dock.manual_connect"),
    DELETE_CONNECTION("gui.roadweaver.map.dock.delete_connection"),
    /**
     * 玩家手绘路线编辑模式。
     *
     * <p>与 {@link #MANUAL_CONNECT} 是两回事：那个是「点两个结构、连一条路」，
     * 这个是「点任意多个点、画一条可自由编辑的折线」，见
     * {@code net.shiroha233.roadweaver.client.route.editor} 包。</p>
     */
    ROUTE_EDIT("gui.roadweaver.map.dock.route_edit"),
    /** 在地图操作栏切换端点标记显示。 */
    TOGGLE_MARKERS("gui.roadweaver.map.dock.toggle_markers"),
    CONFIG("gui.roadweaver.map.dock.config"),
    CLOSE("gui.roadweaver.map.dock.close");

    private final String tooltipKey;

    MapDockAction(String tooltipKey) {
        this.tooltipKey = tooltipKey;
    }

    public String tooltipKey() {
        return tooltipKey;
    }
}
