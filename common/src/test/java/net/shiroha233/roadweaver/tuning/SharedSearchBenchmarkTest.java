/* 文件职责：通过实际BAND命令入口验证内存开关、指标范围及路线结果的一致性。 */
package net.shiroha233.roadweaver.tuning;

import com.sun.management.ThreadMXBean;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SharedSearchBenchmarkTest {
    @TempDir Path directory;

    @Test
    void packedHeightmapsRespectTheirBitWidthAndLongBoundaries() {
        long[] normal = {73L | (91L << 9) | (319L << 54), 127L};
        assertEquals(73, SavedTerrainExport.unpack(normal, 9, 0));
        assertEquals(91, SavedTerrainExport.unpack(normal, 9, 1));
        assertEquals(319, SavedTerrainExport.unpack(normal, 9, 6));
        assertEquals(127, SavedTerrainExport.unpack(normal, 9, 7));
        long[] tall = {983L | (1586L << 48), 2112L};
        assertEquals(1586, SavedTerrainExport.unpack(tall, 12, 4));
        assertEquals(2112, SavedTerrainExport.unpack(tall, 12, 5));
    }

    @Test
    void csvTerrainAndExplicitEndpointsReachTheActualFinderAndRawExport() throws Exception {
        Path terrain = directory.resolve("terrain.csv");
        var csv = new StringBuilder("x,z,surfaceY,groundY,isWater,waterDepth,biome\n");
        for (int z = 0; z <= 64; z++) {
            for (int x = 0; x <= 64; x++) csv.append(x).append(',').append(z)
                    .append(",92,92,false,0,minecraft:plains\n");
        }
        Files.writeString(terrain, csv);
        Path output = directory.resolve("paths");
        SharedSearchBenchmark.main(new String[]{"--terrain-file", terrain.toString(), "--start", "8,8",
                "--end", "56,56", "--seed-from", "0", "--seed-to", "0", "--warmup", "0", "--repeats", "1",
                "--dump-paths", output.toString()});
        var path = SharedRouteObjectiveReplay.readPath(output.resolve("BAND-0-0.txt"), 0);
        assertEquals(new net.minecraft.core.BlockPos(8, 92, 8), path.getFirst());
        assertEquals(new net.minecraft.core.BlockPos(56, 92, 56), path.getLast());
        assertTrue(path.stream().allMatch(position -> position.getY() == 92), "导出须保留CSV高程");
        SharedRouteObjectiveReplay.main(new String[]{"--path-file", output.resolve("BAND-0-0.txt").toString(),
                "--terrain-file", terrain.toString(), "--seed", "0", "--width", "5"});
        Path profiles = directory.resolve("profiles");
        SavedRouteProfileReplay.main(new String[]{terrain.toString(), profiles.toString(),
                output.resolve("BAND-0-0.txt").toString()});
        var reports = com.google.gson.JsonParser.parseString(Files.readString(profiles.resolve("summary.json"))).getAsJsonArray();
        assertEquals(1, reports.size());
        var report = reports.get(0).getAsJsonObject();
        assertEquals("offline-candidate-valid", report.get("result").getAsString(), report.toString());
        var road = SharedRouteObjectiveReplay.readRoad(profiles.resolve("BAND-0-0.nbt"));
        assertTrue(road.spans().isEmpty(), "平地定稿不能凭空产生桥隧跨度");
        assertTrue(road.targetY().stream().allMatch(height -> height == 92), "正式求坡须沿用存档列高");
        assertEquals(path.getFirst(), road.roadSegmentList().getFirst().middlePos());
        assertEquals(path.getLast(), road.roadSegmentList().getLast().middlePos());
    }

    @Test
    void csvWithoutEndpointSamplesFailsBeforeAnySearch() throws Exception {
        Path terrain = directory.resolve("partial.csv");
        Files.writeString(terrain, "x,z,surfaceY,groundY,isWater,waterDepth,biome\n8,8,92,92,false,0,minecraft:plains\n");
        var failure = assertThrows(IllegalArgumentException.class, () -> SharedSearchBenchmark.main(
                new String[]{"--terrain-file", terrain.toString(), "--start", "8,8", "--end", "56,56"}));
        assertTrue(failure.getMessage().contains("端点缺少CSV地形样本"));
    }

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
