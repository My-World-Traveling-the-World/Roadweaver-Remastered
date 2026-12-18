/* 文件职责：检查旧模式分派和世界端口接线，验证桥梁端点在求坡与施工中的分层定位。 */
package net.shiroha233.roadweaver.pathlogic.core;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.nio.file.*;
import java.util.*;
import javax.tools.ToolProvider;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeRangeCalculator;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LegacyTargetProfileWiringTest {
    @Test
    void defaultRecoveryCandidateRunsRealPassesOnItsSelectedFrozenSpans() throws Exception {
        Path root = Files.isDirectory(Path.of("src/main/java")) ? Path.of("src/main/java") : Path.of("common/src/main/java");
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null,
                    files.getJavaFileObjects(root.resolve("net/shiroha233/roadweaver/pathlogic/core/TargetYComputation.java")));
            var unit = task.parse().iterator().next();
            var candidates = new ArrayList<MethodInvocationTree>();
            new TreeScanner<Void, Void>() {
                @Override public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                    if (call.getMethodSelect().toString().equals("LegacyTargetProfile.candidate")) candidates.add(call);
                    return super.visitMethodInvocation(call, unused);
                }
            }.scan(unit, null);
            assertEquals(1, candidates.size());
            var candidate = candidates.getFirst();
            assertEquals(List.of("proposalInitial", "proposalStations", "spans", "cfg", "proposalLocks"),
                    candidate.getArguments().subList(0, 5).stream().map(Object::toString).toList());
            assertEquals("constraints", candidate.getArguments().getLast().toString(),
                    "内部平台和复用锚点必须来自当前正式约束");
            assertEquals("proposalPasses", candidate.getArguments().get(5).toString());
            var portDeclarations = new ArrayList<NewClassTree>();
            new TreeScanner<Void, Void>() {
                @Override public Void visitVariable(VariableTree variable, Void unused) {
                    if (variable.getName().contentEquals("proposalPasses")) {
                        portDeclarations.add(assertInstanceOf(NewClassTree.class, variable.getInitializer()));
                    }
                    return super.visitVariable(variable, unused);
                }
            }.scan(unit, null);
            assertEquals(1, portDeclarations.size());
            var ports = portDeclarations.getFirst();
            assertEquals("LegacyTargetProfile.CandidatePasses", ports.getIdentifier().toString());
            var crossing = new ArrayList<MethodInvocationTree>();
            var undersea = new ArrayList<MethodInvocationTree>();
            new TreeScanner<Void, Void>() {
                @Override public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                    if (call.getMethodSelect().toString().equals("RoadSpanProfileOps.applyCrossingProfiles")) crossing.add(call);
                    if (call.getMethodSelect().toString().equals("UnderseaTunnelPlanner.applyUnderseaTunnelProfile")
                            || call.getMethodSelect().toString().equals("UnderseaTunnelPlanner.convertLongOceanBridgesToUnderseaTunnels")) {
                        undersea.add(call);
                    }
                    return super.visitMethodInvocation(call, unused);
                }
            }.scan(ports.getClassBody(), null);
            assertEquals(1, crossing.size());
            assertEquals(List.of("inputs.centers()", "profile", "inputs.crossingRanges()", "proposalConfig",
                            "footprintWater", "shortDeckFloors"),
                    crossing.getFirst().getArguments().stream().map(Object::toString).toList());
            assertEquals(1, undersea.size(), "候选内部不得转换桥隧类型而沿用旧掩码");
            assertEquals("UnderseaTunnelPlanner.applyUnderseaTunnelProfile", undersea.getFirst().getMethodSelect().toString());
            assertEquals(List.of("RoadSpanProfileOps.toIntegerList(profile)", "selectedSpans", "proposalSegments", "level", "cache",
                            "proposalSamples", "proposalConfig.tunnelClearHeight()"),
                    undersea.getFirst().getArguments().stream().map(Object::toString).toList());
        }
    }

    @Test void crossingMasksPreserveTemporaryEndpointIdentityBeforeTheFirstProfile() {
        var first = new BlockPos(0, 64, 0);
        var second = new BlockPos(0, 64, 0);
        var end = new BlockPos(1, 64, 0);
        var centers = List.of(first, new BlockPos(0, 64, -1), second, end);
        var span = new RoadSpan(second, end, SpanType.BRIDGE);
        assertArrayEquals(new boolean[]{false, false, true, true},
                TargetYComputation.crossings(centers, List.of(span)).bridges());
    }

    @Test void profileAndConstructionUseTheSameBridgeLayerAfterRegrading() {
        var centers = List.of(new BlockPos(0, 60, 0), new BlockPos(1, 60, 0),
                new BlockPos(1, 81, 0), new BlockPos(0, 81, 0));
        var settings = new BridgeRangeCalculator.Settings(true, 0, 0);
        var spans = List.of(new RoadSpan(centers.get(2).below(), centers.get(3).above(), SpanType.BRIDGE));
        var expected = new boolean[]{false, false, true, true};
        assertArrayEquals(expected, TargetYComputation.crossings(centers, spans).bridges());
        assertArrayEquals(expected, BridgeRangeCalculator.compute(settings, centers, spans).isBridge());
        var missing = List.of(new RoadSpan(centers.get(2).east(), centers.get(3), SpanType.BRIDGE));
        assertTrue(TargetYComputation.crossings(centers, missing).ranges().isEmpty());
        assertTrue(BridgeRangeCalculator.compute(settings, centers, missing).mergedRanges().isEmpty());
    }

    @Test
    void legacyRunsOnlyInDpAbsentBranchAndRetainsRealWorldPortOrder() throws Exception {
        Path root = Files.isDirectory(Path.of("src/main/java")) ? Path.of("src/main/java") : Path.of("common/src/main/java");
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var task = (JavacTask)compiler.getTask(null, files, null, List.of("-proc:none"), null,
                    files.getJavaFileObjects(root.resolve("net/shiroha233/roadweaver/pathlogic/core/TargetYComputation.java")));
            var unit = task.parse().iterator().next();
            var found = new ArrayList<TreePath>();
            new TreePathScanner<Void, Void>() {
                public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                    if (call.getMethodSelect().toString().equals("LegacyTargetProfile.apply")) found.add(getCurrentPath());
                    return super.visitMethodInvocation(call, unused);
                }
            }.scan(unit, null);
            assertEquals(1, found.size());
            TreePath current = found.getFirst();
            while (current.getParentPath() != null && !(current.getParentPath().getLeaf() instanceof IfTree)) current = current.getParentPath();
            var dispatch = assertInstanceOf(IfTree.class, current.getParentPath().getLeaf());
            assertEquals("(dpProfile.isPresent())", dispatch.getCondition().toString());
            assertSame(dispatch.getElseStatement(), current.getLeaf());
            var call = (MethodInvocationTree)found.getFirst().getLeaf();
            var ports = assertInstanceOf(NewClassTree.class, call.getArguments().getLast()).getClassBody();
            var portCalls = new LinkedHashMap<String, List<String>>();
            for (var member : ports.getMembers()) if (member instanceof MethodTree method) {
                var statements = method.getBody().getStatements();
                if (method.getName().contentEquals("crossing")) {
                    // 只在false分支里出现方法名仍是空接线，因此要求真实直接调用及原参数。
                    assertEquals(1, statements.size());
                    var statement = assertInstanceOf(ExpressionStatementTree.class, statements.getFirst());
                    var direct = assertInstanceOf(MethodInvocationTree.class, statement.getExpression());
                    assertEquals("RoadSpanProfileOps.applyCrossingProfiles", direct.getMethodSelect().toString());
                    assertEquals(List.of("centers", "profile", "crossingRanges", "cfg",
                            "footprintWater", "shortDeckFloors"),
                            direct.getArguments().stream().map(Object::toString).toList());
                } else if (method.getName().contentEquals("undersea")) {
                    var converted = assertInstanceOf(VariableTree.class, statements.getFirst());
                    var conversion = assertInstanceOf(MethodInvocationTree.class, converted.getInitializer());
                    assertEquals("UnderseaTunnelPlanner.convertLongOceanBridgesToUnderseaTunnels", conversion.getMethodSelect().toString());
                    assertEquals(List.of("spans", "segments", "level", "cache", "footprintSamples"),
                            conversion.getArguments().stream().map(Object::toString).toList());
                    var returned = assertInstanceOf(ReturnTree.class, statements.getLast());
                    assertEquals("undersea", returned.getExpression().toString());
                    var result = assertInstanceOf(VariableTree.class, statements.get(statements.size() - 2));
                    assertEquals("undersea", result.getName().toString());
                    // 沿直接调用链向内检查，禁止条件表达式或只在不可达分支出现真正的世界操作。
                    ExpressionTree expression = result.getInitializer();
                    while (expression instanceof MethodInvocationTree invocation
                            && invocation.getMethodSelect() instanceof MemberSelectTree selected
                            && selected.getExpression() instanceof MethodInvocationTree inner) expression = inner;
                    var applied = assertInstanceOf(MethodInvocationTree.class, expression);
                    assertEquals("UnderseaTunnelPlanner.applyUnderseaTunnelProfile", applied.getMethodSelect().toString());
                    assertEquals(List.of("RoadSpanProfileOps.toIntegerList(profile)", "spans", "segments", "level", "cache", "footprintSamples", "cfg.tunnelClearHeight()"),
                            applied.getArguments().subList(0, 7).stream().map(Object::toString).toList());
                    var capture = assertInstanceOf(LambdaExpressionTree.class, applied.getArguments().getLast());
                    assertEquals("tunnelCeilings[station] = Math.min(tunnelCeilings[station], maximumY)",
                            capture.getBody().toString(), "海床上界须作为独立硬约束交付末次修坡");
                }
                var names = new ArrayList<String>();
                new TreeScanner<Void, Void>() {
                    public Void visitMethodInvocation(MethodInvocationTree invocation, Void unused) {
                        names.add(invocation.getMethodSelect().toString());
                        return super.visitMethodInvocation(invocation, unused);
                    }
                }.scan(method.getBody(), null);
                portCalls.put(method.getName().toString(), names);
            }
            assertEquals(List.of("RoadSpanProfileOps.applyCrossingProfiles"), portCalls.get("crossing"));
            var sea = portCalls.get("undersea");
            assertNotNull(sea);
            assertEquals(1, Collections.frequency(sea, "UnderseaTunnelPlanner.convertLongOceanBridgesToUnderseaTunnels"));
            assertEquals(1, Collections.frequency(sea, "UnderseaTunnelPlanner.applyUnderseaTunnelProfile"));
            assertTrue(sea.indexOf("UnderseaTunnelPlanner.convertLongOceanBridgesToUnderseaTunnels")
                    < sea.indexOf("UnderseaTunnelPlanner.applyUnderseaTunnelProfile"));
        }
    }
}
