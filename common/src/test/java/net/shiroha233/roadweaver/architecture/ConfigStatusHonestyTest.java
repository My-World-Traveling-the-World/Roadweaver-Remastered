/* 文件职责：从Java语法树核对有效配置的生产消费点与元数据状态。 */
package net.shiroha233.roadweaver.architecture;

import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import javax.tools.ToolProvider;
import net.shiroha233.roadweaver.config.meta.ConfigKeyTable;
import net.shiroha233.roadweaver.config.meta.ConfigStatus;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** ACTIVE配置必须有实际调用，具体效果仍由对应行为回归验证。 */
final class ConfigStatusHonestyTest {
    @Test
    void 所有有效键都有生产消费且无废弃旋钮() throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(root.resolve("settings.gradle")), "找不到仓库根");
        var paths = new ArrayList<Path>();
        for (String module : List.of("common", "fabric")) {
            Path sources = root.resolve(module).resolve("src/main/java");
            assertTrue(Files.isDirectory(sources), "缺少生产源码 " + sources);
            try (var files = Files.walk(sources)) {
                paths.addAll(files.filter(path -> path.toString().endsWith(".java"))
                        .filter(path -> {
                            String name = path.toString().replace('\\', '/');
                            return !name.contains("/config/")
                                    && !name.endsWith("/PlannedPathFingerprintService.java");
                        }).toList());
            }
        }
        // 客户端显示开关同样有真实行为消费，配置菜单与元数据已由config路径排除。
        var called = new HashSet<String>();
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "配置守卫需要JDK");
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var diagnostics = new javax.tools.DiagnosticCollector<javax.tools.JavaFileObject>();
            var task = (JavacTask) compiler.getTask(null, files, diagnostics,
                    List.of("-proc:none", "-implicit:none", "-classpath", System.getProperty("java.class.path")), null,
                    files.getJavaFileObjectsFromPaths(paths));
            var units = new ArrayList<com.sun.source.tree.CompilationUnitTree>();
            task.parse().forEach(units::add);
            task.analyze();
            var trees = Trees.instance(task);
            for (var unit : units) new TreePathScanner<Void, Void>() {
                @Override public Void visitMethodInvocation(MethodInvocationTree node, Void ignored) {
                    if (node.getMethodSelect() instanceof MemberSelectTree member) {
                        // 按已解析方法的声明类型认领消费，无关对象的同名方法不计入配置。
                        var method = trees.getElement(new TreePath(getCurrentPath(), member));
                        if (method != null && method.getEnclosingElement().toString()
                                .startsWith("net.shiroha233.roadweaver.config.")) {
                            called.add(member.getIdentifier().toString());
                        }
                    }
                    return super.visitMethodInvocation(node, ignored);
                }
            }.scan(unit, null);
        }
        // ModConfig给桥参数加前缀，显存上限在PerformanceConfig中换算为字节后消费。
        Map<String, String> forwarded = Map.of("deckClearance", "bridgeDeckClearance",
                "pierWidth", "bridgePierWidth", "gpuBudgetHardCapMiB", "gpuBudgetHardCapBytes",
                "maxLengthBlocks", "bridgeMaxLengthBlocks", "useBuoysInstead", "bridgeUseBuoysInstead",
                "useBuoysWhenSkipped", "bridgeUseBuoysWhenSkipped", "rampSegments", "bridgeRampSegments",
                "mergeGap", "bridgeMergeGap");
        assertTrue(ConfigKeyTable.all().size() > 100, "配置元数据意外为空");
        var missing = new ArrayList<String>();
        for (var key : ConfigKeyTable.all()) {
            assertNotEquals(ConfigStatus.UNWIRED, key.status(), key.jsonKey());
            assertNotEquals(ConfigStatus.DEPRECATED, key.status(), key.jsonKey());
            if (key.status() == ConfigStatus.ACTIVE
                    && !called.contains(forwarded.getOrDefault(key.jsonKey(), key.jsonKey()))) {
                missing.add(key.jsonKey());
            }
        }
        assertEquals(List.of(), missing, "标为有效的配置缺少生产消费点");
    }
}
