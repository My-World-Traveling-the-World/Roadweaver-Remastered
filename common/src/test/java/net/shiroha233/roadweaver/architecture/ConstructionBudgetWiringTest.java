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
            body.contains("limits = budget(level)") && body.contains("runBackfill(expanded, limits,")
                && body.contains("verified, attempted") && !body.contains("RoadConstructionLedger.flush")),
            "各回填入口共用世界预算并回传真正尝试的集合，写盘统一在刻末执行");
        assertTrue(backfill.get("budget").getFirst().contains(
            "DeferredInitialRoadConstructionService.budget(level).beginTick(level.getServer().getTickCount(), System::nanoTime)"));
        assertTrue(backfill.get("beginTick").getFirst().contains("new ConstructionTimeBudget(clock)"));
        var replay = backfill.get("replayTimed").getFirst();
        assertTrue(replay.contains("!RoadLifecycle.allowsWrites()") && replay.contains("budget.replay.advance("),
                "首轮和跨刻续跑都须经过服务端生命周期检查");
        var route = methods("route/RouteChunkPreloader.java");
        assertTrue(route.get("placeBatch").stream().anyMatch(body -> body.contains(
            "LoadedChunkRoadBackfill.placePreloadedChunks(level, ready, attempted, preload)")
                && body.contains("preload.pausedKey()")),
            "手绘生产端口不能丢弃预算等待状态");
        assertTrue(route.get("request").getFirst().contains("preload.release(key)"), "撤销票据须撤销对应的施工游标");
        var deferred = methods("generation/DeferredInitialRoadConstructionService.java");
        assertTrue(deferred.get("tick").getFirst().contains("state.budget.pendingBackfill()"),
                "只有普通回填才由延迟队列续跑");
        assertTrue(deferred.get("finishTick").getFirst().contains("RoadConstructionLedger.flushBackfill(level)"));
        assertTrue(deferred.get("tick").stream().anyMatch(body -> body.contains(
            "placeSelectedLoadedChunks(level, loadedForThisDrain, attempted)")
                && body.contains("state.pending.settle(sample, attempted,")),
            "后台调度必须把真实尝试集合交给队列结案");
        var settlement = methods("generation/DeferredChunkQueue.java").get("settle").getFirst();
        assertTrue(settlement.contains("!attempted.contains(key)") && settlement.contains("hint(key)")
                && settlement.contains("settled.test(key) && remove(key, expected)"),
            "预算未触达的区块应继续待办，实际结案后只移除本次复核的版本");
    }
    @Test void sharedBridgeProductionUsesSparseIndexWithoutSuppressingDebugPairs() throws Exception {
        var bodies = methods("pathlogic/bridge/BridgeShareService.java").get("inspect");
        assertNotNull(bodies);assertEquals(1,bodies.size());
        String body = bodies.getFirst();
        assertTrue(body.contains("BridgePairIndex.sparseBatch("),"离线索引不能脱离生产入口");
        assertTrue(body.contains("!logPairs") && body.contains("index.afterInts(i, radius)"),"必须保留完整DEBUG并实际消费有序候选");
        assertTrue(body.contains("nearby.getInt(pair)"),"不能计算候选后仍忽略索引输出");
    }
    @Test void roadConstructionUsesFinalizedSpanMasks() throws Exception {
        var bodies=methods("worldgen/road/RoadSliceConstruction.java").get("processRoadSlice");assertNotNull(bodies);assertEquals(1,bodies.size());
        var station = methods("pathlogic/construction/ConstructionStationWork.java");
        String body=bodies.getFirst()+methods("worldgen/road/RoadSliceConstruction.java").get("prepare").getFirst()+station.get("accept").getFirst()+station.get("buildPavement").getFirst();
        assertTrue(body.contains("ConstructionSpanMasks.of(data, cfg.bridgeRampSegments())"),"生产必须按同一冻结道路和坡道配置复用");
        for(String call:List.of("networkReuseAt(i)","protectedGapAt(i)","preserveGradeAt(i)","directCrossingAt(i)","tunnelAt(i)"))
            assertTrue(body.contains("spanMasks."+call) || body.contains("inputs.spanMasks()."+call),"生产必须实际消费掩码: "+call);
    }

    @Test void liveConstructionSharesStationOrderAndKeepsFinalizationOutsideIt() throws Exception {
        var slices = methods("worldgen/road/RoadSliceConstruction.java");
        String slice = slices.get("processRoadSlice").getFirst();
        assertTrue(slice.contains("new ConstructionSliceState"));
        assertTrue(slice.contains("new SliceWork(state, station,"));
        var advance = compact(slices.get("advance").getFirst());
        assertTrue(advance.contains("state.cursor().runAll(station)"));
        assertTrue(advance.contains("state.cursor().advance(1,()->true,station)"));
        assertTrue(compact(slice).contains(compact(
                "new WorldConstructionStationAccess(world, server, cfg)")),
                "隧道适配器须使用当前施工片段的配置快照");
        var finish = slices.get("finishRoadSlice").getFirst();
        assertTrue(compact(finish).contains(compact("boolean completed=state.completed()"
                +"&&refusalSink.stations().values().stream().noneMatch(RoadSliceConstruction::mustRemainUnbuilt);")));
        assertTrue(finish.contains("return completed"));
        assertFalse((slice + advance + finish).contains("markComplete("));
        assertFalse((slice + advance + finish).contains("releaseChunk("));
        var chunk=methods("worldgen/road/RoadChunkConstruction.java");
        assertTrue(chunk.get("loadedCursor").getFirst().contains("ConstructionTransactionCursor.observed(this,"));
        assertTrue(chunk.get("isCurrent").getFirst().contains("RoadWorldgenPlanCache.peek(server, currentChunk, cfg) == plan"));
        var processSlice = chunk.get("processSlice").getFirst();
        assertTrue(processSlice.contains("SliceWork.Status.DISABLED")
                        && processSlice.contains("SliceWork.Status.MALFORMED")
                        && processSlice.contains("malformedRoads.add(fingerprint)"),
                "关闭铺路与格式错误必须进入不同结案状态");
        assertTrue(chunk.get("finish").getFirst().contains("malformedRoads")
                        && chunk.get("finish").getFirst().contains("RoadConstructionLedger.markAbandoned("),
                "格式错误片段结案为未施工后不能无限重试，也不能报成完工");
        var replay = methods("worldgen/road/PathFeature.java").get("advance").getFirst();
        assertTrue(replay.contains(".loadedCursor()") && replay.contains(".advanceUntil(expired)"),
                "已加载区块必须通过带时间预算的游标推进");
        assertTrue(chunk.get("decorate").getFirst().contains("DecorationExecutor.tryPlaceDecorations(decorations, currentChunk, this::roadOccupied)"));
        var decorateSlice = chunk.get("decorateSlice").getFirst();
        assertTrue(decorateSlice.contains("DecorationExecutor.tryPlaceNext(pendingDecorations, currentChunk, this::roadOccupied)")
                && decorateSlice.contains("return !pendingDecorations.hasNext()"), "回填逐件推进，装饰全部结束才结案");
        assertTrue(chunk.get("commitCompleted").getFirst().contains("RoadConstructionLedger.markComplete("));
        assertTrue(chunk.get("run").getFirst().contains("ConstructionChunkTransaction"));
        assertTrue(chunk.get("release").getFirst().contains("HugeTreeReservation.releaseChunk("));
    }
    @Test void worldStationAdapterOnlyForwardsOriginalOperationsInOriginalArgumentOrder() throws Exception {
        var adapter = methods("pathlogic/construction/WorldConstructionStationAccess.java");
        assertEquals(List.of(
                        compact("{this(world,server,ConfigService.get().snapshot());}"),
                        compact("{this(world,server,TunnelBuildSettings.from(config),config);}"),
                        compact("{this(world,server,tunnelSettings,ConfigService.get().snapshot());}")),
                adapter.remove("<init>").stream().map(ConstructionBudgetWiringTest::compact).toList(),
                "正式入口共用施工快照，独立构造入口在创建时截取配置");
        var expected = Map.ofEntries(
            Map.entry("seaLevel", "{return server.getSeaLevel();}"),
            Map.entry("height", "{return world.getHeight(type,x,z);}"),
            Map.entry("buoy", "{BuoyBuilder.placeBuoy(world,middle,sea,random,cfg);}"),
            Map.entry("templateBridge", "{return BridgeSegmentPlannerNew.processSegment(world,config,request);}"),
            Map.entry("proceduralBridge", "{return BridgeSegmentPlanner.processSegment(world,request);}"),
            Map.entry("proceduralBridgeResult", "{return BridgeSegmentPlanner.processSegmentResult(world,request);}"),
            Map.entry("tunnel", "{RoadTunnelBuilder.processSegment(world,new RoadTunnelBuilder.SegmentRequest(data,seg,index,centers,profile,junction,chunk,tunnelSettings),consumer);}"),
            Map.entry("terrain", "{return RoadConstructionSafety.terrainHeight(world,x,z);}"),
            Map.entry("grade", "{return SegmentPaver.planGrade(world,seg,index,centers,profile,tunnel,crossing,chunk);}"),
            Map.entry("pave", "{return SegmentPaver.paveSegment(world,request);}"),
            Map.entry("apply", "{RoadTunnelBuilder.apply(world,plan,chunk);}"),
            Map.entry("bankSign", "{SkippedBridgeBankSignPlanner.addIfSkippedBridgeBank(world,decorations,averaged,next,prev,width,skipped,index);}"),
            Map.entry("decorate", "{DecorationPlanner.addDecoration(world,request);}")
        );
        assertEquals(expected.keySet(), adapter.keySet(), "适配器只能转发世界操作");
        for (var entry : expected.entrySet()) {
            assertEquals(List.of(compact(entry.getValue())),
                    adapter.get(entry.getKey()).stream().map(ConstructionBudgetWiringTest::compact).toList(),
                    "请求及区块归属必须原样转发，不能夹带结案或随机操作 " + entry.getKey());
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
        var live=methods("worldgen/road/RoadChunkConstruction.java");
        java.util.function.BiConsumer<String,String> same=(name,body)-> {
            assertEquals(1,live.get(name).size(),name);
            assertEquals(compact(body),compact(live.get(name).getFirst()),name);
        };
        var initial=(VariableTree)statements.get(0);
        var loadInitial=compact(live.get("loadInitial").getFirst());
        assertTrue(loadInitial.contains(compact("RoadChunkPlan plan = "
                + initial.getInitializer() + ";")) && loadInitial.contains("returnplan;"),
                "计划加载诊断不能改变 checkedPlan 与缓存计划的选择");
        var empty=(IfTree)statements.get(1);
        // 临时不可用先拒绝，再沿用冻结入口的空计划判据。
        same.accept("isEmpty","{plan.requireAvailable();return "+((ParenthesizedTree)empty.getCondition()).getExpression()+";}");
        var emptyBody=((BlockTree)empty.getThenStatement()).getStatements();
        same.accept("emptyPlan","{recordEmptyPlan(server,currentChunk);}");
        same.accept("recordEmptyPlan","{"+join(emptyBody.subList(0,emptyBody.size()-1))+"}");
        same.accept("consumeCachedEmpty","{if(ConstructionChunkTransaction.timingsEnabled())return false;"
                +"RoadChunkPlan cached=RoadWorldgenPlanCache.peek(server,currentChunk,settings);"
                +"if(cached==null||cached.outcome()!=RoadChunkPlan.Outcome.EMPTY_CONFIRMED)return false;"
                +"recordEmptyPlan(server,currentChunk);return true;}");
        // 邻块准备有意改为逐块可让出，循环次序仍与冻结入口的dx外层、dz内层一致。
        same.accept("prepare","{while(!prepareSlice(plan)){}}");
        var prepareSlice = compact(live.get("prepareSlice").getFirst());
        assertTrue(prepareSlice.contains("intdx=nextPreparation/3-1;intdz=nextPreparation%3-1;"));
        assertTrue(prepareSlice.contains(compact("WorldgenAvoidance.prepareConstructionChunk("
                +"world,new ChunkPos(currentChunk.x+dx,currentChunk.z+dz));")));
        assertTrue(prepareSlice.contains(compact("return ++nextPreparation==9;"))
                && prepareSlice.contains("RoadFlowDiagnostics.log(\"construction.prepare.neighbor\""),
                "邻块预备仍按九块顺序推进并记录单块耗时");
        same.accept("process", "{while(!processSlice(plan)) {}}");
        var paint = compact(live.get("processSlice").getFirst());
        assertTrue(paint.contains("sliceConstruction.processRoadSlice(slice,sharedBridges)"));
        assertTrue(paint.contains("SliceWork.Status.DISABLED")
                        && paint.contains("returnnextSlice(slices.size())"),
                "关闭铺路时只跳过当前切片，不能把关闭误标为施工完成");
        assertTrue(paint.contains("SliceWork.Status.MALFORMED")
                        && paint.contains("malformedRoads.add(fingerprint)")
                        && paint.contains("incompleteRoads.add(fingerprint)"),
                "格式错误切片进入未施工结案，不应进入正常站点循环");
        assertTrue(paint.contains("if(!activeSlice.advance(incremental)){")
                && paint.contains("returnfalse;"));
        assertTrue(paint.contains("activeSlice.finish().getAsBoolean()"));
        var repair=(IfTree)statements.get(13);
        var repairRefusals=compact(live.get("repairRefusals").getFirst());
        assertTrue(repairRefusals.contains(compact("RefusalRepair result = "
                + "persistConstructionRefusalGaps(server, refusals);"))
                && repairRefusals.contains("refusalWriteFailed=result==RefusalRepair.WRITE_FAILED;")
                && repairRefusals.contains("returnresult==RefusalRepair.APPLIED;")
                && repairRefusals.contains("RoadFlowDiagnostics.log(\"construction.refusal_repair\""),
                "拒建重写仍按原提交结果结案并记录耗时");
        var repairBody=((BlockTree)repair.getThenStatement()).getStatements();
        var refreshed=(VariableTree)repairBody.get(1);
        var loadRefreshed=compact(live.get("loadRefreshed").getFirst());
        assertTrue(loadRefreshed.contains(compact("RoadChunkPlan plan = "
                + refreshed.getInitializer() + ";")) && loadRefreshed.contains("returnplan;"),
                "缺口重写后仍须读取新版本施工计划");
        // 已落盘的普通保护原因可清掉，危险拒建须跨重放继续控制未施工结案。
        same.accept("resetRefusals","{for(RefusalAccumulator refusal:refusals.values()){"
                +"refusal.stations().values().removeIf((reason)->!RoadSliceConstruction.mustRemainUnbuilt(reason));}"
                +"refusals.values().removeIf((refusal)->refusal.stations().isEmpty());}");
        assertTrue(paint.contains("decorationStamp=plan.densityStamp();"));
        same.accept("decorate","{DecorationExecutor.tryPlaceDecorations(decorations,currentChunk,this::roadOccupied);}");
        var commitCompleted=compact(live.get("commitCompleted").getFirst());
        assertTrue(commitCompleted.contains(compact("markCurrentConstruction(roadFingerprint, "
                + "() -> RoadConstructionLedger.markComplete(server, currentChunk, roadFingerprint));"))
                && commitCompleted.contains("RoadFlowDiagnostics.log(\"construction.ledger.complete\""),
                "施工完工记录保持原提交入口并输出提交耗时");
        var markCurrent = compact(live.get("markCurrentConstruction").getFirst());
        assertTrue(markCurrent.contains(compact("boolean committed = incremental"
                + "? RoadShardStorage.tryCommitConstruction(server, roadFingerprint,"
                + "constructionVersions.get(roadFingerprint), mark)"
                + ": RoadShardStorage.commitConstruction(server, roadFingerprint,"
                + "constructionVersions.get(roadFingerprint), mark);"))
                && markCurrent.contains(compact("if(!committed) throw new RoadChunkPlan.Deferred();")),
                "回填遇后台写锁须延后，世界生成保留原同步记账入口");
        var incrementalRepair = compact(live.get("repairRefusalsSlice").getFirst());
        assertFalse(incrementalRepair.contains("beginBackgroundCommit"),
                "缺口写入不得建立会暂停整个主世界的全局租约");
        assertTrue(incrementalRepair.contains("ThreadPoolManager.TaskRole.POSTPROCESS")
                && incrementalRepair.contains("ConstructionChunkTransaction.RepairStep.PENDING")
                && incrementalRepair.contains("RoadWorldgenPlanCache.refreshExisting(server,currentChunk,cfg)"),
                "正式回填应受管理提交、跨刻等待，并只刷新仍然打开的会话");
        assertTrue(loadRefreshed.contains(compact("if(plan == null || !isCurrent(plan))"
                + "throw new RoadChunkPlan.Deferred();")),
                "后台刷新结果须在主线程复核当前版本后消费");
        String notify="if(!completedRoads.isEmpty())net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi.completed(server,currentChunk.x,currentChunk.z);";
        // 结案行为有意改变：只有该路的拒建才能停止重试，且施工返回值仍表示真实落块。
        var finish = compact(live.get("finish").getFirst());
        assertFalse(finish.contains("WorldgenPreviewApi.completed("));
        // 结案须受写盘结果与本道路是否完成约束。拒建分类由正式回填的落块测试验收。
        assertTrue(finish.contains(compact(
                "if(!refusalWriteFailed&&(!refusals.isEmpty()||!malformedRoads.isEmpty()))")));
        assertTrue(finish.contains(compact("incompleteRoads.contains(roadFingerprint)")));
        assertTrue(finish.contains(compact("markCurrentConstruction(roadFingerprint,"
                +"()->RoadConstructionLedger.markAbandoned(server,currentChunk,roadFingerprint));")));
        assertTrue(finish.endsWith(compact("return !completedRoads.isEmpty();}")));
        assertFalse(finish.contains("RoadConstructionLedger.markComplete("));
        var release = compact(live.get("release").getFirst());
        assertTrue(release.contains(compact(notify)), "后续片段延后时也须刷新已落块的道路");
        assertTrue(release.contains(compact("if (settled) HugeTreeReservation.releaseChunk(server, currentChunk);")),
                "只有区块结案后才允许释放本块巨树预留");
        assertTrue(finish.contains(compact("settled = !refusalWriteFailed && abandoned.containsAll(incompleteRoads);")),
                "缺口写回失败或仍有道路未结案时须继续保护树体");
    }
    @Test void realChunkEntryUsesPhaseObservedTransaction() throws Exception {
        // 计时组件行为测试不能替代真实入口；同时守住世界入口和事务包装两段接线。
        var facade=methods("worldgen/road/PathFeature.java").get("placeChunk").stream()
                .map(ConstructionBudgetWiringTest::compact).toList();
        assertTrue(facade.stream().anyMatch(body->body.contains(
                "newRoadChunkConstruction(world,server,currentChunk,random,cfg,checkedPlan).run()")));
        var entry=methods("worldgen/road/RoadChunkConstruction.java").get("run").stream()
                .map(ConstructionBudgetWiringTest::compact).toList();
        assertTrue(entry.stream().anyMatch(body -> body.contains("newConstructionChunkTransaction")
                        && body.contains(".run(scope)")
                        && body.contains("RoadFlowDiagnostics.log")
                        && body.contains("construction.chunk.end")),
                "道路区块仍通过正式事务入口执行，并记录真实结束节点 " + entry);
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
