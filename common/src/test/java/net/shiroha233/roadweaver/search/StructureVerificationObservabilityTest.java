/* 文件职责：钉住「结构验证整批全放行」必须常驻可观测，而不是只在调试开关下可见。 */
package net.shiroha233.roadweaver.search;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 核对整批放行的日志与计数约定。文本守卫覆盖源码约定，计数器行为另行执行。 */
class StructureVerificationObservabilityTest {

    private static String source() throws IOException {
        return source(Path.of("").toAbsolutePath());
    }

    private static String source(Path dir) throws IOException {
        Path start = dir;
        for (int i = 0; i < 6 && dir != null; i++) {
            Path cand = dir.resolve("common").resolve("src").resolve("main").resolve("java")
                    .resolve("net").resolve("shiroha233").resolve("roadweaver")
                    .resolve("search").resolve("StructureIndexService.java");
            if (Files.isRegularFile(cand)) {
                return Files.readString(cand, StandardCharsets.UTF_8);
            }
            dir = dir.getParent();
        }
        throw new AssertionError("无法定位结构验证源码，测试未执行实际检查，起点为 " + start);
    }

    @Test
    void 缺少源码时必须报告测试失败() {
        Path isolated = Path.of("unavailable/source/tree/with/more/than/six/parents").toAbsolutePath();
        assertThrows(AssertionError.class, () -> source(isolated));
    }

    @Test
    void 全放行统计必须常驻不受调试开关控制() throws IOException {
        String src = source();
        int inc = src.indexOf("FULL_PASS_BATCHES.incrementAndGet()");
        assertTrue(inc > 0,
                "「整批全放行」的统计必须存在 —— 否则验证失效在默认配置下完全不可见");

        int returnOut = src.indexOf("return out;", inc);
        assertTrue(returnOut > inc,
                "统计必须在 return out 之前执行，否则永远走不到");

        // 此处只核对专属日志文本，实际条件分支是否可达仍需生产入口验证。
        int warnAt = src.indexOf("let every predicted structure through");
        assertTrue(warnAt > 0,
                "必须有一条不依赖 CACHE_DEBUG 的提醒日志 —— "
                        + "否则「验证失效」在默认配置下仍然完全不可见");
        assertTrue(src.contains("LOGGER.warn(\"RoadWeaver structure verification let every predicted structure through"),
                "这条提醒必须是 warn 级且带独立文案，便于真机 grep");
    }

    @Test
    void 计数访问器存在且可重置() {
        StructureIndexService.resetFullPassBatchCount();
        assertEquals(0, StructureIndexService.fullPassBatchCount(), "重置后应为 0");

        long n = StructureIndexService.fullPassBatchCount();
        assertTrue(n >= 0, "计数必须可读且非负，实际 " + n);
    }

    @Test
    void 判定逻辑不得被这个计数器改变() throws IOException {
        String src = source();
        // 计数器只允许以 incrementAndGet / get / set 的形式出现，
        // 不允许被读进任何条件分支去改变返回结果。
        assertTrue(!src.contains("if (FULL_PASS_BATCHES.get()"),
                "这个计数器是纯取证，不得参与任何决策 —— "
                        + "「整批全放行」本身不是错误，拿它去拦截会误伤正常世界");
        assertTrue(!src.contains("fullPassBatchCount() >"),
                "同上：访问器只能用于读数，不能进条件判断");
    }
}
