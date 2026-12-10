package net.shiroha233.roadweaver.route;

import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.StructureConnection;

/** 生产计数接收连接表与手绘登记判据，排队及生成中的连接共同参与优先级。 */
public final class PlayerRoutePendingCountTest {
    private PlayerRoutePendingCountTest() {}

    public static void main(String[] args) {
        for (var status : ConnectionStatus.values()) {
            var connection = new StructureConnection(BlockPos.ZERO, new BlockPos(20, 64, 0), status);
            int expected = status == ConnectionStatus.PLANNED || status == ConnectionStatus.GENERATING ? 1 : 0;
            require(RouteBuildProgress.countActivePlayerRouteConnections(List.of(connection), ignored -> true) == expected,
                    "连接状态计数错误 " + status);
            require(RouteBuildProgress.countActivePlayerRouteConnections(List.of(connection), ignored -> false) == 0,
                    "自动连接不得计入手绘优先级");
        }
        var queued = new StructureConnection(BlockPos.ZERO, new BlockPos(20, 64, 0));
        var building = new StructureConnection(BlockPos.ZERO, new BlockPos(40, 64, 0), ConnectionStatus.GENERATING);
        require(RouteBuildProgress.countActivePlayerRouteConnections(Arrays.asList(null, queued, building), ignored -> true) == 2,
                "暂停期间仍须按连接表计入排队和在建连接");
        require(RouteBuildProgress.countActivePlayerRouteConnections(null, ignored -> true) == 0, "空表应返回零");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
