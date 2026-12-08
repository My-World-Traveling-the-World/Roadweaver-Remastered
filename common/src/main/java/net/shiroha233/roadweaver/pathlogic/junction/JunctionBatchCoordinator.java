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
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeShareService;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.postprocess.JunctionConnector;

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
        List<RoadData> current = new ArrayList<>();
        for (RoadData road : roads) {
            if (road != null && road.roadSegmentList() != null && road.roadSegmentList().size() >= 5) {
                current.add(road);
            }
        }
        List<RoadData> persisted = access == null ? List.of() : ExistingRoadJunctionService.loadNearbyPersisted(access, current);
        BatchRefinement refinement = access == null ? null : access.openRefinement();
        InitialGenerationProgressTracker.setConstructionChunkPlan(
                Math.max(1, current.size()), "merging_final_network");
        Set<Long> refinedRoadFingerprints = new HashSet<>();
        var dependencies = new ArrayList<NetworkJunctionDependencies.Dependency>();
        long mergeStartedAt = System.nanoTime();
        int mergedCount = 0;
        List<CompletableFuture<MergeResult>> futures = new ArrayList<>();
        try {
            // 0.9.020（R-09）：改道的顺序改成「**先让它合并，合并不成的才改道**」。
            //
            // 0.9.018 把预检放在贪心选主之前 —— 那是反的：改道先把「能合并」的前提
            // 拆掉了（本来可以并到走廊上的路被推远），于是能合并的机会被自己损失掉。
            // 现在先跑完单向贪心选主，只对**没被合并**的路做并排重叠预检与改道。
            // 选主依赖原列表顺序，必须逐路更新；本阶段只处理已生成数据，不触发世界采样。
            // 主路列表随批次增长，避免每条路重新拼接存档道路和此前结果。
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
            long donorSelectMs = elapsedMs(mergeStartedAt);
            mergedCount = work.size();

            // 选主快照固定后，精修任务才相互独立；每条路的采样生命周期由端口独立管理。
            long refineStartedAt = System.nanoTime();
            for (MergeWork item : work) {
                futures.add(refinement.refine(item));
            }
            List<MergeResult> results = new ArrayList<>(futures.size());
            for (int i = 0; i < futures.size(); i++) {
                MergeWork item = work.get(i);
                try {
                    // ★ 审计 P2-3：改为有界等待。
                    //
                    // 这里的子任务提交到 TaskRole.POSTPROCESS，而 POSTPROCESS 在
                    // executorFor() 里落到 `default -> sharedExecutor()` ——
                    // 与等待方**同一个池**。目前调用点只有 InitialGenManager
                    // （开局期，暂停闸对所有 role 豁免）所以还没出事，
                    // 但这是一条"一旦有人在运行期复用就自锁"的脆弱路径。
                    //
                    // 加超时把这个隐患彻底堵死：超时按既有语义「保留原 candidate」
                    // （下面的 catch 分支已经是这么做的），不会引入新行为。
                    results.add(futures.get(i).get(
                            ExistingRoadJunctionService.junctionRefineTimeoutMs(), java.util.concurrent.TimeUnit.MILLISECONDS));
                } catch (java.util.concurrent.TimeoutException timedOut) {
                    ExistingRoadJunctionService.LOGGER.warn("RoadWeaver merged interface check 超时（{}ms）index={} owners={} -> {}; retaining original",
                            ExistingRoadJunctionService.junctionRefineTimeoutMs(), item.index(),
                            item.secondary().ownerA2dKey(), item.secondary().ownerB2dKey());
                    futures.get(i).cancel(true);
                    results.add(new MergeResult(item.index(), item.secondary(), item.secondary(), item.selection().donor()));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("道路合并等待被中断");
                } catch (ExecutionException failure) {
                    Throwable cause = failure.getCause();
                    while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
                    if (cause instanceof CancellationException cancelled) throw cancelled;
                    if (cause instanceof Error fatal) throw fatal;
                    ExistingRoadJunctionService.LOGGER.warn("【并行道路合并接口校验失败，保留原路】 " + "RoadWeaver parallel merged interface check failed index={} owners={} -> {}; retaining original",
                            item.index(), item.secondary().ownerA2dKey(), item.secondary().ownerB2dKey(), cause);
                    results.add(new MergeResult(item.index(), item.secondary(), item.secondary(), item.selection().donor()));
                }
            }
            long refineMs = elapsedMs(refineStartedAt);
            long commitStartedAt = System.nanoTime();
            results.sort(Comparator.comparingInt(MergeResult::index));
            for (MergeResult result : results) {
                RoadData best = result.candidate();
                RoadData secondary = result.secondary();
                // 精修没有新产物时直接恢复已生成原稿，不能因重验原稿失败再拖垮批次。
                if (best == secondary) {
                    current.set(result.index(), secondary);
                    continue;
                }
                best = RoadDataValidator.repairFinalHeightSteps(best);
                RoadDataValidator.ValidationResult dataValidation = RoadDataValidator.validateFinalRoad(best);
                FinalRoadStructureValidator.ValidationResult structureValidation = dataValidation.valid()
                        ? refinement.validate(best)
                        : null;
                if (!dataValidation.valid() || structureValidation == null || !structureValidation.safe()) {
                    RoadData fallback = secondary;
                    // 有些结构拒绝只有原因、没有碰撞坐标；记录两者才能分辨是哪一道守卫拒绝。
                    ExistingRoadJunctionService.LOGGER.warn("【内存路口不安全，撤销本次改写】 " + "RoadWeaver discarded unsafe in-memory junction owners={} -> {} dataReason={} "
                                    + "structureReason={} collision={} fallback={}",
                            fallback.ownerA2dKey(), fallback.ownerB2dKey(), dataValidation.reason(),
                            structureValidation == null ? null : structureValidation.reason(),
                            structureValidation == null ? null : structureValidation.collision(),
                            "original");
                    best = fallback;
                } else if (result.donor() != null) {
                    for (int j = 0; j < result.index(); j++) {
                        RoadData donor = current.get(j);
                        if (!donor.hasSameOwnerPair(result.donor())) continue;
                        RoadData lowered = JunctionConnector.lowerPrimaryTunnelGradeAtJunction(donor, best);
                        if (lowered != donor) {
                            if (RoadDataValidator.validateFinalRoad(lowered).valid() && refinement.validate(lowered).safe())
                                current.set(j, lowered);
                            else best = secondary;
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
            }
            // 先提交已精修的合并结果，再改道，避免旧任务覆盖新走廊。
            boolean[] mergedIndices = new boolean[current.size()];
            int braidSkipAbsorbed = 0;
            for (MergeWork item : work) {
                if (item.index() < 0 || item.index() >= mergedIndices.length) continue;
                JunctionSelection selection = item.selection();
                if (selection != null && selection.donor() != null && selection.road() == selection.donor()) {
                    mergedIndices[item.index()] = true;
                    braidSkipAbsorbed++;
                }
            }
            BraidPrecheck braid = access == null ? BraidPrecheck.none() : access.resolveOverlaps(current, persisted, mergedIndices);
            NetworkJunctionDependencies.restoreIndependentRoads(current, dependencies, original -> {
                refinedRoadFingerprints.clear();
                return original;
            }, donor -> persisted.stream().filter(saved -> saved.equals(donor)).findFirst().orElse(null));

            for (int secondaryIndex = 0; secondaryIndex < current.size(); secondaryIndex++) {
                InitialGenerationProgressTracker.recordConstructionChunksDone(secondaryIndex + 1);
            }
            // 串完构造与终验再统计近桥。使用候选数观测选线，禁止把它当成已共享的施工证据。
            var bridgeShare = BridgeShareService.inspect(current,
                    net.shiroha233.roadweaver.config.ConfigService.get().bridgeShareRadius());
            ExistingRoadJunctionService.LOGGER.info("【路网合并各阶段耗时与共用桥统计】 " + "RoadWeaver network merge timing: routes={} persisted={} merged={} donorSelectMs={} "
                            + "refineMs={} commitMs={} totalMs={} braidPairs={} braidRerouted={} "
                            + "braidRejected={} braidScanMs={} braidRerouteMs={} "
                            + "braidSkipAbsorbed={} braidSkipTotal={} "
                            + "bridgeShareRoads={} bridgeShareBridges={} bridgeShareMissingEndpoints={} "
                            + "bridgeShareRecoveredEndpoints={} "
                            + "bridgeShareCandidates={}",
                    current.size(), persisted.size(), mergedCount, donorSelectMs,
                    refineMs, elapsedMs(commitStartedAt), elapsedMs(mergeStartedAt),
                    braid.pairs(), braid.rerouted(), braid.rejected(), braid.scanMs(), braid.rerouteMs(),
                    braidSkipAbsorbed, mergedCount,
                    bridgeShare.roads(), bridgeShare.bridges(), bridgeShare.spanEndpointsMissing(),
                    bridgeShare.spanEndpointsRecovered(),
                    bridgeShare.candidates());
        } finally {
            for (var future : futures) {
                if (!future.isDone()) future.cancel(true);
            }
            if (refinement != null) refinement.close();
        }
        return new MergeBatchResult(List.copyOf(current), refinedRoadFingerprints, List.copyOf(dependencies));
    }

}
