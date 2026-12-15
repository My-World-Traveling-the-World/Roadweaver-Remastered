/* 文件职责：服务端地图补丁桥的 Fabric 实现。 */
package net.shiroha233.roadweaver.network.fabric;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.map.permission.MapAccessService;
import net.shiroha233.roadweaver.map.snapshot.MapSnapshotPatch;

/**
 * Fabric 服务端地图 patch 推送桥接实现。
 */
public final class ServerMapPatchBridgeImpl {
    private ServerMapPatchBridgeImpl() {}

    public static void broadcast(ServerLevel level, ResourceLocation dimensionId, MapSnapshotPatch patch) {
        if (level == null || dimensionId == null || patch == null || patch.isEmpty()) return;
        // 玩家短暂离开主世界时，仍需更新其已加载的主世界地图。
        var viewers = level.getServer().getPlayerList().getPlayers().stream()
                .filter(MapAccessService::canOpenMap).toList();
        MapNetworkFabric.broadcastPatch(viewers, dimensionId, patch);
    }
}
