/* 文件职责：协调地形采样、端点高度和跨度处理，产出逐站目标高程。 */
package net.shiroha233.roadweaver.pathlogic.core;
import java.util.*;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.pathlogic.core.RoadSpanProfileOps.SpanRange;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.PathSpanExtractor;
import net.shiroha233.roadweaver.pathfinding.UnderseaTunnelPlanner;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.profile.ExistingRoadProbe;
import net.shiroha233.roadweaver.pathlogic.profile.GroundBanSources;
import net.shiroha233.roadweaver.pathlogic.profile.ModeDpBridge;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileAbObserver;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileTerrainRecorder;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;

/**
 * 目标高度编排：读取本次地形与结构输入，协调跨度和剖面处理。
 * 本类会访问世界，并非纯函数；DP 硬约束与回落编排由 TargetProfileSolver 独立承担。
 */
public final class TargetYComputation {

    static BlockPos plannedJunctionEnd(ServerLevel level, StructureConnection connection) {
        return net.shiroha233.roadweaver.planning.path.PlannedJunctionPins.end(level, connection);
    }

    /** 许可只覆盖连续标记的三站，纵断面内核继续只读取与地形等长对应的标量输入。 */
    static boolean[] plannedWholeStepPairs(List<RoadSegmentPlacement> segments) {
        boolean[] pairs = new boolean[Math.max(0, segments.size() - 2)];
        boolean any = false;
        for (int i = 0; i < pairs.length; i++) {
            pairs[i] = segments.get(i).steepGrade() && segments.get(i + 1).steepGrade()
                    && segments.get(i + 2).steepGrade();
            any |= pairs[i];
        }
        return any ? pairs : null;
    }

    public static List<Integer> computeTargetY(ServerLevel level, List<RoadSegmentPlacement> segments,
                                                   List<RoadSpan> spans, TerrainSamplingCache cache,
                                                   PathTerrainField terrain,
                                                   RoadGenerationConfig cfg,
                                                   StreamsReflowingCompat.SamplingSession streams,
                                     StructureConnection connection,
                                     int bridgeMinWaterDepth,
                                     java.util.function.LongConsumer windowTiming, java.util.function.LongConsumer dpTiming,
                                     java.util.function.Function<List<Integer>, boolean[]> tunnelSelector) {
        return computeTargetY(level, segments, spans, cache, terrain, cfg, streams, connection, bridgeMinWaterDepth,
                windowTiming, dpTiming, false, tunnelSelector);
    }

