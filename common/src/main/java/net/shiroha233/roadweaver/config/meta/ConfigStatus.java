/* 文件职责：配置项的接线状态 —— 标注「这个键到底有没有生效」。 */
package net.shiroha233.roadweaver.config.meta;

/** 菜单绑定接受已接线和实验性配置。废弃或未接线的条目会触发绑定错误。 */
public enum ConfigStatus {
    /** 已接线，改了有效。 */
    ACTIVE("已接线"),
    /** 已废弃：代码里不再读取，改了无效。 */
    DEPRECATED("已废弃"),
    /** 有字段但<b>尚未接线</b>（改了暂时无效，属已知待办）。 */
    UNWIRED("未接线"),
    /** 实验性：接线了但效果未真机验证。 */
    EXPERIMENTAL("实验性");

    private final String label;
    ConfigStatus(String label) { this.label = label; }

    /** 中文显示名。 */
    public String label() { return this.label; }
}
