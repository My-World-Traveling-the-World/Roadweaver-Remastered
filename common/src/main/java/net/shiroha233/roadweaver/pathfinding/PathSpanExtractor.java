/* 文件职责：从道路段中心线中提取桥梁与隧道跨度。 */
package net.shiroha233.roadweaver.pathfinding;
import net.shiroha233.roadweaver.core.model.CoordKeys;

import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathfinding.terrain.SurfaceWaterClassifier;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static net.shiroha233.roadweaver.pathfinding.impl.PathfindingHelper.isWaterLike;

/**
 * 道路跨度提取器。
 */
public final class PathSpanExtractor {
    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    static final int TUNNEL_RUN_MIN_LENGTH = 3;
    /** 配置不可读取时使用明确的干凹地阈值默认值，不能跳过桥接判定。 */
    static final int DEFAULT_DRY_DEPRESSION_BRIDGE_DEPTH = 6;
    static final int CANYON_BANK_SEARCH_SEGMENTS = 8;
    static final int CANYON_MIN_DEPTH_BLOCKS = 10;
    static final int CANYON_MIN_WIDTH_BLOCKS = 5;
    /** 仅很长且很深的海洋跨越考虑透明海底隧道，普通河湖仍保留桥梁。 */
    public static final int UNDERSEA_TUNNEL_MIN_LENGTH_BLOCKS = 256;
    public static final int UNDERSEA_TUNNEL_MIN_DEPTH_BLOCKS = 8;
    static final double UNDERSEA_TUNNEL_SELECTION_PROBABILITY = 0.5D;
    /** 海底隧道延伸到陆侧的接近段，避免在岸线突然封口。 */
    public static final int UNDERSEA_APPROACH_TUNNEL_BLOCKS = 128;
    /** 浅干凹地在有限端点坡差内允许整平，避免全部升级为桥。 */
    static final int MAX_DRY_CROSSING_ENDPOINT_DELTA = 3;
    /** 搜索越过直接边缘以确认真实峡谷，避免单列噪声拉出过短跨越。 */
    static final int DRY_DEPRESSION_BANK_SEARCH_STATIONS = 32;
    /** 深干凹地禁止落回普通填方，避免在谷底堆出高填土墙。 */
    static final int DRY_DEPRESSION_FORCE_BRIDGE_DEPTH = 16;
    /** 河道桥段允许合并的短陆地站间隔。 */
    static final int STREAMS_BRIDGE_CORRIDOR_GAP_SEGMENTS = 2;

    private PathSpanExtractor() {}

    /** 偏桥模式放宽水跨越深度，其他模式保留原配置阈值。 */
    public static int effectiveBridgeMinDepth(net.shiroha233.roadweaver.config.sub.PlanningConfig.TerrainProfileMode mode,
                                              int configuredMinDepth) {
        return mode == net.shiroha233.roadweaver.config.sub.PlanningConfig.TerrainProfileMode.BRIDGE_FIRST
                ? 1
                : configuredMinDepth;
    }

    public static List<RoadSpan> extractSpans(List<RoadSegmentPlacement> segments,
                                              ServerLevel level,
                                              TerrainSamplingCache cache,
                                              int bridgeMinWaterDepth) {
        return extractSpans(segments, level, cache, null, bridgeMinWaterDepth);
    }

    public static List<RoadSpan> extractSpans(List<RoadSegmentPlacement> segments,
                                              ServerLevel level,
                                              TerrainSamplingCache cache,
                                              PathTerrainField terrain,
                                              int bridgeMinWaterDepth) {
        return extractSpans(segments, level, cache, terrain,
                StreamsReflowingCompat.openSession(level), bridgeMinWaterDepth);
    }

    public static List<RoadSpan> extractSpans(List<RoadSegmentPlacement> segments,
                                              ServerLevel level,
                                              TerrainSamplingCache cache,
                                              PathTerrainField terrain,
                                              StreamsReflowingCompat.SamplingSession streams,
                                              int bridgeMinWaterDepth) {
        return extractSpans(segments, level, cache, terrain, streams, bridgeMinWaterDepth, null);
    }

    public static List<RoadSpan> extractSpans(List<RoadSegmentPlacement> segments,
                                              ServerLevel level,
                                              TerrainSamplingCache cache,
                                              PathTerrainField terrain,
                                              StreamsReflowingCompat.SamplingSession streams,
                                              int bridgeMinWaterDepth,
                                              ReuseCache reuse) {
        if (segments == null || segments.isEmpty()) return new ArrayList<>();
        InputSettings settings = InputSettings.capture(bridgeMinWaterDepth);
        ReuseCache.InputVersion version = reuse == null ? null
                : ReuseCache.version(segments, settings, level, cache, terrain, streams);
        if (version != null) return reuse.getOrExtract(version,
                () -> extractSpansUncached(segments, level, cache, terrain, streams, settings));
        return extractSpansUncached(segments, level, cache, terrain, streams, settings);
    }

