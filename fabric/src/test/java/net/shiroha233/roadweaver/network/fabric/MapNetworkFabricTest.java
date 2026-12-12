package net.shiroha233.roadweaver.network.fabric;

import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class MapNetworkFabricTest {
    @AfterEach
    void clearRequests() {
        MapNetworkFabric.clearRuntime();
    }

    @Test
    void delayedOrRepeatedCompletionsCannotReleaseAnotherSnapshot() {
        UUID player = UUID.randomUUID();
        var previousWorld = MapNetworkFabric.tryBeginMapRequest(player);
        MapNetworkFabric.clearRuntime();
        var current = MapNetworkFabric.tryBeginMapRequest(player);
        for (int i = 1; i < 24; i++) assertNotNull(MapNetworkFabric.tryBeginMapRequest(player));
        assertNull(MapNetworkFabric.tryBeginMapRequest(player));
        assertNotNull(MapNetworkFabric.tryBeginMapRequest(UUID.randomUUID()), "限额按玩家独立计算");
        MapNetworkFabric.finishMapRequest(previousWorld);
        assertNull(MapNetworkFabric.tryBeginMapRequest(player), "旧世界完成回调不能释放本轮名额");
        MapNetworkFabric.finishMapRequest(current);
        assertNotNull(MapNetworkFabric.tryBeginMapRequest(player));
        MapNetworkFabric.finishMapRequest(current);
        assertNull(MapNetworkFabric.tryBeginMapRequest(player), "同一请求只能归还一次");
    }
}
