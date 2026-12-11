/* 文件职责：检查生产源码的包依赖、类规模和职责文档。 */
package net.shiroha233.roadweaver.architecture;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 核对公共与Fabric生产源码的分层、真实依赖和类规模，改动后同步收紧已消除的债务。 */
class ArchitectureGuardTest {

    /** JavaExec 的工作目录是 common 模块，源码根在它下面。 */
    private static final Path SRC = Paths.get("src", "main", "java");
    private static final String ROOT_PKG = "net/shiroha233/roadweaver/";
    private static final Path ROOT = SRC.resolve(ROOT_PKG);

    /** 具有独立分层规则的求解包。 */
    private static final List<String> SOLVER_PACKAGES =
            List.of("metric", "topology", "band", "pipeline");

    /**
     * 层依赖白名单：包 -> 允许它 import 的内部包前缀。
     *
     * <p>不在这张表里的角色一律按「反向依赖」判红。</p>
     */
    private static final List<String[]> LAYER_RULES = List.of(
            // 包名（相对 roadweaver），允许依赖的内部包
            new String[]{"metric",   "core,api,util"},
            new String[]{"topology", "metric,core,api,util"},
            new String[]{"band",     "topology,core,api,util"},
            new String[]{"pipeline", "metric,topology,band,core,api,util"},
            // 求解适配层允许读取道路与配置，纯求解包不能反向引用适配器。
            new String[]{"solverbridge", "metric,topology,band,pipeline,core,util,api,pathfinding,pathlogic,config"}
    );

    /** 超过800行的现有生产文件；1000行硬限由全源集规模守卫负责。 */
    private static final Set<String> BASELINE_LONG_CLASSES = Set.of();

    /** 超过60个显式方法的现有生产文件，清理后必须移出基线。 */
    private static final Set<String> BASELINE_WIDE_CLASSES = Set.of(
            "config.sub.PathfindingCostConfig", "config.sub.PerformanceConfig", "config.sub.PlanningConfig",
            "runtime.progress.SamplingTelemetry", "persistence.files.StructureFileStorage",
            "runtime.ThreadPoolManager");

    private static final String INTERNAL = "net.shiroha233.roadweaver.";
    private static java.util.Map<Path, JavaDependencyScanTest.References> parsedDependencies;

    private static synchronized JavaDependencyScanTest.References dependencies(Path file) throws IOException {
        if (parsedDependencies == null) {
            // 测试进程只解析一次；所有依赖规则因此看到同一份源码，且不需要解析 Minecraft 类型。
            parsedDependencies = JavaDependencyScanTest.parseFiles(allJavaFiles());
        }
        return java.util.Objects.requireNonNull(parsedDependencies.get(file.toAbsolutePath().normalize()), file.toString());
    }


    // ── 约束 1：新架构包存在且带中文职责 ──────────────────────────

    @Test
    void 新架构包必须存在且带中文职责说明() throws IOException {
        assertTrue(Files.isDirectory(ROOT),
                "源码根不存在: " + ROOT.toAbsolutePath() + "（工作目录应为 common 模块）");
        List<String> problems = new ArrayList<>();
        for (String pkg : SOLVER_PACKAGES) {
            Path info = ROOT.resolve(pkg).resolve("package-info.java");
            if (!Files.isRegularFile(info)) {
                problems.add(pkg + "：缺 package-info.java");
                continue;
            }
            String text = Files.readString(info, StandardCharsets.UTF_8);
            if (!text.contains("文件职责")) {
                problems.add(pkg + "：package-info 缺「文件职责」头注");
            }
            if (!text.codePoints().anyMatch(c -> c >= 0x4E00 && c <= 0x9FFF)) {
                problems.add(pkg + "：package-info 没有中文说明（本仓要求完整中文注释）");
            }
        }
        assertTrue(problems.isEmpty(),
                "新架构包不合规：\n  " + String.join("\n  ", problems));
    }

    // ── 约束 2：层依赖单向 ────────────────────────────────────────

