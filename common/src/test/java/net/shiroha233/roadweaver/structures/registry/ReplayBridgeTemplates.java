/* 文件职责：从开发包读取两种内置桥的配置与体素，供离线施工回放使用。 */
package net.shiroha233.roadweaver.structures.registry;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.structures.registry.BridgeTemplateStructureRegistry.BridgeTemplate;
import net.shiroha233.roadweaver.structures.types.BridgeTemplateStructure;

public final class ReplayBridgeTemplates {
    private final List<BridgeTemplate> templates;

    public ReplayBridgeTemplates() throws IOException {
        templates = List.of(load("bridge_bridge_0"), load("bridge_bridge_1"));
    }

    public BridgeTemplate choose(int seed) {
        return BridgeTemplateStructureRegistry.chooseFromList(templates, seed);
    }

    private static BridgeTemplate load(String name) throws IOException {
        try (var reader = new InputStreamReader(resource("worldgen/structure/" + name + ".json"), StandardCharsets.UTF_8)) {
            var json = JsonParser.parseReader(reader).getAsJsonObject();
            var template = ResourceLocation.parse(json.get("template").getAsString());
            var structure = new BridgeTemplateStructure(null, template, json.get("height_offset").getAsInt(),
                    json.get("bridge_deck_start").getAsInt(), json.get("bridge_deck_end").getAsInt());
            var bridge = new BridgeTemplate(ResourceLocation.parse("roadweaver:" + name), null, structure, null);
            try (var stream = resource("structure/" + template.getPath() + ".nbt")) {
                var tag = NbtIo.readCompressed(stream, NbtAccounter.unlimitedHeap());
                var size = tag.getList("size", 3);
                bridge.loadVoxels(new Vec3i(size.getInt(0), size.getInt(1), size.getInt(2)), tag);
                return bridge;
            }
        }
    }

    private static InputStream resource(String path) throws IOException {
        var stream = ReplayBridgeTemplates.class.getResourceAsStream("/data/roadweaver/" + path);
        if (stream == null) throw new IOException("缺少内置桥资源 " + path);
        return stream;
    }
}
