/* 文件职责：预检并排重叠、尝试次路整路改道，并精修路口合并候选。 */
package net.shiroha233.roadweaver.pathlogic.junction;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService.BraidPrecheck;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService.MergeResult;
import net.shiroha233.roadweaver.pathlogic.junction.ExistingRoadJunctionService.MergeWork;

import net.shiroha233.roadweaver.pathlogic.postprocess.JunctionConnector;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.impl.CorridorBan;
import net.shiroha233.roadweaver.generation.RoadGenerationService;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.pathlogic.postprocess.RoadSnapService;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadPathCalculator;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;

/** 按批次顺序将次路与已持久化道路及更早的批内道路比较，优先处理重叠站数最多的路对。 */
public final class ParallelOverlapResolver {
    static BraidPrecheck resolveParallelOverlaps(ServerLevel level,
                                                  List<RoadData> batch,
                                                  List<RoadData> persisted,
                                                  boolean[] skip) {
        if (level == null) return BraidPrecheck.none();
        return resolveParallelOverlaps(batch, persisted, skip,
                connection -> RoadGenerationService.regenerateRoadWithoutPersist(level, connection));
    }

    /** 单条新路也可能与持久主路并排，已接入主路的次路由合并阶段标记跳过。 */
    static BraidPrecheck resolveParallelOverlaps(List<RoadData> batch, List<RoadData> persisted, boolean[] skip,
                                                Function<StructureConnection, RoadData> regenerate) {
        if (batch == null || batch.isEmpty() || batch.size() == 1 && persisted.isEmpty()) return BraidPrecheck.none();
        PathfindingCostConfig cfg = ConfigService.routeSettings().pathfindingCost();
        if (cfg.braidAllowParallelOverlap() || !cfg.braidRerouteOnOverlap()) return BraidPrecheck.none();
        double minDot = cfg.braidMinDirectionDot();
        int radius = cfg.braidRerouteRadius();
        double maxLengthRatio = cfg.braidRerouteMaxLengthRatio();
        int maxDistance = RoadBraidDetector.MAX_DISTANCE;

        long scanStartedAt = System.nanoTime();
        long rerouteMs = 0L;
        int pairs = 0;
        int rerouted = 0;
        int rejected = 0;
        List<RoadData> originals = new ArrayList<>(batch);
        List<RoadData> owners = new ArrayList<>(persisted.size() + batch.size());
        owners.addAll(persisted);
        for (int index = 0; index < batch.size(); index++) {
            RoadData secondary = batch.get(index);
            owners.add(secondary);
            if (skip != null && index < skip.length && skip[index]) continue;
            if (owners.size() < 2) continue;
            for (int attempt = 0; attempt < ExistingRoadJunctionService.BRAID_REROUTE_ATTEMPTS; attempt++) {
                RoadData braidedWith = null;
                RoadBraidDetector.Report report = null;
                for (RoadData owner : owners) {
                    // 存档中同一条连接的旧版本不能成为本次改线的障碍。
                    if (owner == null || NetworkJunctionDependencies.sameRoad(owner, secondary)) continue;
                    if (!boxMayOverlap(owner, secondary, maxDistance)) continue;
                    RoadBraidDetector.Report candidate =
                            RoadBraidDetector.compare(owner, secondary, minDot, maxDistance);
                    if (!candidate.braided()) continue;
                    if (report == null || candidate.stations() > report.stations()) {
                        report = candidate;
                        braidedWith = owner;
                    }
                }
                if (braidedWith == null) break;
                pairs++;
                ExistingRoadJunctionService.LOGGER.info("【检测到并行缠绕道路】 " + "RoadWeaver braid detected attempt={} primary={} secondary={} "
                                + "secondaryRange={}..{} primaryRange={}..{} stations={} "
                                + "votes={}/{} worstDot={} medianDistance={}",
                        attempt, RoadShardStorage.computeFingerprint(braidedWith),
                        RoadShardStorage.computeFingerprint(secondary),
                        report.secondaryFrom(), report.secondaryTo(),
                        report.primaryFrom(), report.primaryTo(), report.stations(),
                        report.parallelVotes(), report.samples(),
                        String.format("%.3f", report.worstDot()), report.medianDistance());
                long rerouteStartedAt = System.nanoTime();
                RoadData candidate = rerouteAvoiding(regenerate, braidedWith, secondary, report,
                        radius, maxLengthRatio, minDot, maxDistance);
                rerouteMs += elapsedMs(rerouteStartedAt);
                if (candidate == null) {
                    rejected++;
                    ExistingRoadJunctionService.LOGGER.info("【并行道路改线被拒，保留原路线】 " + "RoadWeaver braid reroute rejected primary={} secondary={} "
                                    + "stations={} -> kept original",
                            RoadShardStorage.computeFingerprint(braidedWith),
                            RoadShardStorage.computeFingerprint(secondary), report.stations());
                    break;
                }
                ExistingRoadJunctionService.LOGGER.info("【并行道路改线已接受】 " + "RoadWeaver braid rerouted primary={} secondary={} stations={} -> {} "
                                + "banCells={} secondaryRange={}..{}",
                        RoadShardStorage.computeFingerprint(braidedWith),
                        RoadShardStorage.computeFingerprint(secondary),
                        secondary.roadSegmentList().size(), candidate.roadSegmentList().size(),
                        CorridorBan.aroundRoadRun(braidedWith,
                                report.primaryFrom() - ExistingRoadJunctionService.BRAID_BAN_STATION_MARGIN,
                                report.primaryTo() + ExistingRoadJunctionService.BRAID_BAN_STATION_MARGIN, radius).cellCount(),
                        report.secondaryFrom(), report.secondaryTo());
                batch.set(index, candidate);
                secondary = candidate;
                // 下一次尝试应比较当前版本，不能把自身改线前的快照当成另一条路。
                owners.set(owners.size() - 1, candidate);
                rerouted++;
            }
        }
        // 扫描与改线分别计时，统计值可以直接相加。
        long scanOnlyMs = Math.max(0L, elapsedMs(scanStartedAt) - rerouteMs);
        return new BraidPrecheck(pairs, rerouted, rejected, scanOnlyMs, rerouteMs,
                java.util.Collections.unmodifiableList(originals));
    }

