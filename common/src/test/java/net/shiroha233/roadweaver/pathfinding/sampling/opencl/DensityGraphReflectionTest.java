/* 文件职责：验证Fabric噪声字段别名，以及密度节点和噪声表的顺序读取。 */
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

    @Test void liveIntermediaryNoiseFieldsRemainReachable() throws Exception {
        var sources = List.of(
                write("class_5822", """
                        private String field_28774 = "低限噪声";
                        private String field_28775 = "高限噪声";
                        private String field_28776 = "主噪声";
                        private double field_38271 = 0.25;
                        private double field_38272 = 0.5;
                        private double field_38273 = 80.0;
                        private double field_38274 = 160.0;
                        private double field_38275 = 8.0;
                        """),
                write("class_6916$class_6924", "private String field_36554 = \"末地噪声\";"));
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            assertTrue(compiler.getTask(null, files, null, List.of("-proc:none", "-d", directory.toString()), null,
                    files.getJavaFileObjectsFromPaths(sources)).call());
        }
        try (var loader = new URLClassLoader(new java.net.URL[]{directory.toUri().toURL()}, getClass().getClassLoader())) {
            var noise = loader.loadClass("net.minecraft.class_5822").getConstructor().newInstance();
            assertEquals("低限噪声", DensityGraphReflection.read(noise, "minLimitNoise"));
            assertEquals("高限噪声", DensityGraphReflection.read(noise, "maxLimitNoise"));
            assertEquals("主噪声", DensityGraphReflection.read(noise, "mainNoise"));
            assertEquals(0.25, DensityGraphReflection.readDouble(noise, "xzMultiplier", Double.NaN));
            assertEquals(0.5, DensityGraphReflection.readDouble(noise, "yMultiplier", Double.NaN));
            assertEquals(80.0, DensityGraphReflection.readDouble(noise, "xzFactor", Double.NaN));
            assertEquals(160.0, DensityGraphReflection.readDouble(noise, "yFactor", Double.NaN));
            assertEquals(8.0, DensityGraphReflection.readDouble(noise, "smearScaleMultiplier", Double.NaN));
            var end = loader.loadClass("net.minecraft.class_6916$class_6924").getConstructor().newInstance();
            assertEquals("末地噪声", DensityGraphReflection.read(end, "islandNoise"));
            assertNull(DensityGraphReflection.read(end, "missing"));
        }
    }

    @Test void remappedRecordComponentsNeedNoNamedAliases() {
        var noise = new RemappedNoise("噪声", 2.0, 3.0);
        assertEquals("噪声", DensityGraphReflection.readRecord(noise, 0));
        assertEquals(2.0, DensityGraphReflection.readRecordDouble(noise, 1, Double.NaN));
        assertEquals(3.0, DensityGraphReflection.readRecordDouble(noise, 2, Double.NaN));
    }

    @Test void noiseTablesUseFieldTypesAndOrdinalsIncludingInheritedState() {
        var noise = new RemappedPerlin();
        assertEquals(List.of(1.0, 0.5), DensityGraphReflection.readField(noise, List.class, 0));
        assertArrayEquals(new byte[]{3, 1, 4}, (byte[]) DensityGraphReflection.readField(noise, byte[].class, 0));
        assertEquals(-7, DensityGraphReflection.readFieldInt(noise, 0, 0));
        assertEquals(0.25, DensityGraphReflection.readFieldDouble(noise, 0, Double.NaN));
        assertEquals(0.5, DensityGraphReflection.readFieldDouble(noise, 1, Double.NaN));
        assertEquals("原始函数", DensityGraphReflection.read(noise, "argument"));
        assertEquals(4, DensityGraphReflection.readInt(noise, "resolution", 0));
    }

    private record RemappedNoise(String comp_387, double comp_388, double comp_389) {}

    private static class RemappedPerlinBase {
        private final byte[] field_16590 = {3, 1, 4};
    }

    private static final class RemappedPerlin extends RemappedPerlinBase {
        private static final double IGNORED_STATIC = 100.0;
        private final int field_34758 = -7;
        private final List<Double> field_26445 = List.of(1.0, 0.5);
        private final double field_20659 = 0.25;
        private final double field_20660 = 0.5;
        private final String argument = "原始函数";
        private int resolution() { return 4; }
    }

    private Path write(String name, String body) throws Exception {
        Path file = directory.resolve(name + ".java");
        Files.writeString(file, "package net.minecraft; public class " + name + " { " + body + " }");
        return file;
    }
}
