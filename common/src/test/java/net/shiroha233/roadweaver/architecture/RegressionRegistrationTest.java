/* 文件职责：回归套件完备性守卫 —— 每个带 @Test 的测试类都必须真的被跑。 */
package net.shiroha233.roadweaver.architecture;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 真实JUnit测试类必须登记到手工套件，识别方法注解而非文件名或文本。 */
public final class RegressionRegistrationTest {

    /** 回归套件（聚合器）的源码路径，相对 common 模块根。 */
    private static final Path SUITE = Paths.get("src", "test", "java",
            "net", "shiroha233", "roadweaver", "RoadJUnitRegressionSuite.java");

    private static final Path TEST_ROOT = Paths.get("src", "test", "java");

    private static final java.util.Set<String> TEST_ANNOTATIONS = java.util.Set.of(
            "Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate");

    @BeforeAll
    static void locate() {
        // ★ 2026-11-15（独立复核）：原来这里是 assumeTrue —— 找不到套件文件就
        // **跳过**。后果是这个守卫在套件被改名/移动后会「绿着失效」，
        // 而它的职责恰恰是防止测试类漏登记。所以改成硬失败：
        // 套件文件不存在 = 守卫本身失去意义，必须有人看见。
        assertTrue(Files.isRegularFile(SUITE),
                "找不到回归套件文件 " + SUITE.toAbsolutePath()
                        + " —— 本守卫依赖它，找不到就无法判定测试是否漏登记。"
                        + "若工作目录不是 common 模块，请修正测试运行配置，不要跳过。");
    }

    private static java.util.Set<String> registered() throws IOException {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        var compiler = java.util.Objects.requireNonNull(javax.tools.ToolProvider.getSystemJavaCompiler());
        try (var manager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var task = (com.sun.source.util.JavacTask) compiler.getTask(null, manager, null,
                    List.of("-proc:none"), null, manager.getJavaFileObjects(SUITE));
            for (var unit : task.parse()) new com.sun.source.util.TreeScanner<Void, Void>() {
                @Override public Void visitMethodInvocation(com.sun.source.tree.MethodInvocationTree call, Void unused) {
                    if ((call.getMethodSelect().toString().equals("DiscoverySelectors.selectClass")
                            || call.getMethodSelect().toString().equals("org.junit.platform.engine.discovery.DiscoverySelectors.selectClass"))
                            && call.getArguments().size() == 1
                            && call.getArguments().getFirst() instanceof com.sun.source.tree.LiteralTree literal
                            && literal.getValue() instanceof String name) out.add(name);
                    return super.visitMethodInvocation(call, unused);
                }
            }.scan(unit, null);
        }
        return out;
    }

    @Test
    void 带Test注解的测试类必须全部登记进回归套件() throws IOException {
        java.util.Set<String> registered = registered();
        assertTrue(registered.size() >= 100,
                "回归套件只登记了 " + registered.size() + " 个类，清单可能被清空了");

        List<String> missing = new ArrayList<>();
        var selfTests = SelfTestRunnerTest.registeredClasses();
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        org.junit.jupiter.api.Assertions.assertNotNull(compiler, "登记守卫需要JDK");
        try (var files = Files.walk(TEST_ROOT);
                var manager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var paths = files.filter(path -> path.toString().endsWith(".java")).toList();
            var task = (com.sun.source.util.JavacTask) compiler.getTask(null, manager, null,
                    List.of("-proc:none"), null, manager.getJavaFileObjectsFromPaths(paths));
            for (var unit : task.parse()) {
                for (var declaration : unit.getTypeDecls()) {
                    if (!(declaration instanceof com.sun.source.tree.ClassTree type)) continue;
                    boolean[] hasTests = {false};
                    boolean[] hasMain = {false};
                    new com.sun.source.util.TreeScanner<Void, Void>() {
                        @Override public Void visitMethod(com.sun.source.tree.MethodTree node, Void ignored) {
                            if (node.getName().contentEquals("main") && node.getModifiers().getFlags()
                                    .contains(javax.lang.model.element.Modifier.STATIC)
                                    && node.getParameters().size() == 1
                                    && node.getParameters().getFirst().getType().toString().equals("String[]")) hasMain[0] = true;
                            for (var annotation : node.getModifiers().getAnnotations()) {
                                String name = annotation.getAnnotationType().toString();
                                if (TEST_ANNOTATIONS.contains(name.substring(name.lastIndexOf('.') + 1))) hasTests[0] = true;
                            }
                            return super.visitMethod(node, ignored);
                        }
                    }.scan(type, null);
                    String name = unit.getPackageName() + "." + type.getSimpleName();
                    if (hasTests[0] && !registered.contains(name)) missing.add(name);
                    if (!hasTests[0] && hasMain[0] && type.getSimpleName().toString().endsWith("Test")
                            && !selfTests.contains(name)) missing.add(name + " 缺少自测登记");
                }
            }
        }
        assertTrue(missing.isEmpty(),
                "这些测试类含JUnit测试方法却没有登记进 RoadJUnitRegressionSuite，"
                        + "因此永远不会被执行（回归全绿但覆盖率是假的）：\n  "
                        + String.join("\n  ", missing)
                        + "\n修法：把全限定名加进 RoadJUnitRegressionSuite 的 selectClass 清单。");
    }

    @Test
    void 套件里登记的类必须真实存在() throws IOException {
        List<String> dangling = new ArrayList<>();
        for (String fq : registered()) {
            Path p = TEST_ROOT.resolve(fq.replace('.', java.io.File.separatorChar) + ".java");
            if (!Files.isRegularFile(p)) dangling.add(fq);
        }
        assertTrue(dangling.isEmpty(),
                "回归套件里登记了不存在的测试类（改名/删除后留下的死条目）：\n  "
                        + String.join("\n  ", dangling));
    }
}