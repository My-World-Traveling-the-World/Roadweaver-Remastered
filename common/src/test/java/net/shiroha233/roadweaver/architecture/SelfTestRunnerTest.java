/* 文件职责：把全仓 32 个「只有 main 的手写自测」接进 JUnit 回归 —— 它们此前从未被自动执行。 */
package net.shiroha233.roadweaver.architecture;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 把保留main入口的手写自测接入JUnit聚合。逐类迁移到JUnit后同步移出SELF_TESTS，避免重复或漏跑。
 */
class SelfTestRunnerTest {

    /**
     * 需要接入的手写自测类（全限定名，穷举）。
     *
     * <p>新增此类自测时请一并登记，否则它又会变回「永远不跑」。
     * 判断口径：<b>测试目录下、有 {@code main}、没有 {@code @Test}/{@code @ParameterizedTest}</b>。
     * 有意排除两类：`RoadJUnitRegressionSuite`（套件入口本身）与
     * `tuning.RoadCenterlineAudit`（543 行的离线审计工具，不是断言式自测）。</p>
     */
    private static final String[] SELF_TESTS = {
            "net.shiroha233.roadweaver.pathfinding.WaterOnlyBridgePolicyTest",
            "net.shiroha233.roadweaver.pathfinding.sampling.opencl.CoarseLaneCountBoundaryTest",
            "net.shiroha233.roadweaver.pathlogic.grade.EndpointLockSimulationTest",
            "net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafetyPolicyTest",
            "net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceServiceTest",
            "net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidatorTest",
            "net.shiroha233.roadweaver.pathlogic.validation.RoadTopologyWaterSimulationTest",
            "net.shiroha233.roadweaver.pathlogic.validation.RoadWholeFlowSimulationTest",
            "net.shiroha233.roadweaver.persistence.files.CheckpointCacheTest",
            "net.shiroha233.roadweaver.persistence.files.IoDegradedReadOnlyChainTest",
            "net.shiroha233.roadweaver.persistence.files.IoNotCorruptionTest",
            "net.shiroha233.roadweaver.planning.ConnectionFallbackPolicyTest",
            "net.shiroha233.roadweaver.planning.path.PlannedReuseMatchTest",
            "net.shiroha233.roadweaver.planning.terrain.StructureClusterWindowTest",
            "net.shiroha233.roadweaver.postprocess.ParallelCorridorHeadingTest",
            "net.shiroha233.roadweaver.postprocess.ParallelCorridorReuseAuditTest",
            "net.shiroha233.roadweaver.postprocess.SavedEndpoint528SimulationTest",
            "net.shiroha233.roadweaver.postprocess.TunnelJunctionGradeSimulationTest",
            "net.shiroha233.roadweaver.route.AuditFixRegressionTest",
            "net.shiroha233.roadweaver.route.PlayerRoutePendingCountTest",
            "net.shiroha233.roadweaver.route.RouteAuditRound3Test",
            "net.shiroha233.roadweaver.route.RouteBuildProgressTest",
            "net.shiroha233.roadweaver.route.RouteCodecTest",
            "net.shiroha233.roadweaver.route.RoutePreloadCallSiteGuardTest",
            "net.shiroha233.roadweaver.route.RoutePreloadFallbackGuardTest",
            "net.shiroha233.roadweaver.route.RoutePreloadTimingTest",
            "net.shiroha233.roadweaver.route.RouteRoadDataPatcherTest",
            "net.shiroha233.roadweaver.route.RouteSegmentMapperTest",
            "net.shiroha233.roadweaver.route.RouteSmootherTest",
            "net.shiroha233.roadweaver.runtime.ChunkyPreheatFixRegressionTest",
            "net.shiroha233.roadweaver.runtime.PreflightExemptionGuardTest",
            "net.shiroha233.roadweaver.runtime.StartupHardwareProfileSmokeTest",
    };

    /**
     * 统一做一次 MC 引导。
     *
     * <p>32 个自测里大约一半的 {@code main} 自己做了
     * {@code SharedConstants.tryDetectVersion()} + {@code Bootstrap.bootStrap()}，
     * 另一半没做 —— 它们在手写环境里是「先跑别的自测顺带把引导做了」才能work。
     * 这里统一引导一次，让两类都能独立跑；两步都是幂等的，重复调用无害。
     * <b>顺序不能反</b>：只调 {@code bootStrap()} 会在 {@code Util.doFetchChoiceType} 抛
     * {@code ExceptionInInitializerError}。</p>
     */
    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void 名单里的每个自测类都必须存在且有main() {
        for (String fqcn : SELF_TESTS) {
            try {
                Class<?> type = Class.forName(fqcn);
                Method main = type.getMethod("main", String[].class);
                assertTrue(Modifier.isStatic(main.getModifiers()),
                        fqcn + " 的 main 必须是 static");
            } catch (ClassNotFoundException e) {
                fail("自测类不存在：" + fqcn + "（改名后请同步本名单）");
            } catch (NoSuchMethodException e) {
                fail(fqcn + " 没有 main(String[]) —— 若它已改写成 JUnit，请从 SELF_TESTS 删掉");
            }
        }
    }

    /**
     * 逐个执行自测；任何一个失败都会让整个测试红并指出是哪个类。
     *
     * <p>一次跑完全部而不是「失败即停」—— 这样一轮就能看到<b>所有</b>坏掉的自测，
     * 不至于修一个跑一次。</p>
     */
    @Test
    void 全部自测都必须通过() {
        StringBuilder failures = new StringBuilder();
        StringBuilder skippedNames = new StringBuilder();
        int passed = 0;
        int skipped = 0;
        for (String fqcn : SELF_TESTS) {
            try {
                Class<?> type = Class.forName(fqcn);
                Method main = type.getMethod("main", String[].class);
                // 2026-11-15：捕获 stdout 有两个目的 ——
                //   ① 32 个自测会打印大量诊断文本，全量回归里是纯噪音；
                //   ② 更重要的：有几个自测是**条件性**的（缺夹具就打印 SKIP 并正常退出），
                //      如果不区分，它们会被算作「通过」⇒ **虚报覆盖率**。
                //      这里把它们单独数出来，让「名义覆盖」在报告里显形。
                java.io.PrintStream original = System.out;
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                String out;
                try {
                    System.setOut(new java.io.PrintStream(buf, true, java.nio.charset.StandardCharsets.UTF_8));
                    main.invoke(null, (Object) new String[0]);
                } finally {
                    System.setOut(original);
                    out = buf.toString(java.nio.charset.StandardCharsets.UTF_8);
                }
                if (out.contains("SKIP") || out.contains("skipped")) {
                    skipped++;
                    skippedNames.append("\n  ").append(fqcn);
                } else {
                    passed++;
                }
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                failures.append("\n  ").append(fqcn).append(" → ").append(cause);
            } catch (Throwable t) {
                failures.append("\n  ").append(fqcn).append(" → 调用失败 ").append(t);
            }
        }
        if (failures.length() > 0) {
            fail("手写自测有失败（" + passed + " 真通过 / " + skipped + " 跳过 / "
                    + SELF_TESTS.length + " 总数）：" + failures);
        }
        if (skipped > 0) {
            // 用 System.out 而不是 fail：条件跳过是设计如此（缺存档不能把回归弄红），
            // 但必须让人看见「有多少覆盖是名义上的」。
            System.out.println("[SELFTEST] " + skipped + "/" + SELF_TESTS.length
                    + " 个自测因缺夹具而跳过（覆盖是名义上的）：" + skippedNames);
        }
        assertTrue(passed > 0, "至少要有一个真通过的自测，实际 " + passed);
    }
}