package net.shiroha233.roadweaver.generation;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.structures.ProtectedGapMetrics;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadWaterValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import net.shiroha233.roadweaver.persistence.chunk.RoadChunkStore;
import net.shiroha233.roadweaver.persistence.RoadReplacement;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.util.RouteFailureScope;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class InitialMergedRoadValidationTest {
    @Test
    void finalProcessorKeepsTemporaryInputStopWithoutLeakingItToTheNextRoad() {
        var candidate = road(0);
        for (boolean missing : List.of(true, false)) {
            var checks = new InitialRoutePersistOps.FinalChecks(road -> road, road -> road, road -> {
                if (missing) RouteFailureScope.note(RouteFailureScope.Reason.MISSING_INPUT);
                return new FinalRoadWaterValidator.ValidationResult(false, missing ? "sample_unavailable" : "blocked", null);
            }, road -> FinalRoadStructureValidator.ValidationResult.success(),
                    RoadDataValidator::validateForPublication, road -> null, road -> null);
            var result = InitialRoutePersistOps.processFinalRoad(null, candidate, Map.of(), null, Set.of(),
                    new TerrainSamplingCache(), checks, true);
            assertNull(result.road());
            assertEquals(missing ? RouteFailureScope.Reason.MISSING_INPUT : RouteFailureScope.Reason.SEARCH_EXHAUSTED,
                    result.failureReason());
        }
    }

    private String previousProfileMode;

    @org.junit.jupiter.api.BeforeEach
    void selectDpForDpRegression() {
        previousProfileMode = System.getProperty("roadweaver.profileSolver");
        System.setProperty("roadweaver.profileSolver", "dp");
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProfileMode() {
        if (previousProfileMode == null) System.clearProperty("roadweaver.profileSolver");
        else System.setProperty("roadweaver.profileSolver", previousProfileMode);
    }

    @Test
    void defaultLegacyCannotPersistAFullWidthConflict(@TempDir Path root) throws Exception {
        System.clearProperty("roadweaver.profileSolver");
        var road = tightReturn(false);
        assertEquals("full-width-clearance-conflict", RoadDataValidator.validateForPublication(road).reason());
        try (var store = new RoadChunkStore(root)) {
            assertTrue(store.addRoads(List.of(road)).changed().isEmpty());
            assertTrue(store.loadAll().isEmpty());
        }
        try (var reopened = new RoadChunkStore(root)) {
            assertTrue(reopened.loadAll().isEmpty(), "默认 LEGACY 不得将整幅冲突道路写入存档");
        }
    }

    @Test
    void fullWidthClashCannotBeAddedOrReplaceAUsableRoad(@TempDir Path root) throws Exception {
        var invalid = tightReturn(false);
        var original = tightReturn(true);
        assertTrue(RoadDataValidator.validateFinalRoad(invalid).valid(), "基本站序合法才能复现发布漏验");
        assertNotNull(RoadDataValidator.normalizeLegacyRoad(invalid), "读取旧记录仍要保留，发布检查不能静默删路");
        try (var store = new RoadChunkStore(root)) {
            assertTrue(store.addRoads(List.of(invalid)).changed().isEmpty());
            assertTrue(store.loadAll().isEmpty(), "完整路幅争用的新定稿不能写入");
            store.addRoad(original);
            byte[] before = Files.readAllBytes(root.resolve("index.json"));
            var changes = store.replaceRoads(List.of(new RoadReplacement(
                    RoadShardStorage.computeFingerprint(original), invalid)));
            assertTrue(changes.changed().isEmpty());
            assertEquals(List.of(original), store.loadAll(), "改线不通过时保留原路");
            assertArrayEquals(before, Files.readAllBytes(root.resolve("index.json")));
        }
        // 模拟升级前已经写入的旧分片，真实重开存储后仍能读取，也能追加现场缺口。
        Path shard;
        try (var files = Files.list(root.resolve("roads"))) { shard = files.findFirst().orElseThrow(); }
        var tag = new net.minecraft.nbt.CompoundTag();
        tag.put("road", RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, invalid).result().orElseThrow());
        try (var output = new java.io.DataOutputStream(Files.newOutputStream(shard))) {
            net.minecraft.nbt.NbtIo.write(tag, output);
        }
        try (var reopened = new RoadChunkStore(root)) {
            assertEquals(List.of(invalid), reopened.loadAll());
            long fingerprint = RoadShardStorage.computeFingerprint(invalid);
            var committed = reopened.mergeConstructionGaps(Map.of(fingerprint, road -> new RoadData(
                    road.width(), road.roadType(), road.materials(), road.slabMaterials(), road.roadSegmentList(),
                    List.of(new net.shiroha233.roadweaver.core.model.RoadSpan(road.roadSegmentList().getFirst().middlePos(),
                            road.roadSegmentList().getFirst().middlePos(), net.shiroha233.roadweaver.core.model.SpanType.PROTECTED_GAP)),
                    road.targetY(), road.ownerA2dKey(), road.ownerB2dKey())));
            assertEquals(RoadChunkStore.GapOutcome.APPLIED, committed.outcome());
            assertTrue(reopened.loadAll().getFirst().hasProtectedGap());
        }
    }

    @Test
    void finalSpanRebuildUsesTheSubmittersSnapshotAndRestoresWorkerSettings() {
        var task = ConfigService.routeSettings().snapshot();
        task.bridge().setMinWaterDepth(8);
        var worker = task.snapshot();
        worker.bridge().setMinWaterDepth(2);
        var original = tightReturn(true);
        var merged = tightReturn(false);
        var depths = new ArrayList<Integer>();
        InitialFinalRoadProcessor processor;
        try (var scope = ConfigService.useRouteSettings(task)) {
            processor = new InitialFinalRoadProcessor(null, null, new TerrainSamplingCache(),
                    new InitialRoutePersistOps.FinalChecks(road -> road, road -> {
                        depths.add(ConfigService.routeSettings().bridgeMinWaterDepth());
                        return road;
                    }, road -> new FinalRoadWaterValidator.ValidationResult(true, "", null),
                    road -> FinalRoadStructureValidator.ValidationResult.success()), true);
        }
        CompletableFuture.runAsync(() -> {
            try (var scope = ConfigService.useRouteSettings(worker)) {
                var result = processor.process(merged, Map.of(InitialPlanLifecycleOps.ownerKey(original), original), Set.of());
                assertSame(original, result.road());
                assertSame(worker, ConfigService.routeSettings());
            }
        }).join();
        assertEquals(List.of(8), depths);
    }

    @Test
    void publicationChecksEachCandidateOncePerFinalizationAndRechecksGaps() {
        var original = road(0);
        var merged = road(1);
        var originals = Map.of(InitialPlanLifecycleOps.ownerKey(original), original);
        var visited = new ArrayList<RoadData>();
        var checks = new InitialRoutePersistOps.FinalChecks(road -> road, road -> road,
                road -> FinalRoadWaterValidator.ValidationResult.success(),
                road -> FinalRoadStructureValidator.ValidationResult.success(), road -> {
                    visited.add(road);
                    return RoadDataValidator.validateForPublication(road);
                });
        var processor = new InitialFinalRoadProcessor(null, null, new TerrainSamplingCache(), checks, true);
        assertSame(original, processor.process(original, originals, Set.of()).road());
        assertSame(merged, processor.process(merged, originals, Set.of()).road());
        assertSame(merged, processor.process(merged, originals, Set.of()).road());
        assertEquals(List.of(original, merged, merged), visited, "原稿按需验收，结果只在单次定稿内复用");

        visited.clear();
        var waterChecks = new InitialRoutePersistOps.FinalChecks(checks.repair(), checks.reconcile(), road -> {
            if (road.hasProtectedGap()) return FinalRoadWaterValidator.ValidationResult.success();
            var collision = new FinalRoadWaterValidator.Collision(2, road.roadSegmentList().get(2).middlePos(),
                    64, 66, 62, null, "fixture");
            return new FinalRoadWaterValidator.ValidationResult(false, "ordinary_construction_in_water", collision);
        }, checks.structure(), checks.publication());
        var fallback = new InitialFinalRoadProcessor(null, null, new TerrainSamplingCache(), waterChecks, true);
        assertSame(original, fallback.process(merged, originals, Set.of()).road());
        assertEquals(List.of(merged, original), visited);
        visited.clear();
        var gapped = fallback.process(merged, Map.of(), Set.of()).road();
        assertTrue(gapped.hasProtectedGap());
        assertEquals(List.of(merged, gapped), visited, "留缺口改变了道路数据，角色终验须检查新实例");
    }

    @Test
    void mergeRetainsStructureAndWaterGapsInTheSameRoad() {
        var merged = road(0);
        Function<RoadData, FinalRoadWaterValidator.ValidationResult> water = road -> {
            if (road.spans().size() != 1) return FinalRoadWaterValidator.ValidationResult.success();
            var hit = new FinalRoadWaterValidator.Collision(3, road.roadSegmentList().get(3).middlePos(),
                    64, 65, 60, null, "fixture");
            return new FinalRoadWaterValidator.ValidationResult(false, "ordinary_construction_in_water", hit);
        };
        var checks = new InitialRoutePersistOps.FinalChecks(road -> road, road -> road, water,
                road -> road.spans().size() == 2 ? FinalRoadStructureValidator.ValidationResult.success()
                        : new FinalRoadStructureValidator.ValidationResult(false, "protected-structure-intersection", null),
                RoadDataValidator::validateForPublication,
                road -> FinalRoadWaterValidator.retainProtectedGaps(road, water::apply),
                road -> FinalRoadWaterValidator.retainProtectedGapAt(road, 1));
        var processor = new InitialFinalRoadProcessor(null, null, new TerrainSamplingCache(), checks, true);
        var retained = processor.process(merged, Map.of(), Set.of()).road();
        assertNotNull(retained);
        assertEquals(2, retained.spans().size());
        assertEquals(merged.targetY(), retained.targetY());
    }

    @Test
    void mergedFullWidthClashKeepsThePreviouslyValidatedOriginal() {
        var original = tightReturn(true);
        var merged = tightReturn(false);
        var visited = new ArrayList<String>();
        var result = InitialRoutePersistOps.processFinalRoad(null, merged,
                Map.of(InitialPlanLifecycleOps.ownerKey(original), original), null, Set.of(),
                new TerrainSamplingCache(), new InitialRoutePersistOps.FinalChecks(
                        road -> { visited.add("repair"); return road; },
                        road -> { visited.add("spans"); return road; },
                        road -> { visited.add("water"); return new FinalRoadWaterValidator.ValidationResult(true, "", null); },
                        road -> { visited.add("structure"); return FinalRoadStructureValidator.ValidationResult.success(); }), true);
        assertSame(original, result.road(), "合并后必须复验完整路幅，冲突时沿用原定稿");
        assertEquals(List.of("repair", "spans"), visited);
    }

    @Test
    void optionalMergeExceptionKeepsTheOriginalButCancellationStillPropagates() {
        var original = road(0);
        var merged = road(1);
        var originals = Map.of(InitialPlanLifecycleOps.ownerKey(original), original);
        for (var failure : List.of(
                new net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException("等待改线路肩"),
                new CancellationException("世界停止"))) {
            var checks = new InitialRoutePersistOps.FinalChecks(candidate -> { throw failure; },
                    candidate -> fail("施工修复异常后不应处理跨度"),
                    candidate -> fail("已验收原路无需再次扫描水体"),
                    candidate -> fail("已验收原路无需再次扫描建筑"));
            var processor = new InitialFinalRoadProcessor(null, null, new TerrainSamplingCache(), checks, true);
            if (failure instanceof CancellationException) {
                assertSame(failure, assertThrows(CancellationException.class,
                        () -> processor.process(merged, originals, Set.of())));
            } else {
                assertSame(original, processor.process(merged, originals, Set.of()).road());
                assertSame(failure, assertThrows(RuntimeException.class,
                        () -> processor.process(merged, Map.of(), Set.of())));
            }
        }
    }

    @Test
    void aHeightGapFromMergingDoesNotReplaceAnIntactOriginal() {
        var original = road(0);
        var merged = road(1);
        var gapped = FinalRoadWaterValidator.retainProtectedGapAt(merged, 2);
        var checks = new InitialRoutePersistOps.FinalChecks(candidate -> gapped, candidate -> candidate,
                candidate -> FinalRoadWaterValidator.ValidationResult.success(),
                candidate -> FinalRoadStructureValidator.ValidationResult.success());
        var processor = new InitialFinalRoadProcessor(null, null, new TerrainSamplingCache(), checks, true);
        assertSame(original, processor.process(merged,
                Map.of(InitialPlanLifecycleOps.ownerKey(original), original), Set.of()).road());
        assertSame(gapped, processor.process(merged, Map.of(), Set.of()).road());
    }

    private static RoadData tightReturn(boolean flat) {
        // E17 旧 286～301，中心不重复，只有完整路幅在两个高度争用同列。
        int[][] offsets = {{0,0,0},{2,-2,0},{4,-4,0},{6,-6,0},{8,-8,-1},{6,-8,-1},
                {4,-10,-2},{2,-12,-3},{4,-12,-4},{6,-12,-4},{8,-14,-5},{6,-14,-6},
                {4,-14,-6},{2,-14,-7},{0,-14,-8},{-2,-14,-7}};
        var centers = java.util.Arrays.stream(offsets).map(p -> new BlockPos(p[0], 111 + p[2], p[1])).toList();
        var heights = centers.stream().map(p -> flat ? 111 : p.getY()).toList();
        return new RoadData(5, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(centers, 5),
                List.of(), heights, 151L, 152L);
    }

    @Test
    void failedHeightPrefetchLeavesOtherBatchesAndRoadPlanningAvailable() {
        var failed = CompletableFuture.failedFuture(new IllegalStateException("sample batch failed"));
        var ready = CompletableFuture.completedFuture(7);
        var waited = new ArrayList<Future<?>>();
        // 保留故障批次之外的预取结果，逐路精采入口才有机会继续执行。
        int missed = InitialRouteSubmitOps.awaitHeightPrefetch(List.of(failed, ready), future -> {
            waited.add(future);
            future.get();
        }, () -> false, "4");
        assertEquals(1, missed);
        assertEquals(List.of(failed, ready), waited);
        assertEquals(7, ready.join());
    }

    @Test
    void stoppingDuringHeightPrefetchCancelsTheRemainingBatch() {
        var current = new CompletableFuture<>();
        var pending = new CompletableFuture<>();
        var stopped = new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(CancellationException.class, () -> InitialRouteSubmitOps.awaitHeightPrefetch(
                List.of(current, pending), future -> {
                    assertSame(current, future);
                    stopped.set(true);
                    throw new CancellationException("world stopped while sampling");
                }, stopped::get, "4"));
        assertTrue(current.isCancelled());
        assertTrue(pending.isCancelled());
    }

    @Test
    void batchCollectorPumpsQueuedServerWorkBeforeReadingResult() {
        var key = PlannedPathKey.of(BlockPos.ZERO, new BlockPos(20, 64, 0));
        var result = new InitialGenManager.GenResult(key, null, RoadGenerationService.InitialTaskResult.COMPLETED, road(0));
        var future = new CompletableFuture<InitialGenManager.GenResult>() {
            private int checks;
            @Override public boolean isDone() {
                if (++checks > 4 && !super.isDone()) fail("路批未泵送排队任务");
                return super.isDone();
            }
        };
        // 只有服务端执行了回投任务，工作线程才能交付该路。
        var wait = new InitialRoadWait(ready -> future.complete(result));
        var batch = InitialRouteSubmitOps.collectInitialRouteBatch(null, List.of(), -1, List.of(future), wait);
        assertSame(result, batch.results().get(key));
        assertEquals(List.of(result.road()), batch.roads());
    }

    @Test
    void finalRoadWaitPumpsQueuedServerWorkBeforeJoining() {
        var future = new CompletableFuture<String>() {
            @Override public String join() {
                assertTrue(isDone(), "最终验证要等回投任务完成才能取值");
                return super.join();
            }
        };
        var wait = new InitialRoadWait(ready -> {
            assertFalse(ready.getAsBoolean());
            future.complete("verified");
            assertTrue(ready.getAsBoolean());
        });
        assertEquals("verified", wait.join(future));
    }

    @Test
    void mergedWaterConflictRestoresTheValidatedOriginalWithoutRescanningIt() {
        RoadData original = road(0);
        RoadData merged = road(1);
        // 夹具通过基本校验，用同一合并实例验证后续阶段仍会复核。
        assertTrue(RoadDataValidator.validateFinalRoad(merged).valid());
        var visited = new ArrayList<String>();
        var result = InitialRoutePersistOps.processFinalRoad(null, merged,
                Map.of(InitialPlanLifecycleOps.ownerKey(original), original), null, Set.of(),
                new TerrainSamplingCache(), new InitialRoutePersistOps.FinalChecks(
                        road -> { assertSame(merged, road); visited.add("repair"); return road; },
                        road -> { assertSame(merged, road); visited.add("spans"); return road; },
                        road -> {
                            assertSame(merged, road, "原路已经通过水域检查，回退时无需补采重验");
                            visited.add("merged-water");
                            return new FinalRoadWaterValidator.ValidationResult(false, "fixture-underwater", null);
                        },
                        road -> fail("回退已终验原路后无需重复扫描结构")), true);
        assertSame(original, result.road());
        assertEquals(List.of("repair", "spans", "merged-water"), visited);
    }

    @Test
    void finalRoadFailurePreservesSuccessfulRoadsBeforeAndAfterIt() {
        var first = road(0);
        var failed = road(1);
        var last = road(2);
        var firstWork = new InitialGenManager.FinalRoadWork(InitialPlanLifecycleOps.ownerKey(first), first);
        var lastWork = new InitialGenManager.FinalRoadWork(InitialPlanLifecycleOps.ownerKey(last), last);
        var lastFuture = new CompletableFuture<InitialGenManager.FinalRoadWork>();
        var wait = new InitialRoadWait(ready -> lastFuture.complete(lastWork));
        var results = InitialRoadBatchPublisher.collectFinalRoads(List.of(first, failed, last), List.of(
                CompletableFuture.completedFuture(firstWork),
                CompletableFuture.failedFuture(new IllegalStateException("route sampling failed")), lastFuture), wait);
        assertSame(firstWork, results.get(0));
        assertNull(results.get(1).road());
        assertEquals(InitialPlanLifecycleOps.ownerKey(failed), results.get(1).owner());
        assertSame(lastWork, results.get(2));
        assertFalse(lastFuture.isCancelled(), "单路异常不能取消其它路，仍要泵送回投任务并收集结果");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void finalRoadCancellationStopsTheBatchAndCancelsPendingWork(boolean wrapped) {
        var stopped = new CompletableFuture<InitialGenManager.FinalRoadWork>();
        var pending = new CompletableFuture<InitialGenManager.FinalRoadWork>();
        if (wrapped) stopped.completeExceptionally(new java.util.concurrent.CompletionException(
                new CancellationException("world stopped")));
        else stopped.cancel(true);
        assertThrows(CancellationException.class, () -> InitialRoadBatchPublisher.collectFinalRoads(
                List.of(road(0), road(1)), List.of(stopped, pending), new InitialRoadWait(null)));
        assertTrue(pending.isCancelled());
    }

    @Test
    void fatalFinalRoadFailureStopsTheBatchAndCancelsPendingWork() {
        var fatal = new AssertionError("fatal finalization failure");
        var pending = new CompletableFuture<InitialGenManager.FinalRoadWork>();
        assertSame(fatal, assertThrows(AssertionError.class, () -> InitialRoadBatchPublisher.collectFinalRoads(
                List.of(road(0), road(1)), List.of(CompletableFuture.failedFuture(fatal), pending),
                new InitialRoadWait(null))));
        assertTrue(pending.isCancelled());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "repair,true", "spans,true", "data,true",
            "repair,false", "spans,false", "data,false"
    })
    void failedMergeKeepsAValidatedOriginalWhenAvailable(String failureStage, boolean hasOriginal) {
        System.clearProperty("roadweaver.profileSolver");
        var original = road(0);
        var merged = road(1);
        var malformed = new RoadData(merged.width(), merged.roadType(), merged.materials(),
                merged.slabMaterials(), merged.roadSegmentList(), merged.spans(), List.of(64),
                merged.ownerA2dKey(), merged.ownerB2dKey());
        var visited = new ArrayList<String>();
        var result = InitialRoutePersistOps.processFinalRoad(null, merged,
                hasOriginal ? Map.of(InitialPlanLifecycleOps.ownerKey(original), original) : Map.of(),
                null, Set.of(), new TerrainSamplingCache(), new InitialRoutePersistOps.FinalChecks(
                        candidate -> {
                            visited.add("repair");
                            if (failureStage.equals("repair")) return null;
                            return failureStage.equals("data") ? malformed : candidate;
                        },
                        candidate -> {
                            visited.add("spans");
                            return failureStage.equals("spans") ? null : candidate;
                        },
                        candidate -> fail("失败合并应回到已终验原路，或者结束本条连接"),
                        candidate -> fail("失败合并不应继续读取施工体积")), true);
        if (hasOriginal) assertSame(original, result.road(), "合并失败不能丢掉已可用的道路");
        else assertNull(result.road(), "没有可用原路时仍须交回规划");
        assertEquals(failureStage.equals("repair") ? List.of("repair") : List.of("repair", "spans"), visited);
    }

    @Test
    void refinedMergedRoadSkipsOnlyTheRepeatedContinuityRepair() {
        RoadData original = road(0);
        RoadData merged = road(1);
        var visited = new ArrayList<String>();
        var result = InitialRoutePersistOps.processFinalRoad(null, merged,
                Map.of(InitialPlanLifecycleOps.ownerKey(original), original), null,
                Set.of(net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.computeFingerprint(merged)),
                new TerrainSamplingCache(), new InitialRoutePersistOps.FinalChecks(
                        road -> fail("已经精修的同一结果不需要再跑连续性修复"),
                        road -> { visited.add("spans"); return road; },
                        road -> { visited.add("water"); return new FinalRoadWaterValidator.ValidationResult(true, "", null); },
                        road -> {
                            assertSame(merged, road, "原路已经通过结构检查，回退时无需补采重验");
                            visited.add("structure");
                            return new FinalRoadStructureValidator.ValidationResult(false, "fixture-building", null);
                        }), true);
        assertSame(original, result.road());
        assertFalse(result.road().hasProtectedGap(), "有可用原路时直接恢复，先于为失败合并制造缺口");
        assertEquals(List.of("spans", "water", "structure"), visited);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "water,false", "structure,false", "water,true", "structure,true"
    })
    void rejectedRewriteWithoutAUsableOriginalStillFails(String rejectedStage, boolean malformedOriginal) {
        var merged = road(1);
        var source = road(0);
        var invalidOriginal = new RoadData(source.width(), source.roadType(), source.materials(),
                source.slabMaterials(), source.roadSegmentList(), source.spans(), List.of(64),
                source.ownerA2dKey(), source.ownerB2dKey());
        var visited = new ArrayList<String>();
        var result = InitialRoutePersistOps.processFinalRoad(null, merged,
                malformedOriginal ? Map.of(InitialPlanLifecycleOps.ownerKey(source), invalidOriginal) : Map.of(),
                null, Set.of(), new TerrainSamplingCache(), new InitialRoutePersistOps.FinalChecks(
                        candidate -> candidate,
                        candidate -> candidate,
                        candidate -> {
                            assertSame(merged, candidate);
                            visited.add("water");
                            return new FinalRoadWaterValidator.ValidationResult(!rejectedStage.equals("water"), "fixture-water", null);
                        },
                        candidate -> {
                            assertSame(merged, candidate);
                            visited.add("structure");
                            return new FinalRoadStructureValidator.ValidationResult(false, "fixture-building", null);
                        }), true);
        assertNull(result.road(), "没有可用原稿时，水域或结构碰撞仍应终止该改写");
        assertEquals(rejectedStage.equals("water") ? List.of("water") : List.of("water", "structure"), visited);
    }

    @Test
    void 保护缺口按沿途里程比较并优先减小最长断口() {
        var line = new ArrayList<BlockPos>();
        for (int x = 0; x <= 200; x++) line.add(new BlockPos(x, 64, 0));
        var bend = new ArrayList<>(line.subList(0, 61));
        for (int z = 1; z <= 30; z++) bend.add(new BlockPos(60, 64, z));
        for (int x = 61; x <= 70; x++) bend.add(new BlockPos(x, 64, 30));
        for (int z = 29; z >= 0; z--) bend.add(new BlockPos(70, 64, z));
        bend.addAll(line.subList(71, line.size()));
        var curved = withGaps(bend, 60, 130, 200, 202);
        var straight = withGaps(line, 60, 80, 140, 142);
        assertEquals(72, InitialRoutePersistOps.protectedGapBlocks(curved));
        assertEquals(22, InitialRoutePersistOps.protectedGapBlocks(straight));
        assertTrue(InitialRoutePersistOps.leavesFewerGaps(straight, curved));
        assertFalse(InitialRoutePersistOps.leavesFewerGaps(curved, straight));
        assertTrue(InitialRoutePersistOps.leavesFewerGaps(straight, withGaps(line, 50, 73)));
        assertTrue(InitialRoutePersistOps.leavesFewerGaps(withGaps(line, 50, 61, 100, 111), straight));
    }

    @Test
    void 保护缺口在同列分层后合并重叠与相邻站并保留单站() {
        var start = new BlockPos(0, 64, 0);
        var line = List.of(start, start.east(40), start.east(43), start.east(45), start.east(50),
                start.east(60), start.east(40).above(12), start.east(40).above(12).south(50));
        var road = withGaps(line, 2, 1, 2, 3, 4, 4, 6, 6);
        var gaps = ProtectedGapMetrics.of(road);
        assertEquals(List.of(new ProtectedGapMetrics.Range(1, 4, 10, false),
                new ProtectedGapMetrics.Range(6, 6, 1, false)), gaps.ranges());
        assertEquals(2, InitialRoutePersistOps.protectedGapRuns(road));
        assertEquals(2, gaps.internalRuns());
        assertEquals(10, gaps.longestInternal());
        assertEquals(11, gaps.totalBlocks());
    }

    private static RoadData withGaps(List<BlockPos> line, int... indices) {
        var spans = new ArrayList<RoadSpan>();
        for (int i = 0; i < indices.length; i += 2) {
            spans.add(new RoadSpan(line.get(indices[i]), line.get(indices[i + 1]), SpanType.PROTECTED_GAP));
        }
        var stations = line.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        return new RoadData(3, 0, List.of(), List.of(), stations, spans,
                line.stream().map(BlockPos::getY).toList(), 1, 2);
    }

    private static RoadData road(int z) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 0; x < 5; x++) {
            var center = new BlockPos(x, 64, z);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        return new RoadData(3, 0, List.of(), List.of(),
                stations, List.of(), List.of(64, 64, 64, 64, 64), 1L, 2L);
    }
}
