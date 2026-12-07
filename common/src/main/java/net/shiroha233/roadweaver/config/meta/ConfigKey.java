/* 文件职责：单个配置项的元数据记录 —— UI、校验与文档的唯一真相。 */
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

    /** 布尔开关。 */
    public static ConfigKey bool(String jsonKey, boolean def,
                                 ConfigCategory cat, ConfigTier tier, ConfigStatus status,
                                 String nameZh, String nameEn, String tooltipZh, String noteZh) {
        return new ConfigKey(jsonKey, ConfigType.BOOLEAN, def, null, null,
                cat, tier, status, nameZh, nameEn, tooltipZh, "", noteZh);
    }

    /** 整数。 */
    public static ConfigKey integer(String jsonKey, int def, int min, int max,
                                    ConfigCategory cat, ConfigTier tier, ConfigStatus status,
                                    String nameZh, String nameEn, String tooltipZh,
                                    String unit, String noteZh) {
        return new ConfigKey(jsonKey, ConfigType.INT, def, min, max,
                cat, tier, status, nameZh, nameEn, tooltipZh, unit, noteZh);
    }

    /** 浮点。 */
    public static ConfigKey decimal(String jsonKey, double def, double min, double max,
                                    ConfigCategory cat, ConfigTier tier, ConfigStatus status,
                                    String nameZh, String nameEn, String tooltipZh,
                                    String unit, String noteZh) {
        return new ConfigKey(jsonKey, ConfigType.DOUBLE, def, min, max,
                cat, tier, status, nameZh, nameEn, tooltipZh, unit, noteZh);
    }

    /** 字符串列表。默认值直接存 List，便于与配置类字段做元素级比较。 */
    public static ConfigKey list(String jsonKey, java.util.List<String> def,
                                 ConfigCategory cat, ConfigTier tier, ConfigStatus status,
                                 String nameZh, String nameEn, String tooltipZh, String noteZh) {
        return new ConfigKey(jsonKey, ConfigType.LIST, java.util.List.copyOf(def), null, null,
                cat, tier, status, nameZh, nameEn, tooltipZh, "", noteZh);
    }

    /** 字符串。 */
    public static ConfigKey string(String jsonKey, String def,
                                   ConfigCategory cat, ConfigTier tier, ConfigStatus status,
                                   String nameZh, String nameEn, String tooltipZh, String noteZh) {
        return new ConfigKey(jsonKey, ConfigType.STRING, def, null, null,
                cat, tier, status, nameZh, nameEn, tooltipZh, "", noteZh);
    }

    /** 枚举。 */
    public static ConfigKey enumeration(String jsonKey, String def,
                                        ConfigCategory cat, ConfigTier tier, ConfigStatus status,
                                        String nameZh, String nameEn, String tooltipZh, String noteZh) {
        return new ConfigKey(jsonKey, ConfigType.ENUM, def, null, null,
                cat, tier, status, nameZh, nameEn, tooltipZh, "", noteZh);
    }

    /** 是否默认折叠（专家 / 已废弃档）。 */
    public boolean collapsedByDefault() {
        return tier == ConfigTier.EXPERT || tier == ConfigTier.DEPRECATED;
    }

    /** 是否应在 UI 上灰显。 */
    public boolean readOnlyInUi() {
        return status == ConfigStatus.DEPRECATED;
    }
}
