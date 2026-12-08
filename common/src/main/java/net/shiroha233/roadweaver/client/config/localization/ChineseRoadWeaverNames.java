/* 文件职责：将结构、标签及模组标识转换为中文显示名称。 */
package net.shiroha233.roadweaver.client.config.localization;

import java.util.Locale;
import java.util.StringJoiner;
import net.shiroha233.roadweaver.config.structure.StructureEntry;
import net.shiroha233.roadweaver.config.structure.StructureTagEntry;

/** 资源名称优先，未登记名称继续按既有短语、单词及特殊结构规则转换。 */
public final class ChineseRoadWeaverNames {
    private static final ChineseNameDictionary DICTIONARY = ChineseNameDictionary.load();

    private ChineseRoadWeaverNames() {}

    /** 标签显示本地化只在客户端执行，配置数据保留原始名称。 */
    public static String tagDisplayName(StructureTagEntry tag) {
        if (tag == null) return "";
        return tagName(tag.tagId() == null ? "" : tag.tagId().toString(), tag.displayName());
    }

    public static String modName(String namespace, String fallback) {
        return DICTIONARY.mods().getOrDefault(normalize(namespace), fallback);
    }

    public static String structureName(StructureEntry entry, String fallback) {
        return entry != null && entry.id() != null
                ? structureIdName(entry.id().toString(), fallback) : keep(fallback);
    }

    public static String structureIdName(String id, String fallback) {
        String normalized = normalize(id);
        String translated = DICTIONARY.resourceStructures().get(normalized);
        if (translated != null) return translated;
        translated = DICTIONARY.exactStructures().get(normalized);
        if (translated != null) return translated;
        String path = path(id);
        String special = localizeSpecialStructure(namespace(id), path);
        return keep(special.isBlank() ? localizePath(path, fallback) : special, fallback);
    }

    /** 树形目录叶节点优先使用精确词典，其余翻译调用方提供的末段名称。 */
    public static String leafName(StructureEntry entry, String fallback) {
        if (entry != null && entry.id() != null) {
            String exact = DICTIONARY.exactStructures().get(normalize(entry.id().toString()));
            if (exact != null) return exact;
        }
        return keep(localizeSegment(fallback), fallback);
    }

    public static String pathNodeName(String namespace, String pathNode) {
        return keep(localizeSegment(pathNode), pathNode);
    }

    public static String tagName(String id, String fallback) {
        String translated = DICTIONARY.tags().get(normalize(id));
        if (translated != null) return translated.startsWith("#") ? translated : "#" + translated;
        String plainFallback = stripHash(fallback);
        return "#" + keep(localizePath(path(id), plainFallback), plainFallback);
    }

    private static String localizeSpecialStructure(String namespace, String path) {
        String phrase = DICTIONARY.phrases().get(path);
        if (phrase != null) return phrase;
        if ("ctov".equals(namespace)) {
            String[] parts = path.split("/");
            if (parts.length == 2 && sizeSuffix(parts[0]) != null && parts[1].startsWith("village_")) {
                return localizeSegment(parts[1]) + "（" + sizeSuffix(parts[0]) + "）";
            }
        }
        if ("towns_and_towers".equals(namespace) && path.startsWith("exclusives/")) {
            String translated = localizeVillageOrOutpost(path.substring("exclusives/".length()));
            return translated.isBlank() ? "" : translated + "（专属）";
        }
        String settlement = localizeVillageOrOutpost(path);
        if (!settlement.isBlank()) return settlement;
        if (path.startsWith("mimic_")) return "仿原版" + localizeSegment(path.substring("mimic_".length()));
        if (path.startsWith("supply_cache/")) {
            String variant = path.substring("supply_cache/".length());
            return ("dark".equals(variant) ? "黑森林" : localizeSegment(variant)) + "补给贮藏点";
        }
        if (path.startsWith("watchtower/")) return localizeSegment(path.substring("watchtower/".length())) + "瞭望塔";
        if (path.startsWith("underwater/")) return localizeSegment(path.substring("underwater/".length()));
        if (path.startsWith("underground/")) return "地下" + localizeSegment(path.substring("underground/".length()));
        return "";
    }

    private static String localizeVillageOrOutpost(String path) {
        if (path.startsWith("pillager_outpost_"))
            return localizeSegment(path.substring("pillager_outpost_".length())) + "掠夺者前哨站";
        if (path.startsWith("village_")) {
            String variant = path.substring("village_".length());
            return "wandering_trader_camp".equals(variant) ? "流浪商人营地" : localizeSegment(variant) + "村庄";
        }
        return "";
    }

    private static String sizeSuffix(String size) {
        return switch (size) {
            case "large" -> "大";
            case "medium" -> "中";
            case "small" -> "小";
            default -> null;
        };
    }

    private static String localizePath(String path, String fallback) {
        String normalized = normalize(path);
        if (normalized.isEmpty()) return fallback;
        String phrase = DICTIONARY.phrases().get(normalized);
        if (phrase != null) return phrase;
        var translated = new StringJoiner(" · ");
        for (String segment : normalized.split("/")) {
            if (!segment.isEmpty()) translated.add(localizeSegment(segment));
        }
        return translated.length() == 0 ? fallback : translated.toString();
    }

    /** 至少命中一个词条或数字才采用拼接结果，完全未知的名称保留输入。 */
    private static String localizeSegment(String segment) {
        String normalized = normalize(segment);
        if (normalized.isEmpty()) return segment;
        String phrase = DICTIONARY.phrases().get(normalized);
        if (phrase != null) return phrase;
        var translated = new StringBuilder();
        boolean matched = false;
        for (String word : normalized.split("_")) {
            if (word.isEmpty()) continue;
            String replacement;
            if (isNumber(word)) {
                replacement = word;
                matched = true;
            } else {
                replacement = DICTIONARY.words().get(word);
                if (replacement == null) replacement = titleCase(word);
                else matched = true;
            }
            if (!translated.isEmpty() && isAsciiWord(replacement)) translated.append(' ');
            translated.append(replacement);
        }
        return matched && !translated.isEmpty() ? translated.toString() : segment;
    }

    private static String namespace(String id) {
        String normalized = normalize(id);
        int separator = normalized.indexOf(':');
        return separator < 0 ? "" : normalized.substring(0, separator);
    }

    private static String path(String id) {
        String normalized = normalize(id);
        return normalized.substring(normalized.indexOf(':') + 1);
    }

    private static String stripHash(String value) {
        if (value == null) return "";
        return value.startsWith("#") ? value.substring(1) : value;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String keep(String value) {
        return keep(value, "");
    }

    private static String keep(String value, String fallback) {
        return value != null && !value.isBlank() ? value : fallback;
    }

    private static String titleCase(String word) {
        return word.substring(0, 1).toUpperCase(Locale.ROOT) + word.substring(1);
    }

    private static boolean isNumber(String word) {
        return !word.isEmpty() && word.chars().allMatch(Character::isDigit);
    }

    private static boolean isAsciiWord(String word) {
        return word.chars().allMatch(character -> character <= 127);
    }
}
