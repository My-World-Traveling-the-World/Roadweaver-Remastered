/* 文件职责：准备道路切片断面，执行站点游标与桥头收尾，保存本事务认领及拒建证据。 */
package net.shiroha233.roadweaver.worldgen.road;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeBuilder;
import net.shiroha233.roadweaver.pathlogic.bridge.SharedBridgeConstruction;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import net.shiroha233.roadweaver.pathlogic.construction.BuildFrame;
import net.shiroha233.roadweaver.pathlogic.construction.BridgeApproachVolumes;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner;
import net.shiroha233.roadweaver.pathlogic.construction.RoadFluidClearance;
import net.shiroha233.roadweaver.pathlogic.construction.RoadsideClearance;
import net.shiroha233.roadweaver.pathlogic.pathcalc.HeightProfileService;
import net.shiroha233.roadweaver.pathlogic.bridge.BuoyMarkerPlanner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionStationCursor;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionStationWork;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSliceState;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.OriginalConstructionTerrain;
import net.shiroha233.roadweaver.pathlogic.construction.WorldConstructionStationAccess;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeConstructionWater;

final class RoadSliceConstruction {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final com.google.common.cache.Cache<RoadData, PreparedGeometry> GEOMETRY_CACHE =
            com.google.common.cache.CacheBuilder.newBuilder().weakKeys().maximumSize(128).build();
    private final WorldGenLevel world;
    private final ServerLevel server;
    private final ChunkPos currentChunk;
    private final RandomSource random;
    private final ModConfig cfg;
    private final int averagingRadius;
    private final Set<ProcessedSegment> processedSegments = new HashSet<>();
    private final Set<Decoration> decorations = new HashSet<>();
    private final Map<Long, RefusalAccumulator> refusals = new LinkedHashMap<>();

    /** 预热与区块施工共享定稿道路几何，弱键避免道路切换后长期保留旧存档对象。 */
    static void prepareGeometry(RoadData road, BuildFrame.Frames frame, ModConfig config) {
        PreparedGeometry.of(road, frame, config);
    }

    /** 桥面曲线、接坡与模板避让列由已定稿道路计算一次，区块线程共用只读剖面。 */
    static final class PreparedGeometry {
        private final BuildFrame.Frames frame;
        private final int roadClear;
        private final int tunnelClear;
        private final int ramps;
        private final int[] profile;
        private final BridgeSegment bridge;

        private PreparedGeometry(RoadData road, BuildFrame.Frames frame, ModConfig config) {
            this.frame = frame;
            roadClear = config.roadClearHeight();
            tunnelClear = config.tunnelClearHeight();
            ramps = config.bridgeRampSegments();
            profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
            var bridges = frame.isBridge();
            bridge = new BridgeSegment(bridges, road.roadSegmentList(), profile,
                    BridgeApproachVolumes.forRoad(road, bridges, profile, config, frame));
        }

        static PreparedGeometry of(RoadData road, BuildFrame.Frames frame, ModConfig config) {
            var cached = GEOMETRY_CACHE.getIfPresent(road);
            if (cached != null && cached.matches(frame, config)) {
                return cached;
            }
            // 同一道路的跨区块预热与施工共用冷构造，锁内复查以免重复复制整路高程和桥线。
            synchronized (road) {
                cached = GEOMETRY_CACHE.getIfPresent(road);
                if (cached != null && cached.matches(frame, config)) {
                    return cached;
                }
                var geometry = new PreparedGeometry(road, frame, config);
                GEOMETRY_CACHE.put(road, geometry);
                return geometry;
            }
        }

        private boolean matches(BuildFrame.Frames frame, ModConfig config) {
            return this.frame == frame && roadClear == config.roadClearHeight()
                    && tunnelClear == config.tunnelClearHeight()
                    && ramps == config.bridgeRampSegments();
        }

        int[] copyProfile() { return profile.clone(); }

        /** 同包施工只读此数组，需改高程的调用方仍取独立副本。 */
        int[] profile() { return profile; }

        BridgeSegment bridge() { return bridge; }
    }

    RoadSliceConstruction(WorldGenLevel world, ServerLevel server, ChunkPos currentChunk,
            RandomSource random, ModConfig cfg) {
        this.world = world;
        this.server = server;
        this.currentChunk = currentChunk;
        this.random = random;
        this.cfg = cfg;
        averagingRadius = Math.max(0, cfg.averagingRadius());
    }

