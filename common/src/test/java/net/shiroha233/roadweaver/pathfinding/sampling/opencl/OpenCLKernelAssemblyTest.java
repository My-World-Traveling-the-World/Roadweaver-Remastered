/* 文件职责：核对打包后的粗采源码装配、节点编号和Java设备输入布局。 */
package net.shiroha233.roadweaver.pathfinding.sampling.opencl;

import java.util.List;
import java.util.regex.Pattern;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.DensityFunctions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OpenCLKernelAssemblyTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void packagedModulesResolveInDependencyOrderAndExposeOnlyTheCoarseEntry() throws Exception {
        String source = OpenCLRuntime.readKernelSource();
        assertFalse(source.contains("/*__LITHOSTITCHED_FAST_NOISE_TABLE__*/"));
        assertFalse(source.contains("roadweaver_accurate_"));
        var kernels = Pattern.compile("__kernel\\s+void\\s+(\\w+)").matcher(source).results()
                .map(result -> result.group(1)).toList();
        assertEquals(List.of(OpenCLRuntime.COARSE_HEIGHT_KERNEL), kernels);
        assertTrue(source.indexOf("static double improved_noise(") < source.indexOf("static double evaluate_node("));
        assertTrue(source.indexOf("static double evaluate_node(") < source.indexOf("__kernel void"));
    }

    @Test
    void everyDeviceNodeNumberMatchesTheJavaEnum() throws Exception {
        String source = OpenCLRuntime.readKernelSource();
        for (var type : DensityGraphNodeType.values()) {
            var definition = Pattern.compile("(?m)^#define NODE_" + type.name() + " (\\d+)$").matcher(source);
            assertTrue(definition.find(), type.name());
            assertEquals(type.ordinal(), Integer.parseInt(definition.group(1)), type.name());
        }
    }

    @Test
    void aCompiledConstantUsesTheFiveIntegerDeviceLayout() throws Exception {
        var compiled = DensityGraphCompiler.compile(DensityFunctions.constant(7.5D));
        assertTrue(compiled.supported(), compiled.unsupportedReason());
        var program = compiled.program();
        var payload = OpenCLDensityProgramPayload.from(program);
        assertEquals(1, program.nodes().size());
        assertArrayEquals(new int[]{DensityGraphNodeType.CONSTANT.ordinal(), -1, -1, -1, -1}, payload.nodeInts());
        assertArrayEquals(new double[]{7.5D, 0, 0, 0}, payload.nodeValues());
        assertTrue(OpenCLRuntime.readKernelSource().contains("int int_base = node * 5;"));
    }
}
