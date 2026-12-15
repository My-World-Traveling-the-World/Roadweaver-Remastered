/* 文件职责：读写结构状态JSON，保留坐标格式并区分暂时读失败与损坏文件。 */
package net.shiroha233.roadweaver.persistence.files;

import com.google.common.hash.Hashing;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonSerializationContext;
import com.google.gson.JsonSerializer;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureLocationData;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage.StateData;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage.StateHeader;
import net.shiroha233.roadweaver.util.FileStorageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 文件读取和解析分别处理，状态规范化成功后才交给世界缓存。 */
final class StructureFileCodec {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    // 结构表分离后，后续连接状态变更只编码主文件及有变化的连接页。
    private static final int SEPARATE_TABLE_SIZE = 256;
    private record StructureTable(StructureLocationData structureLocations, Map<Long, Integer> structureSources) {}
    /* 显式按x、y、z序列化BlockPos，避免Gson反射进入JDK内部，并兼容旧存档坐标格式。 */
    private static final Gson GSON = new GsonBuilder()
            .registerTypeHierarchyAdapter(BlockPos.class, new BlockPosAdapter())
            .setPrettyPrinting()
            .create();
    private StructureFileCodec() {}

    private static final class BlockPosAdapter implements JsonSerializer<BlockPos>, JsonDeserializer<BlockPos> {
        @Override
        public JsonElement serialize(BlockPos pos, Type type, JsonSerializationContext context) {
            JsonObject out = new JsonObject();
            out.addProperty("x", pos.getX());
            out.addProperty("y", pos.getY());
            out.addProperty("z", pos.getZ());
            return out;
        }

        @Override
        public BlockPos deserialize(JsonElement json, Type type, JsonDeserializationContext context)
                throws JsonParseException {
            if (json == null || !json.isJsonObject()) {
                throw new JsonParseException("expected BlockPos object");
            }
            JsonObject in = json.getAsJsonObject();
            if (!in.has("x") || !in.has("y") || !in.has("z")) {
                throw new JsonParseException("BlockPos is missing x, y, or z");
            }
            return new BlockPos(in.get("x").getAsInt(), in.get("y").getAsInt(), in.get("z").getAsInt());
        }
    }

    static StateData failedRead() {
        var empty = new StateData();
        empty.readFailed = true;
        return empty;
    }

    static StateData read(Path path, boolean retrying, java.util.function.UnaryOperator<StateData> normalize) {
        String json;
        try {
            // 分开读盘和解析：不得因为 Gson 包装了 IO 异常而隔离好文件。
            json = Files.readString(path, StandardCharsets.UTF_8);
        } catch (java.nio.charset.CharacterCodingException malformed) {
            FileStorageIO.quarantineCorrupt(path, LOGGER, "结构状态文件含损坏的 UTF-8 字节");
            return Files.notExists(path) ? new StateData() : failedRead();
        } catch (java.nio.file.NoSuchFileException absent) {
            // 刚发生过读故障时，临时移走的文件不代表真正的新世界。
            return retrying ? failedRead() : new StateData();
        } catch (IOException e) {
            LOGGER.error("无法读取结构文件，暂停此存档的结构写入并稍后重试: {}", path, e);
            return failedRead();
        }
        StateData data;
        try {
            data = GSON.fromJson(json, StateData.class);
            if (data == null) throw new JsonParseException("结构状态必须是对象");
            if (data.structureTable == null && data.structureSha256 == null && data.connectionPages == null) {
                return normalize.apply(data);
            }
        } catch (RuntimeException malformed) {
            FileStorageIO.quarantineCorrupt(path, LOGGER, "结构状态文件损坏");
            return Files.notExists(path) ? new StateData() : failedRead();
        }
        // 备用表可能来自未提交的扫描，重开只读取主文件明确选定的那一版。
        try {
            if (data.connectionPages != null) {
                data.connections = ConnectionPage.load(path, data.connectionPages, GSON);
            }
            if (data.structureTable != null || data.structureSha256 != null) readTable(path, data);
            return normalize.apply(data);
        } catch (IOException | RuntimeException failed) {
            LOGGER.error("无法恢复主文件引用的结构表或连接页，保留原文件并稍后重试: {}", path, failed);
            return failedRead();
        }
    }

    private static void readTable(Path path, StateData data) throws IOException {
        if (!tableName(path, 0).equals(data.structureTable) && !tableName(path, 1).equals(data.structureTable)) {
            throw new IOException("结构表文件名无效");
        }
        var bytes = Files.readAllBytes(path.resolveSibling(data.structureTable));
        if (!digest(bytes).equals(data.structureSha256)) throw new IOException("结构表内容与提交记录不一致");
        var table = GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), StructureTable.class);
        if (table == null || table.structureLocations == null || table.structureSources == null) {
            throw new IOException("结构表缺少位置或来源");
        }
        data.structureLocations = table.structureLocations;
        data.structureSources = table.structureSources;
    }

    /** 世界存储锁内先写变化页，最后一次原子替换同时发布连接、结构来源和手绘归属。 */
    static void write(Path path, StateData state) throws IOException {
        if (state.readFailed) throw new IllegalStateException("结构状态尚未读全，拒绝覆盖原文件: " + path);
        var edges = state.connections;
        var previousPages = state.connectionPages;
        var previousTable = state.structureTable;
        var previousHash = state.structureSha256;
        try {
            state.connectionPages = ConnectionPage.stage(path, previousPages, edges, GSON);
            if (state.connectionPages != null) state.connections = null;
            boolean separate = previousTable != null || state.structureLocations.structureInfos().size() >= SEPARATE_TABLE_SIZE
                    || state.structureLocations.structureLocations().size() >= SEPARATE_TABLE_SIZE
                    || state.structureSources.size() >= SEPARATE_TABLE_SIZE;
            if (separate && (state.structuresChanged || previousTable == null)) {
                var table = new StructureTable(state.structureLocations, state.structureSources);
                var bytes = GSON.toJson(table).getBytes(StandardCharsets.UTF_8);
                state.structureTable = tableName(path, tableName(path, 0).equals(previousTable) ? 1 : 0);
                FileStorageIO.writeBytesAtomic(path.resolveSibling(state.structureTable), bytes);
                state.structureSha256 = digest(bytes);
            } else if (separate && !Files.isRegularFile(path.resolveSibling(previousTable))) {
                throw new IOException("缺少生效的结构表");
            }
            FileStorageIO.writeStringAtomic(path, GSON.toJson(state, separate ? StateHeader.class : StateData.class));
            state.structuresChanged = false;
        } catch (IOException | RuntimeException failed) {
            state.connectionPages = previousPages;
            state.structureTable = previousTable;
            state.structureSha256 = previousHash;
            throw failed;
        } finally {
            state.connections = edges;
        }
    }

    private static String tableName(Path path, int slot) {
        return path.getFileName() + ".structures-" + slot + ".json";
    }

    private static String digest(byte[] bytes) {
        return Hashing.sha256().hashBytes(bytes).toString();
    }
}
