/* 文件职责：按固定顺序选主、发起批量精修并提交通过校验的路网结果。 */
package net.shiroha233.roadweaver.pathlogic.junction;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService.BatchAccess;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService.BatchRefinement;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService.BraidPrecheck;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService.JunctionSelection;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService.MergeBatchResult;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService.MergeResult;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService.MergeWork;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeShareService;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.pathlogic.postprocess.JunctionConnector;
import net.shiroha233.roadweaver.util.TaskFailures;

import static net.shiroha233.roadweaver.pathlogic.junction.ParallelOverlapResolver.elapsedMs;

/** 批次编排不负责单路几何或世界读取，仍由现有端口提供精修与校验。 */
final class JunctionBatchCoordinator {
    private JunctionBatchCoordinator() {}

    static MergeBatchResult connect(BatchAccess access, List<RoadData> roads) {
        if (roads == null || roads.isEmpty()) {
            return new MergeBatchResult(roads == null ? List.of() : List.copyOf(roads), Set.of());
        }
        if (roads.size() < 2 && access == null) {
            return new MergeBatchResult(List.copyOf(roads), Set.of());
        }
        return new NetworkBatch(access, roads).run();
    }

    /** 单批状态由此上下文持有，按选主、精修、终验和改线顺序推进。 */
    private static final class NetworkBatch {
        private final BatchAccess access;
        private final List<RoadData> current;
        private final List<RoadData> persisted;
        private final BatchRefinement refinement;
        private final Set<Long> refinedRoadFingerprints;
        private final List<NetworkJunctionDependencies.Dependency> dependencies;
        private final List<CompletableFuture<MergeResult>> futures;
        private final long mergeStartedAt;
        private long donorSelectMs;
        private long refineMs;
        private long awaitMs;
        private long serverPumpNanos;
        private long commitStartedAt;
        private long candidateMs;
        private long worldCheckNanos;
        private long overlapMs;
        private int mergedCount;
        private int braidSkipAbsorbed;
        private boolean[] mergedIndices;

        private NetworkBatch(BatchAccess access, List<RoadData> roads) {
            this.access = access;
            this.current = new ArrayList<>();
            for (RoadData road : roads) {
                if (road != null && road.roadSegmentList() != null && road.roadSegmentList().size() >= 5) {
                    current.add(road);
                }
            }
            this.persisted = access == null ? List.of()
                    : ExistingRoadJunctionService.loadNearbyPersisted(access, current);
            this.refinement = access == null ? null : access.openRefinement();
            SamplingTelemetry.setConstructionChunkPlan(
                    current.size(), "merging_final_network");
            this.refinedRoadFingerprints = new HashSet<>();
            this.dependencies = new ArrayList<>();
            this.mergeStartedAt = System.nanoTime();
            this.futures = new ArrayList<>();
        }

        private MergeBatchResult run() {
            try {
                List<MergeWork> work = selectMerges();
                List<MergeResult> results = refineCandidates(work);
                commitStartedAt = System.nanoTime();
                commitResults(results);
                candidateMs = elapsedMs(commitStartedAt);
                long overlapStarted = System.nanoTime();
                BraidPrecheck braid = resolveOverlaps();
                overlapMs = elapsedMs(overlapStarted);
                SamplingTelemetry.recordConstructionChunksDone(current.size());
                recordBatchSummary(braid);
            } finally {
                closeRefinement();
            }
            return new MergeBatchResult(List.copyOf(current), refinedRoadFingerprints, List.copyOf(dependencies));
        }

        private List<MergeWork> selectMerges() {
            List<MergeWork> work = new ArrayList<>();
            List<RoadData> owners = new ArrayList<>(persisted.size() + current.size());
            owners.addAll(persisted);
            for (int secondaryIndex = 0; secondaryIndex < current.size(); secondaryIndex++) {
                RoadData secondary = current.get(secondaryIndex);
                JunctionSelection selection = ExistingRoadJunctionService.selectSingleNetworkJunction(owners, secondary);
                RoadData best = selection.road();
                current.set(secondaryIndex, best);
                owners.add(best);
                if (best != secondary && refinement != null) {
                    work.add(new MergeWork(secondaryIndex, secondary, selection));
                }
            }
            donorSelectMs = elapsedMs(mergeStartedAt);
            mergedCount = work.size();
            SamplingTelemetry.recordMergeCandidates(mergedCount);
            return work;
        }

