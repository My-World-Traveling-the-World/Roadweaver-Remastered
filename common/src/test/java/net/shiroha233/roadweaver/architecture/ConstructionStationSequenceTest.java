/* 文件职责：用编译器解析冻结站循环和生产站动作，证明搬迁未改写世界操作顺序。 */
package net.shiroha233.roadweaver.architecture;
import java.nio.file.*;
import java.util.*;
import javax.tools.*;
import com.sun.source.tree.*;
import com.sun.source.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ConstructionStationSequenceTest {
    @Test void synchronousCursorRetainsFrozenWorldOperationBody() throws Exception {
        String old=Files.readString(Path.of("src/test/resources/construction/station-loop-3e2af6a.java.txt"));
        String production=Files.readString(Path.of("src/main/java/net/shiroha233/roadweaver/pathlogic/construction/ConstructionStationWork.java"));
        String[] before={null};
        MethodTree[] accept={null};
        scan(old,new TreeScanner<Void,Void>() {
            @Override public Void visitForLoop(ForLoopTree tree,Void unused){
                if(tree.getCondition().toString().contains("localIndex < slice.segmentCount()"))before[0]=tree.getStatement().toString();
                return super.visitForLoop(tree,unused);
            }
        });
        scan(production,new TreeScanner<Void,Void>() {
            @Override public Void visitMethod(MethodTree tree,Void unused){
                if(tree.getName().contentEquals("accept"))accept[0]=tree;
                return super.visitMethod(tree,unused);
            }
        });
        assertNotNull(before[0]);assertNotNull(accept[0]);
        var guardedTunnels=new ArrayList<TryTree>();
        var chunkCalls=new HashMap<String,List<MethodInvocationTree>>();
        new TreeScanner<Void,Void>() {
            @Override public Void visitTry(TryTree tree,Void unused) {
                guardedTunnels.add(tree);
                return super.visitTry(tree,unused);
            }
            @Override public Void visitMethodInvocation(MethodInvocationTree tree,Void unused) {
                String name=tree.getMethodSelect().toString();
                if(List.of("access.tunnel","access.grade","access.pave","access.apply").contains(name))
                    chunkCalls.computeIfAbsent(name,key->new ArrayList<>()).add(tree);
                return super.visitMethodInvocation(tree,unused);
            }
        }.scan(accept[0].getBody(),null);
        assertEquals(1,guardedTunnels.size(),"单站只给隧道施工增加临时依赖回退边界");
        var guardedTunnel=guardedTunnels.getFirst();
        assertTrue(guardedTunnel.getResources().isEmpty());
        assertNull(guardedTunnel.getFinallyBlock());
        assertEquals(1,guardedTunnel.getBlock().getStatements().size());
        var tunnelStatement=assertInstanceOf(ExpressionStatementTree.class,guardedTunnel.getBlock().getStatements().getFirst());
        var tunnelCall=assertInstanceOf(MethodInvocationTree.class,tunnelStatement.getExpression());
        assertEquals("access.tunnel",tunnelCall.getMethodSelect().toString());
        assertEquals(1,guardedTunnel.getCatches().size());
        var unavailable=guardedTunnel.getCatches().getFirst();
        assertEquals("RoadChunkPlan.Deferred",unavailable.getParameter().getType().toString());
        assertEquals("unavailable",unavailable.getParameter().getName().toString());
        assertEquals(compact("{releaseClaim.accept(i);throw unavailable;}"),compact(unavailable.getBlock().toString()),
                "临时依赖异常须只撤销本站认领并原样抛回事务");
        var chunkArgumentCounts=Map.of("access.tunnel",8,"access.grade",7,"access.pave",15,"access.apply",2);
        for(var entry:chunkArgumentCounts.entrySet()) {
            var calls=chunkCalls.get(entry.getKey());
            assertNotNull(calls,entry.getKey());
            assertEquals(1,calls.size(),"施工端口只能调用一次 "+entry.getKey());
            assertEquals(entry.getValue().intValue(),calls.getFirst().getArguments().size(),entry.getKey());
            assertEquals("currentChunk",calls.getFirst().getArguments().getLast().toString(),
                    "每个施工操作须收到同一个当前区块 "+entry.getKey());
        }
        String expected=before[0].replace("int i = slice.segmentIndexAt(localIndex);","").replace("continue;","return;")
                .replace("completed[0] = false;","state.fail();").replace("constructionRefused[i] = true;","state.refuse(i);")
                .replace("!(constructionRefused != null && i < constructionRefused.length && constructionRefused[i])","!state.refused(i)");
        expected=compact(expected);
        expected=expected.replace(compact("processedSegments.add(new ProcessedSegment(roadFingerprint, i))"),compact("claim.test(i)"));
        expected=expected.replace(compact("server.getSeaLevel()"),compact("access.seaLevel()"));
        expected=expected.replace(compact("world.getHeight("),compact("access.height("));
        expected=expected.replace(compact("BuoyBuilder.placeBuoy(world,"),compact("access.buoy("));
        expected=expected.replace(compact("BridgeSegmentPlannerNew.processSegment( world,"),compact("access.templateBridge("));
        expected=expected.replace(compact("BridgeSegmentPlanner.processSegment(world,"),compact("access.proceduralBridge("));
        // 定稿桥按甲板和淹没外墙派发。其余世界操作继续与冻结循环对拍。
        String bridgePermission = compact("""
                boolean placedTemplate = line != null && access.templateBridge(currentChunk, data, line, seg, middle, prev,
                        actualDeckY, bridgeSegment.isLanding(i));
                if (!placedTemplate) { if (!centerOwned) {
                """);
        assertTrue(expected.contains(bridgePermission));
        expected = expected.replace(bridgePermission,
                compact("""
                        boolean ownsDeck = centerOwned || bridgeCtx.hasLocalDeck(seg, line);
                        boolean waterCorridor = (ownsDeck || bridgeCtx.hasLocalShell(seg, prev, next, line))
                                && bridgeCtx.plannedSubmerged(i, seg, line, actualDeckY);
                        PlacementResult template = line == null || waterCorridor ? PlacementResult.NO_DECK
                            : access.templateBridge(currentChunk, data, line, seg, middle, prev, actualDeckY, bridgeSegment.isLanding(i));
                        if (template == PlacementResult.BLOCKED) {
                            if (ownsDeck) {
                                state.fail();
                                LOGGER.warn("\\u3010\\u6a21\\u677f\\u6865\\u9047\\u5230\\u4fdd\\u62a4\\u65b9\\u5757\\u6216\\u51c0\\u7a7a\\u53d7\\u963b\\uff0c\\u7ad9\\u70b9\\u6682\\u672a\\u5b8c\\u5de5\\u3011 road={} segment={} pos={}",
                                    roadFingerprint, i, middle);
                            }
                            return;
                        }
                        if (template == PlacementResult.NO_DECK) { if (!ownsDeck && !waterCorridor) {
                        """));
        expected=expected.replace(compact("RoadTunnelBuilder.processSegment(world,"),compact("access.tunnel("));
        // 只移除旧隧道地表兜底，其他世界操作仍按冻结版本对拍。
        int surfaceFallback = expected.indexOf("BlockPosblockedCenter=seg.middlePos();");
        int failureTail = expected.indexOf("state.fail();return;}SegmentPaver.SegmentGradegrade", surfaceFallback);
        assertTrue(surfaceFallback >= 0 && failureTail > surfaceFallback);
        expected = expected.substring(0, surfaceFallback) + expected.substring(failureTail);
        expected=expected.replace(compact("SegmentPaver.planGrade( world,"),compact("access.grade("));
        expected=expected.replace(compact("SegmentPaver.planGrade( world,"),compact("access.grade("));
        expected=expected.replace(compact("SegmentPaver.paveSegment(world,"),compact("access.pave("));
        // 所有隧道共用半格坡面，旧样本没有独立铺面参数。
        expected=expected.replace(compact("tunnel.portal());"),compact("tunnel.portal(),tunnel.active());"));
        expected=expected.replace(compact("RoadTunnelBuilder.apply(world, tunnel)"),compact("access.apply(tunnel)"));
        expected=expected.replace(compact("SkippedBridgeBankSignPlanner.addIfSkippedBridgeBank( world,"),compact("access.bankSign("));
        expected=expected.replace(compact("DecorationPlanner.addDecoration( world,"),compact("access.decorate("));
        // 装饰使用本站定稿高程，避免补建时把自身灯柱计入地表高度；其余动作顺序仍冻结。
        String oldDecoration = compact("access.decorate(decorations, averaged,");
        assertTrue(expected.contains(oldDecoration));
        expected=expected.replace(oldDecoration,compact("access.decorate(decorations, middle.atY(baseYForThis),"));
        expected=expected.replace(compact("refusalSink.stations()"),compact("refusals"));
        // 宽墩邻列由所属区块补建，世界操作顺序仍与冻结循环对拍。
        expected = expected.replace(compact("if (!ownsDeck && !waterCorridor)"), compact("""
                BlockPos pierCenter = line == null ? middle : line.mapRoadPosition(middle);
                boolean localPier = cfg.bridgePierMaxHeight() > 0
                        && segmentIndex % Math.max(3, cfg.bridgePierInterval()) == 0
                        && bridgeCtx.hasLocalPier(pierCenter, cfg.bridgePierWidth());
                if (!ownsDeck && !waterCorridor && !localPier)
                """));
        String actual=accept[0].getBody().toString();
        actual=actual.replace("RoadData data = inputs.data();","");
        actual=actual.replace("long roadFingerprint = inputs.roadFingerprint();","");
        actual=actual.replace("ChunkPos currentChunk = inputs.currentChunk();","");
        actual=actual.replace("RoadChunkSlice slice = inputs.slice();","");
        actual=actual.replace("ModConfig cfg = inputs.cfg();","");
        actual=actual.replace("boolean bridgeEnabled = inputs.bridgeEnabled();","");
        actual=actual.replace("int roadType = inputs.roadType();","");
        actual=actual.replace("int roadWidth = inputs.roadWidth();","");
        actual=actual.replace("List<BlockState> materials = inputs.materials();","");
        actual=actual.replace("List<BlockState> slabMaterials = inputs.slabMaterials();","");
        actual=actual.replace("List<RoadSegmentPlacement> segments = inputs.segments();","");
        actual=actual.replace("List<BlockPos> middlePositions = inputs.middlePositions();","");
        actual=actual.replace("boolean[] isBridge = inputs.isBridge();","");
        actual=actual.replace("List<int[]> bridgeRanges = inputs.bridgeRanges();","");
        actual=actual.replace("boolean[] skipSegments = inputs.skipSegments();","");
        actual=actual.replace("ConstructionSpanMasks.Masks spanMasks = inputs.spanMasks();","");
        actual=actual.replace("boolean useBuoysInstead = inputs.useBuoysInstead();","");
        actual=actual.replace("boolean useBuoysWhenSkipped = inputs.useBuoysWhenSkipped();","");
        actual=actual.replace("boolean[] buoyMarkersForBridge = inputs.buoyMarkersForBridge();","");
        actual=actual.replace("boolean[] buoyMarkersForSkipped = inputs.buoyMarkersForSkipped();","");
        actual=actual.replace("BridgeSegment bridgeSegment = inputs.bridgeSegment();","");
        actual=actual.replace("int deckY = inputs.deckY();","");
        actual=actual.replace("BridgeSegmentPlanner.Context bridgeCtx = inputs.bridgeCtx();","");
        actual=actual.replace("BuildFrame.Frames buildFrame = inputs.buildFrame();","");
        actual=actual.replace("int[] baseYArr = state.profile();","");
        actual=compact(actual);
        // 已锁定异常种类、撤销和重抛顺序，只剔除此处包装再继续冻结世界操作对拍。
        actual=replaceOnce(actual,guardedTunnel.toString(),tunnelStatement.toString());
        for(String name:List.of("access.tunnel","access.grade","access.pave","access.apply")) {
            var call=chunkCalls.get(name).getFirst();
            String originalCall=call.getMethodSelect()+"("+call.getArguments().subList(0,call.getArguments().size()-1)
                    .stream().map(Object::toString).collect(java.util.stream.Collectors.joining(","))+")";
            actual=replaceOnce(actual,call.toString(),originalCall);
        }
        // 边界站按真实路幅和隧道体积准入，并锁住先判路面、按事务懒建洞壳的顺序。
        assertTrue(compact(production).contains("privateTunnelConstructionFootprinttunnelFootprint;"),
                "洞壳索引须由本次施工事务持有，不能每站重建或跨定稿共用");
        actual=replaceOnce(actual,"""
                if (!centerOwned && !templateBridgeCandidate) {
                    boolean localPavement = segments.get(i).positions().stream().anyMatch((pos) -> contains(currentChunk, pos));
                    if (!localPavement) {
                        if (tunnelFootprint == null) {
                            tunnelFootprint = TunnelConstructionFootprint.of(data);
                        }
                        if (!tunnelFootprint.stationTouchesChunk(i, currentChunk, slice.isTunnelJunction(i))) return;
                    }
                }
                ""","if (!centerOwned && !templateBridgeCandidate) return;");
        actual=replaceOnce(actual,"if (centerOwned && cfg.roadAppearance().roadSignsEnabled())",
                "if (cfg.roadAppearance().roadSignsEnabled())");
        // 只剔除新增的桥站成功记录和其失败退出。其余读写顺序仍与原实现逐项比对。
        actual=actual.replace("if(builtBridgeStations!=null)builtBridgeStations.set(i);", "")
                .replace("i,middle);return;}}}else{access.tunnel", "i,middle);}}}else{access.tunnel");
        assertEquals(5, actual.split("releaseClaim\\.accept\\(i\\);", -1).length - 1,
                "剔除临时依赖异常后，仍只有五个显式拒建分支撤回认领");
        actual = actual.replace("releaseClaim.accept(i);", "");
        // 模板桥必要桥面拒建与隧道拒建都交回缺口结算，其他世界操作继续对拍。
        actual = replaceOnce(actual, "refusals.putIfAbsent(i, \"protected-bridge-template\"); state.refuse(i);", "");
        actual = replaceOnce(actual, "refusals.putIfAbsent(i, \"bridge-construction-refused\"); state.refuse(i);", "");
        String protectedRefusal = compact("refusals.putIfAbsent(i, \"protected-tunnel-volume\"); state.refuse(i); state.fail();");
        assertTrue(actual.contains(protectedRefusal));
        actual = actual.replace(protectedRefusal, "");
        String explicitRefusal = compact("if (tunnel.refusalReason() != null) { refusals.putIfAbsent(i, tunnel.refusalReason()); state.refuse(i); }");
        assertTrue(actual.contains(explicitRefusal));
        actual = actual.replace(explicitRefusal, "");
        assertEquals(compact(expected),actual,"仅允许循环控制和状态载体转换，世界写/随机/拒绝/装饰顺序必须相同");
    }
    private static String compact(String value){return value.replaceAll("\\s+","");}
    private static String replaceOnce(String source,String added,String original) {
        String target=compact(added);
        int occurrence=source.indexOf(target);
        assertTrue(occurrence>=0,"允许变化必须出现在冻结对拍正文中 "+target);
        assertEquals(occurrence,source.lastIndexOf(target),"允许变化只能出现一次 "+target);
        return source.replace(target,compact(original));
    }
    private static void scan(String source,TreeScanner<Void,Void> visitor) throws Exception {
        var compiler=Objects.requireNonNull(ToolProvider.getSystemJavaCompiler());
        var file=new SimpleJavaFileObject(java.net.URI.create("string:///Fixture.java"),JavaFileObject.Kind.SOURCE){
            @Override public CharSequence getCharContent(boolean ignore){return source;}};
        try(var manager=compiler.getStandardFileManager(null,null,java.nio.charset.StandardCharsets.UTF_8)){
            var task=(JavacTask)compiler.getTask(null,manager,null,List.of("-proc:none"),null,List.of(file));
            for(var tree:task.parse())visitor.scan(tree,null);
        }
    }
}

