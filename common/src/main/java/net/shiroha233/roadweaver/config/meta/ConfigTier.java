/* 文件职责：配置项的可见层级 —— 决定默认展开还是折叠。 */
package net.shiroha233.roadweaver.config.meta;

/** 菜单按可见层级组织同一分类的配置项，基础项直接显示，进阶与专家项各自分组。 */
public enum ConfigTier {
    /** 基础：默认展示。 */
    BASIC("基础"),
    /** 进阶：分类折叠展示。 */
    ADVANCED("进阶"),
    /** 专家：默认折叠，靠搜索找。 */
    EXPERT("专家"),
    /** 已废弃的历史层级，不能绑定到当前菜单。 */
    DEPRECATED("已废弃");

    private final String label;
    ConfigTier(String label) { this.label = label; }

    /** 中文显示名。 */
    public String label() { return this.label; }
}