    Set<Decoration> decorations() { return decorations; }
    Map<Long, RefusalAccumulator> refusals() { return refusals; }

    /** 站序、随机源和共桥证据随片段保留，桥头收尾只在最后一站返回后执行一次。 */
    record SliceWork(Status status, ConstructionSliceState state, IntConsumer station,
                     BooleanSupplier finish, BooleanSupplier clearance) {
        enum Status { READY, DISABLED, MALFORMED }

        SliceWork(ConstructionSliceState state, IntConsumer station, BooleanSupplier finish) {
            this(Status.READY, state, station, finish, () -> true);
        }

        SliceWork(ConstructionSliceState state, IntConsumer station, BooleanSupplier finish, BooleanSupplier clearance) {
            this(Status.READY, state, station, finish, clearance);
        }

        static SliceWork disabled() {
            return new SliceWork(Status.DISABLED, null, null, null, null);
        }

        static SliceWork malformed() {
            return new SliceWork(Status.MALFORMED, null, null, null, null);
        }

        boolean advance(boolean incremental) {
            if (incremental) {
                if (!clearance.getAsBoolean()) return false;
            } else {
                while (!clearance.getAsBoolean()) {
                    // 同步区块生成也完整清退后才铺路，增量回填则每列归还预算。
                }
            }
            if (incremental) {
                if (state.cursor().advance(1, () -> true, station) > 0) return false;
            } else {
                state.cursor().runAll(station);
            }
            return state.cursor().state() == ConstructionStationCursor.State.COMPLETE;
        }
    }

    SliceWork processRoadSlice(RoadChunkSlice slice, SharedBridgeConstruction sharedBridges) {
        if (!cfg.roadAppearance().roadsEnabled()) {
            return SliceWork.disabled();
        }

        long roadFingerprint = slice.fingerprint();
        RoadData source = slice.road();
        int roadType = source.roadType();
        if (roadType != 0 && roadType != 1) {
            LOGGER.warn("【道路类型不支持，拒绝无效施工片段】 " + "RoadWeaver rejected malformed road slice with unsupported roadType={} chunk={} road={}",
                    roadType, currentChunk, roadFingerprint);
            return SliceWork.malformed();
        }

        List<RoadSegmentPlacement> segments = source.roadSegmentList();
        if (segments == null || segments.size() < 5) {
            LOGGER.warn("【站点数不足，拒绝无效施工片段】 " + "RoadWeaver rejected malformed road slice with too few segments chunk={} road={} segments={}",
                    currentChunk, roadFingerprint, segments == null ? 0 : segments.size());
            return SliceWork.malformed();
        }

        // 正常旧NBT已由存储层归一；直接传入空target_y的兼容调用也须给各块同一整路剖面。
        RoadData data = source.targetY().size() == segments.size() ? source
                : constructionProfile(source, cfg, averagingRadius,
                        OriginalConstructionTerrain.source(server));
        boolean bridgeEnabled = cfg.bridgeEnabled();
        RefusalAccumulator refusalSink = refusals.computeIfAbsent(roadFingerprint,
                ignored -> new RefusalAccumulator(slice.source().road(), roadFingerprint));
        var prepared = prepare(data, slice);
        var inputs = prepared.inputs();
        var clearance = RoadsideClearance.prepare(world, inputs, prepared.profile());
        var state = new ConstructionSliceState(segments.size(), slice.segmentCount(), slice::segmentIndexAt);
        state.profile(prepared.profile());
        var work = new ConstructionStationWork(inputs, state,
                new WorldConstructionStationAccess(world, server, cfg),
                i -> processedSegments.add(new ProcessedSegment(slice.source().version(), i)),
                i -> processedSegments.remove(new ProcessedSegment(slice.source().version(), i)),
                decorations, random, refusalSink.stations());
        boolean useBuoysInstead = inputs.useBuoysInstead();
        var bridgeRanges = inputs.bridgeRanges();
        var spanMasks = inputs.spanMasks();
        var bridgeSegment = inputs.bridgeSegment();
        boolean stableBridge = sharedBridges != null && bridgeEnabled
                && !useBuoysInstead && !bridgeRanges.isEmpty();
        boolean finishLanding = bridgeEnabled
                && !useBuoysInstead && bridgeSegment.hasLandingPavement();
        var built = stableBridge || finishLanding ? new BitSet() : null;
        if (built != null) work.recordBuiltBridgeStations(built);
        // 落块先成功才接受复用。格式上保留双桥，使保护拒建或主人不在本块时仍能各自施工。
        IntConsumer station = work;
        if (stableBridge) {
            var covered = sharedBridges.covered(data, bridgeRanges, spanMasks, slice.segmentCount(), slice::segmentIndexAt);
            station = i -> {
                if (!covered.get(i)) work.accept(i);
            };
        }
        return new SliceWork(state, station, () -> finishRoadSlice(inputs, state, refusalSink, built,
                finishLanding, stableBridge ? sharedBridges : null), clearance::advance);
    }