    private static List<RoadSpan> extractSpansUncached(List<RoadSegmentPlacement> segments,
            ServerLevel level, TerrainSamplingCache cache, PathTerrainField terrain,
            StreamsReflowingCompat.SamplingSession streams, InputSettings settings) {
        List<RoadSpan> spans = new ArrayList<>();

        List<BlockPos> centers = new ArrayList<>(segments.size());
        for (RoadSegmentPlacement seg : segments) {
            centers.add(seg.middlePos());
        }

        AccurateHeightSampler accurate = cache.getAccurateSampler(level);
        Set<Long> sampledKeys = new HashSet<>();
        List<BlockPos> missing = new ArrayList<>();
        for (RoadSegmentPlacement segment : segments) {
            if (segment == null) continue;
            List<BlockPos> footprint = segment.positions();
            if (footprint == null || footprint.isEmpty()) footprint = List.of(segment.middlePos());
            for (BlockPos position : footprint) {
                if (position == null) continue;
                long key = AccurateHeightSample.key(position.getX(), position.getZ());
                if (!sampledKeys.add(key)) continue;
                if (terrain == null || !terrain.hasAccurateSample(position.getX(), position.getZ())) {
                    missing.add(position);
                }
            }
        }
        Map<Long, AccurateHeightSample> samples = accurate.samplePositions(missing);
        collectBridgeSpans(spans, segments, centers, level, cache, terrain, accurate, samples,
                streams, settings.effectiveBridgeMinWaterDepth(), settings);
        return spans;
    }

    record InputSettings(
            int effectiveBridgeMinWaterDepth,
            boolean culvertEnabled,
            int culvertMaxStations,
            int culvertMaxWaterDepth,
            int shortCrossingMaxWidthBlocks,
            int dryDepressionBridgeDepth) {
        static InputSettings capture(int bridgeMinWaterDepth) {
            var config = ConfigService.get();
            var planning = config.planning();
            var appearance = config.roadAppearance();
            int effectiveBridgeMinDepth = effectiveBridgeMinDepth(
                    planning.terrainProfileMode(), bridgeMinWaterDepth);
            int dryDepth;
            try {
                dryDepth = Math.max(2, Math.min(16, planning.dryDepressionBridgeDepth()));
            } catch (Throwable ignored) {
                dryDepth = DEFAULT_DRY_DEPRESSION_BRIDGE_DEPTH;
            }
            return new InputSettings(effectiveBridgeMinDepth,
                    appearance.culvertEnabled(), appearance.culvertMaxStations(),
                    appearance.culvertMaxWaterDepth(), planning.shortCrossingMaxWidthBlocks(), dryDepth);
        }
    }

