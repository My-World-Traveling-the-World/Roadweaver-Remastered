/* 文件职责：以语法树守住真实世界边界的观测接线，避免仅测试格式器却生产零调用。 */
package net.shiroha233.roadweaver.planning;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.nio.file.*;
import java.util.*;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RouteEvidenceWiringTest {
    @Test
    void realProfileRepairReceivesThePhysicalTunnelSelectorAndTheCurrentWorld() throws Exception {
        var road = parse("pathlogic/core/Road.java");
        var dispatch = (MethodInvocationTree)only(calls(road, "TargetYComputation.computeTargetY")).getLeaf();
        var selector = assertInstanceOf(LambdaExpressionTree.class, dispatch.getArguments().getLast());
        var mask = assertInstanceOf(MethodInvocationTree.class, selector.getBody());
        assertEquals("RoadSpanProfileOps.excavationMask", mask.getMethodSelect().toString());
        var extraction = assertInstanceOf(MethodInvocationTree.class, mask.getArguments().get(1));
        assertEquals("PathSpanExtractor.refineTunnelSpans", extraction.getMethodSelect().toString());
        assertEquals(List.of("spans", "segments", "preview", "level", "cache"),
                extraction.getArguments().stream().map(Object::toString).toList());
        var target = parse("pathlogic/core/TargetYComputation.java");
        var solve = (MethodInvocationTree)only(calls(target, "TargetProfileSolver.applyProfileSolver")).getLeaf();
        assertEquals("shortDeckFloors", solve.getArguments().getLast().toString(),
                "必须把短跨的甲板高度窗口交给正式求解器");
        var repair = assertInstanceOf(LambdaExpressionTree.class, solve.getArguments().get(solve.getArguments().size() - 3));
        var call = assertInstanceOf(MethodInvocationTree.class, repair.getBody());
        // 正式入口除了物理隧道选择还必须保留拒绝见证。
        assertEquals("TargetProfileRepair.solveForRoad", call.getMethodSelect().toString());
        // 中心站携带精采后确定的洞内高程，物理选择器仍负责确认洞身。
        var arguments = call.getArguments();
        assertEquals("plannedWholeStepPairs", arguments.get(arguments.size() - 5).toString(),
                "新候选的具体整格许可必须进入真实纵断面回调");
        assertEquals("isCrossing", arguments.get(arguments.size() - 4).toString(),
                "整格许可必须排除完整桥涵和干跨，不能只传桥掩码");
        assertEquals("fixedCorridor", arguments.get(arguments.size() - 3).toString());
        var registered = only(calls(target, "LegacyTargetProfile.candidate"));
        var proposalCall = assertInstanceOf(MethodInvocationTree.class, registered.getLeaf());
        var declaration = assertInstanceOf(VariableTree.class, registered.getParentPath().getLeaf());
        assertEquals("fixedCorridor", declaration.getName().toString());
        assertEquals(List.of("proposalInitial", "proposalStations", "cfg", "proposalLocks"),
                proposalCall.getArguments().stream().map(Object::toString).toList());
        var legacy = parse("pathlogic/core/LegacyTargetProfile.java");
        var proposal = only(calls(legacy, "proposeMountainProfile"));
        assertInstanceOf(LambdaExpressionTree.class, proposal.getParentPath().getLeaf(),
                "旧式提案须保持按需计算，完整路幅恢复可以取到同走廊注册结果");
        only(calls(legacy, "ProfileCandidateScope.registerLegacy"));
        assertEquals("tunnelSelector", arguments.get(arguments.size() - 2).toString());
        assertEquals("centers", arguments.getLast().toString());
    }

    @Test
    void bridgeAndCulvertPlanningUseOfflineWaterSamples() throws Exception {
        var target = parse("pathlogic/core/TargetYComputation.java");
        var solve = (MethodInvocationTree)only(calls(target, "TargetProfileSolver.applyProfileSolver")).getLeaf();
        var deck = assertInstanceOf(LambdaExpressionTree.class, solve.getArguments().get(solve.getArguments().size() - 2));
        var floor = assertInstanceOf(MethodInvocationTree.class, deck.getBody());
        assertEquals("TargetProfileSolver.deckFloorFromWater", floor.getMethodSelect().toString());
        assertEquals("footprintWater.applyAsInt(station)", floor.getArguments().getFirst().toString(),
                "桥面必须使用与短跨相同的精采水位");
        only(calls(target, "PathSpanExtractor.footprintWaterSurfaceY"));
        var water = parse("pathlogic/validation/FinalRoadWaterValidator.java");
        assertTrue(calls(water, "level.getHeight").isEmpty(), "后台涵洞规划不能拉起实地区块");
        assertTrue(calls(water, "level.getBlockState").isEmpty(), "水域终验不能直接读取实地方块");
        only(calls(water, "accurate.cachedSample"));
    }

    @Test
    void realValidationCallsUseFinalResultsBehindTheExactDiagnosticGate() throws Exception {
        var unit = parse("pathlogic/core/Road.java");
        var calls = calls(unit, "RoadBuildEvidence.validation");
        assertEquals(3, calls.size());
        assertEquals(List.of("\"final-water\"", "\"final-structure\"", "\"validated\""),
                calls.stream().map(p -> ((MethodInvocationTree)p.getLeaf()).getArguments().get(3).toString()).toList());
        for (TreePath path : calls) {
            assertDirectGate(path);
            var arguments = ((MethodInvocationTree)path.getLeaf()).getArguments();
            assertEquals("rd", arguments.get(2).toString());
            assertEquals("level.dimension().location().toString()", arguments.get(0).toString());
            assertEquals("level.getSeed()", arguments.get(1).toString());
        }
        var water = ((MethodInvocationTree)calls.getFirst().getLeaf()).getArguments();
        assertEquals("waterValidation.safe()", water.get(4).toString());
        assertEquals("waterValidation.reason()", water.get(5).toString());
    }

    @Test
    void chunkEvidenceUsesActualAttemptSetsAndCoarseObserverUsesRealCoordinates() throws Exception {
        var chunk = parse("pathlogic/PathFeature.java");
        var event = only(calls(chunk, "RoadBuildEvidence.chunk"));
        assertDirectGate(event);
        var arguments = ((MethodInvocationTree)event.getLeaf()).getArguments();
        assertEquals("slice.road()", arguments.get(2).toString());
        assertEquals("slice.segmentCount()", arguments.get(6).toString());
        var outcome = (MethodInvocationTree)only(calls(chunk, "RoadBuildEvidence.outcome")).getLeaf();
        assertEquals(List.of("completedRoads.contains(fingerprint)", "incompleteRoads.contains(fingerprint)", "abandoned.contains(fingerprint)"),
                outcome.getArguments().stream().map(Object::toString).toList());
        var planner = parse("planning/impl/PipelinePlanner.java");
        var observed = (MethodInvocationTree)only(calls(planner, "pipeline.planTopologyWithShadow")).getLeaf();
        assertEquals(5, observed.getArguments().size(), "必须传实际证据回调，不能落回无关联旧重载");
        var sink = assertInstanceOf(LambdaExpressionTree.class, observed.getArguments().getLast());
        var identity = (MethodInvocationTree)only(calls(TreePath.getPath(planner, sink), "RouteEvidenceId.of")).getLeaf();
        assertEquals(List.of("evidenceDimension", "evidenceSeed", "RouteEvidenceId.endpoint(evidence.fromX(), evidence.fromZ())",
                "RouteEvidenceId.endpoint(evidence.toX(), evidence.toZ())"),
                identity.getArguments().stream().map(Object::toString).toList());
    }

    private static void assertDirectGate(TreePath path) {
        for (var current = path.getParentPath(); current != null; current = current.getParentPath()) {
            if (current.getLeaf() instanceof IfTree branch) {
                ExpressionTree condition = branch.getCondition();
                while (condition instanceof ParenthesizedTree wrapped) condition = wrapped.getExpression();
                // 仅出现调用不够；false && enabled() 的短路假接线必须失败。
                assertEquals("RoadBuildEvidence.enabled()", condition.toString());
                return;
            }
        }
        fail("真实生产观测必须位于显式开关下");
    }

    private static CompilationUnitTree parse(String relative) throws Exception {
        Path root = Files.isDirectory(Path.of("src/main/java")) ? Path.of("src/main/java") : Path.of("common/src/main/java");
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        try (var files = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var task = (JavacTask)compiler.getTask(null, files, null, List.of("-proc:none"), null,
                    files.getJavaFileObjects(root.resolve("net/shiroha233/roadweaver").resolve(relative)));
            return task.parse().iterator().next();
        }
    }

    private static List<TreePath> calls(Tree tree, String method) {
        return calls(new TreePath(assertInstanceOf(CompilationUnitTree.class, tree)), method);
    }

    private static List<TreePath> calls(TreePath path, String method) {
        var found = new ArrayList<TreePath>();
        new TreePathScanner<Void, Void>() {
            @Override public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                if (call.getMethodSelect().toString().equals(method)) found.add(getCurrentPath());
                return super.visitMethodInvocation(call, unused);
            }
        }.scan(path, null);
        return found;
    }
    private static TreePath only(List<TreePath> values) {
        assertEquals(1, values.size());
        return values.getFirst();
    }
}
