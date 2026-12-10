/* 文件职责：并行走廊重叠的消解与改道 —— 只判「并排了没」并给出改道方案。 */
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
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;

/** 识别并排走廊并尝试局部改线，保留原始连接所有者身份。 */
public final class ParallelOverlapResolver {
    static BraidPrecheck resolveParallelOverlaps(ServerLevel level,
                                                         List<RoadData> batch,
                                                         List<RoadData> persisted,
                                                         boolean[] skip) {
        if (level == null || batch == null || batch.size() < 2) return BraidPrecheck.none();
        PathfindingCostConfig cfg;
        try {
            cfg = ConfigService.get().pathfindingCost();
        } catch (RuntimeException unavailable) {
            return BraidPrecheck.none();
        }
        if (cfg == null || !cfg.braidRerouteOnOverlap()) return BraidPrecheck.none();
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
                    if (owner == secondary) continue;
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
                RoadData candidate = rerouteAvoiding(level, braidedWith, secondary, report,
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
     * 包围盒预筛：两个包围盒的间隔必须小于站距上限才有并排的可能。
     *
     * <p>读不到包围盒时返回 {@code true}（宁可多算一次，不可漏判）。</p>
     */
    static boolean boxMayOverlap(RoadData primary, RoadData secondary, int maxDistance) {
        try {
            RoadSnapService.RoadBounds a = RoadSnapService.roadBounds(primary);
            RoadSnapService.RoadBounds b = RoadSnapService.roadBounds(secondary);
            if (a == null || b == null) return true;
            return a.gap(b) <= maxDistance + ExistingRoadJunctionService.BRAID_BOX_MARGIN;
        } catch (RuntimeException unavailable) {
            return true;
        }
    }

    /**
     * 让 {@code secondary} 绕开 {@code primary} 的重叠段重算一遍，返回新路；不可行时返回
     * {@code null}。
     *
     * <p>四道门，任一不过就保留原路：</p>
     * <ol>
     *   <li>重算成功且站点数没有塌缩（{@code >= MIN_RUN}）；</li>
     *   <li>长度不超过原路的 {@code braidRerouteMaxLengthRatio} 倍（绕太远不如不改）；</li>
     *   <li>{@code RoadDataValidator.validateFinalRoad} 通过；</li>
     *   <li>与原来的那条路<b>仍然不再并排</b>（改完还是并排就说明禁令不够，改道无意义）。</li>
     * </ol>
     */
    static RoadData rerouteAvoiding(ServerLevel level,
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
        if (originalStations == null || originalStations.isEmpty()) return null;
        CorridorBan ban = CorridorBan.aroundRoadRun(primary,
                report.primaryFrom() - ExistingRoadJunctionService.BRAID_BAN_STATION_MARGIN,
                report.primaryTo() + ExistingRoadJunctionService.BRAID_BAN_STATION_MARGIN, radius,
                // R-05：在次路两个端点周围把禁令挖开（半径取 24 与 1.33×radius 的较大者）。
                // 不挖洞的话，重叠段一旦覆盖到端点，A* 的终止条件（manhattan < 2×步距=16）
                // 落在禁区（有效半宽 20~23）里面 ⇒ 必然无解 ⇒ 该形态改道成功率 0%，
                // 而且每次白付一遍完整生成链。
                List.of(connection.from(), connection.to()),
                Math.max(24, (int) Math.ceil(radius * 1.33D)));
        if (ban.isEmpty()) return null;
        // 生成入口已处理普通失败；取消须穿过本层，不能再被重复捕获成无候选。
        RoadData candidate = CorridorBan.withScoped(ban,
                () -> RoadGenerationService.regenerateRoadWithoutPersist(level, connection));
        if (candidate == null || candidate.roadSegmentList() == null) {
            // 这一支原来是**静默**返回 null，调用方只会打一句
            // 区分寻路无解与其它候选拒绝原因。
            ExistingRoadJunctionService.LOGGER.info("【并行道路改线未产生候选】 " + "RoadWeaver braid reroute null-candidate primary={} secondary={} "
                            + "banCells={} radius={} primaryRange={}..{}",
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(secondary),
                    ban.cellCount(), radius, report.primaryFrom(), report.primaryTo());
            return null;
        }
        // O-10：原来只要求新路 ≥ MIN_RUN(6) 站 —— 一条千站的路理论上
        // 可以被一个 6 站的短桩「替换掉」，那不是改道而是把路删了。下界取
        // max(12, 0.6×原站数)：既挡住短桩，也给山区绕行留 40% 的收缩余地。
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
        if (validation == null || !validation.valid()) {
            ExistingRoadJunctionService.LOGGER.info("【并行道路改线候选数据无效】 " + "RoadWeaver braid reroute invalid primary={} secondary={} reason={}",
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(secondary),
                    validation == null ? null : validation.reason());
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
            // 这一支原本静默 —— 是「改道了但还是并排」这一档。
            ExistingRoadJunctionService.LOGGER.info("【改线后仍存在并行缠绕，拒绝候选】 " + "RoadWeaver braid reroute still-parallel primary={} secondary={} stations={}..{} "
                            + "medianDistance={} worstDot={}",
                    RoadShardStorage.computeFingerprint(primary),
                    RoadShardStorage.computeFingerprint(secondary),
                    afterReroute.secondaryFrom(), afterReroute.secondaryTo(),
                    afterReroute.medianDistance(), afterReroute.worstDot());            return null;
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

    static MergeResult refineMergedCandidate(ServerLevel level, MergeWork item) {
        RoadData secondary = item.secondary();
        RoadData best = item.selection().road();
        if (level == null || best == null || secondary == null || best == secondary) {
            return new MergeResult(item.index(), secondary, secondary, item.selection().donor());
        }
        TerrainSamplingCache cache = new TerrainSamplingCache();
        try {
            // 分段计时。真机 refineMs=118s（6 条路并行，后处理 134s 的 88%），
            // 但不知道 tunnel/dedup/repair 哪段贵。纯观测，不改行为。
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
                // 合并结果整体丢弃时，至少保留"共用走廊"的复用标记——否则
                // secondary 会连同复用段一起退回合并前版本，两条路把同一段走廊各铺一遍
                // （真机 20260909 21.06 存档村口那对路：repairMs=8705 失败后退回 1184 站，
                // 94 站共用走廊上出现两条并排的路）。
                //
                // 兜底结果必须**再过一遍** enforceNetworkReuseConstructionOwnership。
                // 上面的第 ② 步只在"合并后版本"(best) 上抑制了与复用段重叠的
                // bridge/tunnel/road_crossing span；而这里兜底用的是 item.secondary()
                // —— **合并前版本**，它从未经过第 ② 步，于是新补的 NETWORK_REUSE 段
                // 被 secondary 自带的同名 span 整个压住，施工照旧按隧道挖，复用失效。
                //
                // 真机取证（存档 20260911 00_08，端点 (97,281)）：

                //   兜底确实补上了复用：NETWORK_REUSE (69,109,253)->(95,95,280) idx 1132..1182
                //   但同一区间还压着 TUNNEL (69,110,252)->(96,94,280) idx 1131..1183，
                //   两者几乎逐格重叠 —— 该 TUNNEL 在最终存档里仍在，复用被它盖住。
                //   而 donor 5168200556913239270 在同一位置**确有**同类型 TUNNEL span，
                //   即 ownerHasSameTypeSpanAt 条件成立，过一遍抑制就会把它删掉。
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