    @Test
    void 层依赖必须单向() throws IOException {
        List<String> violations = new ArrayList<>();
        Set<String> rootTypes = rootTypeNames(allJavaFiles());
        for (String[] rule : LAYER_RULES) {
            String pkg = rule[0];
            Set<String> allowed = new LinkedHashSet<>(List.of(rule[1].split(",")));
            Path dir = ROOT.resolve(pkg);
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    var refs = dependencies(f);
                    for (String fqn : Stream.concat(refs.imports().stream(), refs.qualified().stream()).toList()) {
                        if (!fqn.startsWith(INTERNAL)) continue;
                        String target = topPackage(fqn, rootTypes);
                        if (target.equals(pkg)) continue;
                        if (!allowed.contains(target)) {
                            violations.add(pkg + " -> " + fqn
                                    + "   (" + SRC.relativize(f) + ")");
                        }
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "层依赖必须单向（HANDOFF.md 的依赖表）。反向依赖违反项:\n  "
                        + String.join("\n  ", violations));
    }

    // ── 约束 2b：28 个包的跨包依赖 ratchet（2026-11-13 补强）──────────

    /** 普通导入、全限定名与双向关系分别记录，均覆盖公共模块和Fabric。 */
    private static final Path BIDIRECTIONAL_BASELINE =
            Paths.get("src", "test", "resources", "architecture", "bidirectional-baseline.txt");
    private static final Path DEPS_BASELINE =
            Paths.get("src", "test", "resources", "architecture", "deps-baseline.txt");

    /** 平台启动和渲染混入需要访问客户端，其余包的现存引用逐项记录。 */
    private static final java.util.Map<String, Integer> CLIENT_LEAK_BASELINE = java.util.Map.of("mixin", 3);

    /** 扫出全部「源包 -> 目标包」的依赖边及出现次数。 */
    private static java.util.Map<String, Integer> crossPackageEdges() throws IOException {
        return crossPackageEdges(false);
    }

    private static String topPackage(String fqn, Set<String> rootTypes) {
        String rest = fqn.substring(INTERNAL.length());
        int end = rest.indexOf('.');
        String first = end < 0 ? rest : rest.substring(0, end);
        return end < 0 || rootTypes.contains(first) ? "(root)" : first;
    }

    /** 根包类型的导入、静态成员和嵌套类型必须与源端使用同一包名。 */
    private static Set<String> rootTypeNames(List<Path> files) {
        Set<String> names = new java.util.HashSet<>();
        for (Path file : files) {
            String source = qualifiedClassName(file);
            if (!source.startsWith(INTERNAL)) continue;
            String relative = source.substring(INTERNAL.length());
            if (!relative.contains(".")) names.add(relative);
        }
        return names;
    }

    @Test
    void 根包类型和静态成员使用相同归属() {
        var roots = Set.of("RoadWeaver", "RoadWeaverFabric");
        org.junit.jupiter.api.Assertions.assertEquals("(root)", topPackage(INTERNAL + "RoadWeaver", roots));
        org.junit.jupiter.api.Assertions.assertEquals("(root)", topPackage(INTERNAL + "RoadWeaver.LOGGER", roots));
        org.junit.jupiter.api.Assertions.assertEquals("(root)", topPackage(INTERNAL + "RoadWeaverFabric.Entry", roots));
        org.junit.jupiter.api.Assertions.assertEquals("pathlogic", topPackage(INTERNAL + "pathlogic.core.Road", roots));
    }

    private static java.util.Map<String, Integer> crossPackageEdges(boolean qualified) throws IOException {
        java.util.Map<String, Integer> edges = new java.util.TreeMap<>();
        List<Path> files = allJavaFiles();
        Set<String> rootTypes = rootTypeNames(files);
        for (Path f : files) {
            String source = qualifiedClassName(f);
            if (!source.startsWith(INTERNAL)) continue;
            String srcPkg = topPackage(source, rootTypes);
            var refs = dependencies(f);
            for (String fqn : qualified ? refs.qualified() : refs.imports()) {
                if (!fqn.startsWith(INTERNAL)) continue;
                String dstPkg = topPackage(fqn, rootTypes);
                if (dstPkg.isEmpty() || dstPkg.equals(srcPkg)) continue;
                edges.merge(srcPkg + " -> " + dstPkg, 1, Integer::sum);
            }
        }
        return edges;
    }

    @Test
    void 跨包依赖不许新增也不许变多() throws IOException {
        assertDependencyRatchet(DEPS_BASELINE, crossPackageEdges());
    }

    @Test
    void 不能用全限定名绕过跨包依赖基线() throws IOException {
        assertDependencyRatchet(
                Path.of("src", "test", "resources", "architecture", "qualified-deps-baseline.txt"),
                crossPackageEdges(true));
    }

    private static void assertDependencyRatchet(Path file, java.util.Map<String, Integer> current) throws IOException {
        assertTrue(Files.isRegularFile(file), "缺跨包依赖基线文件: " + file.toAbsolutePath());
        java.util.Map<String, Integer> baseline = new java.util.TreeMap<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            int sep = s.lastIndexOf(' ');
            if (sep <= 0) continue;
            baseline.put(s.substring(0, sep).trim(),
                    Integer.parseInt(s.substring(sep + 1).trim()));
        }

        List<String> added = new ArrayList<>();
        List<String> grown = new ArrayList<>();
        for (java.util.Map.Entry<String, Integer> e : current.entrySet()) {
            Integer allowed = baseline.get(e.getKey());
            if (allowed == null) {
                added.add(e.getKey() + "  (" + e.getValue() + " 处)");
            } else if (e.getValue() > allowed) {
                grown.add(e.getKey() + "  " + allowed + " -> " + e.getValue() + " 处");
            }
        }
        // 次数减少也要收紧，免得以后用同一条边绕回去。
        List<String> stale = new ArrayList<>();
        for (var entry : baseline.entrySet()) {
            int count = current.getOrDefault(entry.getKey(), 0);
            if (count < entry.getValue()) stale.add(entry.getKey() + "  " + entry.getValue() + " -> " + count);
        }

        List<String> problems = new ArrayList<>();
        if (!added.isEmpty()) {
            problems.add("新增了跨包依赖：\n    "
                    + String.join("\n    ", added));
        }
        if (!grown.isEmpty()) {
            problems.add("已有依赖边上的引用次数增加：\n    "
                    + String.join("\n    ", grown));
        }
        if (!stale.isEmpty()) {
            problems.add("这些边的引用次数已减少，请同步收紧基线：\n    "
                    + String.join("\n    ", stale));
        }
        assertTrue(problems.isEmpty(),
                String.join("\n\n", problems)
                        + "\n\n基线文件：" + file
                        + "（新增/变多必须在提交信息里说明理由）。");
    }