        private List<MergeResult> refineCandidates(List<MergeWork> work) {
            long refineStartedAt = System.nanoTime();
            // 提交全部精修后按原候选顺序等待，保持选主快照与结果归属。
            for (MergeWork item : work) futures.add(refinement.refine(item));
            List<MergeResult> results = new ArrayList<>(futures.size());
            long awaitStarted = System.nanoTime();
            for (int i = 0; i < futures.size(); i++) {
                results.add(awaitCandidate(work.get(i), futures.get(i)));
            }
            awaitMs = elapsedMs(awaitStarted);
            refineMs = elapsedMs(refineStartedAt);
            return results;
        }

        private MergeResult awaitCandidate(MergeWork item, CompletableFuture<MergeResult> future) {
            try {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                        ExistingRoadJunctionService.junctionRefineTimeoutMs());
                // 精修会回投流体和地表快照，不能用阻塞 get 占住处理这些任务的服务端线程。
                if (!future.isDone()) {
                    long started = System.nanoTime();
                    access.runServerTasksUntil(() -> future.isDone()
                            || Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline);
                    serverPumpNanos += System.nanoTime() - started;
                }
                return future.get(Math.max(0L, deadline - System.nanoTime()),
                        java.util.concurrent.TimeUnit.NANOSECONDS);
            } catch (java.util.concurrent.TimeoutException timedOut) {
                ExistingRoadJunctionService.LOGGER.warn("RoadWeaver merged interface check 超时（{}ms）index={} owners={} -> {}; retaining original",
                        ExistingRoadJunctionService.junctionRefineTimeoutMs(), item.index(),
                        item.secondary().ownerA2dKey(), item.secondary().ownerB2dKey());
                future.cancel(true);
                return originalResult(item);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CancellationException("道路合并等待被中断");
            } catch (ExecutionException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                ExistingRoadJunctionService.LOGGER.warn("【并行道路合并接口校验失败，保留原路】 " + "RoadWeaver parallel merged interface check failed index={} owners={} -> {}; retaining original",
                        item.index(), item.secondary().ownerA2dKey(), item.secondary().ownerB2dKey(), TaskFailures.unwrap(failure));
                return originalResult(item);
            }
        }

        private MergeResult originalResult(MergeWork item) {
            return new MergeResult(item.index(), item.secondary(), item.secondary(), item.selection().donor());
        }

        private void commitResults(List<MergeResult> results) {
            mergedIndices = new boolean[current.size()];
            results.sort(Comparator.comparingInt(MergeResult::index));
            for (MergeResult result : results) {
                if (commitCandidate(result) == result.secondary()) continue;
                mergedIndices[result.index()] = true;
                braidSkipAbsorbed++;
            }
        }

        /** 本稿的世界读取失败只撤回依赖它的改写，原路和先前候选仍可参与后续复核。 */
        private FinalRoadStructureValidator.ValidationResult validateWorld(RoadData road) {
            long started = System.nanoTime();
            try {
                return refinement.validate(road);
            } catch (RuntimeException failure) {
                TaskFailures.rethrowIfCancelledOrFatal(failure);
                ExistingRoadJunctionService.LOGGER.warn("【路口施工复核失败，撤回改写】 [ROAD-MERGE-VALIDATE-FAILED] owners={}->{}",
                        road.ownerA2dKey(), road.ownerB2dKey(), failure);
                return new FinalRoadStructureValidator.ValidationResult(false, "validation-failed", null);
            } finally {
                worldCheckNanos += System.nanoTime() - started;
            }
        }

