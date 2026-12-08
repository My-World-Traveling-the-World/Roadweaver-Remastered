/* 文件职责：客户端网络桥的 Fabric 实现。 */
package net.shiroha233.roadweaver.client.network.fabric;

import net.minecraft.resources.ResourceLocation;
import net.shiroha233.roadweaver.map.snapshot.MapLoadPhase;

/**
 * Fabric 平台网络桥接实现
 */
public final class ClientNetBridgeImpl {
    private ClientNetBridgeImpl() {}

    public static void requestSnapshot(int requestSeq,
                                       ResourceLocation dimensionId,
                                       MapLoadPhase phase,
                                       int responseIndex,
                                       int minX,
                                       int minZ,
                                       int maxX,
                                       int maxZ) {
        net.shiroha233.roadweaver.client.network.fabric.MapClientNetworkFabric.requestSnapshot(requestSeq, dimensionId, phase, responseIndex, minX, minZ, maxX, maxZ);
    }

    public static void requestTeleport(int x, int y, int z) {
        net.shiroha233.roadweaver.client.network.fabric.MapClientNetworkFabric.requestTeleport(x, y, z);
    }

    public static void requestManualConnect(int ax, int az, int bx, int bz) {
        net.shiroha233.roadweaver.client.network.fabric.MapClientNetworkFabric.requestManualConnect(ax, az, bx, bz);
    }

    public static void requestDeleteConnection(int ax, int az, int bx, int bz) {
        net.shiroha233.roadweaver.client.network.fabric.MapClientNetworkFabric.requestDeleteConnection(ax, az, bx, bz);
    }

    public static void requestSearch(int requestSeq, ResourceLocation dimensionId, String query) {
        net.shiroha233.roadweaver.client.network.fabric.MapClientNetworkFabric.requestSearch(requestSeq, dimensionId, query);
    }
}
