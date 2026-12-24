/* 文件职责：校验最终道路与地表水、实测流体及岩浆的施工净空，保留干谷跨越语义。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import net.shiroha233.roadweaver.util.RouteFailureScope;
import net.shiroha233.roadweaver.util.TaskFailures;
import net.shiroha233.roadweaver.runtime.ConnectionRecoveryBudget;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.SurfaceWaterClassifier;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import net.shiroha233.roadweaver.pathlogic.construction.LoadedRoadFluids;
import net.shiroha233.roadweaver.pathlogic.construction.RoadFluidClearance;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles;

/** 最终水校验阻止普通路面落在表面水中，跨越仍由独立物理跨度处理。 */
public final class FinalRoadWaterValidator {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    public static final String LOADED_SURFACE_WATER = "loaded_surface_water";

    private FinalRoadWaterValidator() {
    }

    /**
     * 计时覆盖这一次完整的水域校验，包括输入检查、流体读取、缺列补采与路幅扫描。
     * 提前返回或抛出异常时也在退出前记录耗时。改线和缺口尝试可多次进入本方法，
     * {@code waterValidationMs} 汇总各次耗时。只接受列数据的内部重载不另行计时。
     */
    public static ValidationResult validate(ServerLevel level,
                                            RoadData road,
                                            TerrainSamplingCache cache,
                                            StreamsReflowingCompat.SamplingSession streams) {
        return validate(level, road, cache, streams, null);
    }

    private static ValidationResult validate(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams, RecoveryScan recovery) {
        SamplingTelemetry.reportRoadTaskOperation("road_water_fluid_scan");
        long startedAt = System.nanoTime();
        try {
            return validateImpl(level, road, cache, streams, recovery);
        } finally {
            net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats
                    .recordWaterValidation(System.nanoTime() - startedAt);
        }
    }