    static List<Integer> computeTargetY(ServerLevel level, List<RoadSegmentPlacement> segments,
                                     List<RoadSpan> spans, TerrainSamplingCache cache, PathTerrainField terrain,
                                     RoadGenerationConfig cfg, StreamsReflowingCompat.SamplingSession streams,
                                     StructureConnection connection, int bridgeMinWaterDepth,
                                     java.util.function.LongConsumer windowTiming, java.util.function.LongConsumer dpTiming,
                                     boolean allowSteepApproach,
                                     java.util.function.Function<List<Integer>, boolean[]> tunnelSelector) {
        int n = segments.size();
        boolean[] plannedWholeStepPairs = allowSteepApproach ? plannedWholeStepPairs(segments) : null;
        RoadSpanProfileOps.throwIfInterrupted();
        List<BlockPos> centers = new ArrayList<>(n);
        for (RoadSegmentPlacement s : segments) {
            RoadSpanProfileOps.throwIfInterrupted();
            centers.add(s.middlePos());
        }

        boolean[] isCrossing = new boolean[n];
        boolean[] isBridge = new boolean[n];
        List<SpanRange> crossingRanges = new ArrayList<>();
        if (spans != null && !spans.isEmpty()) {
            var indexMap = RoadSpanStationIndex.firstMatch(centers);
            for (RoadSpan sp : spans) {
                RoadSpanProfileOps.throwIfInterrupted();
                if (sp.type() != SpanType.BRIDGE && sp.type() != SpanType.ROAD_CROSSING
                        && sp.type() != SpanType.CULVERT) continue;
                Integer si = indexMap.findExact(sp.start());
                Integer ei = indexMap.findExact(sp.end());
                if (si == null || ei == null) continue;
                int a = Math.max(0, Math.min(si, ei));
                int b = Math.min(n - 1, Math.max(si, ei));
                for (int k = a; k <= b; k++) {
                    isCrossing[k] = true;
                    isBridge[k] |= sp.type() == SpanType.BRIDGE;
                }
                crossingRanges.add(new SpanRange(a, b, sp.type()));
            }
        }

        AccurateHeightSampler accurate = cache.getAccurateSampler(level);
        // 中心地面、路幅支撑和平均高度来自同一批精确采样。
        var inputs = TargetTerrainInputs.sample(segments, centers, Math.max(0, cfg.averagingRadius()),
                accurate::samplePositions, accurate::surfaceHeight,
                center -> center == null ? level.getMinBuildHeight()
                        : RoadConstructionSafety.terrainHeight(level, center.getX(), center.getZ()));
        int[] terrainY = inputs.terrainY(), footprintSupport = inputs.footprintSupport(), base = inputs.base();
        Map<Long, AccurateHeightSample> footprintSamples = inputs.footprintSamples();
        // 以路宽内同一批精确水样为准，桥面不等待未加载区块提供实地方块。
        int[] waterSurface = new int[n];
        java.util.Arrays.fill(waterSurface, Integer.MIN_VALUE);
        for (int i = 0; i < n; i++) if (isCrossing[i]) {
            RoadSpanProfileOps.throwIfInterrupted();
            waterSurface[i] = PathSpanExtractor.footprintWaterSurfaceY(
                    segments.get(i), level, cache, terrain, accurate, footprintSamples, streams);
        }
        java.util.function.IntUnaryOperator footprintWater = i -> waterSurface[i];
        int[] shortDeckFloors = ShortCrossingFloors.calculate(crossingRanges, terrainY, isBridge, footprintWater);

        int[] smoothed = RoadGradePlanner.stabilizeSurfaceProfile(
                base, terrainY, footprintSupport, isCrossing,
                cfg.slopeLimitEnabled(), cfg.maxSlopeStepPerTwoSegments(),
                RouteProfileTendency.effectiveMode(connection));
        // 先锁结构边界和已发布主路高度，再确定隧道核心与求坡输入。
        var boundaryLocks = EndpointProfileOps.lockBoundaries(level, connection, accurate, centers, terrainY, smoothed);
        int startBoundary = boundaryLocks.startBoundary();
        int endBoundary = boundaryLocks.endBoundary();
        // 锁定的结构边界高度在后续求坡与隧道处理中保持固定，并作为接坡约束端。

        boolean[] pinnedMask = boundaryLocks.pinnedMask(n);
        // 求解前准备覆土核心，桥涵与普通路面分别保留各自的高程约束。
        SurfaceGradeLimits gradeLimits = SurfaceGradeLimits.capture();
        // 洞口是开放施工区，不能把整条 TUNNEL（含两端）一律套上覆土上界。
        // 用精采后走廊的较低高程识别已有跨度的覆土核心，平滑地表仍可用于没有低位提示的站。
        int[] coveredReference = smoothed.clone();
        for (int i = 1; i + 1 < n; i++) {
            if (!isCrossing[i]) coveredReference[i] = Math.min(smoothed[i], centers.get(i).getY());
        }
        boolean[] tunnelMask = TargetProfileRepair.coveredCore(terrainY, coveredReference,
                RoadSpanProfileOps.excavationMask(centers, spans == null ? List.of() : spans),
                Math.max(1, gradeLimits.tunnelCoreOverburden()));

        // 显式DP模式在同一施工窗口内求坡，失败按其恢复流程处理。
        // 记录本轮地形供失败重放，记录动作在求解前执行。
        ProfileTerrainRecorder.record(
                connection == null ? "?" : connection.from() + "->" + connection.to(), terrainY, isBridge);
        java.util.Optional<int[]> dpProfile = java.util.Optional.empty();
        if (ProfileSolverMode.fromProperty() != ProfileSolverMode.LEGACY && cfg.slopeLimitEnabled()) {
            int[] proposalInitial = smoothed.clone();
            var proposalStations = new LegacyTargetProfile.Stations(centers, terrainY, isCrossing,
                    tunnelMask, pinnedMask, crossingRanges);
            var proposalLocks = boundaryLocks;
            var proposalSegments = List.copyOf(segments);
            var proposalSamples = Map.copyOf(footprintSamples);
            var proposalConfig = cfg.snapshot();
            var proposalPasses = new LegacyTargetProfile.CandidatePasses() {
                        @Override
                        public void crossing(int[] profile, LegacyTargetProfile.Stations inputs) {
                            RoadSpanProfileOps.applyCrossingProfiles(inputs.centers(), profile,
                                    inputs.crossingRanges(), proposalConfig, footprintWater, shortDeckFloors);
                        }

                        @Override
                        public int[] undersea(int[] profile, List<RoadSpan> selectedSpans) {
                            // 当前掩码和甲板约束只描述已选跨度，改桥为洞须在外层建立另一份完整候选。
                            return UnderseaTunnelPlanner.applyUnderseaTunnelProfile(RoadSpanProfileOps.toIntegerList(profile),
                                    selectedSpans, proposalSegments, level, cache, proposalSamples,
                                    proposalConfig.tunnelClearHeight()).stream().mapToInt(Integer::intValue).toArray();
                        }
                    };
            // 普通DP成功时仍登记可用旧链；真正恢复时才冻结本次已合入平台及复用约束的锚点。
            ProfileCandidateScope.registerLegacy(centers);
            try {
                dpProfile = TargetProfileSolver.applyProfileSolver(new TargetProfileSolver.Request(level, centers, smoothed, terrainY, isBridge, tunnelMask, pinnedMask, startBoundary, endBoundary, cfg, gradeLimits, connection, isCrossing),
                // 留下实机重放需要的失败站与限制站，外层生成负责按连接汇总。
                    (heights, crossing, cut, fill, step, two, constraints) -> TargetProfileRepair.solveForRoad(heights, crossing, cut, fill, step, two, constraints,
                new TargetProfileRepair.Options(windowTiming, dpTiming, allowSteepApproach, plannedWholeStepPairs, isCrossing, LegacyTargetProfile.candidate(proposalInitial, proposalStations, spans, cfg,
                                     proposalLocks, proposalPasses, constraints), tunnelSelector, centers)), (station, clearance) -> TargetProfileSolver.deckFloorFromWater(
                                    footprintWater.applyAsInt(station), clearance), shortDeckFloors);
            } catch (IllegalArgumentException failure) {
                // 高程数组来自本次精采；不能拿中心点携带的旧规划Y代替地形来判断锁高是否正确。
                Road.LOGGER.warn("【纵断面拒绝输入】 connection={}->{} cause={} startXZ={} startTerrain={} startLocked={} "
                                + "startPinned={} endXZ={} endTerrain={} endLocked={} endPinned={}",
                        connection == null ? "?" : connection.from(), connection == null ? "?" : connection.to(),
                        failure.toString(), centers.getFirst(), terrainY[0], startBoundary, pinnedMask[0],
                        centers.getLast(), terrainY[n - 1], endBoundary, pinnedMask[n - 1]);
                throw failure;
            }
        }
        final int[] legacySnapshot;
        if (dpProfile.isPresent()) {
            // 成功的DP剖面直接交付，legacy快照留空。
            smoothed = dpProfile.get();
            legacySnapshot = null;
        } else {
            // 默认旧模式及关闭坡限的入口由连续调坡流程处理。
            smoothed = LegacyTargetProfile.apply(smoothed,
                    new LegacyTargetProfile.Stations(centers, terrainY, isCrossing, tunnelMask, pinnedMask, crossingRanges),
                    spans, cfg, boundaryLocks, connection,
                    new LegacyTargetProfile.WorldPasses() {
                        @Override
                        public void crossing(int[] profile) {
                            RoadSpanProfileOps.applyCrossingProfiles(centers, profile, crossingRanges,
                                    cfg, footprintWater, shortDeckFloors);
                        }
                        @Override
                        public int[] undersea(int[] profile) {
                            List<RoadSpan> underseaSpans = UnderseaTunnelPlanner.convertLongOceanBridgesToUnderseaTunnels(
                                    spans, segments, level, cache, footprintSamples);
                            if (underseaSpans != spans && spans != null) {
                                try {
                                    spans.clear();
                                    spans.addAll(underseaSpans);
                                } catch (UnsupportedOperationException ignored) {
                                    // 临时不可变列表不携带桥归属；生产列表可写，保持旧模式的容错语义。
                                }
                            }
                            return UnderseaTunnelPlanner.applyUnderseaTunnelProfile(
                                    RoadSpanProfileOps.toIntegerList(profile), spans, segments, level, cache, footprintSamples,
                                    cfg.tunnelClearHeight()).stream().mapToInt(Integer::intValue).toArray();
                        }
                    });
            legacySnapshot = smoothed.clone();
        }

        // 默认连续调坡，显式DP完成后在此统一转换返回值。
        List<Integer> out = RoadSpanProfileOps.toIntegerList(smoothed);
        TargetProfileDiagnostics.logHeightSteps(centers, terrainY, smoothed, isCrossing, crossingRanges, connection);
        EndpointProfileOps.logEndpointProfile("computeTargetY-exit", connection, smoothed, terrainY, n, startBoundary, endBoundary);
        // 对照开关启用时使用真实旧剖面作为第一臂，挖填窗口与隔站坡限沿用本轮输入。
        // DP直接成功的分支记录缺少旧剖面对照臂。
        if (legacySnapshot != null && ProfileAbObserver.enabled()) {
            int[] sharedPins = legacySnapshot.clone();
            int[] floors = shortDeckFloors == null ? new int[n] : shortDeckFloors.clone();
            if (shortDeckFloors == null) java.util.Arrays.fill(floors, Integer.MIN_VALUE);
            for (int i = 0; i < n; i++) {
                if (isBridge[i]) floors[i] = Math.max(floors[i], TargetProfileSolver.deckFloorFromWater(
                        footprintWater.applyAsInt(i), cfg.bridgeDeckClearance()));
            }
            var comparisonConstraints = new net.shiroha233.roadweaver.pathlogic.profile.ProfileDpSource.Constraints(
                    sharedPins, tunnelMask, Math.max(1, gradeLimits.tunnelCoreOverburden()), floors, pinnedMask);
            ProfileAbObserver.observe(legacySnapshot, terrainY, isCrossing,
                    gradeLimits.plainCut(), gradeLimits.plainFill(),
                    Math.max(1, (cfg.maxSlopeStepPerTwoSegments() + 1) / 2),
                    cfg.maxSlopeStepPerTwoSegments(),
                    connection == null ? "?" : connection.from() + "->" + connection.to(), comparisonConstraints);
        } else if (ProfileAbObserver.enabled()) {
            Road.LOGGER.info("RoadWeaver profile AB skipped: DP 已跳过旧 pass，无 legacy 臂可对比"
                    + " stations={} connection={}->{}", n,
                    connection == null ? "?" : connection.from(),
                    connection == null ? "?" : connection.to());
        }
        // 未开启对照或回写时，直接交付已完成的道路，不为诊断扫描既有道路和保护掩码。
        if (!ProfileAbObserver.enabled() && ModeDpBridge.mode() == ModeDpBridge.Mode.OFF
                && !ModeDpBridge.writebackEnabled()) return out;

        // 对照与跨度回写共用水域、保护和既有道路约束，既有道路探针按端点所有者排除自身。
        GroundBanSources.RoadProbe existingRoad = null;
        if (connection != null && connection.from() != null && connection.to() != null) {
            long ownerA2d = net.shiroha233.roadweaver.planning.PlanningUtils.pos2dKey(connection.from());
            long ownerB2d = net.shiroha233.roadweaver.planning.PlanningUtils.pos2dKey(connection.to());
            existingRoad = ExistingRoadProbe.forCorridor(
                    level, centers, ownerA2d, ownerB2d);
        }
        GroundBanSources.Result groundBans = GroundBanSources.collect(
                terrain, existingRoad, centers, n, Math.max(1, bridgeMinWaterDepth));
        if (legacySnapshot != null) {
            ProfileAbObserver.observeModes(legacySnapshot, terrainY, groundBans.banned(), tunnelMask, Math.max(1, (cfg.maxSlopeStepPerTwoSegments() + 1) / 2), connection == null ? "?" : connection.from() + "->" + connection.to());
        }
        // 独立开关控制跨度求解暂存与对照日志；spanWriteback启用时，Road消费暂存结果参与正式跨度定稿。
        ModeDpBridge.solveAndStash(terrainY, groundBans, gradeLimits, cfg, centers);
        ModeDpBridge.observe(terrainY, groundBans, isCrossing,
                gradeLimits, cfg, centers, spans,
                connection == null ? "?" : connection.from() + "->" + connection.to());
        return out;
    }

}
