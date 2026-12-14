/* 文件职责：按菜单分类、可见层级和接线状态构造配置项。 */
package net.shiroha233.roadweaver.config.meta;

import java.util.List;

/** 分组只在注册配置表时使用。每个键仍独立保存类型、默认值和取值范围。 */
record ConfigGroup(ConfigCategory category, ConfigTier tier, ConfigStatus status) {
    ConfigGroup experimental() {
        return new ConfigGroup(category, tier, ConfigStatus.EXPERIMENTAL);
    }

    ConfigKey integer(String key, int value, int min, int max,
                      String nameZh, String nameEn, String tooltip, String unit) {
        return new ConfigKey(key, ConfigType.INT, value, min, max, category, tier, status,
                nameZh, nameEn, tooltip, unit, "");
    }

    ConfigKey decimal(String key, double value, double min, double max,
                      String nameZh, String nameEn, String tooltip, String unit) {
        return new ConfigKey(key, ConfigType.DOUBLE, value, min, max, category, tier, status,
                nameZh, nameEn, tooltip, unit, "");
    }

    ConfigKey bool(String key, boolean value, String nameZh, String nameEn, String tooltip) {
        return new ConfigKey(key, ConfigType.BOOLEAN, value, null, null, category, tier, status,
                nameZh, nameEn, tooltip, "", "");
    }

    ConfigKey list(String key, List<String> value, String nameZh, String nameEn, String tooltip) {
        return new ConfigKey(key, ConfigType.LIST, List.copyOf(value), null, null, category, tier, status,
                nameZh, nameEn, tooltip, "", "");
    }

    ConfigKey string(String key, String value, String nameZh, String nameEn, String tooltip) {
        return new ConfigKey(key, ConfigType.STRING, value, null, null, category, tier, status,
                nameZh, nameEn, tooltip, "", "");
    }

    /** 默认值保存枚举常量名，绑定菜单时再按实际字段类型解析。 */
    ConfigKey enumeration(String key, String value, String nameZh, String nameEn, String tooltip) {
        return new ConfigKey(key, ConfigType.ENUM, value, null, null, category, tier, status,
                nameZh, nameEn, tooltip, "", "");
    }
}
