/* 文件职责：实现 Fabric 平台道路地图的请求、快照与增量状态网络通信。 */
package net.shiroha233.roadweaver.network.fabric;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.api.RoadNetworkApi;
import net.shiroha233.roadweaver.generation.ConnectionDeletionService;
import net.shiroha233.roadweaver.map.permission.MapAccessService;
import net.shiroha233.roadweaver.map.search.MapSearchResult;
import net.shiroha233.roadweaver.map.search.MapStructureSearchService;
import net.shiroha233.roadweaver.map.snapshot.MapDataCollector;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshot;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;
import net.shiroha233.roadweaver.network.MapNetworkPayloads;
import net.shiroha233.roadweaver.runtime.ThreadPoolManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Fabric 平台网络通信实现。 */
public final class MapNetworkFabric {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final long MAX_MAP_REQUEST_SPAN_BLOCKS = 524_288L;
    private static final long MAX_MAP_REQUEST_AREA_BLOCKS = 4_294_967_296L;
    private static final int MAX_MAP_RESPONSE_INDEX = 4_095;
    private static final int MAX_IN_FLIGHT_MAP_REQUESTS_PER_PLAYER = 24;
    private static final Map<UUID, Set<SnapshotRequest>> IN_FLIGHT_MAP_REQUESTS = new HashMap<>();
    private static boolean payloadTypesRegistered;
    private static long lastGapRevision;

    private MapNetworkFabric() {}

    public static synchronized void clearRuntime() {
        IN_FLIGHT_MAP_REQUESTS.clear();
        lastGapRevision = 0;
    }

