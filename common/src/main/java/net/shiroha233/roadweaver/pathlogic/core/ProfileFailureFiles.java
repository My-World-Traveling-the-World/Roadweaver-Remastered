/* 文件职责：失败才写完整快照；诊断按实际世界目录隔离，不占AB成功样本配额。 */
package net.shiroha233.roadweaver.pathlogic.core;

import com.google.common.hash.Hashing;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.function.BiConsumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFailureSnapshot;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import static net.shiroha233.roadweaver.pathlogic.core.Road.LOGGER;

/** 临时文件写完再改名，同一组完整输入按摘要去重；不会留下被误认成成功证据的半份JSON。 */
final class ProfileFailureFiles {
    private static final Gson JSON=new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private ProfileFailureFiles(){}

    static BiConsumer<RoadProfileRecovery.Profile, ProfileConflict> footprintSink(Road owner, RoadData road) {
        return footprintSink(owner, road.width(), road.roadType(), road.materials(), road.slabMaterials());
    }

    static BiConsumer<RoadProfileRecovery.Profile, ProfileConflict> footprintSink(Road owner, int width, int type,
            List<BlockState> materials, List<BlockState> slabMaterials) {
        return (profile, conflict) -> {
            var connection = owner.connection;
            var road = new RoadData(width, type, materials, slabMaterials, profile.segments(), profile.spans(),
                    profile.heights(), PlanningUtils.pos2dKey(connection.from()), PlanningUtils.pos2dKey(connection.to()));
            recordFootprint(owner.level, connection.from() + "->" + connection.to(), conflict.toString(),
                    RoadData.CODEC.encodeStart(JsonOps.INSTANCE, road).getOrThrow());
        };
    }

    static void record(ServerLevel level,ProfileFailureSnapshot snapshot) {
        var directory=level.getServer().getWorldPath(LevelResource.ROOT).resolve("roadweaver-diagnostics")
                .resolve("profile-failures").resolve(snapshot.dimension().replace(':','_').replace('/','_'));
        recordTo(directory,snapshot);
    }

    static void recordTo(Path directory,ProfileFailureSnapshot snapshot) {
        try {
            var file=write(directory,snapshot);
            LOGGER.warn("【纵断面失败快照已保存】 file={} stations={} conflict={} 选洞前拒绝={}",
                    file,snapshot.terrain().length,snapshot.conflict(),snapshot.beforePhysicalSelection());
        } catch(IOException|RuntimeException failure) {
            // 磁盘错误只影响诊断，原拒绝仍原样上抛；失败与正常没有失败必须能区分。
            LOGGER.warn("【纵断面失败快照写入失败】 directory={} cause={}",directory,failure.toString());
        }
    }

    static Path write(Path directory,ProfileFailureSnapshot snapshot) throws IOException {
        return writeJson(directory, "profile-", JSON.toJson(snapshot));
    }

    /** 物理跨度已确定后的失败保留完整路幅，不再借用只保存求坡约束的快照。 */
    static void recordFootprint(ServerLevel level, String connection, String conflict, JsonElement road) {
        String dimension = level.dimension().location().toString();
        var directory = level.getServer().getWorldPath(LevelResource.ROOT).resolve("roadweaver-diagnostics")
                .resolve("footprint-failures").resolve(dimension.replace(':', '_').replace('/', '_'));
        try {
            var file = writeFootprint(directory, dimension, connection, conflict, road);
            LOGGER.warn("【完整路幅失败快照已保存】 [ROAD-FOOTPRINT-SNAPSHOT] file={} connection={} conflict={}",
                    file, connection, conflict);
        } catch (IOException | RuntimeException failure) {
            LOGGER.warn("【完整路幅失败快照写入失败】 directory={} cause={}", directory, failure.toString());
        }
    }

    static Path writeFootprint(Path directory, String dimension, String connection, String conflict,
            JsonElement road) throws IOException {
        var snapshot = new JsonObject();
        snapshot.addProperty("format", 1);
        snapshot.addProperty("phase", "physical_footprint");
        snapshot.addProperty("dimension", dimension);
        snapshot.addProperty("connection", connection);
        snapshot.addProperty("conflict", conflict);
        snapshot.addProperty("roofOffset", RoadTunnelBuilder.roofOffset());
        snapshot.add("road", road);
        return writeJson(directory, "footprint-", JSON.toJson(snapshot));
    }

    private static Path writeJson(Path directory, String prefix, String json) throws IOException {
        var file=directory.resolve(prefix+Hashing.sha256().hashString(json,StandardCharsets.UTF_8)+".json");
        Files.createDirectories(directory);
        if(Files.isRegularFile(file))return file;
        var temporary=Files.createTempFile(directory,prefix,".json.tmp");
        try {
            Files.writeString(temporary,json,StandardCharsets.UTF_8);
            try {Files.move(temporary,file,StandardCopyOption.ATOMIC_MOVE);}
            catch(FileAlreadyExistsException sameSnapshot){/* 并发记录同一份输入时保留已完成文件。 */}
        } finally {Files.deleteIfExists(temporary);}
        return file;
    }

    static ProfileFailureSnapshot read(Path file) throws IOException {
        var value=com.google.gson.JsonParser.parseString(Files.readString(file,StandardCharsets.UTF_8)).getAsJsonObject();
        // Gson会把缺失的int变成0；重放预算不能被损坏文件静默改写。
        requireFields(value,ProfileFailureSnapshot.class);
        requireFields(value.getAsJsonObject("conflict"),ProfileFailureSnapshot.Conflict.class);
        if (value.has("projection")) {
            requireFields(value.getAsJsonObject("projection"), ProfileFailureSnapshot.Projection.class);
        }
        if (value.has("gradeWindow") && !value.get("gradeWindow").isJsonNull()) {
            requireFields(value.getAsJsonObject("gradeWindow"),
                    net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow.class);
        }
        return JSON.fromJson(value,ProfileFailureSnapshot.class);
    }

    private static void requireFields(com.google.gson.JsonObject value,Class<?> type) {
        for (var field : type.getRecordComponents()) {
            // 旧版没有投影输入，第二版由快照构造器核对版本及站序。
            if (type == ProfileFailureSnapshot.class && field.getName().equals("projection")) continue;
            if (type == ProfileFailureSnapshot.class && field.getName().equals("gradeWindow")) continue;
            if (type == ProfileFailureSnapshot.class && field.getName().equals("ceilingY")) continue;
            // 早期长坡快照只保存整站窗，缺少括点或桥头偏好时仍按当时的约束重放。
            if (type == net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow.class
                    && (field.getName().equals("extraEdges") || field.getName().equals("crossingEdges"))) continue;
            if (!value.has(field.getName()) || value.get(field.getName()).isJsonNull()) {
                throw new IllegalArgumentException("纵断面诊断缺字段: " + field.getName());
            }
        }
    }
}
