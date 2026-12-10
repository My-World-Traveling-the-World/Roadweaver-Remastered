/* 文件职责：检查架构守卫所需仓库根、文件、基线引用与回归登记。 */
package net.shiroha233.roadweaver.architecture;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 核对源码根解析、守卫输入文件、基线消费关系及测试登记。
 * JUnit前提不满足会记为中止；完整回归要求中止数为零，此处进一步给出缺失输入的定位。
 */
class GuardPreconditionTest {

    /** 从 {@code user.dir} 向上找 {@code settings.gradle} —— 与各守卫同一算法。 */
    private static Path resolveRepoRoot() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int up = 0; up < 8 && dir != null; up++) {
            if (Files.isRegularFile(dir.resolve("settings.gradle"))) return dir;
            dir = dir.getParent();
        }
        return null;
    }

    @Test
    void 仓库根必须能被解析到() {
        Path root = resolveRepoRoot();
        assertTrue(root != null,
                "从 user.dir=" + System.getProperty("user.dir")
                        + " 向上 8 层都没找到 settings.gradle。\n"
                        + "架构守卫缺少源码输入，完整回归不能完成，"
                        + "请检查仓库位置与测试工作目录。");
        assertTrue(Files.isRegularFile(root.resolve("settings.gradle")),
                "解析到的根里没有 settings.gradle: " + root);
    }

    @Test
    void 每个守卫依赖的文件都必须存在() throws IOException {
        Path root = resolveRepoRoot();
        assertTrue(root != null, "根解析失败，先看上一个用例");

        // 每个条目 = 一个守卫会读的东西。少任何一个，对应守卫就会跳过或读不到基线。
        Map<String, String> required = new LinkedHashMap<>();
        required.put("settings.gradle", "所有守卫的根标记");
        required.put("common/src/test/resources/architecture/legacy-replacement-baseline.txt", "LegacyLedgerTest（台账）+ S5MethodMapTest");
        required.put("common/src/test/resources/architecture/postprocess-methods-baseline.txt", "S5MethodMapTest");
        required.put("common/src/test/resources/architecture/postprocess-files-baseline.txt", "PostprocessLedgerTest");
        required.put("common/src/main/java/net/shiroha233/roadweaver", "所有源码扫描类守卫");
        required.put("common/src/test/java/net/shiroha233/roadweaver", "回归登记守卫");
        required.put("common/src/test/resources/architecture/dead-code-baseline.txt", "DeadCodeGuardTest");
        required.put("common/src/test/resources/architecture/deps-baseline.txt", "ArchitectureGuardTest");
        required.put("common/src/test/resources/architecture/qualified-deps-baseline.txt", "ArchitectureGuardTest全限定依赖");
        required.put("common/src/test/resources/architecture/bidirectional-baseline.txt", "ArchitectureGuardTest");
        required.put("common/src/test/resources/architecture/duty-header-baseline.txt", "DutyHeaderGuardTest");
        required.put("common/src/test/resources/architecture/recompute-sites-baseline.txt", "S5MethodMapTest");

        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, String> e : required.entrySet()) {
            Path p = root.resolve(e.getKey().replace('/', java.io.File.separatorChar));
            if (!Files.exists(p)) missing.add(e.getKey() + "   ← 被 " + e.getValue() + " 依赖");
        }
        assertTrue(missing.isEmpty(),
                "以下守卫依赖的路径不存在 —— 对应守卫会静默跳过或读到空基线，"
                        + "而构建仍报 PASS：\n  " + String.join("\n  ", missing));
    }

    @Test
    void 基线目录里不许出现未被任何守卫使用的孤儿文件() throws IOException {
        Path root = resolveRepoRoot();
        assertTrue(root != null, "根解析失败");
        Path dir = root.resolve("common/src/test/resources/architecture");
        assertTrue(Files.isDirectory(dir), "基线目录不存在: " + dir);

        // 收集所有守卫源码文本，用来判断某个基线文件是否被引用
        Path guards = root.resolve("common/src/test/java/net/shiroha233/roadweaver/architecture");
        StringBuilder corpus = new StringBuilder();
        try (Stream<Path> s = Files.walk(guards)) {
            for (Path p : s.filter(x -> x.toString().endsWith(".java")).toList()) {
                corpus.append(SourceCodeLines.withoutComments(Files.readString(p, java.nio.charset.StandardCharsets.UTF_8))).append('\n');
            }
        }
        List<String> orphans = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                String name = p.getFileName().toString();
                if (!corpus.toString().contains(name)) orphans.add(name);
            }
        }
        assertTrue(orphans.isEmpty(),
                "基线目录里这些文件没有被任何守卫引用（孤儿基线 = 曾经有守卫、现在没了，"
                        + "或者文件名写错了导致守卫读到空）：\n  " + String.join("\n  ", orphans));
    }

    @Test
    void 守卫目录下的测试类都必须被回归套件登记() throws IOException {
        // 守卫本身也要能被跑到 —— RegressionRegistrationTest 管全仓，这里只钉 architecture 包，
        // 因为「守守卫没跑」和「守卫没守」是两件事，后者更隐蔽。
        Path root = resolveRepoRoot();
        assertTrue(root != null, "根解析失败");
        Path suite = root.resolve("common/src/test/java/net/shiroha233/roadweaver/RoadJUnitRegressionSuite.java");
        assertTrue(Files.isRegularFile(suite), "找不到回归套件: " + suite);
        String suiteText = SourceCodeLines.withoutComments(Files.readString(suite, java.nio.charset.StandardCharsets.UTF_8));

        Path guards = root.resolve("common/src/test/java/net/shiroha233/roadweaver/architecture");
        List<String> unregistered = new ArrayList<>();
        try (Stream<Path> s = Files.walk(guards)) {
            for (Path p : s.filter(x -> x.toString().endsWith("Test.java")).toList()) {
                String name = p.getFileName().toString().replace(".java", "");
                String fqcn = "net.shiroha233.roadweaver.architecture." + name;
                if (!suiteText.contains(fqcn)) unregistered.add(name);
            }
        }
        assertTrue(unregistered.isEmpty(),
                "这些守卫类没有登记进 RoadJUnitRegressionSuite（套件按 FQCN 登记、"
                        + "没有包扫描 ⇒ 没登记的守卫永远不会跑）：\n  " + String.join("\n  ", unregistered));
    }
}
