/* 文件职责：强制配置元数据表与配置类字段双向一致，防止两边漂移。 */
package net.shiroha233.roadweaver.config.meta;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import net.shiroha233.roadweaver.config.ModConfig;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 从根配置发现所有分组，按组核对键名，避免同名字段掩盖漏配。 */
class ConfigKeyTableConsistencyTest {
    private static final List<Field> SECTIONS = instanceFields(ModConfig.class);

    @Test
    void 表与根配置的分组必须一致() {
        var sections = SECTIONS.stream().map(Field::getName).collect(Collectors.toSet());
        assertEquals(sections, Set.copyOf(ConfigKeyTable.registeredConfigs()));
    }

    @Test
    void 每个分组的键名必须与配置字段一致() {
        for (var section : SECTIONS) {
            var fields = instanceFields(section.getType()).stream().map(Field::getName).collect(Collectors.toSet());
            var keys = ConfigKeyTable.forConfig(section.getName()).stream()
                    .map(ConfigKey::jsonKey).collect(Collectors.toSet());
            assertEquals(fields, keys, section.getName());
        }
    }

    @Test
    void 类型与默认值必须逐项相等() throws Exception {
        List<String> problems = new ArrayList<>();
        for (var section : SECTIONS) {
            var keys = ConfigKeyTable.forConfig(section.getName());
            Class<?> cls = section.getType();
            Object sample = cls.getDeclaredConstructor().newInstance();
            for (ConfigKey key : keys) {
                Field f = cls.getDeclaredField(key.jsonKey());
                f.setAccessible(true);
                Object actual = f.get(sample);

                ConfigType expectedType = typeOf(f.getType());
                if (expectedType != key.type()) {
                    problems.add(key.jsonKey() + "：表声明 " + key.type()
                            + "，字段实际是 " + f.getType().getSimpleName());
                    continue;
                }
                if (!valuesEqual(actual, key.defaultValue())) {
                    problems.add(key.jsonKey() + "：表默认值 " + key.defaultValue()
                            + "，字段实际 " + actual);
                }
                if (key.min() != null && key.max() != null
                        && key.min().doubleValue() > key.max().doubleValue()) {
                    problems.add(key.jsonKey() + "：min(" + key.min() + ") > max(" + key.max() + ")");
                }
            }
        }
        assertTrue(problems.isEmpty(),
                "元数据与配置类的类型/默认值不一致：\n  " + String.join("\n  ", problems));
    }

    @Test
    void 同一配置类内键名不得重复() {
        // 不同分组可以各自定义 enabled 等同名字段。
        List<String> dup = new ArrayList<>();
        for (String config : ConfigKeyTable.registeredConfigs()) {
            Set<String> seen = new HashSet<>();
            for (ConfigKey key : ConfigKeyTable.forConfig(config)) {
                if (!seen.add(key.jsonKey())) dup.add(config + "." + key.jsonKey());
            }
        }
        assertTrue(dup.isEmpty(), "同一配置类里键名重复: " + String.join(", ", dup));
    }

    @Test
    void 已废弃的键必须写明原因() {
        List<String> problems = new ArrayList<>();
        for (ConfigKey key : ConfigKeyTable.all()) {
            if (key.status() == ConfigStatus.DEPRECATED && key.noteZh().isBlank()) {
                problems.add(key.jsonKey() + "：标了 DEPRECATED 但没写废弃原因");
            }
            if (key.status() == ConfigStatus.UNWIRED && key.noteZh().isBlank()) {
                problems.add(key.jsonKey() + "：标了 UNWIRED 但没写待办说明");
            }
        }
        assertTrue(problems.isEmpty(),
                "废弃 / 未接线的键必须对玩家解释原因（否则等于骗人）：\n  "
                        + String.join("\n  ", problems));
    }

    @Test
    void 每个键都必须有中文名与中文说明() {
        List<String> problems = new ArrayList<>();
        for (ConfigKey key : ConfigKeyTable.all()) {
            if (key.nameZh().isBlank()) problems.add(key.jsonKey() + "：缺中文名");
            if (key.tooltipZh().isBlank()) problems.add(key.jsonKey() + "：缺中文说明");
            if (key.nameEn().isBlank()) problems.add(key.jsonKey() + "：缺英文名");
        }
        assertTrue(problems.isEmpty(),
                "本仓要求完整中文注释，配置项也不例外：\n  "
                        + String.join("\n  ", problems));
    }

    // ── 工具 ──────────────────────────────────────────────────────

    private static List<Field> instanceFields(Class<?> cls) {
        List<Field> out = new ArrayList<>();
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            if (Modifier.isTransient(f.getModifiers())) continue;
            if (f.isSynthetic()) continue;
            out.add(f);
        }
        return out;
    }

    private static ConfigType typeOf(Class<?> t) {
        if (t == boolean.class || t == Boolean.class) return ConfigType.BOOLEAN;
        if (t == int.class || t == Integer.class || t == long.class || t == Long.class) {
            return ConfigType.INT;
        }
        if (t == double.class || t == Double.class || t == float.class || t == Float.class) {
            return ConfigType.DOUBLE;
        }
        if (t == String.class) return ConfigType.STRING;
        if (t.isEnum()) return ConfigType.ENUM;
        if (List.class.isAssignableFrom(t)) return ConfigType.LIST;
        return ConfigType.STRING;
    }

    private static boolean valuesEqual(Object actual, Object expected) {
        if (actual == null || expected == null) return actual == expected;
        if (actual instanceof Number a && expected instanceof Number b) {
            return a.doubleValue() == b.doubleValue();
        }
        // 枚举：配置类里是枚举常量，元数据表里存的是名字字符串。
        // 这与实际落盘口径一致 —— GSON 序列化枚举写的就是 name()。
        if (actual instanceof Enum<?> constant) {
            return constant.name().equals(String.valueOf(expected));
        }
        return actual.equals(expected);
    }
}
