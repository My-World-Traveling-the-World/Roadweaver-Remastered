/* 文件职责：保留旧模式编排，并为新版严格求解提供无世界副作用的整段调坡候选。 */
package net.shiroha233.roadweaver.pathlogic.core;

// 日志保留原诊断标记与字段以兼容分析工具；中文主说明使用编译期常量，避免热路径翻译开销。

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner;
import net.shiroha233.roadweaver.pathlogic.grade.SlopeContinuityEnforcer;
import java.util.*;
import static net.shiroha233.roadweaver.pathlogic.core.EndpointProfileOps.*;
import static net.shiroha233.roadweaver.pathlogic.core.RoadSpanProfileOps.*;
import static net.shiroha233.roadweaver.pathlogic.core.Road.*;

final class LegacyTargetProfile {
    private LegacyTargetProfile() {}
    static java.util.function.Supplier<int[]> candidate(int[] initial, Stations stations,
            RoadGenerationConfig cfg, BoundaryLocks locks) {
        int[] frozen = initial.clone();
        var inputs = new Stations(List.copyOf(stations.centers()), stations.terrainY().clone(),
                stations.isCrossing().clone(), stations.tunnelMask().clone(), stations.pinnedMask().clone(),
                List.copyOf(stations.crossingRanges()));
        var boundaries = new BoundaryLocks(locks.structureGradesLocked(), locks.startVillage(), locks.endVillage(),
                locks.startUnknown(), locks.endUnknown(),
                locks.startSharedProfile() == null ? null : locks.startSharedProfile().clone(),
                locks.endSharedProfile() == null ? null : locks.endSharedProfile().clone(),
                locks.startBoundary(), locks.endBoundary());
        java.util.function.Supplier<int[]> proposal = () -> proposeMountainProfile(frozen, inputs, cfg, boundaries);
        // 普通DP成功时不计算旧方案；完整路幅随后失败时，恢复器仍能发现本走廊有另一份实际剖面。
        ProfileCandidateScope.registerLegacy(stations.centers());
        return proposal;
    }
    /** 同一组站位及掩码整体传递，避免搬迁时把桥掩码与钉高掩码互换。 */
    record Stations(List<BlockPos> centers, int[] terrainY, boolean[] isCrossing,
                    boolean[] tunnelMask, boolean[] pinnedMask, List<SpanRange> crossingRanges) {}
    /** 端点锁是独立契约，旧模式每次后处理仍按原顺序重座入口坡道。 */
    record BoundaryLocks(boolean structureGradesLocked, boolean startVillage, boolean endVillage,
                         boolean startUnknown, boolean endUnknown, int[] startSharedProfile,
                         int[] endSharedProfile, int startBoundary, int endBoundary) {}
    /** 世界读写留在门面；此处只规定与剖面变换的交错顺序。 */
    interface WorldPasses {
        void crossing(int[] profile);
        int[] undersea(int[] profile);
    }

    /** 候选只改变本次副本；旧接坡能力须经过新版覆土、锁高和全幅验收后才能发布。 */
    static int[] proposeMountainProfile(int[] initial, Stations stations,
            RoadGenerationConfig cfg, BoundaryLocks locks) {
        if (initial.length == 0) return initial.clone();
        int[] proposed = proactiveTunnelProfile(initial.clone(), stations, cfg);
        // 主动入山末次平滑不携带钉高掩码，先恢复原钉高，避免把草稿误当成端点新协议。
        for (int i = 0; i < proposed.length; i++) {
            if (stations.pinnedMask()[i]) proposed[i] = initial[i];
        }
        applyBoundaryGrades(proposed, locks, locks.startVillage() || locks.startUnknown(),
                locks.endVillage() || locks.endUnknown());
        proposed = SlopeContinuityEnforcer.enforceContinuousSlopePreferCut(
                proposed, stations.isCrossing(), cfg.maxSlopeStepPerTwoSegments(), stations.pinnedMask(),
                SlopeContinuityEnforcer.configuredStationSpacing(stations.centers()));
        // 共享接近段包含不止端点一站，整段平滑后仍按原协议重座，由严格求解判断能否接坡。
        applyBoundaryGrades(proposed, locks, stations.pinnedMask()[0],
                stations.pinnedMask()[proposed.length - 1]);
        return proposed;
    }

