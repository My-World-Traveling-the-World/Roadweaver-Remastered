/* 文件职责：守卫 gradle 里注册的测试入口都指向真实存在的类。 */
package net.shiroha233.roadweaver.architecture;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验独立JavaExec调试任务引用的真实类名。
 * 全量套件由RegressionRegistrationTest核对登记，手写自测由SelfTestRunnerTest调用。
 */
public final class GradleTestEntryTest {

    /** 相对 common 模块根。 */
    private static final Path BUILD_FILE = Paths.get("build.gradle");

    private static final Path TEST_SRC = Paths.get("src", "test", "java");

    private static final Path MAIN_SRC = Paths.get("src", "main", "java");

    /** registerMainRegression('任务名', '全限定类名') —— 允许换行与缩进。 */
    private static final Pattern REGISTERED = Pattern.compile(
            "registerMainRegression\\(\\s*'([^']+)'\\s*,\\s*'([\\w.]+)'\\s*\\)", Pattern.DOTALL);

    /** 任意单引号包裹的全限定类名（用于扫其它 register 形式）。 */
    private static final Pattern ANY_FQCN = Pattern.compile("'(net\\.shiroha233\\.roadweaver\\.[\\w.]+)'");

    @BeforeAll
    static void locate() {
        // ★ 2026-11-15（独立复核）：同 RegressionRegistrationTest，
        // 「找不到就跳过」会让守卫静默失效 —— 改成硬失败。
        assertTrue(Files.isRegularFile(BUILD_FILE),
                "找不到 " + BUILD_FILE.toAbsolutePath()
                        + " —— 本守卫需要读取 gradle 入口配置，找不到就无法校验。");
    }

    private static Path classFile(String fqcn) {
        String rel = fqcn.replace('.', java.io.File.separatorChar) + ".java";
        Path inTest = TEST_SRC.resolve(rel);
        if (Files.isRegularFile(inTest)) return inTest;
        Path inMain = MAIN_SRC.resolve(rel);
        if (Files.isRegularFile(inMain)) return inMain;
        return null;
    }

    @Test
    void 注册的测试类名必须都能解析到() throws IOException {
        String text = Files.readString(BUILD_FILE, StandardCharsets.UTF_8);

        List<String> dangling = new ArrayList<>();
        Matcher m = REGISTERED.matcher(text);
        int total = 0;
        while (m.find()) {
            total++;
            String task = m.group(1);
            String fqcn = m.group(2);
            if (classFile(fqcn) == null) {
                dangling.add(task + "  ->  " + fqcn);
            }
        }
        assertTrue(total > 0, "在 common/build.gradle 里没找到任何 registerMainRegression 注册");
        assertTrue(dangling.isEmpty(),
                "这些 gradle 测试任务的类名在源码里找不到 —— 任务会存在但跑不起来"
                        + "（ClassNotFoundException），于是这些 harness 里的断言永远不会执行：\n  "
                        + String.join("\n  ", dangling)
                        + "\n修法：把类名改成重制后的真实包名。多模块仓库的包会搬，"
                        + "写完请自己跑一次该任务确认它能通过。");
    }

    @Test
    void 构建脚本里引用的道路类都必须存在() throws IOException {
        String text = Files.readString(BUILD_FILE, StandardCharsets.UTF_8);
        List<String> dangling = new ArrayList<>();
        Matcher m = ANY_FQCN.matcher(text);
        while (m.find()) {
            String fqcn = m.group(1);
            if (classFile(fqcn) == null && !dangling.contains(fqcn)) {
                dangling.add(fqcn);
            }
        }
        assertTrue(dangling.isEmpty(),
                "common/build.gradle 里引用了不存在的道路类：\n  "
                        + String.join("\n  ", dangling));
    }
}