/* 文件职责：预算生产接线不能只剩离线端口或注释。 */
package net.shiroha233.roadweaver.architecture;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import javax.tools.ToolProvider;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ConstructionBudgetWiringTest {
    @Test void liveBackfillAndRouteUseBudgetAndAttemptedResultPorts() throws Exception {
        var backfill = methods("generation/LoadedChunkRoadBackfill.java");
        assertTrue(backfill.get("placeLoadedChunks").stream().anyMatch(body ->
            body.contains("new ConstructionTimeBudget(System::nanoTime)") && body.contains("verified, attempted")),
            "生产回填必须构造默认时间预算并回传真正尝试的集合");
        var route = methods("route/RouteChunkPreloader.java");
        assertTrue(route.get("placeBatch").stream().anyMatch(body -> body.contains(
            "LoadedChunkRoadBackfill.placePreloadedChunks(level, ready, attempted)")),
            "手绘生产端口不能丢弃预算等待状态");
        var deferred = methods("generation/DeferredInitialRoadConstructionService.java");
        assertTrue(deferred.get("tick").stream().anyMatch(body -> body.contains(
            "placeSelectedLoadedChunks(level, loadedForThisDrain, attempted)")
                && body.contains("state.pending.settle(sample, attempted,")),
            "后台调度必须把真实尝试集合交给队列结案");
        var settlement = methods("generation/DeferredChunkQueue.java").get("settle").getFirst();
        assertTrue(settlement.contains("!attempted.contains(key)") && settlement.contains("hint(key)")
                && settlement.contains("settled.test(key) && remove(key)"),
            "预算未触达的区块应继续待办，实际结案后才能移除");
    }
    @Test void sharedBridgeProductionUsesSparseIndexWithoutSuppressingDebugPairs() throws Exception {
        var bodies = methods("pathlogic/bridge/BridgeShareService.java").get("inspect");
        assertNotNull(bodies);assertEquals(1,bodies.size());
        String body = bodies.getFirst();
        assertTrue(body.contains("BridgePairIndex.sparseBatch("),"离线索引不能脱离生产入口");
        assertTrue(body.contains("!logPairs") && body.contains("index.afterInts(i, radius)"),"必须保留完整DEBUG并实际消费有序候选");
        assertTrue(body.contains("nearby.getInt(pair)"),"不能计算候选后仍忽略索引输出");
    }
    @Test void roadConstructionUsesReadOnlySpanMasksAndKeepsMutableHeightAndBridgeCopies() throws Exception {
        var bodies=methods("worldgen/road/PathFeature.java").get("processRoadSlice");assertNotNull(bodies);assertEquals(1,bodies.size());
        var station = methods("pathlogic/construction/ConstructionStationWork.java");
        String body=bodies.getFirst()+station.get("accept").getFirst()+station.get("buildPavement").getFirst();
        assertTrue(body.contains("ConstructionSpanMasks.of(data, cfg.bridgeRampSegments())"),"生产必须按同一冻结道路和坡道配置复用");
        for(String call:List.of("networkReuseAt(i)","protectedGapAt(i)","preserveGradeAt(i)","directCrossingAt(i)","tunnelAt(i)"))
            assertTrue(body.contains("spanMasks."+call) || body.contains("inputs.spanMasks()."+call),"生产必须实际消费掩码: "+call);
        assertTrue(body.contains("buildFrame.copyForUser()"),"运行期桥晋级必须持有独立可变副本");
        assertTrue(body.contains("targetY.stream().mapToInt(Integer::intValue).toArray()"),"铺装使用片段自有高程，不能跨区块共享可变数组");
    }

    @Test void liveConstructionUsesSynchronousCursorAndKeepsFinalizationOutsideIt() throws Exception {
        String slice=methods("worldgen/road/PathFeature.java").get("processRoadSlice").getFirst();
        assertTrue(slice.contains("new net.shiroha233.roadweaver.pathlogic.construction.ConstructionSliceState"));
        assertTrue(slice.contains("state.cursor().runAll(work)"));
        assertTrue(compact(slice).contains(compact(
                "new net.shiroha233.roadweaver.pathlogic.construction.WorldConstructionStationAccess(world, server, cfg)")),
                "隧道适配器须使用当前施工片段的配置快照");
        assertTrue(compact(slice).contains(compact("boolean completed=state.completed()"
                +"&&refusalSink.stations().values().stream().noneMatch(PathFeature::mustRemainUnbuilt);")));
        assertTrue(slice.contains("return completed"));
        assertFalse(slice.contains("markComplete("));assertFalse(slice.contains("releaseChunk("));
        var all=methods("worldgen/road/PathFeature.java").get("placeChunk");
        assertTrue(all.stream().anyMatch(body->body.contains("DecorationExecutor.tryPlaceDecorations(decorations, currentChunk)")
                && body.contains("RoadConstructionLedger.markComplete(") && body.contains("ConstructionChunkTransaction") && body.contains("HugeTreeReservation.releaseChunk(")));
    }
    @Test void worldStationAdapterOnlyForwardsOriginalOperationsInOriginalArgumentOrder() throws Exception {
        var adapter=methods("pathlogic/construction/WorldConstructionStationAccess.java");
        var parsedAdapter=parsedMethods(Path.of("src/main/java/net/shiroha233/roadweaver/pathlogic/construction/WorldConstructionStationAccess.java"));
        var chunkForwarding=Map.of(
            "tunnel","{RoadTunnelBuilder.processSegment(world,new RoadTunnelBuilder.SegmentRequest(data,seg,index,centers,profile,junction,chunk,tunnelSettings),consumer);}",
            "grade","{return SegmentPaver.planGrade(world,seg,index,centers,profile,tunnel,crossing,chunk);}",
            "pave","{return SegmentPaver.paveSegment(world,new SegmentPaver.PaveRequest(data,seg,index,centers,profile,grade,type,materials,slabs,random,cfg,refusals,portal,tunnelPavement,chunk));}",
            "apply","{RoadTunnelBuilder.apply(world,plan,chunk);}"
        );
        // 区块重载只追加施工归属，先逐项锁定它的签名和转发，再核对全部旧重载。
        for(var entry:chunkForwarding.entrySet()) {
            var overloads=parsedAdapter.get(entry.getKey()).stream()
                .filter(method->!method.getParameters().isEmpty()
                    && compact(method.getParameters().getLast().toString()).equals("ChunkPoschunk")).toList();
            assertEquals(1,overloads.size(),"每个施工端口只能追加一个区块重载 "+entry.getKey());
            var overload=overloads.getFirst();
            var parameters=overload.getParameters();
            var originalParameters=parameters.subList(0,parameters.size()-1).stream()
                .map(parameter->compact(parameter.toString())).toList();
            assertTrue(parsedAdapter.get(entry.getKey()).stream().anyMatch(method->
                method.getParameters().stream().map(parameter->compact(parameter.toString())).toList().equals(originalParameters)
                    && compact(method.getReturnType().toString()).equals(compact(overload.getReturnType().toString()))),
                "追加区块参数前的签名及返回类型必须沿用原重载 "+entry.getKey());
            assertEquals(compact(entry.getValue()),compact(overload.getBody().toString()),
                "施工区块必须按末位原样转发，且不夹带其他操作 "+entry.getKey());
            assertTrue(adapter.get(entry.getKey()).remove(overload.getBody().toString()));
        }
        assertEquals(List.of(
                        compact("{this(world,server,ConfigService.get().snapshot());}"),
                        compact("{this(world,server,TunnelBuildSettings.from(config),config);}"),
                        compact("{this(world,server,tunnelSettings,ConfigService.get().snapshot());}")),
                adapter.remove("<init>").stream().map(ConstructionBudgetWiringTest::compact).toList(),
                "正式入口共用施工快照，兼容入口在适配器创建时截取配置");
        var expected=Map.ofEntries(
            Map.entry("seaLevel",List.of("{return server.getSeaLevel();}")),
            Map.entry("height",List.of("{return world.getHeight(type,x,z);}")),
            Map.entry("buoy",List.of("{BuoyBuilder.placeBuoy(world,middle,sea,random,cfg);}")),
            Map.entry("templateBridge",List.of("{return BridgeSegmentPlannerNew.processSegment(world,chunk,data,line,seg,middle,prev,deck,landing,config);}")),
            Map.entry("proceduralBridge",List.of("{return BridgeSegmentPlanner.processSegment(world,data,seg,middle,prev,next,width,actual,index,random,cfg,ranges,station,context,line);}")),
            Map.entry("tunnel",List.of("{RoadTunnelBuilder.processSegment(world,new RoadTunnelBuilder.SegmentRequest(data,seg,index,centers,profile,junction,null,tunnelSettings),consumer);}")),
            Map.entry("terrain",List.of("{return RoadConstructionSafety.terrainHeight(world,x,z);}")),
            Map.entry("grade",List.of("{return SegmentPaver.planGrade(world,seg,index,centers,profile,tunnel,crossing);}")),
            Map.entry("pave",List.of("{return SegmentPaver.paveSegment(world,new SegmentPaver.PaveRequest(data,seg,index,centers,profile,grade,type,materials,slabs,random,cfg,refusals,false,false,null));}","{return SegmentPaver.paveSegment(world,new SegmentPaver.PaveRequest(data,seg,index,centers,profile,grade,type,materials,slabs,random,cfg,refusals,portal,tunnelPavement,null));}")),
            Map.entry("apply",List.of("{RoadTunnelBuilder.apply(world,plan);}")),
            Map.entry("bankSign",List.of("{SkippedBridgeBankSignPlanner.addIfSkippedBridgeBank(world,decorations,averaged,next,prev,width,skipped,index);}")),
            Map.entry("decorate",List.of("{DecorationPlanner.addDecoration(world,decorations,averaged,index,next,prev,centers,width,random,intervalStation,interval,mode);}"))
        );
        assertEquals(expected.keySet(),adapter.keySet(),"适配器不能夹带结案、读写或随机操作");
        for(var entry:expected.entrySet()) {
            var actual=adapter.get(entry.getKey()).stream().map(body->body.replaceAll("\\s+", "")).sorted().toList();
            var frozen=entry.getValue().stream().map(body->body.replaceAll("\\s+", "")).sorted().toList();
            assertEquals(frozen,actual,"原操作参数及转发次数不可改变:"+entry.getKey());
        }
    }
    @Test void chunkWorldAdapterRetainsFrozenTransactionOperations() throws Exception {
        // 冻结样本来自新版中间提交，逐项核对沿用操作，并单独检查本轮有意调整的边界。
        var frozen=parsedMethods(Path.of("src/test/resources/construction/chunk-transaction-5b399d5.java.txt"));
        var old=frozen.get("placeChunk").stream().filter(m->m.getParameters().size()==6).toList();
        assertEquals(1,old.size());
        var original=(TryTree)old.getFirst().getBody().getStatements().getFirst();
        var statements=original.getBlock().getStatements();
        assertEquals(20,statements.size(),"冻结旧入口发生变化时必须逐句重新核实");
        var live=methods("worldgen/road/PathFeature.java");
        java.util.function.BiConsumer<String,String> same=(name,body)-> {
            assertEquals(1,live.get(name).size(),name);
            assertEquals(compact(body),compact(live.get(name).getFirst()),name);
        };
        var initial=(VariableTree)statements.get(0);
        same.accept("loadInitial","{return "+initial.getInitializer()+";}");
        var empty=(IfTree)statements.get(1);
        // 本轮唯一有意增加的事务语义：临时不可用在旧空判据前拒绝，其他冻结操作继续逐句对拍。
        same.accept("isEmpty","{plan.requireAvailable();return "+((ParenthesizedTree)empty.getCondition()).getExpression()+";}");
        var emptyBody=((BlockTree)empty.getThenStatement()).getStatements();
        same.accept("emptyPlan","{"+join(emptyBody.subList(0,emptyBody.size()-1))+"}");
        StringBuilder prepare=new StringBuilder("{");
        for(int i=2;i<=9;i++) {
            var statement=statements.get(i);
            if(statement instanceof VariableTree variable)
                prepare.append(variable.getName()).append("=").append(variable.getInitializer()).append(';');
            else prepare.append(statement);
        }
        // 原有阶段对拍仍覆盖，新增的施工版本要和落块证据一起传到结案阶段。
        same.accept("prepare",prepare.append('}').toString()
                .replace("prepareConstructionChunk(", "WorldgenAvoidance.prepareConstructionChunk(")
                .replace("refusals=", "constructionVersions=new HashMap<>();refusals="));
        same.accept("process","{"+statements.get(10).toString()
                .replace("incompleteRoads, refusals", "incompleteRoads, constructionVersions, refusals")+"}");
        var repair=(IfTree)statements.get(13);
        same.accept("repairRefusals","{RefusalRepair result=persistConstructionRefusalGaps(server,refusals);"
                +"refusalWriteFailed=result==RefusalRepair.WRITE_FAILED;return result==RefusalRepair.APPLIED;}");
        var repairBody=((BlockTree)repair.getThenStatement()).getStatements();
        var refreshed=(VariableTree)repairBody.get(1);
        same.accept("loadRefreshed","{return "+refreshed.getInitializer()+";}");
        // 已落盘的普通保护原因可清掉，危险拒建须跨重放继续控制未施工结案。
        same.accept("resetRefusals","{for(RefusalAccumulator refusal:refusals.values()){"
                +"refusal.stations().values().removeIf((reason)->!mustRemainUnbuilt(reason));}"
                +"refusals.values().removeIf((refusal)->refusal.stations().isEmpty());}");
        same.accept("decorate","{DecorationExecutor.tryPlaceDecorations(decorations,currentChunk);}");
        same.accept("commitCompleted","{for(long roadFingerprint : completedRoads){"
                +"markCurrentConstruction(roadFingerprint,()->RoadConstructionLedger.markComplete(server,currentChunk,roadFingerprint));}}");
        assertTrue(compact(live.get("markCurrentConstruction").getFirst()).contains(
                compact("if(!RoadShardStorage.commitConstruction(server,roadFingerprint,constructionVersions.get(roadFingerprint),mark))"
                        +"throw new RoadChunkPlan.Deferred();")));
        String notify="if(!completedRoads.isEmpty())net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi.completed(server,currentChunk.x,currentChunk.z);";
        // 结案行为有意改变：只有该路的拒建才能停止重试，且施工返回值仍表示真实落块。
        var finish = compact(live.get("finish").getFirst());
        assertFalse(finish.contains("WorldgenPreviewApi.completed("));
        // 结案须受写盘结果与本道路是否完成约束。拒建分类由正式回填的落块测试验收。
        assertTrue(finish.contains(compact("if(!refusalWriteFailed&&!refusals.isEmpty())")));
        assertTrue(finish.contains(compact("incompleteRoads.contains(roadFingerprint)")));
        assertTrue(finish.contains(compact("markCurrentConstruction(roadFingerprint,"
                +"()->RoadConstructionLedger.markAbandoned(server,currentChunk,roadFingerprint));")));
        assertTrue(finish.endsWith(compact("return !completedRoads.isEmpty();}")));
        assertFalse(finish.contains("RoadConstructionLedger.markComplete("));
        var release = compact(live.get("release").getFirst());
        assertTrue(release.contains(compact(notify)), "后续片段延后时也须刷新已落块的道路");
        assertTrue(release.contains(compact("finally { HugeTreeReservation.releaseChunk(server,currentChunk); }")),
                "刷新通知异常仍须释放本块树木预留");
    }
    @Test void realChunkEntryUsesPhaseObservedTransaction() throws Exception {
        // 计时组件行为测试不能替代真实入口；同时守住世界入口和事务包装两段接线。
        var entry=methods("worldgen/road/PathFeature.java").get("placeChunk").stream()
                .map(ConstructionBudgetWiringTest::compact).toList();
        assertTrue(entry.stream().anyMatch(body->body.contains(
                ".run(server.dimension().location()+\":\"+currentChunk.x+\",\"+currentChunk.z)")));
        var run=methods("pathlogic/construction/ConstructionChunkTransaction.java").get("run").stream()
                .map(ConstructionBudgetWiringTest::compact).toList();
        assertTrue(run.contains("{returnexecute(ConstructionPhaseTiming.wrap(access,context));}"));
    }
    private static String join(List<? extends StatementTree> statements) {
        return statements.stream().map(tree->tree.toString()+(tree instanceof VariableTree?";":""))
                .collect(java.util.stream.Collectors.joining());
    }
    private static String compact(String value) {
        // 只忽略格式空白，不忽略调用、参数或分支。
        return value.replaceAll("\\s+", "");
    }
    private static Map<String,List<MethodTree>> parsedMethods(Path source) throws Exception {
        var compiler=Objects.requireNonNull(ToolProvider.getSystemJavaCompiler());
        var result=new HashMap<String,List<MethodTree>>();
        String text=Files.readString(source);
        var file=new javax.tools.SimpleJavaFileObject(java.net.URI.create("string:///Fixture.java"),javax.tools.JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignore){return text;}
        };
        try(var manager=compiler.getStandardFileManager(null,null,java.nio.charset.StandardCharsets.UTF_8)) {
            var task=(JavacTask)compiler.getTask(null,manager,null,List.of("-proc:none"),null,List.of(file));
            for(var unit:task.parse())new TreeScanner<Void,Void>() {
                @Override public Void visitMethod(MethodTree tree,Void unused) {
                    if(tree.getBody()!=null)result.computeIfAbsent(tree.getName().toString(),k->new ArrayList<>()).add(tree);
                    return super.visitMethod(tree,unused);
                }
            }.scan(unit,null);
        }
        return result;
    }
    private static Map<String,List<String>> methods(String relative) throws Exception {
        Path root=Path.of("src/main/java/net/shiroha233/roadweaver");
        assertTrue(Files.isRegularFile(root.resolve(relative)),"生产接线源文件必须存在");
        var compiler=Objects.requireNonNull(ToolProvider.getSystemJavaCompiler());
        var result=new HashMap<String,List<String>>();
        try(var manager=compiler.getStandardFileManager(null,null,java.nio.charset.StandardCharsets.UTF_8)) {
            var task=(JavacTask)compiler.getTask(null,manager,null,List.of("-proc:none"),null,
                    manager.getJavaFileObjectsFromPaths(List.of(root.resolve(relative))));
            for(var unit:task.parse()) new TreeScanner<Void,Void>() {
                @Override public Void visitMethod(MethodTree tree,Void unused) {
                    if(tree.getBody()!=null) result.computeIfAbsent(tree.getName().toString(),key -> new ArrayList<>()).add(tree.getBody().toString());
                    return super.visitMethod(tree,unused);
                }
            }.scan(unit,null);
        }
        return result;
    }
}
