/* 文件职责：按 Tectonic 3.0.26 实服配置将海滩含水层用到的动态节点还原为原版密度函数。 */
package net.shiroha233.roadweaver.tuning;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.LevelHeightAccessor;

/** 仅用于两个历史服的同输入对照，遇到其他噪声变换时停止，避免混入预设值。 */
record SavedTectonicConfig(JsonObject config) {
    static SavedTectonicConfig read(Path file, LevelHeightAccessor bounds) throws IOException {
        var data = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        var terrain = data.getAsJsonObject("global_terrain");
        if (terrain.get("min_y").getAsInt() != bounds.getMinBuildHeight()
                || terrain.get("max_y").getAsInt() != bounds.getMaxBuildHeight()) {
            throw new IOException("存档高度与 Tectonic 配置不符 " + file);
        }
        if (!data.getAsJsonObject("general").get("mod_enabled").getAsBoolean()
                || !data.getAsJsonObject("caves").get("carvers_enabled").getAsBoolean()
                || !data.getAsJsonObject("islands").get("enabled").getAsBoolean()
                || terrain.get("ultrasmooth").getAsBoolean()
                || data.getAsJsonObject("experimental").get("alternate_erosion_scaling").getAsBoolean()) {
            throw new IOException("当前回放仅覆盖历史服启用的地形叠加与噪声缩放方式 " + file);
        }
        return new SavedTectonicConfig(data);
    }

    /** NoisesMixin 的随机源键去掉 parameter/ 前缀，振幅与起始倍频仍取模组包。 */
    void applyNoiseSeeds(Map<ResourceLocation, JsonElement> noises) {
        for (String name : new String[]{"continentalness", "erosion", "ridge"}) {
            var id = ResourceLocation.fromNamespaceAndPath("tectonic", "parameter/" + name);
            noises.put(ResourceLocation.withDefaultNamespace(name), noises.get(id));
        }
    }

    /** 只处理七个含水层入口实际引用的资源，保留样条和缓存节点。 */
    JsonElement resolve(JsonElement node) {
        if (node.isJsonArray()) {
            var array = node.getAsJsonArray();
            for (int i = 0; i < array.size(); i++) array.set(i, resolve(array.get(i)));
            return array;
        }
        if (!node.isJsonObject()) return node;
        var object = node.getAsJsonObject();
        for (var entry : object.entrySet()) entry.setValue(resolve(entry.getValue()));
        if (!object.has("type")) return object;
        return switch (object.get("type").getAsString()) {
            case "tectonic:config_constant" -> constant(object.get("key").getAsString());
            case "tectonic:config_noise" -> noise(object);
            case "tectonic:config_clamp" -> binary("min",
                    binary("max", object.get("input"), object.get("min")), object.get("max"));
            default -> object;
        };
    }

    private JsonPrimitive constant(String key) {
        var group = switch (key) {
            case "min_y", "max_y", "vertical_scale", "elevation_boost" -> "global_terrain";
            case "deep_ocean_depth", "ocean_depth" -> "oceans";
            case "flat_terrain_skew", "rolling_hills", "jungle_pillars", "ocean_offset", "underground_rivers" -> "continents";
            default -> throw new IllegalArgumentException("未知地形参数 " + key);
        };
        var value = config.getAsJsonObject(group).getAsJsonPrimitive(key);
        if (value.isNumber()) return value;
        // ConfigState.getValue 对地下河使用负号，其余开关开启时取 1。
        if (!value.getAsBoolean()) return new JsonPrimitive(0);
        return new JsonPrimitive(key.equals("underground_rivers") ? -1 : 1);
    }

    private JsonElement noise(JsonObject input) {
        String key = input.get("key").getAsString();
        var output = new JsonObject();
        output.addProperty("type", "minecraft:shifted_noise");
        output.add("shift_x", input.get("shift_x"));
        output.addProperty("shift_y", 0);
        output.add("shift_z", input.get("shift_z"));
        output.addProperty("y_scale", 0);
        if (key.equals("island") || key.equals("temperature") || key.equals("vegetation")) {
            boolean island = key.equals("island");
            var group = config.getAsJsonObject(island ? "islands" : "biomes");
            String prefix = island ? "noise" : key;
            output.add("noise", input.get("noise"));
            output.add("xz_scale", group.get(prefix + "_scale"));
            return binary("add", binary("mul", output, group.get(prefix + "_multiplier")), group.get(prefix + "_offset"));
        }
        String name = input.get("noise").getAsString();
        if (!name.startsWith("tectonic:parameter/")) throw new IllegalArgumentException("未知参数噪声 " + name);
        output.addProperty("noise", "minecraft:" + name.substring("tectonic:parameter/".length()));
        output.add("xz_scale", config.getAsJsonObject("continents").get(key + "_scale"));
        return output;
    }

    private static JsonObject binary(String type, JsonElement a, JsonElement b) {
        var result = new JsonObject();
        result.addProperty("type", "minecraft:" + type);
        result.add("argument1", a);
        result.add("argument2", b);
        return result;
    }
}