    /**
     * 某段站点范围里的**最高水面 Y**—— 与 {@link #collectBridgeSpans}
     * 的逐列水掩码**同一套采样**，整段无水返回 {@link Integer#MIN_VALUE}。
     *
     * <h2>为什么要有这个函数</h2>
     * <p>定甲板（{@code RoadSpanProfileOps.applyCrossingProfiles}）过去**另起一条水面查询**：只问 Streams
     * 模组的 {@code ColumnPlan.inChannel()/waterSurfaceY()}。Streams 缺席、会话降级或该列
     * 判不出河道时那条查询恒为 {@code inChannel=false}，于是真机 32 个跨度**全部**
     * {@code highestWater=none}（连按定义必过水的 {@code type=ROAD_CROSSING} 也一样），
     * 每一个跨度都掉进「干峡谷」分支 {@code minimumDeck = max(两端站Y) + clearance}，
     * 而河面与站同高 ⇒ 桥面贴着水面泡水。</p>
     *
     * <p>根因是**两套口径**：认跨度（BRIDGE / ROAD_CROSSING）用的是这里的逐列水掩码
     * （Streams → 湖泊 → {@code PathTerrainField} 精确列 → 高度图兜底），定甲板用的却是
     * Streams 一条。本函数把甲板侧接到掩码侧：逐列跑一遍 {@link #segmentWaterSample}
     * —— 也就是生成水掩码时**同一个函数**、同一份 terrain / samples / streams 会话、
     * 同一道 {@link #effectiveBridgeMinDepth} 门槛 —— 所以两套口径不可能再分叉。
     * 没有发起第二条独立查询，也没有引入新的水面来源。</p>
     *
     * <p>范围与掩码侧的跨度一一对应：调用方传的是（规整后的）跨度站点区间，它必然覆盖
     * 原来被判定为「湿」的那些站，因此由水掩码生出来的跨度一定能取到具体的水面 Y。</p>
     *
     * @return 区间内逐列采样到的最高水面 Y；整段无水时 {@link Integer#MIN_VALUE}
     */
    public static int waterSurfaceYForRange(List<RoadSegmentPlacement> segments,
                                            ServerLevel level,
                                            TerrainSamplingCache cache,
                                            PathTerrainField terrain,
                                            StreamsReflowingCompat.SamplingSession streams,
                                            int bridgeMinWaterDepth,
                                            int start,
                                            int end) {
        if (segments == null || segments.isEmpty() || level == null) return Integer.MIN_VALUE;
        int from = Math.max(0, Math.min(start, end));
        int to = Math.min(segments.size() - 1, Math.max(start, end));
        if (from > to) return Integer.MIN_VALUE;

        // 与 extractSpans 一样：只补采样 terrain 没覆盖到的 footprint 列。
        AccurateHeightSampler accurate = cache.getAccurateSampler(level);
        Set<Long> sampledKeys = new HashSet<>();
        List<BlockPos> missing = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            RoadSegmentPlacement segment = segments.get(i);
            if (segment == null) continue;
            List<BlockPos> footprint = segment.positions();
            if (footprint == null || footprint.isEmpty()) footprint = List.of(segment.middlePos());
            for (BlockPos position : footprint) {
                if (position == null) continue;
                long key = AccurateHeightSample.key(position.getX(), position.getZ());
                if (!sampledKeys.add(key)) continue;
                if (terrain == null || !terrain.hasAccurateSample(position.getX(), position.getZ())) {
                    missing.add(position);
                }
            }
        }
        Map<Long, AccurateHeightSample> samples = accurate.samplePositions(missing);
        int effectiveBridgeMinDepth = effectiveBridgeMinDepth(
                ConfigService.get().planning().terrainProfileMode(), bridgeMinWaterDepth);

