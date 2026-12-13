/* 文件职责：注册地图客户端接收器并发送玩家请求。 */
package net.shiroha233.roadweaver.client.network.fabric;

import net.minecraft.network.chat.Component;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.client.map.ClientMapAccessGuard;
import net.shiroha233.roadweaver.client.map.RoadMapScreen;
import net.shiroha233.roadweaver.client.map.data.MapSnapshotCache;
import net.shiroha233.roadweaver.map.snapshot.MapLoadPhase;
import net.shiroha233.roadweaver.network.MapNetworkPayloads;
import net.shiroha233.roadweaver.network.fabric.MapNetworkFabric;

/** 客户端网络操作由客户端初始化入口调用，公共载荷注册由两端共用。 */
public final class MapClientNetworkFabric {
    private MapClientNetworkFabric() {}

    public static void registerClientReceivers() {
        MapNetworkFabric.registerPayloadTypes();

        ClientPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.SNAP, (payload, context) ->
                context.client().execute(() -> {
                    if (context.client().screen instanceof RoadMapScreen screen) {
                        screen.acceptSnapshotPart(payload.requestSeq(), payload.dimension(), payload.phase(), payload.responseIndex(), payload.snapshot());
                    }
                })
        );

        ClientPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.PATCH, (payload, context) -> {
            var player = context.player();
            context.client().execute(() -> {
                if (context.client().player == player) applyPatch(context, payload);
            });
        });

        ClientPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.PART, (payload, context) -> {
            var player = context.player();
            context.client().execute(() -> {
                if (context.client().player != player) return;
                if (payload.phase() != null) {
                    if (context.client().screen instanceof RoadMapScreen screen) {
                        screen.acceptSnapshotFragment(payload.requestSeq(), payload.dimension(), payload.phase(),
                                payload.responseIndex(), payload.part());
                    }
                    return;
                }
                var patch = MapSnapshotCache.store(payload.dimension()).assemblePatch(payload.part());
                if (patch != null) applyPatch(context, new MapNetworkPayloads.MapPatchPayload(payload.dimension(), patch));
            });
        });

        ClientPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.ROADS_CHANGED,
                (payload, context) -> context.client().execute(() -> {
                    if (context.client().screen instanceof RoadMapScreen screen) {
                        screen.acceptRoadsChanged(payload.dimension());
                    } else {
                        MapSnapshotCache.clearRoadLayer(payload.dimension());
                    }
                }));

        ClientPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.TP_ACK, (payload, context) ->
                context.client().execute(() -> {
                    if (context.player() == null) return;
                    if (payload.success()) {
                        context.player().displayClientMessage(
                                Component.translatable("gui.roadweaver.map.teleport.success_pos", payload.x(), payload.y(), payload.z()), true);
                    } else {
                        context.player().displayClientMessage(Component.translatable("gui.roadweaver.map.teleport.denied"), true);
                    }
                })
        );

        ClientPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.MAP_WORLD_ID, (payload, context) -> {
            var player = context.player();
            var mc = context.client();
            mc.execute(() -> {
                // 离开的服务器可能还有回调排队；只有原玩家会话能选定自己的笔记目录。
                if (mc.player != player || mc.getSingleplayerServer() != null || mc.getCurrentServer() == null) return;
                net.shiroha233.roadweaver.client.map.data.ClientMapNotes.open(
                        net.shiroha233.roadweaver.client.map.data.MapDataStorage.remote(mc.gameDirectory.toPath(),
                                mc.getCurrentServer().ip, payload.id(), player.getUUID()));
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.ACCESS_SYNC, (payload, context) ->
                context.client().execute(() -> ClientMapAccessGuard.applyServerState(context.client(), payload.allowed()))
        );

        ClientPlayNetworking.registerGlobalReceiver(MapNetworkPayloads.SEARCH_RESP, (payload, context) ->
                context.client().execute(() -> {
                    if (context.client().screen instanceof RoadMapScreen screen) {
                        screen.acceptSearchResults(payload.requestSeq(), payload.dimension(), payload.success(), payload.results());
                    }
                })
        );
    }

    private static void applyPatch(ClientPlayNetworking.Context context, MapNetworkPayloads.MapPatchPayload payload) {
        if (context.client().screen instanceof RoadMapScreen screen) {
            screen.acceptPatch(payload.dimension(), payload.patch());
        } else {
            MapSnapshotCache.applyPatch(payload.dimension(), payload.patch());
        }
    }

    public static void requestSnapshot(int requestSeq,
                                       ResourceLocation dimensionId,
                                       MapLoadPhase phase,
                                       int responseIndex,
                                       int minX,
                                       int minZ,
                                       int maxX,
                                       int maxZ) {
        ClientPlayNetworking.send(new MapNetworkPayloads.MapRequestRectPayload(
                requestSeq, dimensionId, phase, responseIndex, minX, minZ, maxX, maxZ));
    }

    public static void requestTeleport(int x, int y, int z) {
        ClientPlayNetworking.send(new MapNetworkPayloads.MapTeleportPayload(x, y, z));
    }

    public static void requestManualConnect(int ax, int az, int bx, int bz) {
        ClientPlayNetworking.send(new MapNetworkPayloads.MapManualConnectPayload(
                new BlockPos(ax, 0, az), new BlockPos(bx, 0, bz)));
    }

    public static void requestDeleteConnection(int ax, int az, int bx, int bz) {
        ClientPlayNetworking.send(new MapNetworkPayloads.MapDeleteConnectionPayload(
                new BlockPos(ax, 0, az), new BlockPos(bx, 0, bz)));
    }

    public static void requestSearch(int requestSeq, ResourceLocation dimensionId, String query) {
        ClientPlayNetworking.send(new MapNetworkPayloads.MapSearchRequestPayload(requestSeq, dimensionId, query));
    }

}
