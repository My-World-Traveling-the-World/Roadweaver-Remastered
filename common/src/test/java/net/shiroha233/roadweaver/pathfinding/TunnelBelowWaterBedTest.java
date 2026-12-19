/* 文件职责：核对水下隧道的岩层覆土、洞口和长海桥转换。 */
package net.shiroha233.roadweaver.pathfinding;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner.Water;
import net.shiroha233.roadweaver.pathlogic.validation.FinalOceanTunnelPlanner;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import org.junit.jupiter.api.Test;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.IfTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 海床高度指首个水格。路面上方依次预留 1 至 16 格净空、一层顶板和两层岩石，
 * 最高一层岩石须严格低于水格。未知海床和整数溢出均不能放行。
 */
class TunnelBelowWaterBedTest {

    @Test
    void eachUnderseaOperationLazilySharesOneOriginalSemanticsStationIndex() throws Exception {
        // 世界与群系读取留给既有实服入口；语法树钉住两处真实循环共用已验证的分层定位器。
        Path sourceRoot = Files.isDirectory(Path.of("src/main/java"))
                ? Path.of("src/main/java") : Path.of("common/src/main/java");
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null,
                    files.getJavaFileObjects(sourceRoot.resolve(
                            "net/shiroha233/roadweaver/pathfinding/UnderseaTunnelPlanner.java")));
            var methods = new ArrayList<MethodTree>();
            new TreeScanner<Void, Void>() {
                @Override
                public Void visitMethod(MethodTree method, Void unused) {
                    methods.add(method);
                    return super.visitMethod(method, unused);
                }
            }.scan(task.parse().iterator().next(), null);
            for (var name : List.of("convertLongOceanBridgesToUnderseaTunnels", "applyUnderseaTunnelProfile")) {
                var method = methods.stream().filter(value -> value.getName().contentEquals(name))
                        .filter(value -> !name.equals("applyUnderseaTunnelProfile") || value.getParameters().size() == 8)
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("缺少正式海底规划入口 " + name));
                var statements = method.getBody().getStatements();
                var index = statements.stream().filter(statement -> statement instanceof VariableTree variable
                        && variable.getName().contentEquals("centerIndex")).map(VariableTree.class::cast).findFirst()
                        .orElseThrow(() -> new AssertionError(name + " 没有操作级共享索引"));
                assertEquals("RoadSpanStationIndex", index.getType().toString());
                assertEquals("null", index.getInitializer().toString());
                var loop = statements.stream().filter(statement -> statement instanceof EnhancedForLoopTree value
                        && value.getVariable().getName().contentEquals("span"))
                        .map(EnhancedForLoopTree.class::cast).findFirst()
                        .orElseThrow(() -> new AssertionError(name + " 没有正式跨度循环"));
                assertTrue(statements.indexOf(index) < statements.indexOf(loop), "索引必须属于本次操作，不能每轮跨度重新声明");
                var body = assertInstanceOf(BlockTree.class, loop.getStatement());
                var guard = body.getStatements().stream().filter(statement -> statement instanceof IfTree value
                        && value.getCondition().toString().equals("(centerIndex == null)"))
                        .map(IfTree.class::cast).findFirst()
                        .orElseThrow(() -> new AssertionError(name + " 没有共享索引的惰性初始化判据"));
                var assignment = assertInstanceOf(AssignmentTree.class, assertInstanceOf(ExpressionStatementTree.class,
                        assertInstanceOf(BlockTree.class, guard.getThenStatement()).getStatements().getFirst()).getExpression());
                assertEquals("centerIndex", assignment.getVariable().toString());
                assertEquals("RoadSpanStationIndex.firstMatch(centers)", assignment.getExpression().toString());
                var calls = new ArrayList<MethodInvocationTree>();
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                        calls.add(call);
                        return super.visitMethodInvocation(call, unused);
                    }
                }.scan(method.getBody(), null);
                assertEquals(1, calls.stream().filter(call -> call.getMethodSelect().toString()
                        .equals("RoadSpanStationIndex.firstMatch")).count(), "一轮最多建立一个索引");
                assertEquals(List.of("span.start()", "span.end()"), calls.stream()
                        .filter(call -> call.getMethodSelect().toString().equals("centerIndex.find"))
                        .map(call -> call.getArguments().getFirst().toString()).toList(),
                        "两端共用find，不能改成仅认三维坐标而丢掉同列漂移回退");
                assertTrue(calls.stream().noneMatch(call -> call.getMethodSelect().toString().equals("indexOfXz")),
                        "逐端点兼容入口会再次为整条路建立索引");
            }
        }
    }

    @Test
    void finalOceanTunnelKeepsDryEntrancesAndTheWholeBoreBelowTheBed() {
        // 280 格长海面有可达干岸；同一条路线也覆盖占地侧壁的覆土与终验拒绝。
        var stations = IntStream.range(0, 560).mapToObj(x -> new RoadSegmentPlacement(
                new BlockPos(x, 65, 0), List.of(new BlockPos(x, 65, -1),
                new BlockPos(x, 65, 0), new BlockPos(x, 65, 1)))).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), stations,
                List.of(new RoadSpan(stations.get(140).middlePos(), stations.get(419).middlePos(), SpanType.BRIDGE)),
                java.util.Collections.nCopies(560, 65), 0L, 559L);
        var snapshot = ConfigService.captureRouteSettings();
        var cfg = snapshot.terrainProfile();
        try (var scope = ConfigService.useRouteSettings(snapshot)) {
            snapshot.roadAppearance().setTunnelEnabled(true);
            snapshot.roadAppearance().setLandTunnelEnabled(false);
            cfg.setOceanUnderseaChance(1);
            var tunnel = FinalOceanTunnelPlanner.choose(road,
                    (x, z) -> x >= 140 && x <= 419 ? Water.wet(63, z == 3 ? 36 : 42) : Water.dry(),
                    pos -> true, (x, z, roof) -> (x >= 140 && x <= 419 ? 63 : 65) <= roof,
                    -63, 1, RoadDataValidator::isValidFinalRoad);
            assertEquals(SpanType.TUNNEL, tunnel.spans().getFirst().type());
            assertEquals(65, tunnel.targetY().getFirst());
            assertEquals(65, tunnel.targetY().getLast());
            for (int i = 1; i < 560; i++) {
                if (i >= 140 && i <= 419) assertTrue(tunnel.targetY().get(i) <= UnderseaTunnelPlanner.underseaRoadY(36));
                assertTrue(Math.abs(tunnel.targetY().get(i) - tunnel.targetY().get(Math.max(0, i - 2))) <= 1);
            }
            assertSame(road, FinalOceanTunnelPlanner.choose(road,
                    (x, z) -> x >= 140 && x <= 419 ? Water.wet(63, z == 3 ? -60 : 42) : Water.dry(),
                    pos -> true, (x, z, roof) -> false, -63, 1, ignored -> true));
            assertSame(road, FinalOceanTunnelPlanner.choose(road,
                    (x, z) -> x >= 140 && x <= 419 ? Water.wet(63, 42) : Water.dry(),
                    pos -> true, (x, z, roof) -> false, -63, 1, ignored -> false));
            assertSame(road, FinalOceanTunnelPlanner.choose(road,
                    (x, z) -> x >= 140 && x <= 419 ? Water.wet(63, 42) : Water.dry(),
                    pos -> true, (x, z, roof) -> x == 140, -63, 1, ignored -> true));
            cfg.setOceanUnderseaChance(0);
            assertSame(road, FinalOceanTunnelPlanner.choose(road,
                    (x, z) -> x >= 140 && x <= 419 ? Water.wet(63, 42) : Water.dry(),
                    pos -> true, (x, z, roof) -> false, -63, 1, ignored -> true));
        }
    }

    @Test
    void disabledUnderseaConversionKeepsTheBridgeWithoutSamplingEvenAtFullChance() {
        var stations = IntStream.range(0, 560).mapToObj(x -> new RoadSegmentPlacement(
                new BlockPos(x, 65, 0), List.of(new BlockPos(x, 65, 0)))).toList();
        var centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        var bridge = new RoadSpan(centers.get(140), centers.get(419), SpanType.BRIDGE);
        var road = new RoadData(1, 0, List.of(), List.of(), stations,
                List.of(bridge), java.util.Collections.nCopies(560, 65), 0L, 559L);
        var snapshot = ConfigService.captureRouteSettings();
        snapshot.terrainProfile().setOceanUnderseaChance(1);
        snapshot.roadAppearance().setTunnelEnabled(false);
        snapshot.roadAppearance().setLandTunnelEnabled(true);
        try (var scope = ConfigService.useRouteSettings(snapshot)) {
            assertFalse(UnderseaTunnelPlanner.chooseUnderseaTunnel(bridge, centers));
            assertSame(road, FinalOceanTunnelPlanner.choose(road,
                    (x, z) -> { throw new AssertionError("关闭转洞后无需补采海床"); },
                    pos -> true, (x, z, roof) -> false, -63, 1, ignored -> true));
        }
    }

    @Test
    void oceanBridgesUseTheSameChanceAndRoofThroughoutOneSelection() {
        var stations = IntStream.range(0, 1120).mapToObj(x -> new RoadSegmentPlacement(
                new BlockPos(x, 65, 0), List.of(new BlockPos(x, 65, -1),
                new BlockPos(x, 65, 0), new BlockPos(x, 65, 1)))).toList();
        var bridges = IntStream.of(140, 700).mapToObj(x -> new RoadSpan(stations.get(x).middlePos(),
                stations.get(x + 279).middlePos(), SpanType.BRIDGE)).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), stations, bridges,
                java.util.Collections.nCopies(stations.size(), 65), 0L, 1119L);
        var terrain = ConfigService.get().terrainProfile();
        var appearance = ConfigService.get().roadAppearance();
        double chance = terrain.oceanUnderseaChance();
        boolean enabled = appearance.tunnelEnabled();
        int clearHeight = appearance.tunnelClearHeight();
        try {
            appearance.setTunnelEnabled(true);
            terrain.setOceanUnderseaChance(1);
            appearance.setTunnelClearHeight(5);
            var result = FinalOceanTunnelPlanner.choose(road, (x, z) -> {
                // 首座桥的首列触发热改，下一轮才应采用更高洞壳和零选洞概率。
                if (x == 140 && z == 0) {
                    appearance.setTunnelEnabled(false);
                    appearance.setTunnelClearHeight(16);
                    terrain.setOceanUnderseaChance(0);
                }
                int local = x % 560;
                return local >= 140 && local <= 419 ? Water.wet(63, 42) : Water.dry();
            }, pos -> true, (x, z, roof) -> roof >= 42, -63, 1, candidate -> true);
            assertEquals(List.of(SpanType.TUNNEL, SpanType.TUNNEL), result.spans().stream().map(RoadSpan::type).toList());
            assertEquals(33, result.targetY().get(280));
            assertEquals(33, result.targetY().get(840));
        } finally {
            appearance.setTunnelEnabled(enabled);
            appearance.setTunnelClearHeight(clearHeight);
            terrain.setOceanUnderseaChance(chance);
        }
    }

    @Test
    void actualRoofMustBeBelowTheFirstWaterCell() {
        assertTrue(SpanConflictResolver.tunnelFitsBelowWaterBed(50, 4, 58));
        assertFalse(SpanConflictResolver.tunnelFitsBelowWaterBed(50, 4, 57));
        assertFalse(SpanConflictResolver.tunnelFitsBelowWaterBed(50, 4, 56));
        assertFalse(SpanConflictResolver.tunnelFitsBelowWaterBed(50, 4, 55));
        assertFalse(SpanConflictResolver.tunnelFitsBelowWaterBed(50, 4, 54));
        assertFalse(SpanConflictResolver.tunnelFitsBelowWaterBed(50, 4, Integer.MIN_VALUE));
    }

    @Test
    void roofBoundsAndExtremeHeightsKeepTheirMathematicalMeaning() {
        assertTrue(SpanConflictResolver.tunnelFitsBelowWaterBed(50, 0, 55));
        assertFalse(SpanConflictResolver.tunnelFitsBelowWaterBed(50, 1, 54));
        assertTrue(SpanConflictResolver.tunnelFitsBelowWaterBed(50, 100, 70));
        assertFalse(SpanConflictResolver.tunnelFitsBelowWaterBed(50, 100, 69));
        assertFalse(SpanConflictResolver.tunnelFitsBelowWaterBed(Integer.MAX_VALUE - 2, 16, Integer.MAX_VALUE));
        assertTrue(SpanConflictResolver.tunnelFitsBelowWaterBed(Integer.MAX_VALUE - 6, 2, Integer.MAX_VALUE));
        assertTrue(SpanConflictResolver.tunnelFitsBelowWaterBed(-50, 4, -42));
        assertFalse(SpanConflictResolver.tunnelFitsBelowWaterBed(-50, 4, -43));
        assertTrue(SpanConflictResolver.tunnelFitsBelowWaterBed(Integer.MIN_VALUE, 2, Integer.MIN_VALUE + 6));
    }
}