        int highest = Integer.MIN_VALUE;
        for (int i = from; i <= to; i++) {
            BridgeWaterSample sample = segmentWaterSample(level, cache, terrain, accurate, samples,
                    streams, segments.get(i), effectiveBridgeMinDepth, null);
            if (!sample.water() || sample.waterSurfaceY() == Integer.MIN_VALUE) continue;
            highest = Math.max(highest, sample.waterSurfaceY());
        }
        return highest;
    }

    /** 已有精采样本包含路宽列；复用同一水掩码来确定长桥与短跨的净空。 */
    public static int footprintWaterSurfaceY(RoadSegmentPlacement station, ServerLevel level,
            TerrainSamplingCache cache, PathTerrainField terrain, AccurateHeightSampler accurate,
            Map<Long, AccurateHeightSample> samples, StreamsReflowingCompat.SamplingSession streams) {
        return segmentWaterSample(level, cache, terrain, accurate, samples, streams, station, 1, null).waterSurfaceY();
    }

    /** 从最终目标剖面识别隧道，不能只用原始节点的Y跳变代替覆土。 */
    public static List<RoadSpan> refineTunnelSpans(List<RoadSpan> existing,
                                                    List<RoadSegmentPlacement> segments,
                                                    List<Integer> targetY) {
        return refineTunnelSpans(existing, segments, targetY, null, null);
    }

    public static List<RoadSpan> refineTunnelSpans(List<RoadSpan> existing,
                                                    List<RoadSegmentPlacement> segments,
                                                    List<Integer> targetY,
                                                    ServerLevel level,
                                                    TerrainSamplingCache cache) {
        if (segments == null || targetY == null || segments.size() != targetY.size() || segments.size() < 3)
            return LandTunnelSpanExtractor.refineTunnelSpansWithSamples(existing, segments, targetY, Map.of(), null);
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        Map<Long, AccurateHeightSample> samples = TunnelFootprintSampler.sampleTunnelFootprints(segments, centers, targetY, level, cache);
        AccurateHeightSampler accurate = level != null && cache != null ? cache.getAccurateSampler(level) : null;
        return LandTunnelSpanExtractor.refineTunnelSpansWithSamples(existing, segments, targetY, samples, accurate, level == null);
    }

    /** 裁切或合流后从最终路线重建隧道跨度，避免旧端点失配。 */
    public static RoadData refineRoadTunnels(RoadData road,
                                             ServerLevel level,
                                             TerrainSamplingCache cache) {
        if (road == null || level == null || cache == null) return road;
        List<RoadSpan> refined = refineTunnelSpans(
                road.spans(), road.roadSegmentList(), road.targetY(), level, cache);
        // 路口改写可能产生新的干洼地，重跑有界最终高程分类，避免普通施工逐站跳过后留下缺口。

        refined = FillBridgeExtender.refineFinalFillBridgeSpans(
                refined, road.roadSegmentList(), road.targetY(), level, cache);
        if (refined.equals(road.spans())) return road;
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), refined, road.targetY(),
                road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 已分类物理跨度最后互斥归一，避免同站既桥又隧道。 */
    static void collectBridgeSpans(List<RoadSpan> spans,
                                           List<RoadSegmentPlacement> segments,
                                           List<BlockPos> centers,
                                           ServerLevel level,
                                           TerrainSamplingCache cache,
                                           PathTerrainField terrain,
                                           AccurateHeightSampler accurate,
                                           Map<Long, AccurateHeightSample> samples,
                                           StreamsReflowingCompat.SamplingSession streams,
                                           int bridgeMinWaterDepth) {
        collectBridgeSpans(spans, segments, centers, level, cache, terrain, accurate, samples,
                streams, bridgeMinWaterDepth, InputSettings.capture(bridgeMinWaterDepth));
    }

    private static void collectBridgeSpans(List<RoadSpan> spans,
                                           List<RoadSegmentPlacement> segments,
                                           List<BlockPos> centers,
                                           ServerLevel level,
                                           TerrainSamplingCache cache,
                                           PathTerrainField terrain,
                                           AccurateHeightSampler accurate,
                                           Map<Long, AccurateHeightSample> samples,
                                           StreamsReflowingCompat.SamplingSession streams,
                                           int bridgeMinWaterDepth,
                                           InputSettings settings) {
        int maxCulvert = settings.culvertEnabled() ? settings.culvertMaxStations() : 0;
        int maxCulvertDepth = settings.culvertMaxWaterDepth();
        // 同一批跨度使用同一个阈值，避免配置变动让不同湿段采用不同口径。
        int maxShortWidth = settings.shortCrossingMaxWidthBlocks();
        // 即使水浅于桥梁阈值，也要看完整湿段，避免浅岸掩盖深水或遗漏涵洞。
        int minWaterDepth = 1;
        boolean[] waterMask = new boolean[centers.size()];
        // 湿段结束时要向前找连续稳岸，不能读取尚未填入的右岸高度。
        int[] surfaceY = centers.stream().mapToInt(center -> terrainSurfaceY(terrain, accurate, samples, center)).toArray();
        boolean inWater = false;
        int waterStart = -1;
        int highestWaterSurface = Integer.MIN_VALUE;
        int deepest = 0;
        boolean authoritative = false;
        // 只统计每个水段的湿列密度，不改变按实际路宽判断跨越的口径。
        int[] wetColumns = new int[2];
        int runStations = 0;
        int runFullWet = 0;
        int runPartlyWet = 0;
        int runSingleColumnWet = 0;
        int runFootprint = 0;

        for (int i = 0; i < centers.size(); i++) {
            BridgeWaterSample waterSample = segmentWaterSample(
                    level, cache, terrain, accurate, samples, streams, segments.get(i), minWaterDepth, wetColumns);
            boolean water = waterSample.water();
            waterMask[i] = water;

            if (water) {
                deepest = Math.max(deepest, waterSample.depth());
                authoritative |= waterSample.authoritative();
                runStations++;
                if (wetColumns[0] > 0) {
                    runFootprint = Math.max(runFootprint, wetColumns[0]);
                    if (wetColumns[1] >= wetColumns[0]) runFullWet++;
                    else {
                        runPartlyWet++;
                        if (wetColumns[1] <= 1) runSingleColumnWet++;
                    }
                }
            }

            if (water && !inWater) {
                inWater = true;
                waterStart = i;
                highestWaterSurface = waterSample.waterSurfaceY();
            } else if (water) {
                highestWaterSurface = Math.max(highestWaterSurface, waterSample.waterSurfaceY());
            } else if (!water && inWater) {
                ShortCrossingGeometry.appendPlannedWetSpan(spans, centers, surfaceY, waterStart, i - 1, highestWaterSurface,
                        deepest, maxCulvert, maxCulvertDepth, authoritative ? 0 : bridgeMinWaterDepth, maxShortWidth);
                deepest = 0;
                authoritative = false;
                logWaterMaskDiag(waterStart, i - 1, runStations, runFootprint,
                        runFullWet, runPartlyWet, runSingleColumnWet);
                inWater = false;
                waterStart = -1;
                highestWaterSurface = Integer.MIN_VALUE;
                runStations = 0; runFullWet = 0; runPartlyWet = 0; runSingleColumnWet = 0; runFootprint = 0;
            }
        }

        if (inWater && waterStart >= 0) {
            ShortCrossingGeometry.appendPlannedWetSpan(spans, centers, surfaceY, waterStart, centers.size() - 1, highestWaterSurface,
                    deepest, maxCulvert, maxCulvertDepth, authoritative ? 0 : bridgeMinWaterDepth, maxShortWidth);
            logWaterMaskDiag(waterStart, centers.size() - 1, runStations, runFootprint,
                    runFullWet, runPartlyWet, runSingleColumnWet);
        }
        // 用同一批精采识别有两岸的短干沟，不能等路面已沉到谷底后才看填方差值。
        if (!spans.isEmpty()) {
            boolean[] physical = FillBridgeExtender.specialSpanMask(spans, centers);
            for (int i = 0; i < waterMask.length; i++) waterMask[i] |= physical[i];
        }
        for (var notch : ShortCrossingGeometry.dryNotches(centers, surfaceY,
                settings.dryDepressionBridgeDepth(), waterMask, maxShortWidth)) {
            spans.add(new RoadSpan(centers.get(notch.left()), centers.get(notch.right()), SpanType.ROAD_CROSSING));
        }
    }

    /** 0.9.034（R-04 诊断）：一段水域的「湿列密度」只读摘要，每段水一行。 */
    static void logWaterMaskDiag(int waterStart, int waterEnd, int stations, int footprint,
                                         int fullWet, int partlyWet, int singleColumnWet) {
        if (stations <= 0) return;
        LOGGER.info("【桥掩码湿列分布】 " + "RoadWeaver [ROAD-BRIDGE-MASK] waterRange={}..{} stations={} footprintCols={} "
                        + "stationsFullWet={} stationsPartlyWet={} partlyWetSingleColumn={}",
                waterStart, waterEnd, stations, footprint, fullWet, partlyWet, singleColumnWet);
    }

    /** 检查全部栅格路面列，避免中心安全而侧列入水。 */
    static BridgeWaterSample segmentWaterSample(ServerLevel level,
                                                        TerrainSamplingCache cache,
                                                        PathTerrainField terrain,
                                                        AccurateHeightSampler accurate,
                                                        Map<Long, AccurateHeightSample> samples,
                                                        StreamsReflowingCompat.SamplingSession streams,
                                                        RoadSegmentPlacement segment,
                                                        int minWaterDepth,
                                                        int[] wetColumnsOut) {
        if (segment == null) return new BridgeWaterSample(false, Integer.MIN_VALUE, Integer.MIN_VALUE);
        List<BlockPos> footprint = segment.positions();
        if (footprint == null || footprint.isEmpty()) footprint = List.of(segment.middlePos());
        boolean found = false;
        int surface = Integer.MIN_VALUE;
        int bed = Integer.MAX_VALUE;
        int columns = 0;
        int wetColumns = 0;
        int deepest = 0;
        boolean authoritative = false;
        for (BlockPos position : footprint) {
            if (position == null) continue;
            columns++;
            BridgeWaterSample sample = bridgeWaterSample(
                    level, cache, terrain, accurate, samples, streams, position, minWaterDepth);
            if (!sample.water()) continue;
            wetColumns++;
            found = true;
            authoritative |= sample.authoritative();
            surface = Math.max(surface, sample.waterSurfaceY());
            bed = Math.min(bed, sample.bedY());
            deepest = Math.max(deepest, sample.depth());
        }
        if (wetColumnsOut != null && wetColumnsOut.length >= 2) {
            wetColumnsOut[0] = columns;
            wetColumnsOut[1] = wetColumns;
        }
        return found
                ? new BridgeWaterSample(true, surface, bed == Integer.MAX_VALUE ? Integer.MIN_VALUE : bed, authoritative, deepest)
                : new BridgeWaterSample(false, Integer.MIN_VALUE, Integer.MIN_VALUE);
    }

    static int terrainSurfaceY(PathTerrainField terrain,
                                       AccurateHeightSampler accurate,
                                       Map<Long, AccurateHeightSample> samples,
                                       BlockPos pos) {
        if (terrain != null && terrain.hasAccurateSample(pos.getX(), pos.getZ())) {
            return terrain.height(pos.getX(), pos.getZ());
        }
        AccurateHeightSample sample = samples.get(AccurateHeightSample.key(pos.getX(), pos.getZ()));
        return sample != null ? sample.worldSurfaceWg() : accurate.worldSurfaceWg(pos.getX(), pos.getZ());
    }

    static BridgeWaterSample bridgeWaterSample(ServerLevel level,
                                         TerrainSamplingCache cache,
                                         PathTerrainField terrain,
                                         AccurateHeightSampler accurate,
                                         Map<Long, AccurateHeightSample> samples,
                                         StreamsReflowingCompat.SamplingSession streams,
                                         BlockPos pos,
                                         int minWaterDepth) {
        StreamsReflowingCompat.RiverColumn stream = streams == null
                ? StreamsReflowingCompat.sample(level, pos.getX(), pos.getZ())
                : streams.sample(pos.getX(), pos.getZ());
        // 已确认的浅河也要保留跨越。河湖查询失败则继续用精采，既不凭空造水也不丢掉原生水面。
        if (stream.isConfirmedChannel()) {
            return new BridgeWaterSample(true, stream.waterSurfaceY() + 1, stream.bedY() + 1, true);
        }
        if (streams != null) {
            StreamsReflowingCompat.LakeColumn lake = streams.sampleLake(pos.getX(), pos.getZ());
            if (lake.present() && !lake.isUnknown()) {
                return new BridgeWaterSample(true, lake.surfaceY() + 1, lake.bedY() + 1, true);
            }
        }
        if (terrain != null && terrain.hasAccurateSample(pos.getX(), pos.getZ())) {
            PathTerrainField.SampleBundle sample = terrain.sampleBundle(pos.getX(), pos.getZ());
            boolean water = sample.columnWater()
                    && sample.waterDepth() >= Math.max(1, minWaterDepth);
            int waterSurfaceY = SurfaceWaterClassifier.waterSurfaceY(
                    sample.height(), sample.oceanFloor(), sample.waterBiome(), terrain.seaLevel(), sample.columnWater());
            return new BridgeWaterSample(water,
                    water ? waterSurfaceY : Integer.MIN_VALUE,
                    water ? sample.oceanFloor() : Integer.MIN_VALUE);
        }
        int sea = level.getSeaLevel();
        AccurateHeightSample sample = samples.get(AccurateHeightSample.key(pos.getX(), pos.getZ()));
        int oceanFloor = sample != null ? sample.oceanFloorWg() : accurate.oceanFloorWg(pos.getX(), pos.getZ());
        int surfaceY = sample != null ? sample.worldSurfaceWg() : accurate.worldSurfaceWg(pos.getX(), pos.getZ());
        boolean waterBiome = isWaterLike(cache, pos.getX(), pos.getZ(), level);
        boolean waterColumn = SurfaceWaterClassifier.isWaterColumn(surfaceY, oceanFloor, waterBiome, sea);
        int waterDepth = SurfaceWaterClassifier.waterDepth(
                surfaceY, oceanFloor, waterBiome, sea, waterColumn);
        boolean bridgeWater = waterColumn && waterDepth >= Math.max(1, minWaterDepth);
        int waterSurface = bridgeWater
                ? SurfaceWaterClassifier.waterSurfaceY(surfaceY, oceanFloor, waterBiome, sea, true)
                : Integer.MIN_VALUE;
        return new BridgeWaterSample(bridgeWater, waterSurface,
                bridgeWater ? oceanFloor : Integer.MIN_VALUE);
    }

    static SpanType crossingTypeForWidth(int widthBlocks) {
        // 填方发现的跨越也沿用粗规划和精采的水平宽度门槛。
        return widthBlocks <= ConfigService.get().planning().shortCrossingMaxWidthBlocks()
                ? SpanType.ROAD_CROSSING
                : SpanType.BRIDGE;
    }

    /** 水域宽度使用水平格距，与短涉水跨越判据保持同口径。 */
    public static int crossingWidthBlocks(List<BlockPos> centers, int waterStart, int waterEnd) {
        if (centers == null || centers.isEmpty()) return 0;
        int start = Math.max(0, Math.min(waterStart, centers.size() - 1));
        int end = Math.max(start, Math.min(waterEnd, centers.size() - 1));
        double distance = 0.0D;
        for (int i = start; i < end; i++) {
            BlockPos a = centers.get(i);
            BlockPos b = centers.get(i + 1);
            distance += horizontalDistance(a, b);
        }
        double beforeStep = start > 0
                ? horizontalDistance(centers.get(start - 1), centers.get(start)) : 1.0D;
        double afterStep = end + 1 < centers.size()
                ? horizontalDistance(centers.get(end), centers.get(end + 1)) : beforeStep;
        double representedBlockWidth = Math.max(1.0D, (beforeStep + afterStep) * 0.5D);
        return Math.max(1, (int) Math.round(distance + representedBlockWidth));
    }

    static double horizontalDistance(BlockPos a, BlockPos b) {
        long dx = (long) b.getX() - a.getX();
        long dz = (long) b.getZ() - a.getZ();
        return Math.sqrt((double) dx * dx + (double) dz * dz);
    }

    /** 稳定岸侧接近段可以重叠；桥拥有重叠站，短跨越须裁掉重叠而不能双重持久化。 */
    static void appendNormalizedWaterSpan(List<RoadSpan> spans,
                                                  List<BlockPos> centers,
                                                  int waterStart,
                                                  int waterEnd,
                                                  SpanType type) {
        if (spans == null || centers == null || centers.isEmpty()) return;
        int start = Math.max(0, Math.min(waterStart, centers.size() - 1));
        int end = Math.max(start, Math.min(waterEnd, centers.size() - 1));
        // 追加首个跨越或仅有同类跨度时无须反查旧端点，延迟到确实裁剪时再建索引。
        RoadSpanStationIndex centerIndex = null;
        if (type == SpanType.BRIDGE) {
            List<RoadSpan> retained = new ArrayList<>();
            for (RoadSpan existing : spans) {
                if (existing == null || existing.type() != SpanType.ROAD_CROSSING) {
                    retained.add(existing);
                    continue;
                }
                if (centerIndex == null) centerIndex = RoadSpanStationIndex.firstMatch(centers);
                Integer oldStart = centerIndex.findExact(existing.start());
                Integer oldEnd = centerIndex.findExact(existing.end());
                if (oldStart == null || oldEnd == null) {
                    retained.add(existing);
                    continue;
                }
                int left = Math.min(oldStart, oldEnd);
                int right = Math.max(oldStart, oldEnd);
                if (right < start || left > end) {
                    retained.add(existing);
                    continue;
                }
                if (left + 1 < start) {
                    retained.add(new RoadSpan(centers.get(left), centers.get(start - 1),
                            SpanType.ROAD_CROSSING));
                }
                if (right > end + 1) {
                    retained.add(new RoadSpan(centers.get(end + 1), centers.get(right),
                            SpanType.ROAD_CROSSING));
                }
            }
            spans.clear();
            spans.addAll(retained);
            spans.add(new RoadSpan(centers.get(start), centers.get(end), SpanType.BRIDGE));
            return;
        }

        // 后到的短跨按桥边界裁切，完全被桥覆盖时不再输出重复过路跨度。

        List<int[]> remaining = new ArrayList<>();
        remaining.add(new int[]{start, end});
        for (RoadSpan existing : spans) {
            if (existing == null || existing.type() != SpanType.BRIDGE) continue;
            if (centerIndex == null) centerIndex = RoadSpanStationIndex.firstMatch(centers);
            Integer bridgeStart = centerIndex.findExact(existing.start());
            Integer bridgeEnd = centerIndex.findExact(existing.end());
            if (bridgeStart == null || bridgeEnd == null) continue;
            int left = Math.min(bridgeStart, bridgeEnd);
            int right = Math.max(bridgeStart, bridgeEnd);
            List<int[]> next = new ArrayList<>();
            for (int[] interval : remaining) {
                if (interval[1] < left || interval[0] > right) {
                    next.add(interval);
                } else {
                    if (interval[0] < left) next.add(new int[]{interval[0], left - 1});
                    if (interval[1] > right) next.add(new int[]{right + 1, interval[1]});
                }
            }
            remaining = next;
            if (remaining.isEmpty()) break;
        }
        for (int[] interval : remaining) {
            if (interval[0] < interval[1]) {
                spans.add(new RoadSpan(centers.get(interval[0]), centers.get(interval[1]),
                        SpanType.ROAD_CROSSING));
            }
        }
    }

    static boolean[] crossingMask(List<RoadSpan> spans, List<BlockPos> centers) {
        boolean[] result = new boolean[centers.size()];
        RoadSpanStationIndex centerIndex = null;
        for (RoadSpan span : spans) {
            // 涵洞下方留空通水，该站不能又被识别成地表下的隧道。
            if (span.type() != SpanType.BRIDGE && span.type() != SpanType.ROAD_CROSSING
                    && span.type() != SpanType.CULVERT) continue;
            // 一轮掩码共用同一站序索引，不能为每个跨度端点重新分配整路映射。
            if (centerIndex == null) centerIndex = RoadSpanStationIndex.firstMatch(centers);
            Integer start = centerIndex.find(span.start());
            Integer end = centerIndex.find(span.end());
            if (start == null || end == null) continue;
            for (int i = Math.min(start, end); i <= Math.max(start, end); i++) result[i] = true;
        }
        return result;
    }

    record BridgeWaterSample(boolean water, int waterSurfaceY, int bedY, boolean authoritative, int depth) {
        BridgeWaterSample(boolean water, int waterSurfaceY, int bedY, boolean authoritative) {
            this(water, waterSurfaceY, bedY, authoritative, !water ? 0 : bedY == Integer.MIN_VALUE
                    ? Integer.MAX_VALUE : Math.max(0, waterSurfaceY - bedY));
        }
        BridgeWaterSample(boolean water, int waterSurfaceY, int bedY) {
            this(water, waterSurfaceY, bedY, false);
        }
    }

    static int indexOfXz(List<BlockPos> centers, BlockPos target) {
        if (centers == null || target == null) return -1;
        // 新站与旧路层的提示可重合，临时端点引用必须在首次掩码建立前消解。
        Integer index = RoadSpanStationIndex.firstMatch(centers).find(target);
        return index == null ? -1 : index;
    }

    static long xzKey(BlockPos pos) {
        return pos == null ? Long.MIN_VALUE : CoordKeys.blockXz(pos);
    }

    /** 干凹地桥判据按完整路面最低支撑列的填方深度计算，与普通填方上限分离。 */
    static int dryDepressionBridgeDepth() {
        try {
            return Math.max(2, Math.min(16,
                    ConfigService.get().planning().dryDepressionBridgeDepth()));
        } catch (Throwable ignored) {
            return DEFAULT_DRY_DEPRESSION_BRIDGE_DEPTH;
        }
    }

    /** 同一条道路生命周期内的跨度结果，仅接受完全匹配的输入版本。 */
    public static final class ReuseCache {
        private InputVersion version;
        private List<RoadSpan> spans = List.of();

        synchronized List<RoadSpan> getOrExtract(InputVersion requested, Supplier<List<RoadSpan>> extraction) {
            if (version != null && version.matches(requested) && requested.isCurrent()) {
                return new ArrayList<>(spans);
            }
            List<RoadSpan> extracted = List.copyOf(extraction.get());
            if (requested.isCurrent()) {
                version = requested;
                spans = extracted;
            }
            return new ArrayList<>(extracted);
        }

        static InputVersion version(List<RoadSegmentPlacement> segments, InputSettings settings,
                ServerLevel level, TerrainSamplingCache cache, PathTerrainField terrain,
                StreamsReflowingCompat.SamplingSession streams) {
            if (streams == null || level == null || cache == null) return null;
            List<SegmentInput> geometry = new ArrayList<>(segments.size());
            for (RoadSegmentPlacement segment : segments) {
                BlockPos center = segment.middlePos().immutable();
                List<BlockPos> footprint = segment.positions();
                if (footprint == null || footprint.isEmpty()) footprint = List.of(center);
                List<BlockPos> positions = new ArrayList<>(footprint.size());
                for (BlockPos position : footprint) if (position != null) positions.add(position.immutable());
                geometry.add(new SegmentInput(center, List.copyOf(positions)));
            }
            return new InputVersion(List.copyOf(geometry), settings, level, cache,
                    cache.generation(), terrain, streams, level.getSeaLevel(),
                    streams.isAvailable(), streams.isFailed());
        }

        record SegmentInput(BlockPos center, List<BlockPos> footprint) {}

        static final class InputVersion {
            private final List<SegmentInput> geometry;
            private final InputSettings settings;
            private final ServerLevel level;
            private final TerrainSamplingCache cache;
            private final long cacheGeneration;
            private final PathTerrainField terrain;
            private final StreamsReflowingCompat.SamplingSession streams;
            private final int seaLevel;
            private final boolean streamsAvailable;
            private final boolean streamsFailed;

            InputVersion(List<SegmentInput> geometry, InputSettings settings,
                    ServerLevel level, TerrainSamplingCache cache, long cacheGeneration,
                    PathTerrainField terrain, StreamsReflowingCompat.SamplingSession streams,
                    int seaLevel, boolean streamsAvailable, boolean streamsFailed) {
                this.geometry = geometry;
                this.settings = settings;
                this.level = level;
                this.cache = cache;
                this.cacheGeneration = cacheGeneration;
                this.terrain = terrain;
                this.streams = streams;
                this.seaLevel = seaLevel;
                this.streamsAvailable = streamsAvailable;
                this.streamsFailed = streamsFailed;
            }

            boolean matches(InputVersion other) {
                return other != null && geometry.equals(other.geometry)
                        && settings.equals(other.settings)
                        && level == other.level
                        && cache == other.cache
                        && cacheGeneration == other.cacheGeneration
                        && terrain == other.terrain
                        && streams == other.streams
                        && seaLevel == other.seaLevel
                        && streamsAvailable == other.streamsAvailable
                        && streamsFailed == other.streamsFailed;
            }

            boolean isCurrent() {
                return (cache == null || cache.generation() == cacheGeneration)
                        && (level == null || level.getSeaLevel() == seaLevel)
                        && (streams == null || streams.isAvailable() == streamsAvailable
                        && streams.isFailed() == streamsFailed);
            }
        }
    }
}
