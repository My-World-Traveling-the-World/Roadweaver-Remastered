/* 文件职责：协调地形采样、端点高度和跨度处理，产出逐站目标高程。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.IntUnaryOperator;
import java.util.function.LongConsumer;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.sub.RoadGenerationConfig;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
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
import net.shiroha233.roadweaver.pathlogic.grade.SlopeContinuityEnforcer;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.profile.ExistingRoadProbe;
import net.shiroha233.roadweaver.pathlogic.profile.GroundBanSources;
import net.shiroha233.roadweaver.pathlogic.profile.ModeDpBridge;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileAbObserver;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileSolverMode;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileTerrainRecorder;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.RouteProfileTendency;

/**
 * 目标高度编排：读取本次地形与结构输入，协调跨度和剖面处理。
 * 本类会访问世界，并非纯函数；DP 硬约束与回落编排由 TargetProfileSolver 独立承担。
 */
public final class TargetYComputation {

    /** 同一次道路计算的世界、地形和跨度输入；海底转换仍可回写调用方提供的跨度列表。 */
    record Request(ServerLevel level, List<RoadSegmentPlacement> segments, List<RoadSpan> spans,
                   TerrainSamplingCache cache, PathTerrainField terrain, RoadGenerationConfig cfg,
                   StreamsReflowingCompat.SamplingSession streams, StructureConnection connection,
                   int bridgeMinWaterDepth) {}

    /** 求坡观测与接坡许可随本次调用传入，物理隧道选择仍由道路所有者提供。 */
    record Options(LongConsumer windowTiming, LongConsumer dpTiming, boolean allowSteepApproach,
                   Function<List<Integer>, boolean[]> tunnelSelector) {}

    /**
     * 采样结果和结构锁属于同一轮请求，计算阶段共享数组。
     * 求解请求的isCrossing表示长桥锁直，gradeCrossing包括短跨和涵洞的完整跨越掩码。
     */
    record PreparedProfile(TargetProfileSolver.Request request, List<SpanRange> crossingRanges,
                           LegacyTargetProfile.BoundaryLocks boundaryLocks, int[] shortDeckFloors,
                           int[] waterSurface, Map<Long, AccurateHeightSample> footprintSamples) {}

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

    /** 公开兼容入口沿用普通接坡许可，生产调用以成组输入交接本轮上下文。 */
    public static List<Integer> computeTargetY(ServerLevel level, List<RoadSegmentPlacement> segments,
                                     List<RoadSpan> spans, TerrainSamplingCache cache,
                                     PathTerrainField terrain,
                                     RoadGenerationConfig cfg,
                                     StreamsReflowingCompat.SamplingSession streams,
                                     StructureConnection connection,
                                     int bridgeMinWaterDepth,
                                     LongConsumer windowTiming, LongConsumer dpTiming,
                                     Function<List<Integer>, boolean[]> tunnelSelector) {
        return computeTargetY(new Request(level, segments, spans, cache, terrain, cfg, streams, connection,
                bridgeMinWaterDepth), new Options(windowTiming, dpTiming, false, tunnelSelector));
    }

    static List<Integer> computeTargetY(Request request, Options options) {
        boolean[] plannedWholeStepPairs = options.allowSteepApproach() ? plannedWholeStepPairs(request.segments()) : null;
        var prepared = prepare(request);
        Optional<int[]> dpProfile = Optional.empty();
        int[] heights;
        try {
            if (ProfileSolverMode.fromProperty() != ProfileSolverMode.LEGACY && request.cfg().slopeLimitEnabled()) {
                dpProfile = solveDp(request, options, prepared, plannedWholeStepPairs);
            }
            heights = resolveProfile(request, options, prepared, plannedWholeStepPairs, dpProfile);
        } catch (ProfileConflict.Rejected failure) {
            ProfileCandidateScope.rememberFailedSpans(prepared.request().centers(),
                    request.spans() == null ? List.of() : request.spans());
            throw failure;
        }
        var result = RoadSpanProfileOps.toIntegerList(heights);
        RoadSpanProfileOps.throwIfInterrupted();
        return result;
    }

