/* 文件职责：保留旧模式编排，并为新版严格求解提供无世界副作用的整段调坡候选。 */
package net.shiroha233.roadweaver.pathlogic.core;
import net.shiroha233.roadweaver.pathlogic.core.RoadSpanProfileOps.SpanRange;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner;
import net.shiroha233.roadweaver.pathlogic.grade.SlopeContinuityEnforcer;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource;
import java.util.*;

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

    /** 已选跨度的完整旧剖面链只操作副本，桥隧改类须在外层重建约束后另行求解。 */
    static java.util.function.Supplier<int[]> candidate(int[] initial, Stations stations, List<RoadSpan> spans,
            RoadGenerationConfig cfg, BoundaryLocks locks, CandidatePasses passes) {
        return candidate(initial, stations, spans, cfg, locks, passes, null);
    }

    static java.util.function.Supplier<int[]> candidate(int[] initial, Stations stations, List<RoadSpan> spans,
            RoadGenerationConfig cfg, BoundaryLocks locks, CandidatePasses passes, ProfileDpSource.Constraints constraints) {
        int[] frozen = initial.clone();
        boolean[] pins = stations.pinnedMask().clone();
        if (constraints != null) {
            for (int i = 0; i < frozen.length; i++) if (constraints.pinned(i)) {
                frozen[i] = constraints.pin()[i];
                pins[i] = true;
            }
        }
        List<RoadSpan> frozenSpans = spans == null ? List.of() : List.copyOf(spans);
        var inputs = new Stations(List.copyOf(stations.centers()), stations.terrainY().clone(),
                stations.isCrossing().clone(), RoadSpanProfileOps.excavationMask(stations.centers(), frozenSpans),
                pins, List.copyOf(stations.crossingRanges()));
        var boundaries = new BoundaryLocks(locks.structureGradesLocked(), locks.startVillage(), locks.endVillage(),
                locks.startUnknown(), locks.endUnknown(),
                locks.startSharedProfile() == null ? null : locks.startSharedProfile().clone(),
                locks.endSharedProfile() == null ? null : locks.endSharedProfile().clone(),
                locks.startBoundary(), locks.endBoundary());
        RoadGenerationConfig frozenConfig = cfg.snapshot();
        ProfileCandidateScope.registerLegacy(inputs.centers());
        return () -> {
            RoadSpanProfileOps.throwIfInterrupted();
            if (frozen.length == 0) return frozen.clone();
            long started = System.nanoTime();
            int[] proposal = apply(frozen.clone(), inputs, frozenSpans, frozenConfig, boundaries, null,
                    new WorldPasses() {
                        @Override public void crossing(int[] profile) { passes.crossing(profile, inputs); }
                        @Override public int[] undersea(int[] profile) {
                            return passes.undersea(profile, frozenSpans);
                        }
                    }, true);
            int changed = 0;
            for (int i = 0; i < proposal.length; i++) if (proposal[i] != frozen[i]) changed++;
            Road.LOGGER.info("【完整旧剖面候选已交给正式约束复核】 [ROAD-LEGACY-PROFILE] stages=mountain,boundary,crossing,undersea,slope,water_boundary,spike,boundary "
                            + "stations={} spans={} changedStations={} elapsedMs={}",
                    proposal.length, frozenSpans.size(), changed, (System.nanoTime() - started) / 1_000_000L);
            return proposal;
        };
    }
    /** 同一组站位及掩码整体传递，避免搬迁时把桥掩码与钉高掩码互换。 */
    record Stations(List<BlockPos> centers, int[] terrainY, boolean[] isCrossing,
                    boolean[] tunnelMask, boolean[] pinnedMask, List<SpanRange> crossingRanges) {}
    /** 端点锁是独立契约，旧模式每次后处理仍按原顺序重座入口坡道。 */
    record BoundaryLocks(boolean structureGradesLocked, boolean startVillage, boolean endVillage,
                         boolean startUnknown, boolean endUnknown, int[] startSharedProfile,
                         int[] endSharedProfile, int startBoundary, int endBoundary) {
        boolean[] pinnedMask(int stations) {
            boolean[] mask = new boolean[stations];
            if (structureGradesLocked) {
                if (startVillage || startUnknown || startSharedProfile != null) mask[0] = true;
                if (endVillage || endUnknown || endSharedProfile != null) mask[stations - 1] = true;
            }
            if (structureGradesLocked && startSharedProfile != null) {
                java.util.Arrays.fill(mask, 0, Math.min(stations, startSharedProfile.length), true);
            }
            if (structureGradesLocked && endSharedProfile != null) {
                java.util.Arrays.fill(mask, Math.max(0, stations - endSharedProfile.length), stations, true);
            }
            return mask;
        }
    }
    /** 世界读写留在门面；此处只规定与剖面变换的交错顺序。 */
    interface WorldPasses {
        void crossing(int[] profile);
        int[] undersea(int[] profile);
    }

    interface CandidatePasses {
        void crossing(int[] profile, Stations stations);
        int[] undersea(int[] profile, List<RoadSpan> spans);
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
        if (cfg.slopeLimitEnabled()) {
            proposed = SlopeContinuityEnforcer.enforceContinuousSlopePreferCut(
                    proposed, stations.isCrossing(), cfg.maxSlopeStepPerTwoSegments(), stations.pinnedMask(),
                    cfg.slopeByArcLength() ? SlopeContinuityEnforcer.stationSpacing(stations.centers()) : null);
        }
        // 共享接近段包含不止端点一站，整段平滑后仍按原协议重座，由严格求解判断能否接坡。
        applyBoundaryGrades(proposed, locks, stations.pinnedMask()[0],
                stations.pinnedMask()[proposed.length - 1]);
        return proposed;
    }

    static int[] apply(int[] initial, Stations stations, List<RoadSpan> spans,
                       RoadGenerationConfig cfg, BoundaryLocks locks,
                       StructureConnection connection, WorldPasses passes) {
        return apply(initial, stations, spans, cfg, locks, connection, passes, false);
    }

    private static int[] apply(int[] initial, Stations stations, List<RoadSpan> spans,
                       RoadGenerationConfig cfg, BoundaryLocks locks,
                       StructureConnection connection, WorldPasses passes, boolean preserveCandidatePins) {
        int[] smoothed = initial;
        List<BlockPos> centers = stations.centers();
        int n = centers.size();
        int[] terrainY = stations.terrainY();
        boolean[] isCrossing = stations.isCrossing(), pinnedMask = stations.pinnedMask();
        int[] pinnedHeights = preserveCandidatePins ? initial.clone() : initial;
        if (preserveCandidatePins) {
            applyBoundaryGrades(pinnedHeights, locks,
                    locks.startVillage() || locks.startUnknown(), locks.endVillage() || locks.endUnknown());
            // 重座引道可改草稿邻站，内部真实锚点的许可仍来自调用方，不能被端点窗口覆盖。
            for (int i = 1; i + 1 < n; i++) if (pinnedMask[i]) pinnedHeights[i] = initial[i];
        }
        boolean structureGradesLocked = locks.structureGradesLocked();
        boolean startVillage = locks.startVillage(), endVillage = locks.endVillage();
        boolean startUnknown = locks.startUnknown(), endUnknown = locks.endUnknown();
        int startBoundary = locks.startBoundary(), endBoundary = locks.endBoundary();
        int[] tunnelProfile = proactiveTunnelProfile(smoothed, stations, cfg);
        if (preserveCandidatePins) restorePins(tunnelProfile, pinnedHeights, pinnedMask);
        if (!Arrays.equals(smoothed, tunnelProfile)) {
            int changed = 0;
            for (int i = 0; i < smoothed.length; i++) {
                if (smoothed[i] != tunnelProfile[i]) changed++;
            }
            Road.LOGGER.info("【主动隧道规划已选取山体剖面】 " + "RoadWeaver proactive tunnel planning selected mountain profile: changedStations={} totalStations={}",
                    changed, smoothed.length);
            smoothed = tunnelProfile;
        }
        applyBoundaryGrades(smoothed, locks, startVillage || startUnknown, endVillage || endUnknown);
        if (preserveCandidatePins) restorePins(smoothed, pinnedHeights, pinnedMask);
        if (structureGradesLocked && connection != null) {
            BlockPos startCross = connection.from();
            BlockPos endCross = connection.to();
            Road.LOGGER.info("【建筑边界纵坡与端点高度已锁定】 " + "RoadWeaver structure boundary grades locked connection={}->{} startY={} endY={} "
                            + "terrainStartY={} terrainEndY={} startCross=({},{}) endCross=({},{}) stations={} "
                            + "startLocked={} endLocked={} startUnknown={} endUnknown={}",
                    connection.from(), connection.to(), startBoundary, endBoundary,
                    terrainY[0], terrainY[terrainY.length - 1],
                    startCross == null ? "?" : startCross.getX(), startCross == null ? "?" : startCross.getZ(),
                    endCross == null ? "?" : endCross.getX(), endCross == null ? "?" : endCross.getZ(),
                    smoothed.length,
                    startVillage, endVillage, startUnknown, endUnknown);
        }
        EndpointProfileOps.logEndpointProfile("after-structure-lock", connection, smoothed, terrainY, n, startBoundary, endBoundary);
        // 世界操作保持交叉剖面在前、海底重分类在后，不能借拆分交换副作用顺序。
        passes.crossing(smoothed);
        if (preserveCandidatePins) restorePins(smoothed, pinnedHeights, pinnedMask);
        smoothed = passes.undersea(smoothed);
        if (preserveCandidatePins) restorePins(smoothed, pinnedHeights, pinnedMask);

        // 海桥转洞后按洞身参与连续调坡，不能继续享有桥面跳过调坡的权限。
        boolean[] excavation = RoadSpanProfileOps.excavationMask(centers, spans);
        isCrossing = isCrossing.clone();
        for (int i = 0; i < n; i++) if (excavation[i]) isCrossing[i] = false;
        double[] spacing = cfg.slopeLimitEnabled() && cfg.slopeByArcLength()
                ? SlopeContinuityEnforcer.stationSpacing(centers) : null;
        if (cfg.slopeLimitEnabled()) {
            smoothed = SlopeContinuityEnforcer.enforceContinuousSlopePreferCut(
                    smoothed, isCrossing, cfg.maxSlopeStepPerTwoSegments(), pinnedMask, spacing);
        }

        smoothed = RoadSpanProfileOps.closeTunnelWaterBoundary(smoothed, centers, spans);

        // 海底方案可能刚把桥改成洞，按最终跨度识别洞段，避免沿用转换前的桥掩码漏掉孤峰。
        smoothed = RoadGradePlanner.removeSingleStationSpikes(smoothed, excavation);

        // 后道闭合与去尖峰都可能改入口，末次重座必须晚于它们，避免锁高处留下断崖。
        if (structureGradesLocked) applyBoundaryGrades(smoothed, locks, pinnedMask[0], pinnedMask[n - 1]);
        if (preserveCandidatePins) restorePins(smoothed, pinnedHeights, pinnedMask);
        if (cfg.slopeLimitEnabled()) {
            boolean[] finalPins = pinnedMask.clone();
            for (int i = 0; i < n; i++) finalPins[i] |= isCrossing[i];
            if (locks.startSharedProfile() != null) Arrays.fill(finalPins, 0,
                    Math.min(n, locks.startSharedProfile().length), true);
            if (locks.endSharedProfile() != null) Arrays.fill(finalPins,
                    Math.max(0, n - locks.endSharedProfile().length), n, true);
            EndpointProfileOps.closePinnedGrades(smoothed, finalPins, isCrossing, cfg.maxSlopeStepPerTwoSegments(),
                    spacing);
        }

        return smoothed;
    }

    private static void restorePins(int[] profile, int[] initial, boolean[] pins) {
        for (int i = 0; i < profile.length; i++) if (pins[i]) profile[i] = initial[i];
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
        // 后处理另一端的长接坡可能穿过本端，最后同时恢复两个真实边界。
        if (start) profile[0] = locks.startSharedProfile() != null && locks.startSharedProfile().length > 0
                ? locks.startSharedProfile()[0] : locks.startBoundary();
        if (end) profile[profile.length - 1] = locks.endSharedProfile() != null && locks.endSharedProfile().length > 0
                ? locks.endSharedProfile()[0] : locks.endBoundary();
    }

    private static void applyBoundaryGrade(int[] profile, int endpoint, int[] shared, boolean unknown, int boundary) {
        if (shared != null && shared.length > 0) {
            EndpointProfileOps.applySharedApproachProfile(profile, endpoint, shared);
        } else if (unknown) {
            EndpointProfileOps.applyPreferCutBoundaryGrade(profile, endpoint, boundary);
        } else {
            EndpointProfileOps.applySingleBoundaryGrade(profile, endpoint, boundary);
        }
    }
}
