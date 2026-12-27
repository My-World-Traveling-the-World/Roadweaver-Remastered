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
    void successfulRoadReturnMarksThePublishedCandidateCompleteBeforeRollbackRuns() throws Exception {
        var unit = parse("pathlogic/core/Road.java");
        var methods = new ArrayList<MethodTree>();
        new TreeScanner<Void, Void>() {
            @Override public Void visitMethod(MethodTree node, Void ignored) {
                if (node.getName().contentEquals("tryGenerateRoadCandidate")) methods.add(node);
                return super.visitMethod(node, ignored);
            }
        }.scan(unit, null);
        assertEquals(1, methods.size());
        boolean[] complete = {false};
        int[] deliveries = {0};
        new TreeScanner<Void, Void>() {
            @Override public Void visitAssignment(AssignmentTree node, Void ignored) {
                if (node.getVariable().toString().equals("completed") && node.getExpression().toString().equals("true")) {
                    complete[0] = true;
                }
                return super.visitAssignment(node, ignored);
            }
            @Override public Void visitReturn(ReturnTree node, Void ignored) {
                if (node.getExpression() != null && node.getExpression().toString().equals("rd")) {
                    deliveries[0]++;
                    assertTrue(complete[0], "成功交付前必须解除finally中的未完成候选回滚");
                }
                return super.visitReturn(node, ignored);
            }
        }.scan(methods.getFirst(), null);
        assertEquals(1, deliveries[0]);
    }
    @Test
    void realProfileRepairReceivesThePhysicalTunnelSelectorAndTheCurrentWorld() throws Exception {
        var road = parse("pathlogic/core/Road.java");
        var dispatchPath = only(calls(road, "TargetYComputation.computeTargetY"));
        var dispatch = (MethodInvocationTree) dispatchPath.getLeaf();
        var ownerPath = dispatchPath;
        while (!(ownerPath.getLeaf() instanceof MethodTree)) ownerPath = ownerPath.getParentPath();
        var delegate = assertInstanceOf(MethodTree.class, ownerPath.getLeaf());
        assertEquals(7, delegate.getParameters().size(), "候选只交接站序、跨度、采样与断面选择");
        assertTrue(delegate.getParameters().stream().noneMatch(parameter ->
                        Set.of("level", "cfg", "genConfig").contains(parameter.getName().toString())),
                "世界和配置统一读取本条道路的所有者字段");
        var request = assertInstanceOf(NewClassTree.class, dispatch.getArguments().getFirst());
        assertEquals("level", request.getArguments().getFirst().toString());
        assertEquals("genConfig", request.getArguments().get(5).toString());
        var options = assertInstanceOf(NewClassTree.class, dispatch.getArguments().getLast());
        var selector = assertInstanceOf(LambdaExpressionTree.class, options.getArguments().getLast());
        var mask = assertInstanceOf(MethodInvocationTree.class, selector.getBody());
        assertEquals("RoadSpanProfileOps.excavationMask", mask.getMethodSelect().toString());
        var selected = assertInstanceOf(MethodInvocationTree.class, mask.getArguments().get(1));
        assertEquals("sections.apply", selected.getMethodSelect().toString(),
                "正式隧道掩码须保留已选的明挖区间和开放断面");
        var extraction = assertInstanceOf(MethodInvocationTree.class, selected.getArguments().getFirst());
        assertEquals("PathSpanExtractor.refineTunnelSpans", extraction.getMethodSelect().toString());
        assertEquals(List.of("spans", "segments", "preview", "level", "cache"),
                extraction.getArguments().stream().map(Object::toString).toList());
        var target = parse("pathlogic/core/TargetYComputation.java");
        var solve = (MethodInvocationTree)only(calls(target, "TargetProfileSolver.applyProfileSolver")).getLeaf();
        assertEquals(5, solve.getArguments().size());
        assertEquals("ProfileFailureFiles.recorder(request, prepared)", solve.getArguments().getLast().toString(),
                "拒绝快照必须使用本次求坡的站序和同批路幅精采");
        assertEquals("shortDeckFloors", solve.getArguments().get(3).toString(),
                "必须把短跨的甲板高度窗口交给正式求解器");
        var repair = assertInstanceOf(NewClassTree.class, solve.getArguments().get(1));
        assertEquals("TargetProfileRepair", repair.getIdentifier().toString());
        var factory = assertInstanceOf(LambdaExpressionTree.class, repair.getArguments().getFirst());
        assertEquals("constraints", factory.getParameters().getFirst().getName().toString());
        var repairOptions = assertInstanceOf(NewClassTree.class, factory.getBody());
        assertEquals("TargetProfileRepair.Options", repairOptions.getIdentifier().toString());
        // 中心站携带精采后确定的洞内高程，物理选择器仍负责确认洞身。
        var arguments = repairOptions.getArguments();
        assertEquals("plannedWholeStepPairs", arguments.get(arguments.size() - 5).toString(),
                "新候选的具体整格许可必须进入真实纵断面回调");
        assertEquals("isCrossing", arguments.get(arguments.size() - 4).toString(),
                "整格许可必须排除完整桥涵和干跨，不能只传桥掩码");
        var registered = only(calls(target, "LegacyTargetProfile.candidate"));
        var proposalCall = assertInstanceOf(MethodInvocationTree.class, registered.getLeaf());
        assertSame(proposalCall, arguments.get(arguments.size() - 3),
                "完整候选须在取得正式约束后创建，包含本轮内部平台及复用锚点");
        assertEquals(List.of("proposalInitial", "proposalStations", "spans", "cfg", "proposalLocks"),
                proposalCall.getArguments().subList(0, 5).stream().map(Object::toString).toList());
        assertEquals(List.of("proposalPasses", "constraints"),
                proposalCall.getArguments().subList(5, 7).stream().map(Object::toString).toList());
        only(calls(target, "ProfileCandidateScope.registerLegacy"));
        var legacy = parse("pathlogic/core/LegacyTargetProfile.java");
        var complete = calls(legacy, "apply").stream()
                .filter(path -> ((MethodInvocationTree) path.getLeaf()).getArguments().size() == 8
                        && ((MethodInvocationTree) path.getLeaf()).getArguments().getLast().toString().equals("true"))
                .toList();
        var proposal = only(complete);
        boolean lazy = false;
        for (var parent = proposal.getParentPath(); parent != null; parent = parent.getParentPath()) {
            if (parent.getLeaf() instanceof LambdaExpressionTree) lazy = true;
        }
        assertTrue(lazy, "完整旧链保持按需计算，普通成功时不重复跑整段规划");
        assertEquals(2, calls(legacy, "ProfileCandidateScope.registerLegacy").size(),
                "新旧候选入口均登记同一条走廊，恢复器才可发现可用候选");
        assertEquals("tunnelSelector", arguments.get(arguments.size() - 2).toString());
        assertEquals("centers", arguments.getLast().toString());
    }

    @Test
    void bridgeAndCulvertPlanningUseOfflineWaterSamples() throws Exception {
        var target = parse("pathlogic/core/TargetYComputation.java");
        var solve = (MethodInvocationTree)only(calls(target, "TargetProfileSolver.applyProfileSolver")).getLeaf();
        var deck = assertInstanceOf(LambdaExpressionTree.class, solve.getArguments().get(2));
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
        var waterFinalizer = parse("pathlogic/core/RoadWaterFinalizer.java");
        var waterPasses = calls(unit, "RoadWaterFinalizer.finish");
        assertEquals(2, waterPasses.size(), "定稿和末次路幅改线共用水域终验");
        for (var pass : waterPasses) {
            var arguments = ((MethodInvocationTree) pass.getLeaf()).getArguments();
            assertEquals(List.of("this", "rd", "cache", "terrain", "streams", "automatic", "buildIntent"),
                    arguments.stream().map(Object::toString).toList());
        }
        var calls = new ArrayList<>(calls(waterFinalizer, "RoadBuildEvidence.validation"));
        calls.addAll(calls(unit, "RoadBuildEvidence.validation"));
        assertEquals(2, calls.size());
        only(calls(unit, "RoadStructureFinalizer.finish"));
        var structure = parse("pathlogic/core/RoadStructureFinalizer.java");
        var structureCall = only(calls(structure, "RoadBuildEvidence.validation"));
        var structureArguments = ((MethodInvocationTree) structureCall.getLeaf()).getArguments();
        assertEquals("structureValidation.safe()", structureArguments.get(4).toString());
        assertEquals("structureValidation.reason()", structureArguments.get(5).toString());
        calls.add(1, structureCall);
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
        var chunk = parse("worldgen/road/RoadChunkConstruction.java");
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
