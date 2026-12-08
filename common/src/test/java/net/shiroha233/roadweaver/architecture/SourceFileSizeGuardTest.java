/* 文件职责：按词法检查生产、测试、GameTest、维护Java工具与OpenCL的有效代码行。 */
package net.shiroha233.roadweaver.architecture;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 注释和空行不计，字符串及文本块中的内容按实际占用代码行计入。 */
class SourceFileSizeGuardTest {
    private static final Path REPO_ROOT = Path.of("..").toAbsolutePath().normalize();

    @Test
    void Java与OpenCL有效代码不得超过一千行() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path root : List.of(REPO_ROOT.resolve("common/src"), REPO_ROOT.resolve("fabric/src"),
                REPO_ROOT.resolve("scripts"))) {
            assertTrue(Files.isDirectory(root), "缺维护源码根 " + root);
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(p -> p.toString().endsWith(".java") || p.toString().endsWith(".cl")).toList()) {
                    String text = Files.readString(file, StandardCharsets.UTF_8);
                    int lines = file.toString().endsWith(".java")
                            ? SourceCodeLines.counts(text)[1] : SourceCodeLines.openClLines(text);
                    if (lines > 1000) violations.add(REPO_ROOT.relativize(file) + " 有效代码=" + lines);
                }
            }
        }
        assertTrue(violations.isEmpty(), "需按职责拆分超限文件\n" + String.join("\n", violations));
    }

    @Test
    void 注释空行与同行代码正确区分() {
        assertEquals(0, SourceCodeLines.counts("")[1]);
        assertEquals(2, SourceCodeLines.counts("// 注释\rint x=1;\r/* 块 */\nint y=2;")[1]);
        assertEquals(1, SourceCodeLines.counts("class X { String s = \"http://x\"; /* 注释 */ }\r\n")[1]);
    }

    @Test
    void 文本块内的注释标记属于字符串代码() {
        String source = "class X {\n String s = \"\"\"\n // 字符串数据\n value\n \"\"\";\n}\n";
        assertEquals(6, SourceCodeLines.counts(source)[1]);
    }

    @Test
    void OpenCL宏与字符串算代码而注释不计入() {
        assertEquals(3, SourceCodeLines.openClLines("#define N 4\n/* 注释\n另行 */\n"
                + "char* text = \"https://x/*data*/\"; // 注释\nint value = N;"));
    }
}
