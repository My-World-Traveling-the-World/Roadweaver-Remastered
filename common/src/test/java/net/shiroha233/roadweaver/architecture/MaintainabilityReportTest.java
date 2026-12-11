/* 文件职责：汇总全仓生产Java的词法规模、语法结构和真实方法文档，检查既有规模与职责头约束。 */
package net.shiroha233.roadweaver.architecture;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.DocTrees;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePathScanner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import javax.lang.model.element.Modifier;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖common和Fabric的全部生产源码，包括兼容包内的外部命名空间。
 * 有效行共用JDK词法器，方法和分支由语法树统计，字符串与注释不会伪造结构。
 * 方法文档使用实际附着的Javadoc，只报告覆盖数量，允许删除已无用途的方法。
 */
public final class MaintainabilityReportTest {
    private static final int LONG_FILE = 400;
    private static final int VERY_LONG_FILE = 800;
    private static final int LONG_PARAMETER_COUNT = 8;

    /** 单文件度量保留源码和语法树的对应关系，便于报告定位。 */
    private static final class Row {
        String path;
        final List<MethodRow> declarations = new ArrayList<>();
        int code;
        int methods;
        int branches;
        int longParameters;
        int publicMethods;
        int publicDocs;
        int privateMethods;
        int privateDocs;
        boolean hasHeader;
    }

    /** 保存真实声明位置与词法规模，逐文件整理可直接定位方法和构造器。 */
    private record MethodRow(String owner, String name, long line, int parameters, int codeLines,
                             boolean constructor, String access, boolean documented) {}

    @Test
    void 维护性指标不得退化() throws IOException {
        Path root = locateRoot();
        assertNotNull(root, "未找到common与Fabric源码根，无法生成维护性报告");
        var rows = collectRows(root);
        assertFalse(rows.isEmpty(), "生产源码清单不能为空");
        int duty = (int) rows.stream().filter(row -> row.hasHeader).count();
        int veryLong = (int) rows.stream().filter(row -> row.code > VERY_LONG_FILE).count();
        int overLimit = (int) rows.stream().filter(row -> row.code > 1000).count();
        Path report = root.resolve("common/build/maintainability-report.md");
        Files.createDirectories(report.getParent());
        Files.writeString(report, render(rows), StandardCharsets.UTF_8);
        Files.writeString(report.resolveSibling("maintainability-methods.json"),
                new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(rows) + "\n",
                StandardCharsets.UTF_8);
        System.out.println("MaintainabilityReport 文件=" + rows.size()
                + " 有效行=" + rows.stream().mapToInt(row -> row.code).sum()
                + " 职责头=" + duty + " 超过800行=" + veryLong + " 报告=" + report);
        assertAll(
                () -> assertEquals(rows.size(), duty, "每份生产Java的第一行应说明文件职责"),
                () -> assertTrue(veryLong <= 3, "超过800有效行的文件上限为3，当前为" + veryLong),
                () -> assertEquals(0, overLimit, "维护代码不得超过1000有效行"));
    }

