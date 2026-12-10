package net.shiroha233.roadweaver.api;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 保留历史兼容入口的形状。关联模组现已使用独立API，当前接线由API契约测试核对。 */
class ExternalReflectionContractTest {

    /**
     * tanshugetrees 现在用的标准 API 入口。
     *
     * <p>改造前它反射的是 {@code features.path.pathlogic.core.HugeTreeReservation} ——
     * 那个旧 FQN 已在 tanshugetrees 改用 {@code StructureReservationApi} 之后
     * <b>整体删除</b>。本测试改为钉住「标准 API 入口必须存在」，
     * 并额外断言旧 FQN <b>确实已经不在了</b>（防止有人把它当兼容壳又加回来）。</p>
     */
    private static final String TANSHUGETREES_TARGET =
            "net.shiroha233.roadweaver.api.incoming.StructureReservationApi";

    /** 已被删除的旧反射目标：不应再出现。 */
    private static final String RETIRED_TANSHUGETREES_TARGET =
            "net.shiroha233.roadweaver.features.path.pathlogic.core.HugeTreeReservation";

    /** 历史内部目标保留形状，当前关联模组经标准 API 订阅生命周期。 */
    private static final String INITIAL_GEN_TARGET =
            "net.shiroha233.roadweaver.generation.InitialGenManager";

    /** 历史就绪查询入口，当前 chunky-autogen 经 PlanningReadinessApi 调用后端。 */
    private static final String READINESS_INDEX_TARGET =
            "net.shiroha233.roadweaver.planning.RoadPlanningReadinessIndex";

    @Test
    void tanshugetreesReflectionTargetStillExists() {
        Class<?> type = assertDoesNotThrow(() -> Class.forName(TANSHUGETREES_TARGET),
                "巨树预留的标准API入口必须可加载");
        assertNotNull(type);
    }

    @Test
    void tanshugetreesReserveSignatureStillMatches() {
        assertDoesNotThrow(() -> {
            Class<?> type = Class.forName(TANSHUGETREES_TARGET);
            var method = type.getMethod("reserve",
                    ServerLevel.class, String.class, BlockPos.class, int[].class, int.class);
            // 标准 API 用 boolean 回报是否登记成功（原来反射调的是 void，调用方无从知道）。
            assertEquals(boolean.class, method.getReturnType());
            assertEquals(5, method.getParameterCount());
        }, "StructureReservationApi.reserve 的签名必须保持 (ServerLevel, String, BlockPos, int[], int) -> boolean");
    }

    @Test
    void retiredReflectionTargetIsReallyGone() {
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName(RETIRED_TANSHUGETREES_TARGET),
                "旧反射目标必须已删除。若它又被加回来，说明有人在维持一条本该消失的兼容路径 —— "
                        + "那正是 api.interop 那次失败的形态。");
    }

    @Test
    void realReservationImplementationStillExists() {
        // 标准 API 背后的真身必须存在（api 只是门面）
        assertDoesNotThrow(() -> Class.forName(
                "net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation"));
    }

    @Test
    void mixinTargetsStillExist() {
        assertDoesNotThrow(() -> {
            var method = Class.forName(INITIAL_GEN_TARGET).getMethod("isActive");
            assertEquals(boolean.class, method.getReturnType());
            org.junit.jupiter.api.Assertions.assertTrue(java.lang.reflect.Modifier.isStatic(method.getModifiers()));
        });
    }

    @Test
    void chunkyAutogenReflectionTargetStillExists() {
        assertDoesNotThrow(() -> {
            var type = Class.forName(READINESS_INDEX_TARGET);
            for (String name : java.util.List.of("requestRegion", "regionState")) {
                var method = type.getMethod(name, Object.class, int.class, int.class);
                assertEquals(String.class, method.getReturnType());
                org.junit.jupiter.api.Assertions.assertTrue(java.lang.reflect.Modifier.isStatic(method.getModifiers()));
            }
            var api = net.shiroha233.roadweaver.api.incoming.PlanningReadinessApi.class;
            assertEquals(net.shiroha233.roadweaver.api.incoming.ReadinessState.class,
                    api.getMethod("requestRegion", ServerLevel.class, int.class, int.class).getReturnType());
            assertEquals(void.class, api.getMethod("setChunkyPreflightActive", boolean.class).getReturnType());
            assertEquals(boolean.class, net.shiroha233.roadweaver.api.incoming.PlanningLifecycleApi.class
                    .getMethod("addListener", net.shiroha233.roadweaver.api.incoming.PlanningLifecycleListener.class).getReturnType());
        });
    }
}
