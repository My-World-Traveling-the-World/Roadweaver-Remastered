/* 文件职责：一次读取中文名称和词典资源，向显示层交付不可变映射。 */
package net.shiroha233.roadweaver.client.config.localization;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.slf4j.LoggerFactory;

/** 词典只在类初始化时读取，运行期查询不打开资源。 */
record ChineseNameDictionary(Map<String, String> mods, Map<String, String> exactStructures,
        Map<String, String> phrases, Map<String, String> words,
        Map<String, String> resourceStructures, Map<String, String> tags) {
    static ChineseNameDictionary load() {
        JsonObject dictionary = read("structure_dictionary_zh_cn.json");
        JsonObject names = read("roadweaver_structures_zh_cn.json");
        return new ChineseNameDictionary(group(dictionary, "mods"), group(dictionary, "structures"),
                group(dictionary, "phrases"), group(dictionary, "words"),
                group(names, "structures"), group(names, "tags"));
    }

    private static JsonObject read(String fileName) {
        String resource = "/assets/roadweaver/localization/" + fileName;
        try (var stream = ChineseNameDictionary.class.getResourceAsStream(resource)) {
            if (stream == null) throw new IOException("缺少中文词典 " + resource);
            try (var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(reader).getAsJsonObject();
            }
        } catch (IOException | JsonParseException | IllegalStateException failure) {
            LoggerFactory.getLogger("roadweaver").warn("中文词典读取失败，使用原始名称 resource={}", resource, failure);
            return new JsonObject();
        }
    }

    private static Map<String, String> group(JsonObject resource, String name) {
        JsonElement section = resource.get(name);
        if (section == null || !section.isJsonObject()) return Map.of();
        var result = new HashMap<String, String>();
        for (var entry : section.getAsJsonObject().entrySet()) {
            if (entry.getValue().isJsonPrimitive()) result.put(
                    entry.getKey().trim().toLowerCase(Locale.ROOT), entry.getValue().getAsString());
        }
        return Map.copyOf(result);
    }
}
