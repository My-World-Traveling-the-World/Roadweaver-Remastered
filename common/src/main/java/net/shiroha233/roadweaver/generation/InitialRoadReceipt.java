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
    /** 旧回执使用原版压缩坐标。高度无法完整写入时，另存该端点的 Y。 */
    private record Entry(long from, long to, long actualFrom, long actualTo, long fingerprint, boolean supplement,
                         Integer fromY, Integer toY, Integer actualFromY, Integer actualToY) {
        Entry(StructureConnection original, StructureConnection actual, long fingerprint, boolean supplement) {
            this(original.from().asLong(), original.to().asLong(), actual.from().asLong(), actual.to().asLong(),
                    fingerprint, supplement, extendedY(original.from()), extendedY(original.to()),
                    extendedY(actual.from()), extendedY(actual.to()));
        }

        private static Integer extendedY(BlockPos pos) {
            return BlockPos.of(pos.asLong()).getY() == pos.getY() ? null : pos.getY();
        }

        private static BlockPos position(long packed, Integer y) {
            var position = BlockPos.of(packed);
            return y == null ? position : position.atY(y);
        }

        StructureConnection original() {
            return new StructureConnection(position(from, fromY), position(to, toY));
        }

        StructureConnection actual() {
            return new StructureConnection(position(actualFrom, actualFromY), position(actualTo, actualToY));
        }
    }

    /** 终验前保留原连接编号。合路重建对象后，只有唯一归属才能用平面端点认领原编号。 */
    static final class OriginalRoutes {
        private final Map<RoadData, StructureConnection> byRoad = new java.util.IdentityHashMap<>();
        private final Map<PlannedPathKey, StructureConnection> byOwner = new HashMap<>();

        OriginalRoutes(InitialRoadReceipt receipt) {
            for (var task : receipt.originals()) {
                var result = receipt.results().get(PlannedPathKey.of(task));
                if (result == null || result.road() == null) continue;
                var road = result.road();
                byRoad.put(road, task);
                if (!road.hasOwnerPair()) continue;
                var key = InitialPlanLifecycleOps.ownerKey(road);
                byOwner.put(key, byOwner.containsKey(key) ? null : task);
            }
        }

        StructureConnection find(RoadData road) {
            var original = byRoad.get(road);
            if (original != null || !road.hasOwnerPair()) return original;
            return byOwner.get(InitialPlanLifecycleOps.ownerKey(road));
        }
    }

    void stage(ServerLevel level, List<RoadData> roads) {
        if (roads.isEmpty()) return;
        StructureFileStorage.requireReadableConnections(level);
        boolean recheckOwnership = !InitialGenManager.active;
        var pending = recheckOwnership ? StructureFileStorage.connectionSnapshot(level).active() : List.<StructureConnection>of();
        var indices = indexByEndpoints(pending);
        var automatic = InitialNetworkAttachment.automaticEdges(level);
        var byOwner = new HashMap<PlannedPathKey, Long>();
        for (var road : roads) byOwner.put(InitialPlanLifecycleOps.ownerKey(road), RoadShardStorage.computeFingerprint(road));
        var entries = new ArrayList<Entry>();
        for (var original : originals) {
            var key = PlannedPathKey.of(original);
            var result = results.get(key);
            var effective = result == null ? null : result.effectiveConnection();
            if (effective == null || !byOwner.containsKey(InitialNetworkAttachment.flatKey(effective))) effective = original;
            if (recheckOwnership) {
                var index = indices.get(key);
                if (index == null || pending.get(index).status() != ConnectionStatus.PLANNED
                        || !automatic.test(original) || (effective != original && !automatic.test(effective))) {
                    throw new CancellationException("提交前原连接已变更，按新连接表重选");
                }
            }
            if (result != null && result.result() == RoadGenerationService.InitialTaskResult.FAILED) continue;
            var fingerprint = byOwner.get(InitialNetworkAttachment.flatKey(effective));
            if (fingerprint != null) entries.add(new Entry(original, effective, fingerprint, false));
        }
        for (var edge : supplements) {
            var road = InitialPlanLifecycleOps.supplementRoad(edge, roads);
            if (road == null) continue;
            if (recheckOwnership && !automatic.test(edge)) {
                throw new CancellationException("提交前候补连接归属已变更");
            }
            entries.add(new Entry(edge, edge, RoadShardStorage.computeFingerprint(road), true));
        }
        try {
            FileStorageIO.writeStringAtomic(path(level), GSON.toJson(entries));
        } catch (IOException failure) {
            throw new UncheckedIOException("无法保存开局道路提交回执", failure);
        }
    }

    /** 恢复与正常发布共用无向三维端点，避免反向失配或误认同列其他层的待建边。 */
    private static Map<PlannedPathKey, Integer> indexByEndpoints(List<StructureConnection> connections) {
        var indices = new HashMap<PlannedPathKey, Integer>();
        for (int i = 0; i < connections.size(); i++) indices.put(PlannedPathKey.of(connections.get(i)), i);
        return indices;
    }

    /** 缺分片时继续计算；只有指纹和所有者均吻合，且原边仍归自动生成时才补交状态。 */
    static void recover(ServerLevel level) {
        var file = path(level);
        if (Files.notExists(file)) return;
        StructureFileStorage.requireReadableConnections(level);
        if (!RoadShardStorage.readyForRecovery(level)) throw new IllegalStateException("道路分片尚未读全，保留开局回执");
        var connections = StructureFileStorage.getStructureConnections(level);
        var indices = indexByEndpoints(connections);
        var automatic = InitialNetworkAttachment.automaticEdges(level);
        boolean changed = false;
        try {
            var entries = GSON.fromJson(Files.readString(file), com.google.gson.JsonArray.class);
            if (entries == null) entries = new com.google.gson.JsonArray();
            for (var item : entries) {
                // 一条坏记录不能阻止同批其它道路补交。无有效指纹的项留给正常生成流程。
                if (!item.isJsonObject()) continue;
                Entry entry;
                try {
                    entry = GSON.fromJson(item, Entry.class);
                } catch (com.google.gson.JsonParseException malformed) {
                    RoadGenerationService.LOGGER.warn("【跳过损坏的开局道路回执项】 file={}", file, malformed);
                    continue;
                }
                var original = entry.original();
                var actual = entry.actual();
                var key = PlannedPathKey.of(original);
                var index = indices.get(key);
                if (index == null && !entry.supplement()) continue;
                if (index != null && connections.get(index).status() != ConnectionStatus.PLANNED) continue;
                if (!automatic.test(original) || !automatic.test(actual)) continue;
                var road = RoadShardStorage.loadByFingerprint(level, entry.fingerprint());
                if (road == null || !InitialPlanLifecycleOps.ownerKey(road).equals(InitialNetworkAttachment.flatKey(actual))) continue;
                if (entry.supplement() && !actual.equals(PublishedPavement.atRoadHeight(actual, road))) continue;
                var finalKey = PlannedPathKey.of(actual);
                if (!finalKey.equals(key)) {
                    if (indices.containsKey(finalKey) || !RoadTaskExecutor.reachesOriginalEndpoints(level, original, road)) continue;
                    indices.remove(key);
                } else if (index != null) {
                    // 只改了朝向时沿用最新存档的端点顺序。
                    actual = connections.get(index);
                }
                var status = road.hasProtectedGap() ? ConnectionStatus.PROTECTED_GAP : ConnectionStatus.COMPLETED;
                var settled = new StructureConnection(actual.from(), actual.to(), status);
                indices.put(finalKey, index == null ? connections.size() : index);
                if (index == null) connections.add(settled);
                else connections.set(index, settled);
                changed = true;
            }
            if (changed) StructureFileStorage.setStructureConnections(level, connections);
            clear(level);
        } catch (java.nio.charset.CharacterCodingException | com.google.gson.JsonParseException failure) {
            // 隔离损坏回执，保留当前连接表继续启动。
            try {
                Files.move(file, file.resolveSibling(file.getFileName() + ".corrupt-" + System.nanoTime()),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                RoadGenerationService.LOGGER.warn("【开局道路提交回执损坏，已隔离后继续】 file={} cause={}", file, failure);
                return;
            } catch (IOException quarantineFailure) {
                throw new UncheckedIOException("无法隔离损坏的开局道路提交回执", quarantineFailure);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("暂时无法读取开局道路提交回执，保留文件待重试", failure);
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