    /**
     * 包围盒间隔不超过距离上限与预筛余量之和时进入精判，缺少包围盒时也进入精判。
     */
    static boolean boxMayOverlap(RoadData primary, RoadData secondary, int maxDistance) {
        RoadSnapService.RoadBounds a = RoadSnapService.roadBounds(primary);
        RoadSnapService.RoadBounds b = RoadSnapService.roadBounds(secondary);
        return a == null || b == null || a.gap(b) <= maxDistance + ExistingRoadJunctionService.BRAID_BOX_MARGIN;
    }

    /**
     * 临时禁行主路重叠段，通过 {@code regenerateRoadWithoutPersist} 重新生成整条次路。
     * 以改道前站数 N 为基准，候选站数至少为 12 和向下取整的 0.6N 中的较大值，
     * 至多为向下取整的 {@code N × maxLengthRatio}。
     * 候选还须通过终稿校验、中心线禁行检查和与当前主路的缠绕复检。
     * 返回空值时调用方保留本轮改道前的版本，取消信号继续向上传递。
     */
    private static RoadData rerouteAvoiding(Function<StructureConnection, RoadData> regenerate,
                                            RoadData primary,
                                            RoadData secondary,
                                            RoadBraidDetector.Report report,
                                            int radius,
                                            double maxLengthRatio,
                                            double minDot,
                                            int maxDistance) {
        if (report.primaryFrom() < 0 || report.primaryTo() < 0) return null;
        StructureConnection connection = connectionOf(secondary);
        if (connection == null) return null;
        List<RoadSegmentPlacement> originalStations = secondary.roadSegmentList();
        CorridorBan ban = CorridorBan.aroundRoadRun(primary,
                report.primaryFrom() - ExistingRoadJunctionService.BRAID_BAN_STATION_MARGIN,
                report.primaryTo() + ExistingRoadJunctionService.BRAID_BAN_STATION_MARGIN, radius,
                // 为次路两端留出接入空间，避免主路的禁行走廊封住起终点。
                List.of(connection.from(), connection.to()),
                Math.max(24, (int) Math.ceil(radius * 1.33D)));
        if (ban.isEmpty()) return null;
        // 生成入口已处理普通失败；取消须穿过本层，不能再被重复捕获成无候选。
        RoadData candidate = CorridorBan.withScoped(ban, () -> regenerate.apply(connection));
        if (candidate == null) {
            ExistingRoadJunctionService.LOGGER.info("【并行道路改线未产生候选】 " + "RoadWeaver braid reroute null-candidate primary={} secondary={} "
                            + "banCells={} radius={} primaryRange={}..{}",
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(secondary),
                    ban.cellCount(), radius, report.primaryFrom(), report.primaryTo());
            return null;
        }
        // 长路线额外按原站数设下限，防止短残段替换整路。
        int minimumStations = Math.max(12,
                (int) Math.floor(originalStations.size() * ExistingRoadJunctionService.BRAID_REROUTE_MIN_LENGTH_RATIO));
        if (candidate.roadSegmentList().size() < minimumStations) {
            ExistingRoadJunctionService.LOGGER.info("【并行道路改线候选过短】 " + "RoadWeaver braid reroute too short primary={} secondary={} stations={} minimum={}",
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(secondary),
                    candidate.roadSegmentList().size(), minimumStations);
            return null;
        }
        int limit = (int) Math.floor(originalStations.size() * maxLengthRatio);
        if (candidate.roadSegmentList().size() > limit) {
            ExistingRoadJunctionService.LOGGER.info("【并行道路改线候选过长】 " + "RoadWeaver braid reroute too long primary={} secondary={} stations={} limit={}",
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(secondary),
                    candidate.roadSegmentList().size(), limit);
            return null;
        }
        RoadDataValidator.ValidationResult validation = RoadDataValidator.validateFinalRoad(candidate);
        if (!validation.valid()) {
            ExistingRoadJunctionService.LOGGER.info("【并行道路改线候选数据无效】 " + "RoadWeaver braid reroute invalid primary={} secondary={} reason={}",
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(secondary),
                    validation.reason());
            return null;
        }
        // 后处理也能挪横向路心；只发布仍然避开禁区的最终改道。
        if (ban.intersectsPath(candidate.roadSegmentList().stream()
                .map(RoadSegmentPlacement::middlePos).toList())) {
            ExistingRoadJunctionService.LOGGER.info("【改线后走廊仍与禁行区相交，拒绝候选】 " + "RoadWeaver braid reroute rejected: final corridor intersects ban {}->{}",
                    connection.from(), connection.to());
            return null;
        }
        RoadBraidDetector.Report afterReroute = RoadBraidDetector.compare(primary, candidate, minDot, maxDistance);
        if (afterReroute.braided()) {
            ExistingRoadJunctionService.LOGGER.info("【改线后仍存在并行缠绕，拒绝候选】 " + "RoadWeaver braid reroute still-parallel primary={} secondary={} stations={}..{} "
                            + "medianDistance={} worstDot={}",
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(secondary),
                    afterReroute.secondaryFrom(), afterReroute.secondaryTo(),
                    afterReroute.medianDistance(), afterReroute.worstDot());
            return null;
        }
        return candidate;
    }

