/* 文件职责：保存单项配置的字段约束、菜单位置与说明。 */
package net.shiroha233.roadweaver.config.meta;

/**
 * 集中描述配置键的类型、默认值、范围、分级、接线状态及界面文案。配置表与声明字段通过一致性测试双向核对，存档键沿用字段名。
 * @param jsonKey       JSON 键 = Java 字段名（GSON 默认命名）
 * @param type          取值类型
 * @param defaultValue  出厂默认值（必须与配置类字段初值相等）
 * @param min           数值下限（非数值型为 null）
 * @param max           数值上限（非数值型为 null）
 * @param category      功能分类（UI 分组）
 * @param tier          可见层级
 * @param status        接线状态
 * @param nameZh        中文名
 * @param nameEn        英文名
 * @param tooltipZh     中文说明（写清「改了会发生什么」）
 * @param unit          单位
 * @param noteZh        备注：废弃原因 / 未接线说明 / 调参建议（可为空串）
 */
public record ConfigKey(
        String jsonKey,
        ConfigType type,
        Object defaultValue,
        Number min,
        Number max,
        ConfigCategory category,
        ConfigTier tier,
        ConfigStatus status,
        String nameZh,
        String nameEn,
        String tooltipZh,
        String unit,
        String noteZh) {

    /** 仅有补充说明的选项需要填写备注，普通配置项沿用空串。 */
    ConfigKey withNote(String note) {
        return new ConfigKey(jsonKey, type, defaultValue, min, max, category, tier, status,
                nameZh, nameEn, tooltipZh, unit, note);
    }

    /** 旧版折叠提示。当前菜单按分组的可见层级控制展开状态。 */
    public boolean collapsedByDefault() {
        return tier == ConfigTier.EXPERT || tier == ConfigTier.DEPRECATED;
    }

    /** 是否应在 UI 上灰显。 */
    public boolean readOnlyInUi() {
        return status == ConfigStatus.DEPRECATED;
    }
}
