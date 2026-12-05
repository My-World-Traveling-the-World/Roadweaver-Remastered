/* 文件职责：落盘前的涉水校验：路面不得泡在水里、桥下必须真的有水。 */
package net.shiroha233.roadweaver.pathlogic.validation;

// 日志保留原诊断标记与字段以兼容分析工具；中文主说明使用编译期常量，避免热路径翻译开销。

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.SurfaceWaterClassifier;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.construction.LoadedRoadFluids;
import net.shiroha233.roadweaver.pathlogic.construction.RoadFluidClearance;
import net.shiroha233.roadweaver.pathlogic.core.Road;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles;
import net.shiroha233.roadweaver.postprocess.JunctionTrimOps;

/** 最终水校验阻止普通路面落在表面水中，跨越仍由独立物理跨度处理。 */
public final class FinalRoadWaterValidator {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    public static final String LOADED_SURFACE_WATER = "loaded_surface_water";

    private FinalRoadWaterValidator() {
    }

    /**
     * 0.9.013：全量水面验收。外面包一层计时，把耗时记进
     * {@code DetailedRoadGenerationStats} 的 {@code waterValidationMs}。
     *
     * <p>为什么在这里计时而不是在调用点：{@code Road.java} 的 planningRepair 段一次修复里
     * 最多调本方法 5 遍，而那段 50,059 ms 一直拆不开（已计量合计只有 122,665 / wallMs 233,558，
     * 111 秒没名字）。在方法内部加一次 nanoTime 是唯一不需要改 6 个调用点、也不受
     * 「lambda 捕获了被重新赋值的 rd」限制的做法。</p>
     */
    public static ValidationResult validate(ServerLevel level,
                                            RoadData road,
                                            TerrainSamplingCache cache,
                                            StreamsReflowingCompat.SamplingSession streams) {
        long startedAt = System.nanoTime();
        try {
            return validateImpl(level, road, cache, streams);
        } finally {
            net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats
                    .recordWaterValidation(System.nanoTime() - startedAt);
        }
    }