    static int[] apply(int[] initial, Stations stations, List<RoadSpan> spans,
                       RoadGenerationConfig cfg, BoundaryLocks locks,
                       StructureConnection connection, WorldPasses passes) {
        int[] smoothed = initial;
        List<BlockPos> centers = stations.centers();
        int n = centers.size();
        int[] terrainY = stations.terrainY();
        boolean[] isCrossing = stations.isCrossing(), tunnelMask = stations.tunnelMask(), pinnedMask = stations.pinnedMask();
        boolean structureGradesLocked = locks.structureGradesLocked();
        boolean startVillage = locks.startVillage(), endVillage = locks.endVillage();
        boolean startUnknown = locks.startUnknown(), endUnknown = locks.endUnknown();
        int startBoundary = locks.startBoundary(), endBoundary = locks.endBoundary();
        int[] tunnelProfile = proactiveTunnelProfile(smoothed, stations, cfg);
        if (!Arrays.equals(smoothed, tunnelProfile)) {
            int changed = 0;
            for (int i = 0; i < smoothed.length; i++) {
                if (smoothed[i] != tunnelProfile[i]) changed++;
            }
            LOGGER.info("【主动隧道规划已选取山体剖面】 " + "RoadWeaver proactive tunnel planning selected mountain profile: changedStations={} totalStations={}",
                    changed, smoothed.length);
            smoothed = tunnelProfile;
        }
        applyBoundaryGrades(smoothed, locks, startVillage || startUnknown, endVillage || endUnknown);
        if (structureGradesLocked) {
            BlockPos startCross = connection.from();
            BlockPos endCross = connection.to();
            LOGGER.info("【建筑边界纵坡与端点高度已锁定】 " + "RoadWeaver structure boundary grades locked connection={}->{} startY={} endY={} "
                            + "terrainStartY={} terrainEndY={} startCross=({},{}) endCross=({},{}) stations={} "
                            + "startLocked={} endLocked={} startUnknown={} endUnknown={}",
                    connection.from(), connection.to(), startBoundary, endBoundary,
                    terrainY[0], terrainY[terrainY.length - 1],
                    startCross == null ? "?" : startCross.getX(), startCross == null ? "?" : startCross.getZ(),
                    endCross == null ? "?" : endCross.getX(), endCross == null ? "?" : endCross.getZ(),
                    smoothed.length,
                    startVillage, endVillage, startUnknown, endUnknown);
        }
        logEndpointProfile("after-structure-lock", connection, smoothed, terrainY, n, startBoundary, endBoundary);
        // 世界操作保持交叉剖面在前、海底重分类在后，不能借拆分交换副作用顺序。
        passes.crossing(smoothed);
        smoothed = passes.undersea(smoothed);

        smoothed = SlopeContinuityEnforcer.enforceContinuousSlopePreferCut(
                smoothed, isCrossing, cfg.maxSlopeStepPerTwoSegments(), pinnedMask,
                SlopeContinuityEnforcer.configuredStationSpacing(centers));

        smoothed = closeTunnelWaterBoundary(smoothed, centers, spans);

        smoothed = RoadGradePlanner.removeSingleStationSpikes(smoothed, tunnelMask);

        // 后道闭合与去尖峰都可能改入口，末次重座必须晚于它们，避免锁高处留下断崖。
        if (structureGradesLocked) applyBoundaryGrades(smoothed, locks, pinnedMask[0], pinnedMask[n - 1]);

        return smoothed;
    }

    private static int[] proactiveTunnelProfile(int[] initial, Stations stations, RoadGenerationConfig cfg) {
        boolean[] tunnelGuard = stations.isCrossing();
        if (!stations.crossingRanges().isEmpty()) {
            // 河岸附近仍保留地面爬坡，不能因借用旧候选把桥头一起压成隧道。
            int riversideTunnelGuard = Math.max(2, cfg.bridgeRampSegments() + 4);
            tunnelGuard = tunnelGuard.clone();
            for (SpanRange range : stations.crossingRanges()) {
                int from = Math.max(0, range.start() - riversideTunnelGuard);
                int to = Math.min(initial.length - 1, range.end() + riversideTunnelGuard);
                for (int k = from; k <= to; k++) tunnelGuard[k] = true;
            }
        }
        return RoadGradePlanner.applyProactiveTunnelProfile(initial, stations.terrainY(), tunnelGuard,
                cfg.slopeLimitEnabled(), cfg.maxSlopeStepPerTwoSegments(), stations.pinnedMask());
    }

    private static void applyBoundaryGrades(int[] profile, BoundaryLocks locks, boolean start, boolean end) {
        if (!locks.structureGradesLocked()) return;
        if (start) applyBoundaryGrade(profile, 0, locks.startSharedProfile(), locks.startUnknown(), locks.startBoundary());
        if (end) applyBoundaryGrade(profile, profile.length - 1, locks.endSharedProfile(), locks.endUnknown(), locks.endBoundary());
    }

    private static void applyBoundaryGrade(int[] profile, int endpoint, int[] shared, boolean unknown, int boundary) {
        if (shared != null && shared.length > 0) {
            applySharedApproachProfile(profile, endpoint, shared);
        } else if (unknown) {
            applyPreferCutBoundaryGrade(profile, endpoint, boundary);
        } else {
            applySingleBoundaryGrade(profile, endpoint, boundary);
        }
    }
}