    @Test
    void 双向依赖不许新增() throws IOException {
        assertTrue(Files.isRegularFile(BIDIRECTIONAL_BASELINE),
                "缺双向依赖基线: " + BIDIRECTIONAL_BASELINE.toAbsolutePath());
        java.util.Set<String> allowed = new java.util.TreeSet<>();
        for (String line : Files.readAllLines(BIDIRECTIONAL_BASELINE, StandardCharsets.UTF_8)) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            int arrow = s.indexOf("<->");
            if (arrow <= 0) continue;
            String a = s.substring(0, arrow).trim();
            String rest = s.substring(arrow + 3).trim();
            int sep = rest.indexOf(' ');
            String b = sep > 0 ? rest.substring(0, sep).trim() : rest;
            allowed.add(a.compareTo(b) <= 0 ? a + " <-> " + b : b + " <-> " + a);
        }

        java.util.Map<String, Integer> edges = allDependencyEdges();
        java.util.Set<String> current = new java.util.TreeSet<>();
        for (String edge : edges.keySet()) {
            int arrow = edge.indexOf(" -> ");
            if (arrow <= 0) continue;
            String a = edge.substring(0, arrow).trim();
            String b = edge.substring(arrow + 4).trim();
            if (edges.containsKey(b + " -> " + a)) {
                current.add(a.compareTo(b) <= 0 ? a + " <-> " + b : b + " <-> " + a);
            }
        }
        writeDependencyInventory(edges);