    /** 优先使用持久所有者还原连接身份，旧数据缺少所有者时回退到施工首末站。 */
    static StructureConnection connectionOf(RoadData road) {
        List<RoadSegmentPlacement> stations = road == null ? null : road.roadSegmentList();
        if (stations == null || stations.size() < 2) return null;
        RoadSegmentPlacement first = stations.get(0);
        RoadSegmentPlacement last = stations.get(stations.size() - 1);
        BlockPos from = first == null ? null : first.middlePos();
        BlockPos to = last == null ? null : last.middlePos();
        if (from == null || to == null || from.equals(to)) return null;
        if (road.hasOwnerPair()) {
            from = PlanningUtils.posFrom2dKey(road.ownerA2dKey());
            to = PlanningUtils.posFrom2dKey(road.ownerB2dKey());
        }
        return new StructureConnection(from, to, ConnectionStatus.PLANNED);
    }

    static long elapsedMs(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000L;
    }

    /** 合并后依次精修隧道、去重并确认施工归属，最后修复接口高程。结构快照不可用时交回原路。 */
    static MergeResult refineMergedCandidate(ServerLevel level, MergeWork item) {
        RoadData secondary = item.secondary();
        RoadData best = item.selection().road();
        if (level == null || best == null || secondary == null || best == secondary) {
            return new MergeResult(item.index(), secondary, secondary, item.selection().donor());
        }
        TerrainSamplingCache cache = new TerrainSamplingCache();
        try {
            long tunnelStartedAt = System.nanoTime();
            best = PathSpanExtractor.refineRoadTunnels(best, level, cache);
            long tunnelMs = elapsedMs(tunnelStartedAt);
            long dedupStartedAt = System.nanoTime();
            best = RoadSnapService.enforceNetworkReuseConstructionOwnership(
                    RoadSnapService.deduplicateExactSpans(best), item.selection().donor());
            long dedupMs = elapsedMs(dedupStartedAt);
            int nodesBeforeRepair = best.roadSegmentList() == null ? 0 : best.roadSegmentList().size();
            long repairStartedAt = System.nanoTime();
            var repairConnection = connectionOf(best);
            if (repairConnection == null) return new MergeResult(item.index(), secondary, secondary, item.selection().donor());
            RoadData refinedHeight = RoadPathCalculator.repairAfterNetworkMerge(
                    best, level, cache, repairConnection);
            long repairMs = elapsedMs(repairStartedAt);
            ExistingRoadJunctionService.LOGGER.info("【合并路线精修各阶段耗时】 " + "RoadWeaver merge refine timing: index={} owners={} -> {} tunnelMs={} dedupMs={} "
                            + "repairMs={} nodes={} -> {}",
                    item.index(), secondary.ownerA2dKey(), secondary.ownerB2dKey(),
                    tunnelMs, dedupMs, repairMs, nodesBeforeRepair,
                    refinedHeight == null || refinedHeight.roadSegmentList() == null
                            ? -1 : refinedHeight.roadSegmentList().size());
            if (refinedHeight == null) {
                ExistingRoadJunctionService.LOGGER.warn("【局部接口修复失败，撤销并行路口改写】 " + "RoadWeaver discarded parallel junction rewrite because local interface repair failed owners={} -> {}",
                        best.ownerA2dKey(), best.ownerB2dKey());
                // 接口修坡失败后在合并前的次路上重建复用标记。原次路仍带自己的物理跨度，
                // 必须重新核对施工归属，避免共用走廊内两条路重复架桥或开洞。
                RoadData reused = JunctionConnector.createSecondaryReuseAtCorridor(
                        item.selection().donor(), secondary);
                best = RoadSnapService.enforceNetworkReuseConstructionOwnership(
                        reused, item.selection().donor());
            } else {
                best = refinedHeight;
            }
            return new MergeResult(item.index(), secondary, best, item.selection().donor());
        } catch (PlanningSnapshotUnavailableException unavailable) {
            ExistingRoadJunctionService.LOGGER.warn("【精确结构快照不可用，保留并行路口原路线】 " + "RoadWeaver retained original road because parallel junction structure snapshot is unavailable owners={} -> {} reason={}",
                    secondary.ownerA2dKey(), secondary.ownerB2dKey(), unavailable.getMessage());
            return new MergeResult(item.index(), secondary, secondary, item.selection().donor());
        } finally {
            cache.clear();
        }
    }
}
