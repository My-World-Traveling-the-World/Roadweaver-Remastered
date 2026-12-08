/* 文件职责：在Fabric映射运行时验证植被查询的普通异常、取消与致命错误。 */
package net.shiroha233.roadweaver.worldgen.fabric;

import java.lang.reflect.Proxy;
import java.util.concurrent.CancellationException;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.WorldGenLevel;

public class VegetationRoadGuardGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE)
    public void ordinaryWorldLookupFailureContinuesTheFeature(GameTestHelper helper) {
        helper.assertTrue(!VegetationRoadGuard.isOnRoad(world(new IllegalStateException("世界暂不可读")), BlockPos.ZERO),
                "普通查询失败继续原特征");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void cancellationAndFatalWorldFailuresPropagate(GameTestHelper helper) {
        for (var expected : java.util.List.of(new CancellationException("取消世界查询"),
                new AssertionError("世界读取致命错误"))) {
            Throwable actual = null;
            try {
                VegetationRoadGuard.isOnRoad(world(expected), BlockPos.ZERO);
            } catch (Throwable failure) {
                actual = failure;
            }
            helper.assertTrue(actual == expected, "取消与致命错误必须保留原始实例");
        }
        helper.succeed();
    }

    private static WorldGenLevel world(Throwable failure) {
        return (WorldGenLevel) Proxy.newProxyInstance(VegetationRoadGuardGameTest.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, arguments) -> { throw failure; });
    }
}
