/* 文件职责：验证共同拓扑指标能区分点覆盖、完整连通及旧规划器插入的节点。 */
package net.shiroha233.roadweaver.tuning;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TopologyReplayMetricsTest {
    @TempDir Path directory;

    @Test
    void fullPointCoverageCanStillHaveTwoComponents() {
        var a = new BlockPos(-8, 0, 0);
        var b = new BlockPos(-4, 0, 0);
        var c = new BlockPos(4, 0, 0);
        var d = new BlockPos(8, 0, 0);
        var result = TopologyReplayMetrics.measure(List.of(a, b, c, d),
                List.of(new StructureConnection(a, b), new StructureConnection(c, d)), 4);
        assertEquals(0, result.isolatedInput());
        assertEquals(2, result.components());
        assertEquals(8, result.totalLength());
        assertEquals(0, result.overlongEdges());
    }

    @Test
    void insertedNodesAndDuplicateDirectionsKeepOneGraphAndStableHash() {
        var a = new BlockPos(-8, 64, 0);
        var b = new BlockPos(8, 70, 0);
        var middle = BlockPos.ZERO;
        var edges = List.of(new StructureConnection(a, middle), new StructureConnection(middle, b));
        var forward = TopologyReplayMetrics.measure(List.of(a, b), edges, 7);
        var reversed = TopologyReplayMetrics.measure(List.of(b, a), List.of(new StructureConnection(b, middle),
                new StructureConnection(middle, a), new StructureConnection(a, middle)), 7);
        assertEquals(3, forward.vertices());
        assertEquals(1, forward.components());
        assertEquals(2, forward.maxDegree());
        assertEquals(0, forward.cycles());
        assertEquals(2, forward.overlongEdges());
        assertEquals(1, reversed.duplicateEdges());
        assertEquals(forward.totalLength(), reversed.totalLength());
        assertEquals(forward.edgeHash(), reversed.edgeHash());
    }

    @Test
    void commandRunsProductionPlannerAndReportsAnIsolatedInput() throws Exception {
        Path cases = directory.resolve("points.json");
        Path output = directory.resolve("result.csv");
        Files.writeString(cases, """
                {"format":1,"terrain":"flat-y0","cases":[
                  {"name":"same-input","points":[[-8,0],[0,0],[64,64]]}
                ]}
                """);
        SharedTopologyReplay.main(new String[]{"--cases-file", cases.toString(), "--out", output.toString(),
                "--max-edge", "16", "--step", "4"});
        var lines = Files.readAllLines(output);
        assertEquals(2, lines.size());
        var row = lines.get(1).split(",");
        assertEquals("PIPELINE", row[1]);
        assertEquals("3", row[2]);
        assertEquals("1", row[4]);
        assertEquals("2", row[5]);
        assertEquals("1", row[6]);
        assertEquals("0", row[10]);
    }

    @Test
    void supplementUsesItsOwnLengthLimitAndConnectsAnIsolatedInput() throws Exception {
        Path cases = directory.resolve("supplement-points.json");
        Path output = directory.resolve("supplement.csv");
        Files.writeString(cases, """
                {"format":1,"terrain":"flat-y0","cases":[
                  {"name":"split","points":[[-8,0],[0,0],[64,64]]}
                ]}
                """);
        SharedTopologyReplay.main(new String[]{"--cases-file", cases.toString(), "--out", output.toString(),
                "--stage", "supplemented", "--max-edge", "16", "--step", "4",
                "--join-max-edge", "128", "--join-min-angle", "35", "--join-degree-cap", "3"});
        var row = Files.readAllLines(output).get(1).split(",");
        assertEquals("2", row[4]);
        assertEquals("1", row[5]);
        assertEquals("0", row[6]);
        assertEquals("0", row[10]);
        assertEquals("supplemented", row[13]);
        assertEquals("1", row[14]);
        assertEquals("2", row[15]);
        assertEquals("0", row[16]);
        assertEquals("1", row[17]);
        assertEquals("0", row[18]);
    }

    @Test
    void emptyPrimaryKeepsTheProductionEarlyReturnWithNoExistingRoads() throws Exception {
        Path cases = directory.resolve("empty-primary.json");
        Path output = directory.resolve("empty-primary.csv");
        Files.writeString(cases, """
                {"format":1,"terrain":"flat-y0","cases":[
                  {"name":"empty","points":[[0,0],[128,0],[256,0]]}
                ]}
                """);
        SharedTopologyReplay.main(new String[]{"--cases-file", cases.toString(), "--out", output.toString(),
                "--stage", "supplemented", "--max-edge", "16", "--step", "4",
                "--join-max-edge", "256"});
        var row = Files.readAllLines(output).get(1).split(",");
        assertEquals("0", row[4]);
        assertEquals("3", row[5]);
        assertEquals("3", row[6]);
        assertEquals("0", row[14]);
        assertEquals("0", row[17]);
    }
}
