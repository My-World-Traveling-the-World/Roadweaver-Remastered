package net.shiroha233.roadweaver.planning;

import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 覆盖共享端点复用的连接状态与接入半径，包含同批尚未完工但已有候选的连接。
 */
class EndpointReuseStatusTest {

    @Test
    void settledRoutesAreReusable() {
        assertTrue(ExistingRoadEndpointReuse.isReusableStatus(ConnectionStatus.COMPLETED));
        assertTrue(ExistingRoadEndpointReuse.isReusableStatus(ConnectionStatus.PROTECTED_GAP),
                "PROTECTED_GAP 是有路但穿村留缺口，路本体已存在，可以接");
    }

    @Test
    void sameBatchRoutesAreReusable() {
        // 0.9.082 的核心放宽：同批次并行生成的 PLANNED/GENERATING 也能被复用
        assertTrue(ExistingRoadEndpointReuse.isReusableStatus(ConnectionStatus.PLANNED),
                "并行生成时先完成规划的邻居还是 PLANNED，不放宽就永远看不到它");
        assertTrue(ExistingRoadEndpointReuse.isReusableStatus(ConnectionStatus.GENERATING));
    }

    @Test
    void failedOrFilteredRoutesAreNeverReusable() {
        assertFalse(ExistingRoadEndpointReuse.isReusableStatus(ConnectionStatus.FAILED),
                "失败的路没有本体，接上去就是断头路");
        assertFalse(ExistingRoadEndpointReuse.isReusableStatus(ConnectionStatus.FILTERED));
        assertFalse(ExistingRoadEndpointReuse.isReusableStatus(null));
    }

    @Test
    void approachRadiusCoversParallelPlanningDistance() {
        // 12 格是「路已建好只差几格接上」的口径；两条同时规划的路在村口相距几十格
        assertEquals(48, ExistingRoadEndpointReuse.APPROACH_THRESHOLD,
                "接入点搜索半径必须覆盖两条并行规划路的实际间距");
    }
}
