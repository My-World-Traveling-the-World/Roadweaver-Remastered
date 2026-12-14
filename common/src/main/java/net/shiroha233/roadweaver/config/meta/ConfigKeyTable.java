/* 文件职责：全仓配置元数据的总注册表 —— UI 与校验的唯一入口。 */
package net.shiroha233.roadweaver.config.meta;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/** 按 ModConfig 子对象登记持久化键。字段名只在所属对象内唯一，菜单分类独立于存档层级。 */
public final class ConfigKeyTable {

    private ConfigKeyTable() {}

    /** 已接入元数据的配置类 → 它对应的键集合。保留对象限定名，展示分类不改变JSON对象形状。 */
    private static final Map<String, List<ConfigKey>> BY_CONFIG = new LinkedHashMap<>();

    static {
        BY_CONFIG.put("structurePrediction", StructurePredictionKeys.ALL);
        BY_CONFIG.put("planning", PlanningKeys.ALL);
        BY_CONFIG.put("terrainProfile", TerrainProfileKeys.ALL);
        BY_CONFIG.put("pathfindingCost", PathfindingCostKeys.ALL);
        BY_CONFIG.put("roadAppearance", RoadAppearanceKeys.ALL);
        BY_CONFIG.put("bridge", BridgeKeys.ALL);
        BY_CONFIG.put("performance", PerformanceKeys.ALL);
        BY_CONFIG.put("roadsideStructure", RoadsideStructureKeys.ALL);
        BY_CONFIG.put("roadsideVillage", RoadsideVillageKeys.ALL);
        BY_CONFIG.put("client", ClientKeys.ALL);
    }

    /** 全部已接入的键（不可变）。 */
    public static List<ConfigKey> all() {
        return BY_CONFIG.values().stream()
                .flatMap(List::stream)
                .toList();
    }

    /** 某个配置类的键（类名用 ModConfig 里的字段名，如 {@code bridge}）。 */
    public static List<ConfigKey> forConfig(String configField) {
        return BY_CONFIG.getOrDefault(configField, List.of());
    }

    /** 按注册顺序返回首个同名字段。区分同名开关时应先用 forConfig 限定子对象。 */
    public static Optional<ConfigKey> byJsonKey(String jsonKey) {
        for (List<ConfigKey> keys : BY_CONFIG.values()) {
            for (ConfigKey key : keys) {
                if (key.jsonKey().equals(jsonKey)) return Optional.of(key);
            }
        }
        return Optional.empty();
    }

    /** 已接入的配置类字段名集合（测试用）。 */
    public static List<String> registeredConfigs() {
        return List.copyOf(BY_CONFIG.keySet());
    }

    /** 按分类分组（UI 用）。 */
    public static Map<ConfigCategory, List<ConfigKey>> byCategory() {
        Map<ConfigCategory, List<ConfigKey>> grouped = new LinkedHashMap<>();
        for (ConfigCategory cat : ConfigCategory.values()) {
            List<ConfigKey> keys = all().stream()
                    .filter(k -> k.category() == cat)
                    .collect(Collectors.toCollection(ArrayList::new));
            if (!keys.isEmpty()) {
                grouped.put(cat, Collections.unmodifiableList(keys));
            }
        }
        return grouped;
    }

    /** 统计：某接线状态的键有多少个（供台账与 UI 顶部提示用）。 */
    public static long countByStatus(ConfigStatus status) {
        return all().stream().filter(k -> k.status() == status).count();
    }
}
