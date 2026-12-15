/* 文件职责：在道路分片和连接表两次原子写之间，保留本批原边、最终端点与道路指纹。 */
package net.shiroha233.roadweaver.generation;

import com.google.gson.Gson;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.persistence.files.FileStoragePathResolver;
import net.shiroha233.roadweaver.persistence.files.StructureFileStorage;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.util.FileStorageIO;

/** 同时只有一个开局批次。回执在分片写入前落盘，整批连接发布后删除。 */
record InitialRoadReceipt(List<StructureConnection> originals, List<StructureConnection> supplements,
                          Map<PlannedPathKey, InitialGenManager.GenResult> results) {
    private static final Gson GSON = new Gson();
    private record Entry(long from, long to, long actualFrom, long actualTo, long fingerprint, boolean supplement) {}

    void stage(ServerLevel level, List<RoadData> roads) {
        if (roads.isEmpty()) return;
        StructureFileStorage.requireReadableConnections(level);
        var pending = StructureFileStorage.getStructureConnections(level);
        var byOwner = new HashMap<PlannedPathKey, Long>();
        for (var road : roads) byOwner.put(InitialPlanLifecycleOps.ownerKey(road), RoadShardStorage.computeFingerprint(road));
        var entries = new ArrayList<Entry>();
        for (var original : originals) {
            if (!InitialGenManager.active && (!pending.contains(original)
                    || !InitialNetworkAttachment.allowsAutomaticReplacement(level, original))) {
                throw new CancellationException("续建期间原连接已变更，按新连接表重选");
            }
            var result = results.get(PlannedPathKey.of(original));
            var effective = result == null ? null : result.effectiveConnection();
            if (effective == null || !byOwner.containsKey(InitialNetworkAttachment.flatKey(effective))) effective = original;
            add(entries, byOwner, original, effective, false);
        }
        for (var edge : supplements) add(entries, byOwner, edge, edge, true);
        try {
            FileStorageIO.writeStringAtomic(path(level), GSON.toJson(entries));
        } catch (IOException failure) {
            throw new UncheckedIOException("无法保存开局道路提交回执", failure);
        }
    }

    private static void add(List<Entry> entries, Map<PlannedPathKey, Long> byOwner,
                            StructureConnection original, StructureConnection actual, boolean supplement) {
        var fingerprint = byOwner.get(InitialNetworkAttachment.flatKey(actual));
        if (fingerprint != null) entries.add(new Entry(original.from().asLong(), original.to().asLong(),
                actual.from().asLong(), actual.to().asLong(), fingerprint, supplement));
    }

    /** 缺分片时继续计算；只有指纹和所有者均吻合，且原边仍归自动生成时才补交状态。 */
    static void recover(ServerLevel level) {
        var file = path(level);
        if (Files.notExists(file)) return;
        StructureFileStorage.requireReadableConnections(level);
        if (!RoadShardStorage.readyForRecovery(level)) throw new IllegalStateException("道路分片尚未读全，保留开局回执");
        var connections = StructureFileStorage.getStructureConnections(level);
        boolean changed = false;
        try {
            for (var entry : GSON.fromJson(Files.readString(file), Entry[].class)) {
                var original = new StructureConnection(BlockPos.of(entry.from()), BlockPos.of(entry.to()));
                var actual = new StructureConnection(BlockPos.of(entry.actualFrom()), BlockPos.of(entry.actualTo()));
                var road = RoadShardStorage.loadByFingerprint(level, entry.fingerprint());
                if (road == null || !InitialPlanLifecycleOps.ownerKey(road).equals(InitialNetworkAttachment.flatKey(actual))
                        || !InitialNetworkAttachment.allowsAutomaticReplacement(level, original)
                        || !InitialNetworkAttachment.allowsAutomaticReplacement(level, actual)) continue;
                int index = connections.indexOf(original);
                if (index < 0 && !entry.supplement()) continue;
                if (!actual.equals(original) && !RoadTaskExecutor.reachesOriginalEndpoints(level, original, road)) continue;
                var status = road.hasProtectedGap() ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.COMPLETED;
                var settled = new StructureConnection(actual.from(), actual.to(), status);
                if (index >= 0) connections.set(index, settled);
                else if (connections.stream().noneMatch(edge -> PlannedPathKey.of(edge).equals(PlannedPathKey.of(actual)))) {
                    connections.add(settled);
                }
                changed = true;
            }
            if (changed) StructureFileStorage.setStructureConnections(level, connections);
            clear(level);
        } catch (IOException failure) {
            throw new UncheckedIOException("无法读取开局道路提交回执", failure);
        }
    }

    static void clear(ServerLevel level) {
        try {
            Files.deleteIfExists(path(level));
        } catch (IOException failure) {
            throw new UncheckedIOException("无法清理开局道路提交回执", failure);
        }
    }

    private static Path path(ServerLevel level) {
        return FileStoragePathResolver.categoryRoot(level, "initial-generation").resolve("pending-roads.json");
    }
}
