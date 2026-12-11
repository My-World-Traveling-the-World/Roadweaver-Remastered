/* 文件职责：钉住「隧道能否从河床下方穿过」的判据边界 —— 哨兵、夹取、溢出、严格小于。 */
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
 * 隧道从河床下穿过判据测试（2026-11-15）。
 *
 * <h2>被测的是什么</h2>
 * <p>{@code SpanConflictResolver.tunnelFitsBelowWaterBed(roadY, clearHeight, bedY)}
 * 回答一个问题：<b>一段隧道从河床下面走，会不会顶穿河床？</b>
 * 判据是「隧道净空顶面（{@code roadY + clearHeight - 1}）必须严格低于河床底面」。</p>
 *
 * <p>它决定的是「水面上的桥」还是「水下的隧道」—— 判错方向会直接毁掉地形：
 * 乐观判错 ⇒ 隧道顶穿河床、水灌进隧道；保守判错 ⇒ 明明能走隧道却去架桥。</p>
 *
 * <h2>四个必须钉住的边界</h2>
 * <ol>
 *   <li><b>哨兵值</b>：{@code bedY == Integer.MIN_VALUE} 表示「这里没有河床数据」，
 *       必须返回 {@code false}（不能拿 MIN_VALUE 去比 —— 它是「未知」，不是「很低」）；</li>
 *   <li><b>净空夹取</b>：{@code clearHeight} 被夹到 <b>[2, 16]</b>。
 *       下界 2 防「零净空」，上界 16 防配置写大了把隧道判成不可能；</li>
 *   <li><b>溢出保护</b>：{@code roadY} 接近 {@code Integer.MAX_VALUE} 时，
 *       {@code roadY + clearHeight - 1} 用 int 会溢出成负数 ⇒ 判据反转。
 *       实现里用 {@code long} 承接，这个测试证明它不是多余的；</li>
 *   <li><b>严格小于</b>：顶面<b>等于</b>河床底面时<b>不</b>合格（隧道顶和河床底同高 ⇒ 顶穿）。</li>
 * </ol>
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
        var cfg = ConfigService.get().terrainProfile();
        double chance = cfg.oceanUnderseaChance();
        try {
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
        } finally {
            cfg.setOceanUnderseaChance(chance);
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