    public static synchronized void registerPayloadTypes() {
        if (payloadTypesRegistered) return;

        PayloadTypeRegistry.playC2S().register(MapNetworkPayloads.REQ_RECT, MapNetworkPayloads.MapRequestRectPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(MapNetworkPayloads.TP_REQ, MapNetworkPayloads.MapTeleportPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(MapNetworkPayloads.MAN_REQ, MapNetworkPayloads.MapManualConnectPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(MapNetworkPayloads.DELETE_REQ, MapNetworkPayloads.MapDeleteConnectionPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(MapNetworkPayloads.SEARCH_REQ, MapNetworkPayloads.MapSearchRequestPayload.CODEC);

        PayloadTypeRegistry.playS2C().register(MapNetworkPayloads.SNAP, MapNetworkPayloads.MapSnapshotPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(MapNetworkPayloads.PATCH, MapNetworkPayloads.MapPatchPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(MapNetworkPayloads.PART, MapNetworkPayloads.MapPartPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(MapNetworkPayloads.ROADS_CHANGED, MapNetworkPayloads.MapRoadsChangedPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(MapNetworkPayloads.TP_ACK, MapNetworkPayloads.MapTeleportAckPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(MapNetworkPayloads.ACCESS_SYNC, MapNetworkPayloads.MapAccessSyncPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(MapNetworkPayloads.SEARCH_RESP, MapNetworkPayloads.MapSearchResponsePayload.CODEC);

        PayloadTypeRegistry.playS2C().register(MapNetworkPayloads.MAP_WORLD_ID, MapNetworkPayloads.MapWorldIdPayload.CODEC);
        payloadTypesRegistered = true;
    }

    public static void registerServerReceivers() {
        registerPayloadTypes();
        ServerPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.REQ_RECT, (payload, context) ->
                handleSnapshot(payload, context.player(), context.server()));
        ServerPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.TP_REQ, (payload, context) ->
                context.server().execute(() -> handleTeleport(payload, context.player(), context.server())));
        ServerPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.MAN_REQ, (payload, context) ->
                context.server().execute(() -> handleConnect(payload, context.player())));
        ServerPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.DELETE_REQ, (payload, context) ->
                context.server().execute(() -> handleDelete(payload, context.player())));
        ServerPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.SEARCH_REQ, (payload, context) ->
                handleSearch(payload, context.player(), context.server()));
    }

    private static void handleSnapshot(MapNetworkPayloads.MapRequestRectPayload payload, ServerPlayer player,
                                       MinecraftServer server) {
        if (!MapAccessService.canOpenMap(player)) {
            server.execute(() -> syncMapAccess(player));
            return;
        }
        var level = player.serverLevel();
        if (!level.dimension().location().equals(payload.dimension()) || !validMapRequest(payload)) {
            sendEmptySnapshotResponse(server, player, payload);
            return;
        }
        var request = tryBeginMapRequest(player.getUUID());
        if (request == null) {
            sendEmptySnapshotResponse(server, player, payload);
            return;
        }
        long epoch = ThreadPoolManager.currentEpoch();
        boolean multipart = ServerPlayNetworking.canSend(player, MapNetworkPayloads.PART);
        try {
            // 退出世界会取消读取任务，完成回调仍须释放本次占用的名额。
            ThreadPoolManager.supplyAsync(ThreadPoolManager.TaskRole.MAP_READ, () -> {
                        if (!ThreadPoolManager.isEpoch(epoch)) return null;
                        var response = new MapNetworkPayloads.MapSnapshotPayload(payload.requestSeq(), payload.dimension(),
                                payload.phase(), payload.responseIndex(), buildSnapshot(level, payload));
                        return MapNetworkPayloads.snapshotPackets(response, multipart);
                    }).whenComplete((packets, failure) -> {
                        finishMapRequest(request);
                        if (!ThreadPoolManager.isEpoch(epoch)) return;
                        if (failure != null) {
                            LOGGER.warn("【地图道路快照请求失败】 RoadWeaver map snapshot request failed", failure);
                            sendEmptySnapshotResponse(server, player, payload);
                            return;
                        }
                        if (packets == null) return;
                        server.execute(() -> {
                            if (!canReply(player, level, epoch) || player.hasDisconnected()) return;
                            for (var packet : packets) ServerPlayNetworking.send(player, packet);
                        });
                    });
        } catch (RuntimeException submissionFailure) {
            finishMapRequest(request);
            if (ThreadPoolManager.isEpoch(epoch)) {
                LOGGER.warn("【地图道路快照请求提交失败】 RoadWeaver could not submit a map snapshot request", submissionFailure);
                sendEmptySnapshotResponse(server, player, payload);
            }
        }
    }

    private static MapSnapshot buildSnapshot(ServerLevel level, MapNetworkPayloads.MapRequestRectPayload payload) {
        int minX = payload.minX(), minZ = payload.minZ(), maxX = payload.maxX(), maxZ = payload.maxZ();
        return switch (payload.phase()) {
            case STRUCTURES -> MapDataCollector.buildStructuresSnapshot(level, minX, minZ, maxX, maxZ);
            case ROADS -> MapDataCollector.buildRoadsSnapshot(level, minX, minZ, maxX, maxZ);
            case CONNECTIONS -> MapDataCollector.buildConnectionsSnapshot(level, minX, minZ, maxX, maxZ);
        };
    }

    private static void handleConnect(MapNetworkPayloads.MapManualConnectPayload payload, ServerPlayer player) {
        if (!player.hasPermissions(2)) {
            player.displayClientMessage(Component.translatable("gui.roadweaver.map.manual_connect.denied"), true);
            return;
        }
        if (!Level.OVERWORLD.equals(player.serverLevel().dimension())) return;
        RoadNetworkApi.ensureConnection(player.serverLevel(), payload.from(), payload.to());
    }

    private static void handleDelete(MapNetworkPayloads.MapDeleteConnectionPayload payload, ServerPlayer player) {
        if (!player.hasPermissions(2)) {
            player.displayClientMessage(Component.translatable("gui.roadweaver.map.delete_connection.denied"), true);
            return;
        }
        if (!Level.OVERWORLD.equals(player.serverLevel().dimension())) return;
        var result = ConnectionDeletionService.delete(player.serverLevel(), payload.from(), payload.to());
        String key = switch (result) {
            case DELETED -> "gui.roadweaver.map.delete_connection.deleted";
            case COMPLETED_PROTECTED -> "gui.roadweaver.map.delete_connection.completed_protected";
            case NOT_FOUND -> "gui.roadweaver.map.delete_connection.not_found";
            case INVALID -> "gui.roadweaver.map.delete_connection.invalid";
        };
        player.displayClientMessage(Component.translatable(key), true);
    }

    private static void handleSearch(MapNetworkPayloads.MapSearchRequestPayload payload, ServerPlayer player,
                                     MinecraftServer server) {
        var level = player.serverLevel();
        UUID playerId = player.getUUID();
        if (!MapAccessService.canOpenMap(player) || !level.dimension().location().equals(payload.dimension())
                || !MapStructureSearchService.tryBeginRequest(playerId)) {
            sendSearchFailure(server, player, payload);
            return;
        }
        long epoch = ThreadPoolManager.currentEpoch();
        try {
            ThreadPoolManager.<List<MapSearchResult>>supplyAsync(ThreadPoolManager.TaskRole.MAP_READ,
                            () -> ThreadPoolManager.isEpoch(epoch)
                                    ? MapStructureSearchService.search(level, payload.query()) : List.of())
                    .whenComplete((results, failure) -> {
                        MapStructureSearchService.finishRequest(playerId);
                        var reply = new MapNetworkPayloads.MapSearchResponsePayload(payload.requestSeq(),
                                payload.dimension(), failure == null, failure == null ? results : List.of());
                        server.execute(() -> {
                            if (canReply(player, level, epoch)) ServerPlayNetworking.send(player, reply);
                        });
                    });
        } catch (RuntimeException submissionFailure) {
            MapStructureSearchService.finishRequest(playerId);
            sendSearchFailure(server, player, payload);
        }
    }

    private static void sendSearchFailure(MinecraftServer server, ServerPlayer player,
                                          MapNetworkPayloads.MapSearchRequestPayload payload) {
        server.execute(() -> ServerPlayNetworking.send(player, new MapNetworkPayloads.MapSearchResponsePayload(
                payload.requestSeq(), payload.dimension(), false, List.of())));
    }

    /** 后台结果转回服务端线程后，再核对任务代次、玩家和原世界。 */
    private static boolean canReply(ServerPlayer player, ServerLevel level, long epoch) {
        return ThreadPoolManager.isEpoch(epoch) && !player.isRemoved() && player.serverLevel() == level;
    }

    private static void handleTeleport(MapNetworkPayloads.MapTeleportPayload payload,
                                       ServerPlayer player,
                                       MinecraftServer server) {
        if (!player.isCreative() && !player.hasPermissions(2)) {
            ServerPlayNetworking.send(player, new MapNetworkPayloads.MapTeleportAckPayload(false, 0, 0, 0));
            return;
        }

        var level = player.serverLevel();
        long epoch = ThreadPoolManager.currentEpoch();
        int x = payload.x();
        int z = payload.z();
        level.getChunkSource().getChunkFuture(x >> 4, z >> 4, ChunkStatus.FULL, true)
                .whenComplete((ignored, failure) -> server.execute(() -> {
                    if (!canReply(player, level, epoch) || player.hasDisconnected()) return;
                    if (failure != null) {
                        ServerPlayNetworking.send(player, new MapNetworkPayloads.MapTeleportAckPayload(false, 0, 0, 0));
                        return;
                    }
                    int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
                    y = y <= level.getMinBuildHeight() ? level.getSeaLevel() + 1 : y + 1;
                    player.teleportTo(level, x + 0.5, y, z + 0.5, player.getYRot(), player.getXRot());
                    ServerPlayNetworking.send(player, new MapNetworkPayloads.MapTeleportAckPayload(true, x, y, z));
                }));
    }

    private static boolean validMapRequest(MapNetworkPayloads.MapRequestRectPayload payload) {
        if (payload == null || payload.phase() == null || payload.dimension() == null
                || payload.responseIndex() < 0
                || payload.responseIndex() > MAX_MAP_RESPONSE_INDEX
                || payload.maxX() < payload.minX()
                || payload.maxZ() < payload.minZ()) return false;
        long spanX = (long) payload.maxX() - payload.minX() + 1L;
        long spanZ = (long) payload.maxZ() - payload.minZ() + 1L;
        return spanX > 0L && spanZ > 0L
                && spanX <= MAX_MAP_REQUEST_SPAN_BLOCKS
                && spanZ <= MAX_MAP_REQUEST_SPAN_BLOCKS
                && spanX <= MAX_MAP_REQUEST_AREA_BLOCKS / spanZ;
    }

    private static void sendEmptySnapshotResponse(
            MinecraftServer server,
            ServerPlayer player,
            MapNetworkPayloads.MapRequestRectPayload payload) {
        if (server == null || player == null || payload == null) return;
        server.execute(() -> {
            if (!player.isRemoved() && !player.hasDisconnected()) {
                ServerPlayNetworking.send(player, new MapNetworkPayloads.MapSnapshotPayload(
                        payload.requestSeq(), payload.dimension(), payload.phase(), payload.responseIndex(),
                        MapSnapshot.empty()));
            }
        });
    }

    /** 同一玩家跨世界复用标识，每次请求按实例归还，避免旧回调扣减新世界的名额。 */
    static final class SnapshotRequest {
        private final UUID playerId;

        private SnapshotRequest(UUID playerId) {
            this.playerId = playerId;
        }
    }

    static synchronized SnapshotRequest tryBeginMapRequest(UUID playerId) {
        if (playerId == null) return null;
        var active = IN_FLIGHT_MAP_REQUESTS.computeIfAbsent(playerId, ignored -> new HashSet<>());
        if (active.size() >= MAX_IN_FLIGHT_MAP_REQUESTS_PER_PLAYER) return null;
        var request = new SnapshotRequest(playerId);
        active.add(request);
        return request;
    }

    static synchronized void finishMapRequest(SnapshotRequest request) {
        var active = IN_FLIGHT_MAP_REQUESTS.get(request.playerId);
        if (active != null && active.remove(request) && active.isEmpty()) {
            IN_FLIGHT_MAP_REQUESTS.remove(request.playerId);
        }
    }

    /** 同 tick 的并发拒建合并成一条消息。通知所有在线玩家，切回主世界也要重新取道路。 */
    public static void flushConstructionGapChanges(ServerLevel overworld) {
        long revision = net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.constructionGapRevision(overworld);
        if (lastGapRevision == revision) return;
        lastGapRevision = revision;
        var payload = new MapNetworkPayloads.MapRoadsChangedPayload(overworld.dimension().location());
        for (ServerPlayer player : overworld.getServer().getPlayerList().getPlayers()) {
            if (ServerPlayNetworking.canSend(player, MapNetworkPayloads.ROADS_CHANGED)) {
                ServerPlayNetworking.send(player, payload);
            }
        }
    }

    public static void broadcastPatch(ServerPlayer player, ResourceLocation dimensionId, MapSnapshotPatch patch) {
        if (player != null) broadcastPatch(List.of(player), dimensionId, patch);
    }

    /** 同一维度按新旧通道各拆一次，复用不可变载荷，避免在服务端线程为每位玩家重扫整批道路。 */
    static void broadcastPatch(List<ServerPlayer> players, ResourceLocation dimensionId, MapSnapshotPatch patch) {
        if (players.isEmpty() || dimensionId == null || patch == null || patch.isEmpty()) return;
        var byChannel = new HashMap<Boolean, List<CustomPacketPayload>>();
        for (var player : players) {
            boolean multipart = ServerPlayNetworking.canSend(player, MapNetworkPayloads.PART);
            var packets = byChannel.computeIfAbsent(multipart,
                    supported -> MapNetworkPayloads.patchPackets(dimensionId, patch, supported));
            for (var packet : packets) ServerPlayNetworking.send(player, packet);
        }
    }

    public static void syncMapWorld(ServerPlayer player) {
        // 单人房主直接使用本地存档；对局域网来客和独立服务端玩家只同步周目标识。
        if (player.server.isSingleplayerOwner(player.getGameProfile())
                || !ServerPlayNetworking.canSend(player, MapNetworkPayloads.MAP_WORLD_ID)) return;
        try {
            var root = player.server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
            var id = net.shiroha233.roadweaver.map.MapNotesScope.worldId(root);
            ServerPlayNetworking.send(player, new MapNetworkPayloads.MapWorldIdPayload(id));
        } catch (java.io.IOException | IllegalArgumentException failure) {
            LOGGER.error("读取存档的地图周目标识失败，本次联机无法保存私人笔记", failure);
        }
    }

    public static void syncMapAccess(ServerPlayer player) {
        if (player != null) {
            ServerPlayNetworking.send(player, new MapNetworkPayloads.MapAccessSyncPayload(MapAccessService.canOpenMap(player)));
        }
    }
}
