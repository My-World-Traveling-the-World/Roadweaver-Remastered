/* 文件职责：用正式Fabric命名形状验证密度图字段与访问器的反射回退。 */
package net.shiroha233.roadweaver.pathfinding.sampling.opencl;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class DensityGraphReflectionTest {
    @TempDir Path directory;

    @Test void intermediaryFieldsAndAccessorsRemainReachable() throws Exception {
        var sources = List.of(
                write("class_3537", """
                        private int field_34758 = -7;
                        private double field_20660 = 0.25;
                        public String method_38478() { return "振幅"; }
                        """),
                write("class_6916$class_6931", """
                        private String comp_387 = "噪声";
                        private double comp_388 = 2.0;
                        private double comp_389 = 3.0;
                        """),
                write("class_6916$class_6924", "private String field_36554 = \"末地噪声\";"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            assertTrue(compiler.getTask(null, files, null, List.of("-proc:none", "-d", directory.toString()), null,
                    files.getJavaFileObjectsFromPaths(sources)).call());
        }
        try (var loader = new URLClassLoader(new java.net.URL[]{directory.toUri().toURL()}, getClass().getClassLoader())) {
            var perlin = loader.loadClass("net.minecraft.class_3537").getConstructor().newInstance();
            assertEquals(-7, DensityGraphReflection.read(perlin, "firstOctave"));
            assertEquals(0.25, DensityGraphReflection.read(perlin, "lowestFreqInputFactor"));
            assertEquals("振幅", DensityGraphReflection.read(perlin, "amplitudes"));
            var noise = loader.loadClass("net.minecraft.class_6916$class_6931").getConstructor().newInstance();
            assertEquals("噪声", DensityGraphReflection.read(noise, "noise"));
            assertEquals(2.0, DensityGraphReflection.read(noise, "xzScale"));
            assertEquals(3.0, DensityGraphReflection.read(noise, "yScale"));
            var end = loader.loadClass("net.minecraft.class_6916$class_6924").getConstructor().newInstance();
            assertEquals("末地噪声", DensityGraphReflection.read(end, "islandNoise"));
            assertNull(DensityGraphReflection.read(end, "missing"));
        }
    }

    private Path write(String name, String body) throws Exception {
        Path file = directory.resolve(name + ".java");
        Files.writeString(file, "package net.minecraft; public class " + name + " { " + body + " }");
        return file;
    }
}
