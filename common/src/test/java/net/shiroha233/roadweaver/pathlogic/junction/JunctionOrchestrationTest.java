package net.shiroha233.roadweaver.pathlogic.junction;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.pathlogic.postprocess.JunctionTrimOps;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class JunctionOrchestrationTest {
    @BeforeAll
    static void prepareRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void serverThreadPumpsWorldReadsWhileWaitingForJunctionRefinement() {
        var primary = line(0, 1, 2);
        var secondary = line(8, 3, 4);
        var site = new Site(List.of(primary), true);
        var needsWorldRead = new CompletableFuture<ExistingRoadJunctionService.MergeResult>() {
            @Override public ExistingRoadJunctionService.MergeResult get(long timeout, java.util.concurrent.TimeUnit unit)
                    throws InterruptedException, java.util.concurrent.ExecutionException, java.util.concurrent.TimeoutException {
                assertTrue(isDone(), "阻塞等待之前必须处理后台精修回投的服务端快照");
                return super.get(timeout, unit);
            }
        };
        site.refinementResults.add(needsWorldRead);
        var pumped = new AtomicInteger();
        site.serverPump = ready -> {
            assertFalse(ready.getAsBoolean());
            var item = site.submitted.getFirst();
            pumped.incrementAndGet();
            needsWorldRead.complete(new ExistingRoadJunctionService.MergeResult(
                    item.index(), item.secondary(), item.selection().road(), item.selection().donor()));
            assertTrue(ready.getAsBoolean());
        };

        var result = ExistingRoadJunctionService.connectPlannedBatchWithAccess(site, List.of(secondary));

        assertEquals(1, pumped.get());
        assertReused(secondary, result.roads().getFirst());
        assertEquals(1, site.validated.size());
        assertTrue(site.closed);
    }

    @Test
    void failedRuntimeRefinementKeepsTheIndependentRoadAndNeverWritesTheDonor() {
        var primary = line(0, 1, 2);
        var secondary = line(8, 3, 4);
        var site = new Site(List.of(primary), true);
        site.runtimeFailure = new IllegalStateException("精采失败");
        assertSame(secondary, ExistingRoadJunctionService.connectToExistingNetworkWithAccess(site, secondary));
        assertEquals(1, site.runtimeRefines.get());
    }
    @Test
    void acceptedMergeIsValidatedBeforeOverlapAndKeepsItsSharedCorridor() {
        var primary = line(0, 1, 2);
        var secondary = line(8, 3, 4);
        var site = new Site(List.of(primary), true);
        site.overlapReplacement = line(40, 3, 4);
        var result = ExistingRoadJunctionService.connectPlannedBatchWithAccess(site, List.of(secondary));
        assertEquals(1, site.validated.size());
        assertSame(site.validated.getFirst(), site.overlapInputs.getFirst());
        assertTrue(site.overlapSkip[0], "已通过精修和终验的合并路不能再次拆开改线");
        assertSame(site.validated.getFirst(), result.roads().getFirst());
        assertReused(secondary, result.roads().getFirst());
    }

    @Test
    void rejectedMergeHandsTheIndependentOriginalToOverlapResolution() {
        var primary = line(0, 1, 2);
        var secondary = line(8, 3, 4);
        var site = new Site(List.of(primary), false);
        var result = ExistingRoadJunctionService.connectPlannedBatchWithAccess(site, List.of(secondary));
        assertFalse(site.overlapSkip[0], "撤销合并后的独立原路仍需参与并排检查");
        assertSame(secondary, site.overlapInputs.getFirst());
        assertSame(secondary, result.roads().getFirst());
        assertTrue(result.refinedRoadFingerprints().isEmpty());
    }

    @Test
    void aFailedWorldCheckRestoresOnlyThatCandidateAndContinuesInCommitOrder() {
        var first = line(8, 3, 4);
        var second = line(1008, 7, 8);
        var site = new Site(List.of(line(0, 1, 2), line(1000, 5, 6)), true);
        site.firstValidationFailure = new IllegalStateException("候选的精采列暂不可用");
        var result = ExistingRoadJunctionService.connectPlannedBatchWithAccess(site, List.of(first, second));
        assertEquals(2, site.validated.size());
        assertSame(first, result.roads().getFirst());
        assertReused(second, result.roads().getLast());
        assertArrayEquals(new boolean[]{false, true}, site.overlapSkip);
        assertEquals(java.util.Set.of(RoadShardStorage.computeFingerprint(result.roads().getLast())),
                result.refinedRoadFingerprints());
        assertEquals(1, result.dependencies().size());
        assertSame(second, result.dependencies().getFirst().original());
        assertTrue(site.closed);
    }

    @Test
    void cancellationDuringWorldCheckStopsBeforeOverlapAndClosesTheBatch() {
        var site = new Site(List.of(line(0, 1, 2)), true);
        site.firstValidationFailure = new java.util.concurrent.CompletionException(
                new java.util.concurrent.CancellationException("世界已退出"));
        assertThrows(java.util.concurrent.CancellationException.class, () ->
                ExistingRoadJunctionService.connectPlannedBatchWithAccess(site, List.of(line(8, 3, 4))));
        assertEquals(1, site.validated.size());
        assertNull(site.overlapInputs);
        assertTrue(site.closed);
    }

    @Test
    void restoringOneDependencyPreservesTheUnchangedRefinementFingerprint() {
        var firstPrimary = line(0, 1, 2);
        var firstBranch = line(8, 3, 4);
        var secondPrimary = line(1000, 5, 6);
        var secondBranch = line(1008, 7, 8);
        var site = new Site(List.of(), true);
        site.overlapEdit = roads -> roads.set(0, line(200, 1, 2));

        var result = ExistingRoadJunctionService.connectPlannedBatchWithAccess(site,
                List.of(firstPrimary, firstBranch, secondPrimary, secondBranch));

        assertEquals(2, site.submitted.size(), "两组相互独立的路口都必须真实完成精修");
        assertSame(firstBranch, result.roads().get(1), "第一组主路移走后恢复独立原路");
        var retained = result.roads().get(3);
        assertReused(secondBranch, retained);
        assertEquals(java.util.Set.of(RoadShardStorage.computeFingerprint(retained)),
                result.refinedRoadFingerprints(), "只撤销实际恢复道路的精修凭据");
    }

    @Test
    void laterBranchCannotKeepBorrowedPavementAfterTheSharedRootMoves() {
        var primary = line(0, 1, 2);
        var middle = line(8, 3, 4);
        var last = line(16, 4, 5);
        var site = new Site(List.of(), true);
        site.overlapEdit = roads -> roads.set(0, line(200, 1, 2));

        var result = ExistingRoadJunctionService.connectPlannedBatchWithAccess(site,
                List.of(primary, middle, last));

        assertEquals(2, site.submitted.size(), "两条支路必须真实进入选主和精修");
        assertTrue(site.donors.get(1).hasSameOwnerPair(middle), "后路确实借用已经改写的中间路");
        assertSame(middle, result.roads().get(1), "共同主路移走后须恢复中间独立原稿");
        assertSame(last, result.roads().get(2), "中间路恢复后仍要复查后路的实际支撑");
        assertTrue(result.refinedRoadFingerprints().isEmpty(), "已恢复原稿不能残留改写稿凭据");
        assertTrue(result.roads().stream().allMatch(RoadDataValidator::isValidFinalRoad));
    }

    @Test
    void 批量后路选中前路并提交精修产物() {
        RoadData primary = line(0, 1, 2);
        RoadData secondary = line(8, 3, 4);
        Site site = new Site(List.of(), true);

        var result = ExistingRoadJunctionService.connectPlannedBatchWithAccess(site, List.of(primary, secondary));

        assertEquals(2, result.roads().size());
        assertSame(primary, result.roads().get(0));
        RoadData merged = result.roads().get(1);
        assertReused(secondary, merged);
        assertEquals(List.of(primary), site.donors);
        assertEquals(List.of(merged), site.validated);
        assertEquals(java.util.Set.of(RoadShardStorage.computeFingerprint(merged)), result.refinedRoadFingerprints());
        assertTrue(site.closed);
    }

    @Test
    void 已选主的候选撞结构时校验保留拒绝原因并退回原路() {
        RoadData primary = line(0, 1, 2);
        RoadData secondary = line(8, 3, 4);
        Site site = new Site(List.of(primary), false);

        // 读生产日志，避免只断言假现场自己提供的校验原因。
        List<String> messages = new ArrayList<>();
        Logger logger = (Logger) LogManager.getLogger("roadweaver");
        var appender = new AbstractAppender("junction-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override public void append(LogEvent event) {
                messages.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        ExistingRoadJunctionService.MergeBatchResult result;
        try {
            result = ExistingRoadJunctionService.connectPlannedBatchWithAccess(site, List.of(secondary));
        } finally {
            logger.removeAppender(appender);
            appender.stop();
        }

        assertEquals(List.of(primary), site.donors);
        assertEquals(1, site.validated.size(), "必须在已选出候选后被拒绝");
        assertReused(secondary, site.validated.getFirst());
        assertTrue(messages.stream().anyMatch(message -> message.contains("structureReason=test-structure-collision")));
        assertTrue(messages.stream().anyMatch(message -> message.contains("merged=1 ")
                && message.contains("acceptedAtCommit=0 retainedFingerprints=0")
                && message.contains("refineAwaitMs=") && message.contains("serverPumpMs=")
                && message.contains("candidateCommitMs=") && message.contains("worldCheckMs=")));
        assertSame(secondary, result.roads().getFirst());
        assertTrue(result.refinedRoadFingerprints().isEmpty());
        assertTrue(site.closed);
    }

    @Test
    void 单路先查附近存档再精修复用路() {
        RoadData primary = line(0, 1, 2);
        RoadData secondary = line(8, 3, 4);
        Site site = new Site(List.of(primary), true);

        RoadData merged = ExistingRoadJunctionService.connectToExistingNetworkWithAccess(site, secondary);

        assertReused(secondary, merged);
        assertEquals(List.of(-32, -24, 190, 40), site.queryBounds);
        assertEquals(1, site.runtimeRefines.get());
    }

    private static void assertReused(RoadData secondary, RoadData merged) {
        assertNotSame(secondary, merged);
        var validated = RoadDataValidator.validateFinalRoad(merged);
        assertTrue(validated.valid(), validated::reason);
        assertTrue(JunctionTrimOps.networkReuseStationCount(merged) >= 50,
                "需要可施工复用的共同走廊，而非某个字段发生变化");
    }

    @Test
    void failedRefinementRestoresTheOriginalWithoutRescanningIt() {
        var primary = line(0, 1, 2);
        var secondary = line(8, 3, 4);
        var site = new Site(List.of(primary), false);
        site.refinementResults.add(CompletableFuture.failedFuture(new IllegalStateException("refine sampling failed")));
        var result = ExistingRoadJunctionService.connectPlannedBatchWithAccess(site, List.of(secondary));
        assertEquals(List.of(primary), site.donors, "必须真实选中合并并提交精修任务");
        assertSame(secondary, result.roads().getFirst());
        assertTrue(site.validated.isEmpty(), "精修失败后原稿无需再次读取世界验证结构");
        assertTrue(result.refinedRoadFingerprints().isEmpty());
        assertTrue(site.closed);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"cancelled", "wrapped", "interrupted", "fatal"})
    void stoppedRefinementCancelsSiblingsAndNeverCommits(String failureType) {
        var primary = line(0, 1, 2);
        var site = new Site(List.of(primary), true);
        CompletableFuture<ExistingRoadJunctionService.MergeResult> stopped;
        if (failureType.equals("interrupted")) {
            stopped = new CompletableFuture<>() {
                @Override public ExistingRoadJunctionService.MergeResult get(long timeout, java.util.concurrent.TimeUnit unit)
                        throws InterruptedException {
                    throw new InterruptedException("merge wait interrupted");
                }
            };
        } else if (failureType.equals("fatal")) {
            stopped = CompletableFuture.failedFuture(new AssertionError("fatal refinement error"));
        } else if (failureType.equals("wrapped")) {
            stopped = CompletableFuture.failedFuture(new java.util.concurrent.CompletionException(
                    new java.util.concurrent.CancellationException("world stopped")));
        } else {
            stopped = new CompletableFuture<>();
            stopped.cancel(true);
        }
        var pending = new CompletableFuture<ExistingRoadJunctionService.MergeResult>();
        site.refinementResults.add(stopped);
        site.refinementResults.add(pending);
        try {
            if (failureType.equals("fatal")) {
                assertThrows(AssertionError.class, () -> ExistingRoadJunctionService.connectPlannedBatchWithAccess(
                        site, List.of(line(8, 3, 4), line(16, 5, 6))));
            } else {
                assertThrows(java.util.concurrent.CancellationException.class,
                        () -> ExistingRoadJunctionService.connectPlannedBatchWithAccess(
                                site, List.of(line(8, 3, 4), line(16, 5, 6))));
            }
            assertEquals(2, site.donors.size(), "两条路必须都进入精修提交");
            assertTrue(pending.isCancelled());
            assertTrue(site.validated.isEmpty(), "整批取消后不能继续验收并提交合并");
            assertTrue(site.closed);
            assertEquals(failureType.equals("interrupted"), Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static RoadData line(int z, long ownerA, long ownerB) {
        // 合法的两格站距；80 站近邻平行走廊远超过并入所需长度。
        List<RoadSegmentPlacement> stations = new ArrayList<>();
        List<Integer> heights = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            BlockPos pos = new BlockPos(i * 2, 64, z);
            stations.add(new RoadSegmentPlacement(pos, List.of(pos)));
            heights.add(64);
        }
        RoadData road = new RoadData(5, 0, List.of(), List.of(), stations, List.of(), heights, ownerA, ownerB);
        assertTrue(RoadDataValidator.isValidFinalRoad(road), "夹具必须通过候选前置校验");
        return road;
    }

    private static final class Site implements ExistingRoadJunctionService.BatchAccess,
            ExistingRoadJunctionService.BatchRefinement, ExistingRoadJunctionService.RuntimeAccess {
        private final List<RoadData> persisted;
        private final FinalRoadStructureValidator.ValidationResult validation;
        private final List<RoadData> donors = new ArrayList<>();
        private final List<RoadData> validated = new ArrayList<>();
        private final List<CompletableFuture<ExistingRoadJunctionService.MergeResult>> refinementResults = new ArrayList<>();
        private final List<ExistingRoadJunctionService.MergeWork> submitted = new ArrayList<>();
        private java.util.function.Consumer<java.util.function.BooleanSupplier> serverPump;
        private final AtomicInteger runtimeRefines = new AtomicInteger();
        private List<Integer> queryBounds;
        private boolean closed;
        private RoadData overlapReplacement;
        private java.util.function.Consumer<List<RoadData>> overlapEdit;
        private List<RoadData> overlapInputs;
        private boolean[] overlapSkip;
        private RuntimeException runtimeFailure;
        private RuntimeException firstValidationFailure;

        private Site(List<RoadData> persisted, boolean safe) {
            this.persisted = persisted;
            validation = safe ? FinalRoadStructureValidator.ValidationResult.success()
                    : new FinalRoadStructureValidator.ValidationResult(false, "test-structure-collision", null);
        }

        public List<RoadData> query(int minX, int minZ, int maxX, int maxZ) {
            queryBounds = List.of(minX, minZ, maxX, maxZ);
            return persisted;
        }

        public ExistingRoadJunctionService.BatchRefinement openRefinement() { return this; }
        public void runServerTasksUntil(java.util.function.BooleanSupplier ready) {
            if (serverPump != null) serverPump.accept(ready);
        }
        public ExistingRoadJunctionService.BraidPrecheck resolveOverlaps(
                List<RoadData> current, List<RoadData> persisted, boolean[] skip) {
            overlapInputs = List.copyOf(current);
            overlapSkip = skip.clone();
            if (overlapReplacement != null && !skip[current.size() - 1]) {
                current.set(current.size() - 1, overlapReplacement);
            }
            if (overlapEdit != null) overlapEdit.accept(current);
            return ExistingRoadJunctionService.BraidPrecheck.none();
        }

        public CompletableFuture<ExistingRoadJunctionService.MergeResult> refine(
                ExistingRoadJunctionService.MergeWork item) {
            // 模拟地下采样不改变本例的平地候选；不模拟选主和提交。
            donors.add(item.selection().donor());
            submitted.add(item);
            if (!refinementResults.isEmpty()) return refinementResults.removeFirst();
            return CompletableFuture.completedFuture(new ExistingRoadJunctionService.MergeResult(
                    item.index(), item.secondary(), item.selection().road(), item.selection().donor()));
        }

        public FinalRoadStructureValidator.ValidationResult validate(RoadData road) {
            validated.add(road);
            if (validated.size() == 1 && firstValidationFailure != null) throw firstValidationFailure;
            return validation;
        }

        public void close() { closed = true; }
        public RoadData refineTunnels(RoadData road) {
            runtimeRefines.incrementAndGet();
            if (runtimeFailure != null) throw runtimeFailure;
            return road;
        }
    }
}