    private static ValidationResult validateImpl(ServerLevel level,
                                            RoadData road,
                                            TerrainSamplingCache cache,
                                            StreamsReflowingCompat.SamplingSession streams) {
        if (level == null || cache == null) return ValidationResult.failure(
                "missing_context", new Collision(-1, null, Integer.MIN_VALUE,
                        Integer.MIN_VALUE, Integer.MIN_VALUE, null, "missing_context"));
        if (road == null || road.roadSegmentList() == null || road.targetY() == null
                || road.roadSegmentList().size() != road.targetY().size()) {
            return ValidationResult.failure("invalid_road", new Collision(
                    -1, null, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, null,
                    "invalid_road"));
        }
        var positions = roadColumns(road);
        AccurateHeightSampler accurate = cache.getAccurateSampler(level);
        var config = ConfigService.get();
        var fluids = captureFluids(level, road, positions.values(), true);
        var boreFluid = TunnelStationRoles.findLoadedBoreFluid(road, fluids, hit -> true);
        if (boreFluid != null) {
            return ValidationResult.failure(RoadFluidClearance.REFUSAL, boreCollision(road, boreFluid));
        }
        var portalFluid = TunnelStationRoles.firstLoadedPortalFluid(level, road, fluids,
                TunnelStationRoles.withCachedSurface(accurate::cachedWorldSurfaceWg, TunnelStationRoles.originalGround(level)));
        if (portalFluid != null) {
            // 与普通净空共用拒绝类型，标明洞口来源以便绕行或保留相邻缺口。
            return ValidationResult.failure(RoadFluidClearance.REFUSAL, portalCollision(road, portalFluid));
        }

        // Task 2: reuse the sampler's shared chunk/column cache first and only
        // fetch the genuinely missing columns. Every later validate() call for
        // the same road (rerouted, gapped, fallback variants) then hits the
        // shared cache instead of resampling the whole footprint.
        Set<Long> known = accurate.cachedSamples(positions.values()).keySet();
        List<BlockPos> missing = new ArrayList<>();
        for (BlockPos position : positions.values()) {
            if (!known.contains(AccurateHeightSample.key(position.getX(), position.getZ()))) {
                missing.add(position);
            }
        }
        // Logging-only diagnostics: sampling-count summary per validate call.
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("【水域校验采样缓存和缺失列统计】 " + "RoadWeaver water validation sampling connection={}->{} totalColumns={} cachedColumns={} missingColumns={} backend={} refilled={}",
                    road.ownerA2dKey(), road.ownerB2dKey(),
                    positions.size(), known.size(), missing.size(),
                    accurate.backendName(), !missing.isEmpty());
        }
        if (!missing.isEmpty()) {
            accurate.samplePositions(missing);
        }
        Map<Long, AccurateHeightSample> samples = accurate.cachedSamples(positions.values());
        StreamsReflowingCompat.SamplingSession riverSession = streams == null
                ? StreamsReflowingCompat.openSession(level) : streams;
        int seaLevel = level.getSeaLevel();
        var columns = new ColumnSource() {
            @Override public WaterColumn sample(int x, int z) {
                return sample(x, Integer.MIN_VALUE, z);
            }

            @Override public WaterColumn sample(int x, int roadY, int z) {
                // 单列河流 API 失败也要用精采列验算，哨兵高度会错误放行低于水面的道路。
                var water = riverSession.confirmedSurfaceWater(x, z);
                var loaded = fluids.surfaceWater(x, roadY, z);
                if (loaded != null && (water == null || loaded.surfaceY() >= water.surfaceY())) {
                    return WaterColumn.wet(loaded.surfaceY(), loaded.bedY(), LOADED_SURFACE_WATER);
                }
                if (water != null) {
                    return WaterColumn.wet(water.surfaceY(), water.bedY(), water.lake() ? "streams_lake" : "streams_channel");
                }
                AccurateHeightSample sample = samples.get(AccurateHeightSample.key(x, z));
                if (sample == null) return WaterColumn.unavailable();
                return terrainWater(sample, cache.isWaterLike(level, x, z), seaLevel);
            }
        };
        return riverSession.withQueryBatch(() -> validate(road, config.tunnelClearHeight(), columns,
                (surface, inTunnel) -> fluids.isEmpty() ? null : RoadFluidClearance.firstHazard(
                fluids, surface, inTunnel ? config.tunnelClearHeight() : config.roadClearHeight())));
    }

    /** 缺口回退只需扫一次已加载流体，所有标记完成后再做常规整路水域终验。 */
    public static List<Collision> loadedHazardCollisions(ServerLevel level, RoadData road, TerrainSamplingCache cache) {
        var config = ConfigService.get();
        int clearRoad = config.roadClearHeight(), clearTunnel = config.tunnelClearHeight();
        var fluids = captureFluids(level, road, roadColumns(road).values(), false);
        if (fluids.isEmpty()) return List.of();
        var sampler = cache.getAccurateSampler(level);
        var ground = TunnelStationRoles.withCachedSurface(sampler::cachedWorldSurfaceWg, TunnelStationRoles.originalGround(level));
        var collisions = new ArrayList<Collision>();
        TunnelStationRoles.findLoadedBoreFluid(road, fluids, hit -> {
            collisions.add(boreCollision(road, hit));
            return false;
        });
        TunnelStationRoles.findLoadedPortalFluid(level, road, fluids, ground, hit -> {
            collisions.add(portalCollision(road, hit));
            return false;
        });
        var indices = stationIndices(road);
        boolean[] tunnel = spanMask(road, SpanType.TUNNEL, indices);
        boolean[] reuse = spanMask(road, SpanType.NETWORK_REUSE, indices);
        boolean[] gap = spanMask(road, SpanType.PROTECTED_GAP, indices);
        for (int station = 0; station < road.roadSegmentList().size(); station++) {
            if (reuse[station] || gap[station]) continue;
            var segment = road.roadSegmentList().get(station);
            if (segment == null || segment.positions() == null) continue;
            int targetY = road.targetY().get(station);
            for (var column : segment.positions()) {
                if (column == null) continue;
                var hazard = RoadFluidClearance.firstHazard(fluids, column.atY(targetY),
                        tunnel[station] ? clearTunnel : clearRoad);
                if (hazard != null) {
                    collisions.add(clearanceCollision(station, hazard, targetY, tunnel[station]));
                    break;
                }
            }
        }
        return List.copyOf(collisions);
    }

    private static LoadedRoadFluids captureFluids(ServerLevel level, RoadData road, Iterable<BlockPos> positions,
                                                 boolean surfaceWater) {
        var config = ConfigService.get();
        int clearRoad = config.roadClearHeight(), clearTunnel = config.tunnelClearHeight();
        boolean tunnels = road.spans().stream().anyMatch(span -> span.type() == SpanType.TUNNEL);
        int clearance = tunnels ? Math.max(clearTunnel, RoadTunnelBuilder.MAX_PORTAL_CLEAR_HEIGHT) : clearRoad;
        return LoadedRoadFluids.capture(level, positions, road.targetY(), Math.max(clearance, clearRoad), tunnels, surfaceWater,
                Math.max(clearRoad, clearTunnel));
    }

    private static Map<Long, BlockPos> roadColumns(RoadData road) {
        var columns = new LinkedHashMap<Long, BlockPos>();
        for (int i = 0; i < road.roadSegmentList().size(); i++) {
            var segment = road.roadSegmentList().get(i);
            if (segment == null || segment.positions() == null) continue;
            for (BlockPos column : segment.positions()) {
                if (column == null) continue;
                var planned = i < road.targetY().size() ? column.atY(road.targetY().get(i)) : column;
                columns.putIfAbsent(planned.asLong(), planned);
            }
        }
        return columns;
    }

    private static Collision portalCollision(RoadData road, TunnelStationRoles.PortalFluid hit) {
        return new Collision(hit.station(), hit.position(), road.targetY().get(hit.station()),
                Integer.MIN_VALUE, Integer.MIN_VALUE, SpanType.TUNNEL, "loaded_portal_excavation_fluid");
    }

    private static Collision boreCollision(RoadData road, TunnelStationRoles.BoreFluid hit) {
        return new Collision(hit.station(), hit.position(), road.targetY().get(hit.station()),
                Integer.MIN_VALUE, Integer.MIN_VALUE, SpanType.TUNNEL, "loaded_tunnel_shell_fluid");
    }

    private static Collision clearanceCollision(int station, BlockPos hit, int targetY, boolean tunnel) {
        return new Collision(station, hit, targetY, Integer.MIN_VALUE, Integer.MIN_VALUE,
                tunnel ? SpanType.TUNNEL : null, "loaded_non_water_fluid");
    }

    /** 涵洞与终验用同一采样口径，不能让后台规划请求实地区块。 */
    public static CulvertPlanner.Probe probe(ServerLevel level, TerrainSamplingCache cache,
                                             StreamsReflowingCompat.SamplingSession streams) {
        if (level == null || cache == null) {
            return (x, z) -> CulvertPlanner.Water.unavailable();
        }
        StreamsReflowingCompat.SamplingSession session = streams == null
                ? StreamsReflowingCompat.openSession(level) : streams;
        int seaLevel = level.getSeaLevel();
        AccurateHeightSampler accurate = cache.getAccurateSampler(level);
        return (x, z) -> {
            var water = session.confirmedSurfaceWater(x, z);
            if (water != null) return CulvertPlanner.Water.wet(water.surfaceY(), water.bedY());
            AccurateHeightSample sample = accurate.cachedSample(x, z);
            if (sample == null) {
                // 终验通常已经填好路宽缓存；缺列只补这个位置，仍然使用生成器采样。
                sample = accurate.samplePositions(List.of(new BlockPos(x, 0, z))).get(AccurateHeightSample.key(x, z));
            }
            if (sample == null) return CulvertPlanner.Water.unavailable();
            WaterColumn column = terrainWater(sample, cache.isWaterLike(level, x, z), seaLevel);
            return column.water() ? CulvertPlanner.Water.wet(column.waterSurfaceY(), column.bedY())
                    : CulvertPlanner.Water.dry();
        };
    }

    /** 改线和抬跨使用已加载实块水面，未知列继续交给普通规划取样。 */
    public static CulvertPlanner.Probe loadedWaterProbe(ServerLevel level, RoadData road) {
        var fluids = captureFluids(level, road, roadColumns(road).values(), true);
        return new CulvertPlanner.Probe() {
            @Override public CulvertPlanner.Water at(int x, int z) {
                return at(x, Integer.MIN_VALUE, z);
            }

            @Override public CulvertPlanner.Water at(int x, int roadY, int z) {
                var wet = fluids.surfaceWater(x, roadY, z);
                return wet == null ? CulvertPlanner.Water.unavailable() : CulvertPlanner.Water.wet(wet.surfaceY(), wet.bedY());
            }
        };
    }

    // 新启用的地形塑形也按同一套原生水面判据复验。
    static WaterColumn terrainWater(AccurateHeightSample sample, boolean waterBiome, int seaLevel) {
        int surface = sample.worldSurfaceWg(), bed = sample.oceanFloorWg();
        if (!SurfaceWaterClassifier.isWaterColumn(surface, bed, waterBiome, seaLevel)) return WaterColumn.dry();
        return WaterColumn.wet(SurfaceWaterClassifier.waterSurfaceY(surface, bed, waterBiome, seaLevel, true),
                bed, "terrain_heightmap");
    }

    static ValidationResult validate(RoadData road, int tunnelClearHeight, ColumnSource columns) {
        return validate(road, tunnelClearHeight, columns, (surface, tunnel) -> null);
    }

    private static ValidationResult validate(RoadData road, int tunnelClearHeight, ColumnSource columns,
            java.util.function.BiFunction<BlockPos, Boolean, BlockPos> hazards) {
        if (road == null || columns == null || road.roadSegmentList() == null || road.targetY() == null
                || road.roadSegmentList().size() != road.targetY().size()) {
            return ValidationResult.failure("invalid_road", new Collision(
                    -1, null, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, null, "invalid_road"));
        }
        int size = road.roadSegmentList().size();
        // 共用一次站索引。桥、隧、缺口在同一 X/Z 的不同路层上不能互相覆盖。
        var indices = stationIndices(road);
        boolean[] bridge = spanMask(road, SpanType.BRIDGE, indices);
        boolean[] crossing = spanMask(road, SpanType.ROAD_CROSSING, indices);
        boolean[] tunnel = spanMask(road, SpanType.TUNNEL, indices);
        // A culvert is a dry deck over open water: the bed is left alone, so the station is legal even
        // though its surface is above the water rather than inside it.
        boolean[] culvert = spanMask(road, SpanType.CULVERT, indices);
        boolean[] reused = spanMask(road, SpanType.NETWORK_REUSE, indices);
        boolean[] protectedGap = spanMask(road, SpanType.PROTECTED_GAP, indices);
        // Counted while scanning: when this validation fails, "how much water did this road actually
        // touch" is the first thing the next investigation needs, and a single collision point cannot
        // say whether the route clips one puddle or runs down a river.
        int checkedColumns = 0;
        int wetColumns = 0;
        for (int index = 0; index < size; index++) {
            if (reused[index] || protectedGap[index]) continue;
            RoadSegmentPlacement segment = road.roadSegmentList().get(index);
            if (segment == null || segment.positions() == null) continue;
            int targetY = road.targetY().get(index);
            for (BlockPos position : segment.positions()) {
                if (position == null) continue;
                // 岩浆使用独立拒绝原因，不能当作普通水面交给桥涵处理。
                BlockPos hazard = hazards.apply(position.atY(targetY), tunnel[index]);
                if (hazard != null) {
                    return ValidationResult.failure(RoadFluidClearance.REFUSAL,
                            clearanceCollision(index, hazard, targetY, tunnel[index]));
                }
                WaterColumn column = columns.sample(position.getX(), targetY, position.getZ());
                checkedColumns++;
                if (column == null || !column.available()) {
                    return ValidationResult.failure("sample_unavailable",
                            new Collision(index, position, targetY, Integer.MIN_VALUE,
                                    Integer.MIN_VALUE, null, "sample_unavailable"));
                }
                if (!column.water()) continue;
                boolean observed = LOADED_SURFACE_WATER.equals(column.source());
                if (bridge[index] && !observed) continue;
                // 短跨用目标路面直接铺；只有跨度标签而甲板仍贴水，会在施工时盖住过水口。
                int requiredY = (crossing[index] || culvert[index] || observed || column.source().startsWith("streams_"))
                        ? column.waterSurfaceY() + CulvertPlanner.DECK_ABOVE_WATER : column.waterSurfaceY();
                if (targetY >= requiredY) continue;
                wetColumns++;
                // A tunnel whose roof exactly meets the sampled riverbed is
                // still below the water column.  Treat equality as safe so
                // a one-block quantization difference cannot reject an
                // otherwise valid underwater crossing.
                if (tunnel[index] && targetY + Math.max(1, tunnelClearHeight) <= column.bedY()) continue;
                SpanType active = bridge[index] ? SpanType.BRIDGE : tunnel[index] ? SpanType.TUNNEL
                        : culvert[index] ? SpanType.CULVERT : crossing[index] ? SpanType.ROAD_CROSSING : null;
                String spanAt = bridge[index] ? "BRIDGE"
                        : crossing[index] ? "ROAD_CROSSING"
                        : tunnel[index] ? "TUNNEL"
                        : reused[index] ? "NETWORK_REUSE"
                        : protectedGap[index] ? "PROTECTED_GAP" : "ordinary";
                LOGGER.warn("【普通施工列入水，水域校验失败】 " + "RoadWeaver water validation failed road={}->{} segment={} station={} pos={} reason=ordinary_construction_in_water "
                                + "targetY={} waterSurfaceY={} bedY={} source={} span={} wetColumns={} checkedColumns={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), index,
                        position.getX() + "," + position.getZ(), position,
                        targetY, column.waterSurfaceY(), column.bedY(), column.source(), spanAt,
                        wetColumns, checkedColumns);
                return ValidationResult.failure("ordinary_construction_in_water",
                        new Collision(index, position, targetY,
                                column.waterSurfaceY(), column.bedY(), active, column.source()));
            }
        }
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("【水域校验通过，短跨与涵洞净空已核实】 " + "RoadWeaver water validation passed road={}->{} stations={} checkedColumns={} "
                            + "wetColumns={} (templateBridgeExempt=true)",
                    road.ownerA2dKey(), road.ownerB2dKey(), size, checkedColumns, wetColumns);
        }
        return ValidationResult.success();
    }

    /** 无法桥接的孤立水冲突保留明确不施工站，其他可用站不因一列失败被整路丢弃。
 *
     * Keep a route when one water column cannot be represented by a bridge or
     * direct crossing. The marked station is intentionally left unbuilt; all
     * other stations remain ordinary road construction.
     */
    public static RoadData retainProtectedGapAt(RoadData road, int index) {
        if (road == null || road.roadSegmentList() == null
                || index < 0 || index >= road.roadSegmentList().size()) return null;
        BlockPos point = road.roadSegmentList().get(index).middlePos();
        if (point == null) return null;
        List<RoadSpan> spans = new java.util.ArrayList<>(road.spans() == null
                ? List.of() : road.spans());
        boolean exists = spans.stream().anyMatch(span -> span != null
                && span.type() == SpanType.PROTECTED_GAP
                && point.equals(span.start()) && point.equals(span.end()));
        if (!exists) spans.add(new RoadSpan(point, point, SpanType.PROTECTED_GAP));
        return new RoadData(road.width(), road.roadType(), road.materials(),
                road.slabMaterials(), road.roadSegmentList(), List.copyOf(spans),
                road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    /**
     * 0.8.322：一轮兜底最多补几个保护缺口。
     *
     * <p>真机 20260909 15.21：一条 2000+ 站的路因为**两个** 1 格宽水洼（segment 617 与 619，
     * 路面比河床低 1 格、且没有 span 覆盖）被整条拒收。旧兜底只标第一个碰撞点，标完第二次
     * 校验仍在第二格失败，于是放弃整条路。</p>
     */
    public static final int MAX_PROTECTED_GAP_FALLBACK = 4;

    /** 保护缺口兜底用的水校验入口（便于在循环里反复校验）。 */
    @FunctionalInterface
    public interface WaterValidation {
        ValidationResult validate(RoadData road);
    }

    /**
     * 0.8.322：把"标保护缺口"的兜底改成可迭代——循环标记碰撞站，直到水校验通过
     * （最多 {@value #MAX_PROTECTED_GAP_FALLBACK} 格）。任何一步不满足（原因不是
     * {@code ordinary_construction_in_water}、没有碰撞点、标记后结构校验不过、
     * 循环结束仍不安全）就返回 {@code null}，调用方照旧拒收整条路。
     *
     * <p>只影响"本来就要被丢掉"的路，代价是被标记的那几格不铺路。</p>
     */
    public static RoadData retainProtectedGaps(RoadData road, int maxGaps, WaterValidation validation) {
        if (road == null || validation == null) return null;
        RoadData current = road;
        int marked = 0;
        int limit = Math.max(1, maxGaps);
        while (marked < limit) {
            ValidationResult result = validation.validate(current);
            if (result == null || result.safe()) break;
            if (!"ordinary_construction_in_water".equals(result.reason())) break;
            Collision collision = result.collision();
            if (collision == null) break;
            RoadData gapped = retainProtectedGapAt(current, collision.segmentIndex());
            if (gapped == null || gapped == current) break;
            if (!RoadDataValidator.validateFinalRoad(gapped).valid()) break;
            current = gapped;
            marked++;
        }
        if (marked == 0 || current == road) return null;
        ValidationResult finalResult = validation.validate(current);
        return finalResult != null && finalResult.safe() ? current : null;
    }

    private static RoadSpanStationIndex stationIndices(RoadData road) {
        var indices = new RoadSpanStationIndex();
        if (!road.spans().isEmpty()) {
            for (int i = 0; i < road.roadSegmentList().size(); i++) {
                var segment = road.roadSegmentList().get(i);
                if (segment != null) indices.add(segment.middlePos(), i);
            }
        }
        return indices;
    }

    private static boolean[] spanMask(RoadData road, SpanType type, RoadSpanStationIndex indices) {
        boolean[] mask = new boolean[road.roadSegmentList().size()];
        for (RoadSpan span : road.spans()) {
            if (span == null || span.type() != type || span.start() == null || span.end() == null) continue;
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start == null || end == null) continue;
            for (int index = Math.min(start, end); index <= Math.max(start, end); index++) {
                mask[index] = true;
            }
        }
        return mask;
    }

    @FunctionalInterface
    interface ColumnSource {
        WaterColumn sample(int x, int z);

        default WaterColumn sample(int x, int roadY, int z) {
            return sample(x, z);
        }
    }

    record WaterColumn(boolean available, boolean water, int waterSurfaceY, int bedY, String source) {
        static WaterColumn unavailable() {
            return new WaterColumn(false, false, Integer.MIN_VALUE, Integer.MIN_VALUE, "unavailable");
        }

        static WaterColumn dry() {
            return new WaterColumn(true, false, Integer.MIN_VALUE, Integer.MIN_VALUE, "dry");
        }

        static WaterColumn wet(int waterSurfaceY, int bedY) {
            return wet(waterSurfaceY, bedY, "test_or_external");
        }

        static WaterColumn wet(int waterSurfaceY, int bedY, String source) {
            return new WaterColumn(true, true, waterSurfaceY, bedY,
                    source == null || source.isBlank() ? "unknown" : source);
        }
    }

    public record Collision(int segmentIndex,
                            BlockPos position,
                            int targetY,
                            int waterSurfaceY,
                            int bedY,
                            SpanType activeSpan,
                            String source) {
    }

    public record ValidationResult(boolean safe, String reason, Collision collision) {
        public static ValidationResult success() {
            return new ValidationResult(true, "ok", null);
        }

        static ValidationResult failure(String reason, Collision collision) {
            return new ValidationResult(false, reason, collision);
        }
    }

}