        private RoadData commitCandidate(MergeResult result) {
            RoadData secondary = result.secondary();
            RoadData best = result.candidate();
            if (best == secondary) {
                // 精修没有新产物时保留原稿，不对原稿重做世界结构校验。
                current.set(result.index(), secondary);
                return secondary;
            }

            best = RoadDataValidator.repairFinalHeightSteps(best);
            RoadDataValidator.ValidationResult dataValidation = RoadDataValidator.validateFinalRoad(best);
            FinalRoadStructureValidator.ValidationResult structureValidation = dataValidation.valid()
                    ? validateWorld(best)
                    : null;
            if (!dataValidation.valid() || structureValidation == null || !structureValidation.safe()) {
                ExistingRoadJunctionService.LOGGER.warn("【内存路口不安全，撤销本次改写】 " + "RoadWeaver discarded unsafe in-memory junction owners={} -> {} dataReason={} "
                                + "structureReason={} collision={} fallback={}",
                        secondary.ownerA2dKey(), secondary.ownerB2dKey(), dataValidation.reason(),
                        structureValidation == null ? null : structureValidation.reason(),
                        structureValidation == null ? null : structureValidation.collision(),
                        "original");
                best = secondary;
            } else if (result.donor() != null) {
                for (int j = 0; j < result.index(); j++) {
                    RoadData donor = current.get(j);
                    if (!NetworkJunctionDependencies.sameRoad(donor, result.donor())) continue;
                    RoadData lowered = JunctionConnector.lowerPrimaryTunnelGradeAtJunction(donor, best);
                    if (lowered != donor) {
                        if (RoadDataValidator.validateFinalRoad(lowered).valid()
                                && validateWorld(lowered).safe()) {
                            current.set(j, lowered);
                        } else {
                            best = secondary;
                        }
                    }
                    break;
                }
            }

            if (best != secondary) {
                refinedRoadFingerprints.add(RoadShardStorage.computeFingerprint(best));
                if (result.donor() != null) dependencies.add(
                        new NetworkJunctionDependencies.Dependency(secondary, result.donor()));
            }
            current.set(result.index(), best);
            return best;
        }

        private BraidPrecheck resolveOverlaps() {
            BraidPrecheck braid = access == null ? BraidPrecheck.none()
                    : access.resolveOverlaps(current, persisted, mergedIndices);
            NetworkJunctionDependencies.restoreIndependentRoads(current, dependencies, original -> {
                // 撤回一条借道路时，只移除它当前改写稿的凭据，其它精修结果仍然有效。
                for (RoadData road : current) {
                    if (NetworkJunctionDependencies.sameRoad(road, original)) {
                        refinedRoadFingerprints.remove(RoadShardStorage.computeFingerprint(road));
                        break;
                    }
                }
                return original;
            }, donor -> persisted.stream().filter(saved -> saved.equals(donor)).findFirst().orElse(null));
            return braid;
        }

        private void recordBatchSummary(BraidPrecheck braid) {
            long bridgeStarted = System.nanoTime();
            var bridgeShare = BridgeShareService.inspect(current,
                    net.shiroha233.roadweaver.config.ConfigService.routeSettings().bridgeShareRadius());
            // merged 沿用旧的入选候选数。等待含服务端泵任务，候选提交含世界复核，子项不能重复相加。
            ExistingRoadJunctionService.LOGGER.info("【路网合并各阶段耗时与共用桥统计】 " + "RoadWeaver network merge timing: routes={} persisted={} merged={} donorSelectMs={} "
                            + "refineMs={} commitMs={} totalMs={} braidPairs={} braidRerouted={} "
                            + "braidRejected={} braidScanMs={} braidRerouteMs={} "
                            + "braidSkipAbsorbed={} braidSkipTotal={} "
                            + "bridgeShareRoads={} bridgeShareBridges={} bridgeShareMissingEndpoints={} "
                            + "bridgeShareRecoveredEndpoints={} "
                            + "bridgeShareCandidates={} acceptedAtCommit={} retainedFingerprints={} "
                            + "refineAwaitMs={} serverPumpMs={} candidateCommitMs={} worldCheckMs={} overlapMs={} bridgeShareMs={}",
                    current.size(), persisted.size(), mergedCount, donorSelectMs,
                    refineMs, elapsedMs(commitStartedAt), elapsedMs(mergeStartedAt),
                    braid.pairs(), braid.rerouted(), braid.rejected(), braid.scanMs(), braid.rerouteMs(),
                    braidSkipAbsorbed, mergedCount,
                    bridgeShare.roads(), bridgeShare.bridges(), bridgeShare.spanEndpointsMissing(),
                    bridgeShare.spanEndpointsRecovered(),
                    bridgeShare.candidates(), braidSkipAbsorbed, refinedRoadFingerprints.size(),
                    awaitMs, serverPumpNanos / 1_000_000L, candidateMs, worldCheckNanos / 1_000_000L,
                    overlapMs, elapsedMs(bridgeStarted));
        }

        private void closeRefinement() {
            for (var future : futures) {
                if (!future.isDone()) future.cancel(true);
            }
            if (refinement != null) refinement.close();
        }
    }

}