    private static Path locateRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && dir != null; depth++, dir = dir.getParent()) {
            if (Files.isDirectory(dir.resolve("common/src/main/java"))
                    && Files.isDirectory(dir.resolve("fabric/src/main/java"))) return dir;
        }
        return null;
    }

    private static List<Row> collectRows(Path root) throws IOException {
        var paths = new ArrayList<Path>();
        for (String module : List.of("common", "fabric")) {
            try (var files = Files.walk(root.resolve(module).resolve("src/main/java"))) {
                paths.addAll(files.filter(path -> path.toString().endsWith(".java")).sorted().toList());
            }
        }
        var rows = new ArrayList<Row>();
        var byPath = new HashMap<Path, Row>();
        for (Path path : paths) {
            String source = Files.readString(path, StandardCharsets.UTF_8);
            var row = new Row();
            row.path = root.relativize(path).toString();
            row.code = SourceCodeLines.counts(source)[1];
            row.hasHeader = source.lines().findFirst().orElse("").contains("文件职责");
            rows.add(row);
            byPath.put(path.toAbsolutePath().normalize(), row);
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "统计方法与分支需要JDK21编译器");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, manager, diagnostics,
                    List.of("-proc:none"), null, manager.getJavaFileObjectsFromPaths(paths));
            DocTrees docs = DocTrees.instance(task);
            for (CompilationUnitTree unit : task.parse()) {
                Row row = byPath.get(Path.of(unit.getSourceFile().toUri()).toAbsolutePath().normalize());
                assertNotNull(row, "语法树应对应生产源码");
                new Metrics(row, docs, Files.readString(Path.of(unit.getSourceFile().toUri()))).scan(unit, null);
            }
        }
        assertTrue(diagnostics.getDiagnostics().stream()
                .noneMatch(diagnostic -> diagnostic.getKind() == javax.tools.Diagnostic.Kind.ERROR),
                () -> "生产源码语法解析失败 " + diagnostics.getDiagnostics());
        return rows;
    }

    /** 只扫描声明与控制流节点，不进行符号绑定或执行生产代码。 */
    private static final class Metrics extends TreePathScanner<Void, Void> {
        private final Row row;
        private final DocTrees docs;
        private final String source;

        Metrics(Row row, DocTrees docs, String source) {
            this.row = row;
            this.docs = docs;
            this.source = source;
        }

        @Override
        public Void scan(Tree tree, Void unused) {
            if (tree != null && switch (tree.getKind()) {
                case IF, FOR_LOOP, ENHANCED_FOR_LOOP, WHILE_LOOP, DO_WHILE_LOOP, CASE, CATCH,
                        CONDITIONAL_EXPRESSION, CONDITIONAL_AND, CONDITIONAL_OR -> true;
                default -> false;
            }) row.branches++;
            return super.scan(tree, unused);
        }

        @Override
        public Void visitMethod(MethodTree method, Void unused) {
            var unit = getCurrentPath().getCompilationUnit();
            var positions = docs.getSourcePositions();
            long start = positions.getStartPosition(unit, method);
            long end = positions.getEndPosition(unit, method);
            Tree owner = getCurrentPath().getParentPath().getLeaf();
            var flags = method.getModifiers().getFlags();
            boolean documented = docs.getDocCommentTree(getCurrentPath()) != null;
            row.declarations.add(new MethodRow(owner instanceof ClassTree type ? type.getSimpleName().toString() : "",
                    method.getName().toString(), unit.getLineMap().getLineNumber(start), method.getParameters().size(),
                    SourceCodeLines.counts(source.substring(Math.toIntExact(start), Math.toIntExact(end)))[1],
                    method.getReturnType() == null, flags.toString(), documented));
            // 构造器单独承担初始化，不混入方法文档分母。
            if (method.getReturnType() != null) {
                row.methods++;
                if (method.getParameters().size() > LONG_PARAMETER_COUNT) row.longParameters++;
                if (flags.contains(Modifier.PRIVATE)) {
                    row.privateMethods++;
                    if (documented) row.privateDocs++;
                } else {
                    boolean interfaceMethod = owner instanceof ClassTree type
                            && (type.getKind() == Tree.Kind.INTERFACE || type.getKind() == Tree.Kind.ANNOTATION_TYPE);
                    if (interfaceMethod || flags.contains(Modifier.PUBLIC) || flags.contains(Modifier.PROTECTED)) {
                        row.publicMethods++;
                        if (documented) row.publicDocs++;
                    }
                }
            }
            return super.visitMethod(method, unused);
        }
    }

    private static String render(List<Row> rows) {
        var report = new StringBuilder("# 维护性指标报告\n\n");
        report.append("覆盖common与Fabric全部生产Java。有效行排除注释，结构指标来自语法树。\n\n");
        report.append("| 指标 | 当前值 |\n| --- | --- |\n");
        report.append("| 文件数 | ").append(rows.size()).append(" |\n");
        report.append("| 有效代码行 | ").append(rows.stream().mapToInt(row -> row.code).sum()).append(" |\n");
        report.append("| 超过400有效行 | ").append(rows.stream().filter(row -> row.code > LONG_FILE).count()).append(" |\n");
        report.append("| 超过800有效行 | ").append(rows.stream().filter(row -> row.code > VERY_LONG_FILE).count()).append(" |\n");
        report.append("| 超过8参数的方法 | ").append(rows.stream().mapToInt(row -> row.longParameters).sum()).append(" |\n");
        report.append("| 公开及受保护方法附着Javadoc | ")
                .append(rows.stream().mapToInt(row -> row.publicDocs).sum()).append(" / ")
                .append(rows.stream().mapToInt(row -> row.publicMethods).sum()).append(" |\n");
        report.append("| 私有方法附着Javadoc | ")
                .append(rows.stream().mapToInt(row -> row.privateDocs).sum()).append(" / ")
                .append(rows.stream().mapToInt(row -> row.privateMethods).sum()).append(" |\n");
        report.append("\n## 分支密度最高的十个文件\n\n");
        rows.stream().filter(row -> row.code >= 80)
                .sorted(Comparator.comparingDouble((Row row) -> -(100.0 * row.branches / row.code)))
                .limit(10).forEach(row -> report.append(String.format("- %.1f 每百行 %s（%d有效行，%d分支）%n",
                        100.0 * row.branches / row.code, row.path, row.code, row.branches)));
        report.append("\n## 长参数方法最多的十个文件\n\n");
        rows.stream().filter(row -> row.longParameters > 0)
                .sorted(Comparator.comparingInt((Row row) -> -row.longParameters)).limit(10)
                .forEach(row -> report.append("- ").append(row.longParameters).append(" 个 ").append(row.path).append('\n'));
        report.append("\n## 方法最多的十个文件\n\n");
        rows.stream().sorted(Comparator.comparingInt((Row row) -> -row.methods)).limit(10)
                .forEach(row -> report.append("- ").append(row.methods).append(" 个 ").append(row.path).append('\n'));
        return report.toString();
    }
}