    private boolean finishRoadSlice(ConstructionStationWork.Inputs inputs, ConstructionSliceState state,
            RefusalAccumulator refusalSink, BitSet built, boolean finishLanding, SharedBridgeConstruction sharedBridges) {
        var data = inputs.data();
        var slice = inputs.slice();
        var spanMasks = inputs.spanMasks();
        var isBridge = inputs.isBridge();
        long roadFingerprint = slice.fingerprint();
        if (!refusalSink.stations().isEmpty()) {
            // 首批告警会节流，分块汇总保留每个拒建站及现场原因，避免把未铺站误诊成接坡坏了。
            LOGGER.warn("【当前区块道路拒建站明细】 [ROAD-CONSTRUCTION-REFUSALS] road={} chunk={} stations={}",
                    roadFingerprint, currentChunk, refusalSink.stations());
        }
        // 坡道必须在模板重复投影结束后落块。共享桥段仍由首次成功建成的一侧负责。
        // 普通站拒建不能拦住本块已铺桥段的接坡，否则重试会跳过已认领的桥站并遗留整格断层。
        if (finishLanding && !BridgeBuilder.finishLandingPavement(world, currentChunk, data, cfg, inputs.bridgeSegment(), built,
                (station, reason) -> refusalSink.stations().putIfAbsent(station, reason))) {
            state.fail();
            // 收尾本身失败时撤回桥站认领，避免同次缺口重试误把未完成的半格铺面当作已完成。
            for (int index = built.nextSetBit(0); index >= 0; index = built.nextSetBit(index + 1)) {
                processedSegments.remove(new ProcessedSegment(slice.source().version(), index));
            }
        }
        boolean completed = state.completed()
                && refusalSink.stations().values().stream().noneMatch(RoadSliceConstruction::mustRemainUnbuilt);
        if (sharedBridges != null && completed) sharedBridges.recordCompleted(data, inputs.bridgeRanges(), spanMasks, built);
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("【道路区块片段施工结果】 RoadWeaver road slice result road={} chunk={} segments={} bridge={} tunnel={} "
                        + "reuse={} gap={} completed={}",
                    roadFingerprint, currentChunk, slice.segmentCount(), countMask(isBridge), spanMasks.tunnelCount(),
                    spanMasks.networkReuseCount(), spanMasks.protectedGapCount(), completed);
        }
        if (!completed) {
            int tunnelStations = 0;
            int tunnelJunctionStations = 0;
            for (int index = 0; index < isBridge.length; index++) {
                if (index < spanMasks.size() && spanMasks.tunnelAt(index)) tunnelStations++;
                if (slice.isTunnelJunction(index)) tunnelJunctionStations++;
            }
            LOGGER.warn("【道路区块施工尚未完成】 " + "RoadWeaver chunk construction incomplete road={} chunk={} tunnelStations={} "
                            + "tunnelJunctionStations={} segments={}",
                    roadFingerprint, currentChunk, tunnelStations, tunnelJunctionStations, inputs.segments().size());
        }
        return completed;

    }

    /** 按定稿共享只读掩码和高程，拒建、认领与桥头收尾状态归本切片。 */
    private PreparedSlice prepare(RoadData data, RoadChunkSlice slice) {
        boolean bridgeEnabled = cfg.bridgeEnabled();
        int roadType = data.roadType();
        int roadWidth = Math.max(1, data.width());
        List<BlockState> materials = data.materials();
        List<BlockState> slabMaterials = data.slabMaterials();
        var segments = data.roadSegmentList();
        // 掩码、曲线、模板避让和桥头踏步均由定稿生成，区块只读取。
        BuildFrame.Frames buildFrame = BuildFrame.of(slice.fingerprint(), segments, data.spans(), cfg);
        List<BlockPos> middlePositions = buildFrame.middlePositions();
        // 区块施工只读取已发布跨度，现场新增水体按拒建记账，不能另选桥端或改高。
        boolean[] isBridge = buildFrame.isBridge();
        List<int[]> bridgeRanges = buildFrame.mergedRanges();
        boolean[] skipSegments = buildFrame.skipSegments();
        // 只读跨度按定稿复用，区块单独持有施工状态。
        var spanMasks = ConstructionSpanMasks.of(
                data, cfg.bridgeRampSegments());

        boolean useBuoysInstead = bridgeEnabled && cfg.bridgeUseBuoysInstead();
        boolean useBuoysWhenSkipped = bridgeEnabled && cfg.bridgeUseBuoysWhenSkipped();

        int intervalBlocks = Math.max(4, cfg.buoyIntervalBlocks());
        boolean[] buoyMarkersForBridge = (useBuoysInstead
                ? BuoyMarkerPlanner.markersForBridgeRanges(middlePositions, bridgeRanges, intervalBlocks)
                : null);
        boolean[] buoyMarkersForSkipped = (useBuoysWhenSkipped
                ? BuoyMarkerPlanner.markersForMask(middlePositions, skipSegments, intervalBlocks)
                : null);

        // 无高程的兼容输入已在进入本方法前用整路原始地形补齐。
        var geometry = PreparedGeometry.of(data, buildFrame, cfg);
        BridgeSegment bridgeSegment = geometry.bridge();
        BridgeSegmentPlanner.Context bridgeCtx = BridgeSegmentPlanner.newContext(
                currentChunk, segments, bridgeSegment, slice.segmentCount(), slice::segmentIndexAt,
                true,
                BridgeConstructionWater.originalTerrain(server));

        // 请求共用同一配置、掩码、桥段和高程，切片状态只记录施工结果。
        var inputs = new ConstructionStationWork.Inputs(
                data, slice.fingerprint(), currentChunk, slice, cfg, bridgeEnabled, roadType, roadWidth,
                materials, slabMaterials, segments, middlePositions, isBridge, bridgeRanges, skipSegments,
                spanMasks, useBuoysInstead, useBuoysWhenSkipped, buoyMarkersForBridge, buoyMarkersForSkipped,
                bridgeSegment, bridgeCtx, buildFrame);

        return new PreparedSlice(inputs, geometry.profile());
    }

    private record PreparedSlice(ConstructionStationWork.Inputs inputs, int[] profile) {}

    static boolean mustRemainUnbuilt(String reason) {
        if (reason == null || reason.isBlank()) return false;
        // 只有结构保护类缺口可在 RESET 重铺时重试；流体、深挖、填方入水和施工规则拒建必须保留。
        return !reason.startsWith("protected-") && !reason.startsWith("protection-");
    }

    /** 道路切片含临时共用跨度，按冻结的存档输入合并拒建。 */
    record RefusalAccumulator(RoadData road, long fingerprint, java.util.TreeMap<Integer, String> stations) {
        RefusalAccumulator(RoadData road, long fingerprint) {
            this(road, fingerprint, new java.util.TreeMap<>());
        }
    }


    static RoadData constructionProfile(RoadData road, ModConfig cfg, int averagingRadius,
            java.util.function.IntBinaryOperator originalHeight) {
        var segments = road.roadSegmentList();
        if (road.targetY().size() == segments.size()) return road;
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var profile = HeightProfileService.buildOriginal(centers, averagingRadius,
                cfg.slopeLimitEnabled(), cfg.maxSlopeStepPerTwoSegments(), originalHeight);
        var heights = Arrays.stream(profile.smoothedY()).boxed().toList();
        LOGGER.info("【兼容无定稿高程调用，按整路原始中心列共用剖面】 [ROAD-CONSTRUCTION-PROFILE] stations={} owners={}->{} source=original",
                segments.size(), road.ownerA2dKey(), road.ownerB2dKey());
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, road.spans(), heights, road.ownerA2dKey(), road.ownerB2dKey());
    }


    /** 认领键使用输入版本和站序，本事务的缺口刷新保留版本，外部替换另建认领。 */
    private record ProcessedSegment(Object constructionVersion, int segmentIndex) {}

    private static int countMask(boolean[] mask) {
        if (mask == null) return 0;
        int count = 0;
        for (boolean value : mask) {
            if (value) count++;
        }
        return count;
    }
}
