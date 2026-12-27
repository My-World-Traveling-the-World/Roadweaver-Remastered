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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileFailureSnapshot;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.util.TaskFailures;
import static net.shiroha233.roadweaver.pathlogic.core.Road.LOGGER;

/** 临时文件写完再改名，同一组完整输入按摘要去重；不会留下被误认成成功证据的半份JSON。 */
final class ProfileFailureFiles {
    private static final Gson JSON=new GsonBuilder().disableHtmlEscaping().create();
    private static final int MAX_COLUMNS_PER_STATION = 24;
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
            recordFootprint(owner.level, connection.from() + "->" + connection.to(), conflict, road);
        };
    }

    /** 按完整平面站序配对两类快照；保留站号，折返时同一列可属于不同的路腿。 */
    private record Column(int station, int x, int z, AccurateHeightSample sample) {}
    record Evidence(String stationOrder, int stations, int missing, int omitted, List<Column> columns) {}

    static Evidence evidence(List<RoadSegmentPlacement> segments, List<Integer> heights, int station,
            int limitingStation, BlockPos clash, java.util.function.Function<List<BlockPos>,
                    Map<Long, AccurateHeightSample>> lookup) {
        var order = Hashing.sha256().newHasher();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        for (var center : centers) order.putInt(center.getX()).putInt(center.getZ());
        int[] profile = heights == null ? null : heights.stream().mapToInt(Integer::intValue).toArray();
        var selected = new ArrayList<BlockPos>();
        var owners = new ArrayList<Integer>();
        int omitted = 0;
        for (int index : java.util.stream.IntStream.of(station, limitingStation).distinct().toArray()) {
            if (index < 0 || index >= segments.size()) continue;
            var columns = new java.util.LinkedHashMap<Long, BlockPos>();
            Consumer<BlockPos> add = point -> columns.putIfAbsent(AccurateHeightSample.key(point.getX(), point.getZ()), point);
            add.accept(centers.get(index));
            if (clash != null) add.accept(clash);
            var segment = segments.get(index);
            segment.positions().forEach(add);
            if (profile != null) {
                var section = PlannedSectionBuilder.plannedSection(segment, index, centers, profile, index);
                if (section != null) section.shell().forEach(add);
            }
            int count = 0;
            for (var point : columns.values()) {
                if (++count > MAX_COLUMNS_PER_STATION) { omitted++; continue; }
                selected.add(point);
                owners.add(index);
            }
        }
        var samples = lookup.apply(selected);
        var columns = new ArrayList<Column>();
        int missing = 0;
        for (int i = 0; i < selected.size(); i++) {
            var point = selected.get(i);
            var sample = samples.get(AccurateHeightSample.key(point.getX(), point.getZ()));
            if (sample == null) missing++;
            columns.add(new Column(owners.get(i), point.getX(), point.getZ(), sample));
        }
        return new Evidence(order.hash().toString(), segments.size(), missing, omitted, List.copyOf(columns));
    }

    static Consumer<ProfileFailureSnapshot> recorder(TargetYComputation.Request request,
            TargetYComputation.PreparedProfile prepared) {
        if (request.level() == null) return null;
        return snapshot -> {
            var conflict = snapshot.conflict();
            var columns = evidence(request.segments(), null, conflict.station(), conflict.limitingStation(),
                    null, ignored -> prepared.footprintSamples());
            record(request.level(), snapshot, columns);
        };
    }

    static void record(ServerLevel level, ProfileFailureSnapshot snapshot, Evidence columns) {
        var directory = level.getServer().getWorldPath(LevelResource.ROOT).resolve("roadweaver-diagnostics")
                .resolve("profile-failures").resolve(snapshot.dimension().replace(':', '_').replace('/', '_'));
        recordTo(directory, snapshot, columns);
    }

    static void recordTo(Path directory,ProfileFailureSnapshot snapshot) {
        recordTo(directory, snapshot, null);
    }

    private static void recordTo(Path directory, ProfileFailureSnapshot snapshot, Evidence columns) {
        try {
            var file=write(directory,snapshot,columns);
            LOGGER.warn("【纵断面失败快照已保存】 file={} stations={} conflict={} 选洞前拒绝={}",
                    file,snapshot.terrain().length,snapshot.conflict(),snapshot.beforePhysicalSelection());
        } catch(IOException|RuntimeException failure) {
            // 磁盘错误只影响诊断，原拒绝仍原样上抛；失败与正常没有失败必须能区分。
            LOGGER.warn("【纵断面失败快照写入失败】 directory={} cause={}",directory,failure.toString());
        }
    }

    static Path write(Path directory,ProfileFailureSnapshot snapshot) throws IOException {
        return write(directory, snapshot, null);
    }

    static Path write(Path directory, ProfileFailureSnapshot snapshot, Evidence columns) throws IOException {
        var value = JSON.toJsonTree(snapshot).getAsJsonObject();
        if (columns != null) value.add("columnEvidence", JSON.toJsonTree(columns));
        return writeJson(directory, "profile-", JSON.toJson(value));
    }

    /** 物理跨度已确定后的失败保留完整路幅，不再借用只保存求坡约束的快照。 */
    private static void recordFootprint(ServerLevel level, String connection, ProfileConflict conflict, RoadData road) {
        String dimension = level.dimension().location().toString();
        var directory = level.getServer().getWorldPath(LevelResource.ROOT).resolve("roadweaver-diagnostics")
                .resolve("footprint-failures").resolve(dimension.replace(':', '_').replace('/', '_'));
        try {
            Evidence columns = null;
            try {
                // 完整路幅可能已换线，只读当时已有的精采列；缺列保留原坐标，不触发补采。
                columns = evidence(road.roadSegmentList(), road.targetY(), conflict.station(), conflict.limitingStation(),
                        conflict.repairCenter(), positions -> AccurateHeightSampler.create(level).cachedSamples(positions));
            } catch (RuntimeException unavailable) {
                TaskFailures.rethrowIfCancelledOrFatal(unavailable);
                LOGGER.warn("【路幅冲突列取证失败】 connection={} cause={}", connection, unavailable.toString());
            }
            var file = writeFootprint(directory, dimension, connection, conflict.toString(),
                    RoadData.CODEC.encodeStart(JsonOps.INSTANCE, road).getOrThrow(), columns);
            LOGGER.warn("【完整路幅失败快照已保存】 [ROAD-FOOTPRINT-SNAPSHOT] file={} connection={} conflict={}",
                    file, connection, conflict);
        } catch (IOException | RuntimeException failure) {
            TaskFailures.rethrowIfCancelledOrFatal(failure);
            LOGGER.warn("【完整路幅失败快照写入失败】 directory={} cause={}", directory, failure.toString());
        }
    }

    static Path writeFootprint(Path directory, String dimension, String connection, String conflict,
            JsonElement road) throws IOException {
        return writeFootprint(directory, dimension, connection, conflict, road, null);
    }

    private static Path writeFootprint(Path directory, String dimension, String connection, String conflict,
            JsonElement road, Evidence columns) throws IOException {
        var snapshot = new JsonObject();
        snapshot.addProperty("format", 1);
        snapshot.addProperty("phase", "physical_footprint");
        snapshot.addProperty("dimension", dimension);
        snapshot.addProperty("connection", connection);
        snapshot.addProperty("conflict", conflict);
        snapshot.addProperty("roofOffset", RoadTunnelBuilder.roofOffset());
        if (columns != null) snapshot.add("columnEvidence", JSON.toJsonTree(columns));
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