    /** DP 有解即交付。旧式调坡先应用桥涵水位，再允许海桥转洞，最后按实际跨度收拢施工窗口。 */
    private static int[] resolveProfile(Request request, Options options, PreparedProfile prepared,
            boolean[] plannedWholeStepPairs, Optional<int[]> dpProfile) {
        var profile = prepared.request();
        var crossingRanges = prepared.crossingRanges();
        if (dpProfile.isPresent()) {
            return finishProfile(request, profile, crossingRanges, dpProfile.get(), false);
        } else {
            var centers = profile.centers();
            var cfg = request.cfg();
            var level = request.level();
            var segments = request.segments();
            var spans = request.spans();
            var cache = request.cache();
            var footprintSamples = prepared.footprintSamples();
            int[] shortDeckFloors = prepared.shortDeckFloors();
            IntUnaryOperator footprintWater = i -> prepared.waterSurface()[i];
            var stations = new LegacyTargetProfile.Stations(centers, profile.terrainY(), profile.gradeCrossing(),
                    profile.tunnelMask(), profile.pinnedMask(), crossingRanges);
            int[] lockedHeights = cfg.slopeLimitEnabled() ? profile.smoothed().clone() : null;
            int[] tunnelCeilings = new int[centers.size()];
            Arrays.fill(tunnelCeilings, Integer.MAX_VALUE);
            int[] smoothed = LegacyTargetProfile.apply(profile.smoothed(), stations, spans, cfg,
                    prepared.boundaryLocks(), request.connection(),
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
                            if (spans != null && !underseaSpans.equals(spans)) {
                                try {
                                    spans.clear();
                                    spans.addAll(underseaSpans);
                                } catch (UnsupportedOperationException ignored) {
                                    // 临时不可变列表不携带桥归属；生产列表可写，保持旧模式的容错语义。
                                }
                            }
                            if (spans == null || spans.stream().noneMatch(span -> span != null && span.type() == SpanType.TUNNEL)) {
                                return profile;
                            }
                            int[] undersea = UnderseaTunnelPlanner.applyUnderseaTunnelProfile(
                                    RoadSpanProfileOps.toIntegerList(profile), spans, segments, level, cache, footprintSamples,
                                    cfg.tunnelClearHeight(), (station, maximumY) ->
                                            tunnelCeilings[station] = Math.min(tunnelCeilings[station], maximumY))
                                    .stream().mapToInt(Integer::intValue).toArray();
                            return undersea;
                        }
                    });
            if (cfg.slopeLimitEnabled()) {
                return closeLegacyProfile(request, options, prepared, smoothed, tunnelCeilings,
                        lockedHeights, plannedWholeStepPairs);
            }
            return finishProfile(request, profile, crossingRanges, smoothed, true);
        }
    }

    /** 统计与实验性桥隧选择读取最终剖面。调坡完成后没有写者，无需复制一份观测数组。 */
    private static int[] finishProfile(Request request, TargetProfileSolver.Request profile,
            List<SpanRange> ranges, int[] heights, boolean legacy) {
        RoadSpanProfileOps.throwIfInterrupted();
        var connection = request.connection();
        boolean[] crossing = profile.gradeCrossing();
        boolean[] tunnels = profile.tunnelMask();
        // 关闭坡限时没有末次投影，海桥仍可能改成隧道。诊断按改桥后的跨度计数。
        if (legacy && !request.cfg().slopeLimitEnabled() && !ranges.isEmpty()) {
            var current = crossings(profile.centers(), request.spans());
            crossing = current.all();
            ranges = current.ranges();
            tunnels = RoadSpanProfileOps.excavationMask(profile.centers(), request.spans());
        }
        TargetProfileDiagnostics.logHeightSteps(profile.centers(), profile.terrainY(), heights,
                crossing, ranges, connection);
        EndpointProfileOps.logEndpointProfile("computeTargetY-exit", connection, heights, profile.terrainY(),
                heights.length, profile.startBoundary(), profile.endBoundary());
        boolean compare = ProfileAbObserver.enabled();
        if (compare && (!legacy || !request.cfg().slopeLimitEnabled())) {
            Road.LOGGER.info("【跳过纵断面对照】 原因={} 站数={} 连接={}",
                    legacy ? "坡限关闭，缺少正式施工窗口" : "直接采用 DP，缺少旧式剖面", heights.length, connection);
        }
        if ((compare && legacy) || ModeDpBridge.mode() != ModeDpBridge.Mode.OFF || ModeDpBridge.writebackEnabled()) {
            observeModes(request, profile, heights, crossing, legacy ? tunnels : null);
        }
        return heights;
    }

    /** 仅在观测或回写启用时扫描地面禁区。既有道路探针按端点所有者排除本路。 */
    private static void observeModes(Request request, TargetProfileSolver.Request profile,
            int[] heights, boolean[] crossing, boolean[] legacyTunnels) {
        var connection = request.connection();
        var centers = profile.centers();
        var cfg = request.cfg();
        var terrainY = profile.terrainY();
        var gradeLimits = profile.gradeLimits();
        String tag = connection == null ? "?" : connection.from() + "->" + connection.to();
        GroundBanSources.RoadProbe existingRoad = null;
        if (connection != null && connection.from() != null && connection.to() != null) {
            long ownerA2d = PlanningUtils.pos2dKey(connection.from());
            long ownerB2d = PlanningUtils.pos2dKey(connection.to());
            existingRoad = ExistingRoadProbe.forCorridor(request.level(), centers, ownerA2d, ownerB2d);
        }
        var groundBans = GroundBanSources.collect(request.terrain(), existingRoad, centers, heights.length,
                Math.max(1, request.bridgeMinWaterDepth()));
        if (legacyTunnels != null) {
            ProfileAbObserver.observeModes(heights, terrainY, groundBans.banned(), legacyTunnels,
                    Math.max(1, (cfg.maxSlopeStepPerTwoSegments() + 1) / 2), tag);
        }
        // 跨度回写与观测开关相互独立，Road 在正式定稿阶段读取暂存结果。
        ModeDpBridge.solveAndStash(terrainY, groundBans, gradeLimits, cfg, centers);
        ModeDpBridge.observe(terrainY, groundBans, crossing, gradeLimits, cfg, centers,
                request.spans(), tag);
        RoadSpanProfileOps.throwIfInterrupted();
    }

    /** 本轮精采、跨越范围和边界锁高一次准备，旧式调坡与DP共用同一份输入。 */
    private static PreparedProfile prepare(Request request) {
        var level = request.level();
        var segments = request.segments();
        var spans = request.spans();
        var cache = request.cache();
        var terrain = request.terrain();
        var cfg = request.cfg();
        var streams = request.streams();
        var connection = request.connection();
        int n = segments.size();
        RoadSpanProfileOps.throwIfInterrupted();
        List<BlockPos> centers = new ArrayList<>(n);
        for (RoadSegmentPlacement s : segments) {
            RoadSpanProfileOps.throwIfInterrupted();
            centers.add(s.middlePos());
        }

        var crossings = crossings(centers, spans);
        boolean[] isCrossing = crossings.all(), isBridge = crossings.bridges();
        var crossingRanges = crossings.ranges();

        AccurateHeightSampler accurate = cache.getAccurateSampler(level);
        // 中心地面、路幅支撑和平均高度来自同一批精确采样。
        // 与跨度提取和终验共用本路已取得的天然列，重排站序后仍按新路幅组装支撑及窗口。
        var inputs = TargetTerrainInputs.sample(segments, centers, Math.max(0, cfg.averagingRadius()),
                positions -> cache.sampleValidationColumns(level, positions, ignored -> {}).samples(), accurate::surfaceHeight,
                center -> center == null ? level.getMinBuildHeight()
                        : RoadConstructionSafety.terrainHeight(level, center.getX(), center.getZ()));
        int[] terrainY = inputs.terrainY(), footprintSupport = inputs.footprintSupport(), base = inputs.base();
        Map<Long, AccurateHeightSample> footprintSamples = inputs.footprintSamples();
        // 以路宽内同一批精确水样为准，桥面不等待未加载区块提供实地方块。
        int[] waterSurface = new int[n];
        Arrays.fill(waterSurface, Integer.MIN_VALUE);
        for (int i = 0; i < n; i++) if (isCrossing[i]) {
            RoadSpanProfileOps.throwIfInterrupted();
            waterSurface[i] = PathSpanExtractor.footprintWaterSurfaceY(
                    segments.get(i), level, cache, terrain, accurate, footprintSamples, streams);
        }
        IntUnaryOperator footprintWater = i -> waterSurface[i];
        int[] shortDeckFloors = ShortCrossingFloors.calculate(crossingRanges, terrainY, isBridge, footprintWater);

        alignWetBridgeApproaches(crossingRanges, waterSurface, terrainY, base);
        int[] smoothed = RoadGradePlanner.stabilizeSurfaceProfile(
                base, terrainY, footprintSupport, isCrossing,
                cfg, RouteProfileTendency.effectiveMode(connection),
                cfg.slopeLimitEnabled() ? SlopeContinuityEnforcer.stationSpacing(centers) : null);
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
        return new PreparedProfile(new TargetProfileSolver.Request(level, centers, smoothed, terrainY, isBridge,
                tunnelMask, pinnedMask, startBoundary, endBoundary, cfg, gradeLimits, connection, isCrossing),
                crossingRanges, boundaryLocks, shortDeckFloors, waterSurface, footprintSamples);
    }

    /** 平滑前按较低一岸托起过水桥面，避免水面低谷把引道拉到地下。精采地形仍供施工校验。 */
    private static void alignWetBridgeApproaches(List<SpanRange> ranges, int[] water, int[] terrain, int[] base) {
        for (var range : ranges) {
            int left = range.start() - 1, right = range.end() + 1;
            if (range.type() != SpanType.BRIDGE || left < 0 || right >= base.length) continue;
            if (Arrays.stream(water, range.start(), right).allMatch(y -> y == Integer.MIN_VALUE)) continue;
            int bank = Math.min(terrain[left], terrain[right]);
            for (int i = range.start(); i < right; i++) base[i] = Math.max(base[i], bank);
        }
    }

    /** 桥涵优先匹配原三维站，重定高的端点只允许在原列选择最近路层。 */
    record Crossings(boolean[] all, boolean[] bridges, List<SpanRange> ranges) {}

    static Crossings crossings(List<BlockPos> centers, List<RoadSpan> spans) {
        int n = centers.size();
        boolean[] all = new boolean[n], bridges = new boolean[n];
        var ranges = new ArrayList<SpanRange>();
        if (spans == null || spans.isEmpty()) return new Crossings(all, bridges, ranges);
        var indexMap = RoadSpanStationIndex.firstMatch(centers);
        for (RoadSpan sp : spans) {
            RoadSpanProfileOps.throwIfInterrupted();
            if (sp.type() != SpanType.BRIDGE && sp.type() != SpanType.ROAD_CROSSING
                    && sp.type() != SpanType.CULVERT) continue;
            Integer si = indexMap.find(sp.start());
            Integer ei = indexMap.find(sp.end());
            if (si == null || ei == null) continue;
            int a = Math.min(si, ei), b = Math.max(si, ei);
            for (int k = a; k <= b; k++) {
                all[k] = true;
                bridges[k] |= sp.type() == SpanType.BRIDGE;
            }
            ranges.add(new SpanRange(a, b, sp.type()));
        }
        return new Crossings(all, bridges, ranges);
    }

    /** 末次世界处理可能改桥为洞，重新组装跨度权限后再联合修坡，避免恢复旧桥水位下界。 */
    static int[] closeLegacyProfile(Request request, Options options, PreparedProfile prepared,
            int[] preferred, int[] tunnelCeilings, int[] lockedHeights, boolean[] plannedWholeStepPairs) {
        RoadSpanProfileOps.throwIfInterrupted();
        var profile = prepared.request();
        var centers = profile.centers();
        var crossings = crossings(centers, request.spans());
        var excavation = RoadSpanProfileOps.excavationMask(centers,
                request.spans() == null ? List.of() : request.spans());
        int[] detour = ProfileCandidateScope.mountainReference(centers);
        int[] reference = detour == null ? preferred.clone() : detour;
        for (int i = 0; i < reference.length; i++) {
            if (excavation[i]) reference[i] = Math.min(reference[i], tunnelCeilings[i]);
        }
        var core = TargetProfileRepair.coveredCore(profile.terrainY(), reference, excavation,
                Math.max(1, profile.gradeLimits().tunnelCoreOverburden()));
        for (int i = 0; i < reference.length; i++) {
            if (core[i]) tunnelCeilings[i] = Math.min(tunnelCeilings[i], reference[i]);
        }
        var finalRequest = new TargetProfileSolver.Request(profile.level(), centers, lockedHeights,
                profile.terrainY(), crossings.bridges(), core, profile.pinnedMask(), profile.startBoundary(),
                profile.endBoundary(), profile.cfg(), profile.gradeLimits(), profile.connection(), crossings.all(), tunnelCeilings);
        IntUnaryOperator water = i -> prepared.waterSurface()[i];
        int[] floors = ShortCrossingFloors.calculate(crossings.ranges(), profile.terrainY(), crossings.bridges(), water);
        Function<List<Integer>, boolean[]> tunnels = options.tunnelSelector() == null
                ? ignored -> excavation.clone() : options.tunnelSelector();
        int[] result = TargetProfileSolver.closeLegacyProfile(finalRequest,
                new TargetProfileRepair(ignored -> new TargetProfileRepair.Options(options.windowTiming(),
                        options.dpTiming(), options.allowSteepApproach(), plannedWholeStepPairs, crossings.all(),
                        null, tunnels, centers, reference)),
                (station, clearance) -> TargetProfileSolver.deckFloorFromWater(water.applyAsInt(station), clearance),
                floors, ProfileFailureFiles.recorder(request, prepared));
        return finishProfile(request, finalRequest, crossings.ranges(), result, true);
    }

    /** 优化失败时，旧式候选在取得正式约束后生成，洞身权限继续经调用方的物理选址确认。 */
    private static Optional<int[]> solveDp(Request request, Options options, PreparedProfile prepared,
                                          boolean[] plannedWholeStepPairs) {
        var level = request.level();
        var segments = request.segments();
        var spans = request.spans();
        var cache = request.cache();
        var cfg = request.cfg();
        var connection = request.connection();
        var profile = prepared.request();
        var centers = profile.centers();
        int[] smoothed = profile.smoothed(), terrainY = profile.terrainY();
        boolean[] isCrossing = profile.gradeCrossing();
        boolean[] tunnelMask = profile.tunnelMask(), pinnedMask = profile.pinnedMask();
        int startBoundary = profile.startBoundary(), endBoundary = profile.endBoundary();
        int n = centers.size();
        var crossingRanges = prepared.crossingRanges();
        var boundaryLocks = prepared.boundaryLocks();
        var footprintSamples = prepared.footprintSamples();
        int[] shortDeckFloors = prepared.shortDeckFloors();
        IntUnaryOperator footprintWater = i -> prepared.waterSurface()[i];
        var windowTiming = options.windowTiming();
        var dpTiming = options.dpTiming();
        boolean allowSteepApproach = options.allowSteepApproach();
        var tunnelSelector = options.tunnelSelector();
        int[] proposalInitial = smoothed.clone();
        var proposalStations = new LegacyTargetProfile.Stations(centers, terrainY, isCrossing,
                tunnelMask, pinnedMask, crossingRanges);
        var proposalLocks = boundaryLocks;
        var proposalSegments = List.copyOf(segments);
        // 逐路采样返回独立只读批次，局修追加列不会改动这份候选的证据。
        var proposalSamples = footprintSamples;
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
            return TargetProfileSolver.applyProfileSolver(profile,
                    // 取得正式约束后再创建候选，失败见证由外层按连接汇总。
                    new TargetProfileRepair(constraints -> new TargetProfileRepair.Options(windowTiming, dpTiming,
                            allowSteepApproach, plannedWholeStepPairs, isCrossing,
                            LegacyTargetProfile.candidate(proposalInitial, proposalStations, spans, cfg,
                                    proposalLocks, proposalPasses, constraints), tunnelSelector, centers)),
                    (station, clearance) -> TargetProfileSolver.deckFloorFromWater(
                            footprintWater.applyAsInt(station), clearance), shortDeckFloors,
                    ProfileFailureFiles.recorder(request, prepared));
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
}