        List<String> added = new ArrayList<>();
        for (String pair : current) {
            if (!allowed.contains(pair)) added.add(pair);
        }
        assertTrue(added.isEmpty(),
                "新形成了双向依赖（循环）—— 这是比「多一条 import」严重得多的问题：\n  "
                        + String.join("\n  ", added)
                        + "\n要么改掉其中一个方向，要么（若确实无法避免）把它加进 "
                        + "common/src/test/resources/architecture/bidirectional-baseline.txt "
                        + "并在提交信息里说明理由。");

        // 反向：基线里已经不再互相依赖的对必须删掉，否则等于给它留后门
        List<String> stale = new ArrayList<>();
        for (String pair : allowed) {
            if (!current.contains(pair)) stale.add(pair);
        }
        assertTrue(stale.isEmpty(),
                "基线里这些对已经不再双向依赖了，请从基线删除（否则以后重新加回来守卫不会响）：\n  "
                        + String.join("\n  ", stale)
                        + "\n文件：common/src/test/resources/architecture/bidirectional-baseline.txt");
    }

    @Test
    void 服务端包不得依赖客户端() throws IOException {
        var actual = new java.util.TreeMap<String, Integer>();
        allDependencyEdges().forEach((edge, count) -> {
            String[] parts = edge.split(" -> ");
            if (parts[1].equals("client") && !parts[0].equals("client")) actual.put(parts[0], count);
        });
        org.junit.jupiter.api.Assertions.assertEquals(CLIENT_LEAK_BASELINE, actual,
                "客户端依赖变化需核对实际环境并同步收紧基线");
    }

    private static java.util.Map<String, Integer> allDependencyEdges() throws IOException {
        var edges = new java.util.TreeMap<>(crossPackageEdges());
        crossPackageEdges(true).forEach((edge, count) -> edges.merge(edge, count, Integer::sum));
        return edges;
    }

    /** 循环整理需要定位实际引用文件，导入与全限定名沿用守卫同一份语法树。 */
    private static void writeDependencyInventory(java.util.Map<String, Integer> edges) throws IOException {
        List<Path> files = allJavaFiles();
        Set<String> roots = rootTypeNames(files);
        var owners = new ArrayList<java.util.Map<String, Object>>();
        Path root = Path.of("..").toAbsolutePath().normalize();
        for (Path file : files) {
            String name = qualifiedClassName(file);
            if (!name.startsWith(INTERNAL)) continue;
            String from = topPackage(name, roots);
            var refs = dependencies(file);
            var targets = new java.util.TreeMap<String, List<String>>();
            Stream.concat(refs.imports().stream(), refs.qualified().stream())
                    .filter(ref -> ref.startsWith(INTERNAL)).distinct().forEach(ref -> {
                        String to = topPackage(ref, roots);
                        if (!from.equals(to) && edges.containsKey(to + " -> " + from)) {
                            targets.computeIfAbsent(to, ignored -> new ArrayList<>()).add(ref);
                        }
                    });
            targets.forEach((to, references) -> owners.add(java.util.Map.of("from", from, "to", to,
                    "file", root.relativize(file.toAbsolutePath().normalize()).toString(), "references", references)));
        }
        Path output = root.resolve("common/build/architecture-dependency-owners.json");
        Files.createDirectories(output.getParent());
        Files.writeString(output, new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(owners)
                + "\n", StandardCharsets.UTF_8);
    }

    @Test
    void 客户端类只在客户端实现或已登记客户端混入中引用() throws IOException {
        Path config = Path.of("..", "fabric", "src", "main", "resources", "roadweaver.mixins.json");
        var mixins = com.google.gson.JsonParser.parseString(Files.readString(config)).getAsJsonObject();
        Set<String> clientMixins = new java.util.HashSet<>();
        String prefix = mixins.get("package").getAsString() + ".";
        for (var entry : mixins.getAsJsonArray("client")) clientMixins.add(prefix + entry.getAsString());
        List<String> violations = new ArrayList<>();
        for (Path file : allJavaFiles()) {
            String name = qualifiedClassName(file);
            if (file.toString().replace('\\', '/').contains("/client/") || clientMixins.contains(name)) continue;
            var refs = dependencies(file);
            for (String reference : Stream.concat(refs.imports().stream(), refs.qualified().stream()).toList()) {
                if (reference.startsWith(INTERNAL + "client.") || reference.startsWith("net.minecraft.client.")
                        || reference.startsWith("com.mojang.blaze3d.")) violations.add(file + " -> " + reference);
            }
        }
        assertTrue(violations.isEmpty(), "服务端源码读取客户端类型\n" + String.join("\n", violations));
    }

    // ── 约束 3 / 4：类规模 ratchet ───────────────────────────────

    @Test
    void 超过八百行的类不许新增() throws IOException {
        Set<String> names = new java.util.TreeSet<>();
        for (Path file : allJavaFiles()) if (effectiveCodeLines(file) > 800) names.add(className(file));
        org.junit.jupiter.api.Assertions.assertEquals(BASELINE_LONG_CLASSES, names, "超过800行的规模基线必须与实际一致");
    }

    @Test
    void 超过六十个方法的类不许新增() throws IOException {
        Set<String> names = new java.util.TreeSet<>();
        for (Path file : allJavaFiles()) if (dependencies(file).methods() > 60) names.add(className(file));
        org.junit.jupiter.api.Assertions.assertEquals(BASELINE_WIDE_CLASSES, names, "方法规模基线必须与实际一致");
    }

    // ── 约束 5：中文「文件职责」头注 ratchet ─────────────────────

    // ── 约束 6：文档与代码同源 ───────────────────────────────────

    @Test
    void 架构文档必须说明每个新架构包() throws IOException {
        Path doc = Paths.get("..", "HANDOFF.md");
        assertTrue(Files.isRegularFile(doc),
                "HANDOFF.md 不存在（工作目录应为 common 模块，往上一级找）: "
                        + doc.toAbsolutePath());
        String text = Files.readString(doc, StandardCharsets.UTF_8);
        List<String> missing = new ArrayList<>();
        for (String pkg : SOLVER_PACKAGES) {
            if (!text.contains(pkg)) missing.add(pkg);
        }
        assertTrue(missing.isEmpty(),
                "HANDOFF.md 缺这些新架构包的职责说明（文档与代码必须同源）: "
                        + String.join(", ", missing));
    }

    // ── 工具 ─────────────────────────────────────────────────────

    private static List<Path> allJavaFiles() throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path root : List.of(SRC, Paths.get("..", "fabric", "src", "main", "java"))) {
            assertTrue(Files.isDirectory(root), "缺生产源码根 " + root);
            try (Stream<Path> stream = Files.walk(root)) {
                files.addAll(stream.filter(p -> p.toString().endsWith(".java")).toList());
            }
        }
        return files;
    }

    private static String qualifiedClassName(Path file) {
        String path = file.toString().replace('\\', '/');
        String relative = path.substring(path.indexOf("src/main/java/") + "src/main/java/".length());
        return relative.substring(0, relative.length() - ".java".length()).replace('/', '.');
    }

    private static String className(Path file) {
        String name = qualifiedClassName(file);
        return name.startsWith(INTERNAL) ? name.substring(INTERNAL.length()) : name;
    }

    private static int effectiveCodeLines(Path file) throws IOException {
        return SourceCodeLines.counts(Files.readString(file, StandardCharsets.UTF_8))[1];
    }
}
