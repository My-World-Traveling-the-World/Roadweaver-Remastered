/* 文件职责：通过实际BAND命令入口验证内存开关、指标范围及路线结果的一致性。 */
package net.shiroha233.roadweaver.tuning;

import com.sun.management.ThreadMXBean;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SharedSearchBenchmarkTest {
    @Test
    void memoryObservationPreservesTheRouteAndReportsItsMeasurementScope() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var plain = run(false);
        var measured = run(true);
        assertEquals("true", measured[3], "固定种子必须实际产出路线");
        assertEquals(Arrays.asList(plain).subList(8, 12), Arrays.asList(measured).subList(8, 12),
                "内存观测不得改变站数、长度、坡度和湿地结果");
        assertEquals("-1", plain[6], "关闭观测时不能冒充零分配");
        assertEquals("-1", plain[7]);
        if (ManagementFactory.getPlatformMXBean(ThreadMXBean.class).isThreadAllocatedMemorySupported()) {
            assertTrue(Long.parseLong(measured[5]) > 0);
            assertTrue(Long.parseLong(measured[6]) >= Long.parseLong(measured[5]),
                    "全JVM计数区间须覆盖调用线程的完整测量区间");
        }
        assertTrue(Long.parseLong(measured[7]) > 0, "实际搜索必须读取堆池峰值");
    }

    private static String[] run(boolean memory) throws Exception {
        var args = new ArrayList<>(List.of("--seed-from", "0", "--seed-to", "0",
                "--warmup", "0", "--repeats", "1"));
        if (memory) args.add("--measure-memory");
        var previousOutput = System.out;
        var bytes = new ByteArrayOutputStream();
        try (var output = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(output);
            SharedSearchBenchmark.main(args.toArray(String[]::new));
        } finally {
            System.setOut(previousOutput);
        }
        String report = bytes.toString(StandardCharsets.UTF_8);
        assertTrue(report.contains("jvmAllocationScope=all-platform-threads"), report);
        assertTrue(report.contains("heapScope=sum-of-pool-peaks-upper-bound"), report);
        String[] row = report.lines().filter(line -> line.startsWith("BAND,0,0,")).findFirst().orElseThrow().split(",");
        assertEquals(12, row.length, report);
        return row;
    }
}