    private static ValidationResult validateImpl(ServerLevel level,
                                            RoadData road,
                                            TerrainSamplingCache cache,
                                            StreamsReflowingCompat.SamplingSession streams,
                                            RecoveryScan recovery) {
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
        var config = ConfigService.captureRouteSettings();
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

        // 批采按平面列复用缓存并补缺，直接持有结果，避免邻路淘汰共享缓存后丢失已采高度。
        SamplingTelemetry.reportRoadTaskOperation("road_water_terrain");
        SamplingTelemetry.reportRoadTaskWaiting("final_water_terrain_columns");
        Map<Long, AccurateHeightSample> samples;
        try {
            samples = cache.sampleValidationColumns(level, positions.values(), missing -> {}).samples();
        } catch (RuntimeException | Error failure) {
            SamplingTelemetry.reportRoadTaskOperation("road_water_terrain_failed");
            throw failure;
        }
        SamplingTelemetry.reportRoadTaskOperation("road_water_scan");
        StreamsReflowingCompat.SamplingSession riverSession = streams == null
                ? StreamsReflowingCompat.openSession(level) : streams;
        int seaLevel = level.getSeaLevel();
        var columns = new ColumnSource() {
            private int scanned;
            @Override public WaterColumn sample(int x, int z) {
                return sample(x, Integer.MIN_VALUE, z);
            }

            @Override public WaterColumn sample(int x, int roadY, int z) {
                if ((++scanned & 255) == 0) {
                    SamplingTelemetry.reportRoadTaskOperation("road_water_scan");
                }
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
        return riverSession.withQueryBatch(() -> validate(road, config.tunnelClearHeight(), config.bridgeDeckClearance(), columns,
                (surface, inTunnel) -> fluids.isEmpty() ? null : RoadFluidClearance.firstHazard(
                fluids, surface, inTunnel ? config.tunnelClearHeight() : config.roadClearHeight()), recovery));
    }

    /** 缺口回退只需扫一次已加载流体，所有标记完成后再做常规整路水域终验。 */
    public static List<Collision> loadedHazardCollisions(ServerLevel level, RoadData road, TerrainSamplingCache cache) {
        var config = ConfigService.routeSettings();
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
        var config = ConfigService.routeSettings();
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

    // 从精采列恢复原生水面，供地形塑形后的候选复验。
    static WaterColumn terrainWater(AccurateHeightSample sample, boolean waterBiome, int seaLevel) {
        int surface = sample.worldSurfaceWg(), bed = sample.oceanFloorWg();
        if (!SurfaceWaterClassifier.isWaterColumn(surface, bed, waterBiome, seaLevel)) return WaterColumn.dry();
        return WaterColumn.wet(SurfaceWaterClassifier.waterSurfaceY(surface, bed, waterBiome, seaLevel, true),
                bed, "terrain_heightmap");
    }

    static ValidationResult validate(RoadData road, int tunnelClearHeight, ColumnSource columns) {
        return validate(road, tunnelClearHeight, ConfigService.routeSettings().bridgeDeckClearance(), columns);
    }

    static ValidationResult validate(RoadData road, int tunnelClearHeight, int bridgeClearance, ColumnSource columns) {
        return validate(road, tunnelClearHeight, bridgeClearance, columns, (surface, tunnel) -> null);
    }

    private static ValidationResult validate(RoadData road, int tunnelClearHeight, int bridgeClearance, ColumnSource columns,
            java.util.function.BiFunction<BlockPos, Boolean, BlockPos> hazards) {
        return validate(road, tunnelClearHeight, bridgeClearance, columns, hazards, null);
    }

    private static ValidationResult validate(RoadData road, int tunnelClearHeight, int bridgeClearance, ColumnSource columns,
            java.util.function.BiFunction<BlockPos, Boolean, BlockPos> hazards, RecoveryScan recovery) {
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
        // 涵洞保持开放河床，干燥路面位于水上仍是合法跨越。

        boolean[] culvert = spanMask(road, SpanType.CULVERT, indices);
        boolean[] reused = spanMask(road, SpanType.NETWORK_REUSE, indices);
        boolean[] protectedGap = spanMask(road, SpanType.PROTECTED_GAP, indices);
        // 普通终验返回首个冲突；恢复扫描保留逐站原因，危险流体仍优先交给专用恢复。

        int checkedColumns = 0;
        int wetColumns = 0;
        ValidationResult firstFailure = null;
        for (int index = 0; index < size; index++) {
            if (recovery != null) {
                TaskFailures.throwIfInterrupted();
                if (!ConnectionRecoveryBudget.hasTime()) {
                    recovery.complete = false;
                    break;
                }
                recovery.stations++;
            }
            if (reused[index] || protectedGap[index]) continue;
            RoadSegmentPlacement segment = road.roadSegmentList().get(index);
            if (segment == null || segment.positions() == null) continue;
            int targetY = road.targetY().get(index);
            ValidationResult stationFailure = null;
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
                if (recovery != null) recovery.columns++;
                if (column == null || !column.available()) {
                    RouteFailureScope.note(
                            RouteFailureScope.Reason.MISSING_INPUT);
                    var missing = ValidationResult.failure("sample_unavailable",
                            new Collision(index, position, targetY, Integer.MIN_VALUE,
                                    Integer.MIN_VALUE, null, "sample_unavailable"));
                    if (recovery == null) return missing;
                    recovery.missingColumns++;
                    if (stationFailure == null) stationFailure = missing;
                    continue;
                }
                if (!column.water()) continue;
                boolean observed = LOADED_SURFACE_WATER.equals(column.source());
                // 水中桥廊可交给玻璃封护，埋在河床下的路面必须保留为隧道。
                if (bridge[index] && !observed && targetY > column.bedY()) continue;
                // 短跨用目标路面直接铺；只有跨度标签而甲板仍贴水，会在施工时盖住过水口。
                int clearance = bridge[index] ? Math.max(1, bridgeClearance)
                        : RoadConstants.SHALLOW_WATER_DECK_CLEARANCE;
                int requiredY = column.waterSurfaceY() + clearance;
                if (targetY >= requiredY) continue;
                wetColumns++;
                // 高度图河床是首个水格，实体顶板必须严格位于其下方。

                if (tunnel[index] && net.shiroha233.roadweaver.pathfinding.SpanConflictResolver.tunnelFitsBelowWaterBed(
                        targetY, tunnelClearHeight, column.bedY())) continue;
                SpanType active = bridge[index] ? SpanType.BRIDGE : tunnel[index] ? SpanType.TUNNEL
                        : culvert[index] ? SpanType.CULVERT : crossing[index] ? SpanType.ROAD_CROSSING : null;
                String spanAt = bridge[index] ? "BRIDGE"
                        : crossing[index] ? "ROAD_CROSSING"
                        : tunnel[index] ? "TUNNEL"
                        : reused[index] ? "NETWORK_REUSE"
                        : protectedGap[index] ? "PROTECTED_GAP" : "ordinary";
                if (recovery == null) LOGGER.warn("【普通施工列入水，水域校验失败】 " + "RoadWeaver water validation failed road={}->{} segment={} station={} pos={} reason=ordinary_construction_in_water "
                                + "targetY={} waterSurfaceY={} bedY={} source={} span={} wetColumns={} checkedColumns={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), index,
                        position.getX() + "," + position.getZ(), position,
                        targetY, column.waterSurfaceY(), column.bedY(), column.source(), spanAt,
                        wetColumns, checkedColumns);
                var wet = ValidationResult.failure("ordinary_construction_in_water",
                        new Collision(index, position, targetY,
                                column.waterSurfaceY(), column.bedY(), active, column.source()));
                if (recovery == null) return wet;
                recovery.wetColumns++;
                if (stationFailure == null) stationFailure = wet;
            }
            if (stationFailure != null) {
                // 整站扫描完再登记。路肩另一列的危险流体必须先交给专用恢复，不能被普通水缺口隐去。
                recovery.collisions.add(stationFailure.collision());
                if (firstFailure == null) firstFailure = stationFailure;
            }
        }
        if (firstFailure != null) return firstFailure;
        if (recovery == null && LOGGER.isDebugEnabled()) {
            LOGGER.debug("【水域校验通过，短跨与涵洞净空已核实】 " + "RoadWeaver water validation passed road={}->{} stations={} checkedColumns={} "
                            + "wetColumns={} (templateBridgeExempt=true)",
                    road.ownerA2dKey(), road.ownerB2dKey(), size, checkedColumns, wetColumns);
        }
        return ValidationResult.success();
    }

    /** 无法桥接的孤立水冲突保留明确不施工站，其他可用站不因一列失败被整路丢弃。 */
    public static RoadData retainProtectedGapAt(RoadData road, int index) {
        if (road == null || road.roadSegmentList() == null
                || index < 0 || index >= road.roadSegmentList().size()) return null;
        BlockPos point = road.roadSegmentList().get(index).middlePos();
        if (point == null) return null;
        if (spanMask(road, SpanType.PROTECTED_GAP, stationIndices(road))[index]) return road;
        return withProtectedGapAt(road, point);
    }

    private static RoadData withProtectedGapAt(RoadData road, BlockPos point) {
        List<RoadSpan> spans = new java.util.ArrayList<>(road.spans() == null
                ? List.of() : road.spans());
        spans.add(new RoadSpan(point, point, SpanType.PROTECTED_GAP, "fluid"));
        return new RoadData(road.width(), road.roadType(), road.materials(),
                road.slabMaterials(), road.roadSegmentList(), List.copyOf(spans),
                road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 普通涉水与单列缺采样都可以局部留缺口，危险流体和无效道路仍拒绝。 */
    public static boolean canRetainProtectedGap(ValidationResult result) {
        return result != null && ("ordinary_construction_in_water".equals(result.reason())
                || "sample_unavailable".equals(result.reason()));
    }

    /** 保护缺口兜底用的水校验入口（便于在循环里反复校验）。 */
    @FunctionalInterface
    public interface WaterValidation {
        ValidationResult validate(RoadData road);
    }

    /** 批量恢复产生的候选及其末次完整水域复验结果，混合流体可继续交由编排层处理。 */
    public record GapRecovery(RoadData road, ValidationResult validation) {}

    private static final class RecoveryScan {
        private final List<Collision> collisions = new ArrayList<>();
        private int stations;
        private int columns;
        private int wetColumns;
        private int missingColumns;
        private boolean complete = true;
    }

    /** 正式世界入口一次收集普通水和缺采样站，连续站合并成范围，最后完整复验剩余道路。 */
    public static RoadData retainProtectedGaps(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams) {
        var recovered = recoverProtectedGaps(level, road, cache, streams);
        return recovered != null && recovered.validation().safe() ? recovered.road() : null;
    }

    /**
     * 只改变保护缺口跨度，同一轮共用精采和已加载流体快照。
     * 洞壳、洞口和普通路幅的危险流体沿既有优先级返回，已经确认的普通水进展可交给下一阶段。
     */
    public static GapRecovery recoverProtectedGaps(ServerLevel level, RoadData road, TerrainSamplingCache cache,
            StreamsReflowingCompat.SamplingSession streams) {
        TaskFailures.throwIfInterrupted();
        if (road == null || road.roadSegmentList() == null || !ConnectionRecoveryBudget.hasTime()) return null;
        int size = road.roadSegmentList().size();
        boolean[] gaps = spanMask(road, SpanType.PROTECTED_GAP, stationIndices(road));
        int existing = 0;
        for (boolean gap : gaps) if (gap) existing++;
        if (existing == size) return null;
        var recovery = new RecoveryScan();
        var scanned = validate(level, road, cache, streams, recovery);
        if (recovery.collisions.isEmpty()) {
            // 同站另一侧可能先遇到岩浆，沿用这次真实拒因，让编排层接着处理危险流体。
            return recovery.complete ? new GapRecovery(road, scanned) : null;
        }
        TaskFailures.throwIfInterrupted();
        if (existing + recovery.collisions.size() >= size) {
            LOGGER.info("【水域缺口将覆盖整路，保留失败结果】 [ROAD-WATER-GAP-BATCH] owners={}->{} scannedStations={} checkedColumns={} wetColumns={} missingColumns={} newGapStations={} finalSafe=false finalReason=all_stations_gapped",
                    road.ownerA2dKey(), road.ownerB2dKey(), recovery.stations, recovery.columns,
                    recovery.wetColumns, recovery.missingColumns, recovery.collisions.size());
            return null;
        }
        var spans = new ArrayList<>(road.spans());
        int ranges = 0;
        for (int at = 0; at < recovery.collisions.size();) {
            int first = recovery.collisions.get(at).segmentIndex();
            int last = first;
            while (++at < recovery.collisions.size() && recovery.collisions.get(at).segmentIndex() == last + 1) last++;
            spans.add(new RoadSpan(road.roadSegmentList().get(first).middlePos(),
                    road.roadSegmentList().get(last).middlePos(), SpanType.PROTECTED_GAP, "fluid"));
            ranges++;
        }
        var candidate = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), List.copyOf(spans), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        var geometry = RoadDataValidator.validateFinalRoad(candidate);
        if (!geometry.valid()) return null;
        TaskFailures.throwIfInterrupted();
        var checked = validate(level, candidate, cache, streams);
        var first = recovery.collisions.getFirst();
        LOGGER.info("【水域缺口批量恢复】 [ROAD-WATER-GAP-BATCH] owners={}->{} scannedStations={} checkedColumns={} wetColumns={} missingColumns={} newGapStations={} newGapRanges={} scanComplete={} scanReason={} firstStation={} firstSource={} finalSafe={} finalReason={}",
                road.ownerA2dKey(), road.ownerB2dKey(), recovery.stations, recovery.columns,
                recovery.wetColumns, recovery.missingColumns, recovery.collisions.size(), ranges, recovery.complete, scanned.reason(),
                first.segmentIndex(), first.source(), checked.safe(), checked.reason());
        return new GapRecovery(candidate, checked);
    }

    /** 默认按实际站数限制恢复，每站最多新增一次缺口。 */
    public static RoadData retainProtectedGaps(RoadData road, WaterValidation validation) {
        return road == null ? null : retainProtectedGaps(road, road.roadSegmentList().size(), validation);
    }

    /** 显式额度调用仍要求剩余道路完整通过水域校验，部分进展由独立入口交回编排层。 */
    public static RoadData retainProtectedGaps(RoadData road, int maxGaps, WaterValidation validation) {
        RoadData current = retainProtectedGapProgress(road, maxGaps, validation);
        if (current == null) return null;
        ValidationResult finalResult = validation.validate(current);
        return finalResult != null && finalResult.safe() ? current : null;
    }

    /**
     * 只隔离已确认的普通涉水或缺采样站。遇到另一类流体时交回局部进展，供后续恢复继续使用。
     * 站数、连接剩余预算、已有缺口与无进展检查共同保证有限结束，全部停铺不能成为成功候选。
     */
    public static RoadData retainProtectedGapProgress(RoadData road, int maxGaps, WaterValidation validation) {
        if (road == null || validation == null) return null;
        RoadData current = road;
        int marked = 0;
        int size = road.roadSegmentList().size();
        boolean[] gaps = spanMask(road, SpanType.PROTECTED_GAP, stationIndices(road));
        int gapCount = 0;
        for (boolean gap : gaps) if (gap) gapCount++;
        if (gapCount == size) return null;
        int limit = Math.min(size, Math.max(1, maxGaps));
        while (marked < limit && ConnectionRecoveryBudget.hasTime()) {
            TaskFailures.throwIfInterrupted();
            ValidationResult result = validation.validate(current);
            if (result == null) break;
            if (result.safe()) return current;
            if (!canRetainProtectedGap(result)) break;
            Collision collision = result.collision();
            if (collision == null) break;
            int at = collision.segmentIndex();
            if (at < 0 || at >= size || gaps[at] || gapCount + 1 == size) break;
            BlockPos point = current.roadSegmentList().get(at).middlePos();
            if (point == null) break;
            RoadData gapped = withProtectedGapAt(current, point);
            if (!RoadDataValidator.validateFinalRoad(gapped).valid()) break;
            gaps[at] = true;
            gapCount++;
            current = gapped;
            marked++;
        }
        if (marked == 0 || current == road) return null;
        return current;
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
