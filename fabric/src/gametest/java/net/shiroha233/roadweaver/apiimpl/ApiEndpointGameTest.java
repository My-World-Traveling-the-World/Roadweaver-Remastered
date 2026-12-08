/* 文件职责：通过实际世界数据门面核对结构登记的自动接线开关。 */
package net.shiroha233.roadweaver.apiimpl;

import java.util.List;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.shiroha233.roadweaver.persistence.WorldDataProvider;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.planning.PlanningUtils;

public final class ApiEndpointGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE)
    public void automaticRegistrationPlansOnlyTheNearestExistingEndpoint(GameTestHelper helper) {
        var level = helper.getLevel();
        var provider = WorldDataProvider.getInstance();
        var previousLocations = provider.getStructureLocations(level);
        var previousConnections = provider.getStructureConnections(level);
        var start = new BlockPos(24130000, 64, -24130000);
        try {
            provider.setStructureConnections(level, List.of());
            ApiBackendImpl.INSTANCE.registerStructureEndpoint(level, start, "roadweaver:test_api", false);
            ApiBackendImpl.INSTANCE.registerStructureEndpoint(level, start.east(40), "roadweaver:test_api", false);
            helper.assertTrue(provider.getStructureConnections(level).isEmpty(), "关闭自动接线只登记端点");
            var third = start.east(44);
            ApiBackendImpl.INSTANCE.registerStructureEndpoint(level, third, "roadweaver:test_api", true);
            var planned = provider.getStructureConnections(level);
            helper.assertTrue(planned.size() == 1, "自动接线只新增一条最近连接");
            helper.assertTrue(PlanningUtils.topologyKey(planned.getFirst()).equals(
                    PlanningUtils.topologyKey(new StructureConnection(third, start.east(40)))),
                    "接到水平最近的已有端点，存储可规范化方向和高度 " + planned);
        } finally {
            provider.setStructureLocations(level, previousLocations);
            provider.setStructureConnections(level, previousConnections);
        }
        helper.succeed();
    }
}
