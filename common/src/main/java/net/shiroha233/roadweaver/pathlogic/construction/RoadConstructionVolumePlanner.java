/* 文件职责：结合本次地形与模板输入，枚举最终道路可能改写的方块列及高度区间。 */
package net.shiroha233.roadweaver.pathlogic.construction;
import net.shiroha233.roadweaver.core.model.CoordKeys;


import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSection;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionFootprint;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionVolumes;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelBuildSettings;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelPlan;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.compat.SanctuaryRoadGuard;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeConstructionWater;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeRangeCalculator;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.util.Line;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

/** 统一枚举最终道路可能修改的列，供保护与施工体积校验共用。 */
public final class RoadConstructionVolumePlanner {
    private RoadConstructionVolumePlanner() {
    }

    public enum Kind {
        ROAD,
        ROAD_FALLING_CAP,
        TUNNEL,
        TUNNEL_PORTAL,
        TUNNEL_JUNCTION,
        TUNNEL_FALLING_CAP,
        BRIDGE_DECK,
        BRIDGE_HEADROOM,
        BRIDGE_FALLING_CAP,
        BRIDGE_TEMPLATE,
        BRIDGE_GLASS,
        BRIDGE_SUPPORT,
        BRIDGE_PIER
    }

    /** 普通路的村口净空从该列实际铺面上方起算，其他工程体积检查完整高度带。 */
    public record ColumnVolume(int segmentIndex, Kind kind, int x, int z, int minY, int maxY, int villageMinY) {
        public ColumnVolume(int segmentIndex, Kind kind, int x, int z, int minY, int maxY) {
            this(segmentIndex, kind, x, z, minY, maxY, Math.min(minY, maxY));
        }

        public ColumnVolume {
            if (minY > maxY) {
                int swap = minY;
                minY = maxY;
                maxY = swap;
            }
        }

        public BlockPos representativePos() {
            return new BlockPos(x, minY, z);
        }
    }

    @FunctionalInterface
    public interface VolumeVisitor {
        /** 访问者返回false立即停止，避免已找到冲突后仍遍历全路。 */
        boolean visit(ColumnVolume volume);

        /** 留缺口时，本站首个命中已经决定停铺和原因。其他访问者仍枚举完整断面。 */
        default boolean needsConditionalVolumes(int segmentIndex) { return true; }
    }

    @FunctionalInterface
    public interface TerrainHeight {
        int sample(int x, int z);
    }

    @FunctionalInterface
    public interface WatercourseLookup {
        boolean isWatercourse(int x, int z);
    }

    @FunctionalInterface
    public interface TemplateBridgeProvider {
        TemplateBridgePlan plan(BridgeStation station);
    }

    /** 仅原生投影及空模板保证所有模板列落在 ProjectionBounds 内。外部提供者仍完整枚举。 */
    @FunctionalInterface
    interface ProjectedTemplates extends TemplateBridgeProvider {}

    public record TemplateBridgePlan(List<BlockPos> blocks, boolean centerChunkHandles) {
        public TemplateBridgePlan {
            blocks = blocks == null || blocks.isEmpty() ? List.of() : List.copyOf(blocks);
        }

        public static TemplateBridgePlan none() {
            return new TemplateBridgePlan(List.of(), false);
        }
    }

    public record BridgeStation(Line line,
                                RoadSegmentPlacement segment,
                                BlockPos middle,
                                BlockPos previous,
                                int deckY,
                                boolean landing) {
    }

    public record Context(ModConfig config,
                          TerrainHeight terrain,
                          TerrainHeight foundation,
                          WatercourseLookup watercourse,
                          TemplateBridgeProvider templateBridgeProvider,
                          ServerLevel level,
                          TunnelStationRoles.Ground originalTunnelGround,
                          TunnelConstructionVolumes.BlockLookup blockAt,
                          SanctuaryRoadGuard sanctuaries) {
        private static final TunnelConstructionVolumes.BlockLookup HEIGHT_ONLY_BLOCKS =
                position -> Blocks.STONE.defaultBlockState();

        public Context(ModConfig config,
                       TerrainHeight terrain,
                       WatercourseLookup watercourse,
                       TemplateBridgeProvider templateBridgeProvider) {
            this(config, terrain, terrain, watercourse, templateBridgeProvider, null, null, null);
        }

        public Context(ModConfig config, TerrainHeight terrain, TerrainHeight foundation,
                       WatercourseLookup watercourse, TemplateBridgeProvider templateBridgeProvider) {
            this(config, terrain, foundation, watercourse, templateBridgeProvider, null, null, null);
        }

        public Context(ModConfig config, TerrainHeight terrain, TerrainHeight foundation,
                       WatercourseLookup watercourse, TemplateBridgeProvider templateBridgeProvider, ServerLevel level) {
            this(config, terrain, foundation, watercourse, templateBridgeProvider, level, null, null);
        }

        public Context(ModConfig config, TerrainHeight terrain, TerrainHeight foundation,
                       WatercourseLookup watercourse, TemplateBridgeProvider templateBridgeProvider, ServerLevel level,
                       TunnelStationRoles.Ground originalTunnelGround) {
            this(config, terrain, foundation, watercourse, templateBridgeProvider, level, originalTunnelGround, null);
        }

        public Context(ModConfig config, TerrainHeight terrain, TerrainHeight foundation,
                       WatercourseLookup watercourse, TemplateBridgeProvider templateBridgeProvider, ServerLevel level,
                       TunnelStationRoles.Ground originalTunnelGround, TunnelConstructionVolumes.BlockLookup blockAt) {
            this(config, terrain, foundation, watercourse, templateBridgeProvider, level, originalTunnelGround, blockAt,
                    SanctuaryRoadGuard.forLevel(level));
        }

        public Context {
            // 世界入口传入本轮配置快照。这里只补缺省输入，校正配置应由创建快照的一侧完成。
            config = config == null ? new ModConfig() : config;
            terrain = terrain == null ? (x, z) -> 64 : terrain;
            foundation = foundation == null ? terrain : foundation;
            watercourse = watercourse == null ? (x, z) -> false : watercourse;
            templateBridgeProvider = templateBridgeProvider == null
                    ? (ProjectedTemplates) station -> TemplateBridgePlan.none() : templateBridgeProvider;
            // 旧的纯高度夹具保持干燥几何语义，真实世界入口始终提供受候选精采范围约束的方块读取。
            blockAt = blockAt == null ? HEIGHT_ONLY_BLOCKS : blockAt;
            java.util.Objects.requireNonNull(sanctuaries);
        }

        /** 建筑索引只覆盖已解码结构，快照巨构在所有高度独立参与桥隧粗筛。 */
        boolean mayIntersect(PlanningSnapshot snapshot, BlockPos column, int minY, int maxY) {
            return sanctuaries.contains(column.getX(), column.getZ())
                    || snapshot.mayIntersectConstruction(column, minY, maxY);
        }

        /** 纯高度输入的默认岩石只用于几何推导，不能据此证明某层天然岩盖实际存在。 */
        public boolean hasBlockEvidence() {
            return blockAt != HEIGHT_ONLY_BLOCKS;
        }

        public static Context forWorld(ServerLevel level,
                                       AccurateHeightSampler sampler,
                                       StreamsReflowingCompat.SamplingSession streams,
                                       Map<Long, AccurateHeightSample> prefetched) {
            return forWorld(level, sampler, streams, prefetched, null);
        }

        public static Context forWorld(ServerLevel level, AccurateHeightSampler sampler,
                                       StreamsReflowingCompat.SamplingSession streams,
                                       Map<Long, AccurateHeightSample> prefetched, PlanningSnapshot snapshot) {
            var config = ConfigService.captureRouteSettings();
            var samples = new ExactColumnReads(prefetched, sampler::cachedSample);
            var saved = SavedRoadChunks.readMissingColumns(level, prefetched.keySet());
            TerrainHeight actualGround = (x, z) -> {
                var loaded = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (loaded != null) return ConstructionGround.loadedHeight(loaded, x, z);
                var chunk = saved.get(net.minecraft.world.level.ChunkPos.asLong(x >> 4, z >> 4));
                return chunk == null ? Integer.MIN_VALUE : chunk.ground(x, z);
            };
            StreamsReflowingCompat.SamplingSession session = streams == null
                    ? StreamsReflowingCompat.openSession(level) : streams;
            WatercourseLookup plannedWater = (x, z) -> session.confirmedSurfaceWater(x, z) != null;
            Predicate<BlockPos> templateWater = pos -> {
                int x = pos.getX(), z = pos.getZ();
                var loaded = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (loaded != null) {
                    // 用已完成区块的实时高度图和方块；只读已取得的区块，避免触发补建或任务等待。
                    int top = loaded.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
                    return top > loaded.getMinBuildHeight() && !loaded.getBlockState(pos.atY(top)).getFluidState().isEmpty();
                }
                return samples.predictedOpenWater(x, z, plannedWater);
            };
            // 世界入口冻结本轮配置，后续枚举持续读取同一份快照。
            return new Context(
                    config,
                    (x, z) -> Math.max(cachedSurfaceHeight(level, sampler, samples, x, z), actualGround.sample(x, z)),
                    (x, z) -> cachedOceanFloor(level, samples, x, z),
                    (x, z) -> {
                        if (session.isAvailable()) {
                            StreamsReflowingCompat.RiverColumn column = session.sample(x, z);
                            if (column.isUnknown() || column.inChannel() || column.inCorridor()) return true;
                        }
                        return RoadConstructionSafety.hasSurfaceWaterNearby(x, z, (waterX, waterZ) -> {
                            AccurateHeightSample sample = samples.get(waterX, waterZ);
                            if (sample == null
                                    && level.getChunkSource().getChunkNow(waterX >> 4, waterZ >> 4) == null) {
                                // 路肩探测缺样时跳过该路肩，路体另有独立校验。

                                return true;
                            }
                            return RoadConstructionSafety.heightmapsContainSurfaceWater(
                                    cachedWorldSurface(level, samples, waterX, waterZ),
                                    cachedOceanFloor(level, samples, waterX, waterZ));
                        });
                    },
                    (ProjectedTemplates) station -> {
                        BridgeSegmentPlannerNew.PlannedBridge planned = BridgeSegmentPlannerNew.plannedBridge(
                                level, station.line(), station.segment(), station.middle(), station.previous(),
                                station.deckY(), station.landing(), templateWater);
                        return new TemplateBridgePlan(planned.blocks(), planned.centerChunkHandles());
                     }, level, TunnelStationRoles.withCachedSurface((x, z) -> {
                         // 原始山体和已有塔基共同决定覆土，已施工的开口仍由原始地表兜底。
                         var sample = samples.get(x, z);
                         int actual = actualGround.sample(x, z);
                         return sample == null ? (actual == Integer.MIN_VALUE ? null : actual)
                                 : Math.max(sample.worldSurfaceWg(), actual);
                     }, (x, z, roofY) -> {
                         throw new PlanningSnapshotUnavailableException("最终洞口角色缺少候选精采列 x=" + x + " z=" + z);
                     }), PlanningBlockReads.forWorld(level, prefetched, session, snapshot, saved,
                             config.structureAvoidanceEnabled()));
        }

        private static int cachedSurfaceHeight(ServerLevel level, AccurateHeightSampler sampler,
                                               ExactColumnReads samples, int x, int z) {
            AccurateHeightSample sample = samples.get(x, z);
            if (sample != null) return sampler.surfaceHeight(sample);
            if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) != null) {
                return RoadConstructionSafety.terrainHeight(level, x, z);
            }
            throw new PlanningSnapshotUnavailableException(
                    "final validation accurate terrain sample is unavailable at " + x + "," + z);
        }

        private static int cachedWorldSurface(ServerLevel level, ExactColumnReads samples, int x, int z) {
            AccurateHeightSample sample = samples.get(x, z);
            if (sample != null) return sample.worldSurfaceWg();
            if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) != null) {
                return level.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z);
            }
            throw new PlanningSnapshotUnavailableException(
                    "final validation world-surface sample is unavailable at " + x + "," + z);
        }

        private static int cachedOceanFloor(ServerLevel level, ExactColumnReads samples, int x, int z) {
            AccurateHeightSample sample = samples.get(x, z);
            if (sample != null) return sample.oceanFloorWg();
            if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) != null) {
                return level.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);
            }
            throw new PlanningSnapshotUnavailableException(
                    "final validation ocean-floor sample is unavailable at " + x + "," + z);
        }
    }

    @FunctionalInterface
    interface ExactColumnLookup {
        AccurateHeightSample get(int x, int z);
    }

    /** 一次校验只复用精确采样；缓存缺失和实时区块高度仍交给原查询路径。 */
    static final class ExactColumnReads {
        private final Map<Long, AccurateHeightSample> prefetched;
        private final ExactColumnLookup lookup;
        private Long2ObjectOpenHashMap<AccurateHeightSample> acquired;

        ExactColumnReads(Map<Long, AccurateHeightSample> prefetched, ExactColumnLookup lookup) {
            this.prefetched = prefetched;
            this.lookup = lookup;
        }

        AccurateHeightSample get(int x, int z) {
            long key = AccurateHeightSample.key(x, z);
            AccurateHeightSample sample = prefetched.get(key);
            if (sample == null && acquired != null) sample = acquired.get(key);
            if (sample != null) return sample;
            sample = lookup.get(x, z);
            // 缺失样本稍后可能可用；也不能把读活区块的替代高度当作精确采样缓存。
            if (sample != null) {
                if (acquired == null) acquired = new Long2ObjectOpenHashMap<>();
                acquired.put(key, sample);
            }
            return sample;
        }

        boolean predictedOpenWater(int x, int z, WatercourseLookup plannedWater) {
            // 河流可能尚未落块；其余位置用两张精采高度图比较，群系本身不能证明这一列有水。
            if (plannedWater.isWatercourse(x, z)) return true;
            AccurateHeightSample sample = get(x, z);
            if (sample == null) {
                throw new PlanningSnapshotUnavailableException(
                        "final validation bridge water sample is unavailable at " + x + "," + z);
            }
            return RoadConstructionSafety.heightmapsContainSurfaceWater(sample.worldSurfaceWg(), sample.oceanFloorWg());
        }
    }

    /** 预取校验实际会访问的路面、洞口、壳层及侧探列，纯几何枚举不触发区块Future。 */
    public static List<BlockPos> terrainSamplePositions(RoadData road) {
        if (road == null || road.roadSegmentList() == null || road.roadSegmentList().isEmpty()) {
            return List.of();
        }
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        List<RoadSegmentPlacement> validSegments = new ArrayList<>(segments.size());
        List<BlockPos> centers = new ArrayList<>(segments.size());
        int pavementColumns = 0;
        for (RoadSegmentPlacement segment : segments) {
            if (segment == null || segment.middlePos() == null) continue;
            validSegments.add(segment);
            centers.add(segment.middlePos());
            if (segment.positions() != null) pavementColumns += segment.positions().size();
        }
        if (centers.isEmpty()) return List.of();
        int[] profile = road.targetY() == null
                ? new int[centers.size()]
                : road.targetY().stream().mapToInt(Integer::intValue).toArray();
        if (profile.length != centers.size()) {
            profile = new int[centers.size()];
            for (int i = 0; i < centers.size(); i++) profile[i] = centers.get(i).getY();
        }
        SpanMasks masks = SpanMasks.from(centers, road.spans());
        ModConfig config = ConfigService.routeSettings();
        // 与 PathFeature 共用同一份按路缓存；spans 已进入 BuildFrame 的缓存键。
        // validSegments 与 centers 一一对应，保持旧调用对空站点的过滤语义。
        var frame = BuildFrame.of(RoadShardStorage.computeFingerprint(road), validSegments, road.spans(), config);
        BridgeRangeCalculator.RangeResult bridgeRanges = frame.copyForUser();
        BridgeSegment bridgeSegment = new BridgeSegment(bridgeRanges.isBridge(), segments, profile,
                BridgeApproachVolumes.forRoad(road, bridgeRanges.isBridge(), profile, config, frame));
        // 集合只判水平列是否见过，列表固定首次访问的坐标和高度，跨层同列仍按原站序预取。
        var seen = new LongOpenHashSet(pavementColumns);
        var ordered = new ArrayList<BlockPos>(pavementColumns);
        Consumer<BlockPos> add = position -> {
            if (position != null && seen.add(CoordKeys.blockXz(position))) ordered.add(position);
        };
        for (int index = 0; index < segments.size() && index < centers.size(); index++) {
            RoadSegmentPlacement segment = segments.get(index);
            if (segment == null) continue;
            if (segment.positions() != null) segment.positions().forEach(add);
            if (masks.networkReuse[index] || masks.protectedGap[index]) continue;
            if (bridgeRanges.isBridge()[index] && !bridgeRanges.skipSegments()[index]) {
                Line line = bridgeSegment.getLine(index);
                List<BlockPos> mapped = line == null || segment.positions() == null
                        ? segment.positions() : line.mapRoadPositions(segment.positions());
                if (mapped != null) mapped.forEach(add);
                BlockPos middle = centers.get(index);
                BlockPos pierCenter = line == null ? middle : line.mapRoadPosition(middle);
                int pierHalf = Math.max(0, config.bridgePierWidth() - 1);
                for (int dx = -pierHalf; dx <= pierHalf; dx++) {
                    for (int dz = -pierHalf; dz <= pierHalf; dz++) {
                        add.accept(pierCenter.offset(dx, 0, dz));
                    }
                }
                continue;
            }
            if (masks.tunnel[index] || masks.tunnelJunction[index]) {
                int spanStart = masks.tunnelStart[index] >= 0
                        ? masks.tunnelStart[index] : Math.max(0, index - 1);
                PlannedSection section = PlannedSectionBuilder.plannedSection(
                        segment, index, centers, profile, spanStart);
                if (section != null) {
                    // 只补本候选可能施工的列，覆盖条件观景壳及纵向封水，缺样随后沿同一走廊补齐。
                    TunnelConstructionFootprint.visitRawColumns(section, add);
                }
                continue;
            }
            // 路肩列不再采样（见下方 visit 里的说明：路肩已停建）。
        }
        return List.copyOf(ordered);
    }

    public static boolean visit(RoadData road, Context context, VolumeVisitor visitor) {
        return visit(road, context, visitor, null);
    }

    /** 可选独立墩在实心块或保护前停下，单独观察可能占地，避免推测的墩长成为拒路依据。 */
    public static boolean visit(RoadData road, Context context, VolumeVisitor visitor,
            Consumer<ColumnVolume> templatePierAudit) {
        return visitForStructures(road, context, null, visitor, templatePierAudit);
    }

    /** 只查建筑时，用最大可能施工范围排除远处断面。占地审计仍要遍历完整体积。 */
    public static boolean visitForStructures(RoadData road, Context context, PlanningSnapshot snapshot,
            VolumeVisitor visitor, Consumer<ColumnVolume> templatePierAudit) {
        var bridgeWater = context == null || context.level() == null ? null
                : BridgeConstructionWater.originalTerrain(context.level(),
                        context.blockAt() instanceof PlanningBlockReads reads ? reads::firstAirY : null);
        return visit(road, context, visitor, templatePierAudit, bridgeWater, snapshot);
    }

    /** 离线列高回放可显式提供原始水层，避免依赖服务端区块与噪声生成器。 */
    public static boolean visit(RoadData road, Context context, VolumeVisitor visitor,
            Consumer<ColumnVolume> templatePierAudit, BridgeConstructionWater bridgeWater) {
        return visit(road, context, visitor, templatePierAudit, bridgeWater, null);
    }

    static boolean visit(RoadData road, Context context, VolumeVisitor visitor,
            Consumer<ColumnVolume> templatePierAudit, BridgeConstructionWater bridgeWater, PlanningSnapshot snapshot) {
        if (road == null || context == null || visitor == null
                || road.roadSegmentList() == null || road.roadSegmentList().isEmpty()
                || road.targetY() == null || road.targetY().size() != road.roadSegmentList().size()) {
            return false;
        }
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        List<BlockPos> centers = new ArrayList<>(segments.size());
        for (RoadSegmentPlacement segment : segments) {
            if (segment == null || segment.middlePos() == null) return false;
            centers.add(segment.middlePos());
        }
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        SpanMasks masks = SpanMasks.from(centers, road.spans());
        var pavementMasks = ConstructionSpanMasks.of(road, context.config().bridgeRampSegments());
        // 体积规划不再另算一套桥范围；copyForUser 防止后续就地修改污染缓存。
        var frame = BuildFrame.of(RoadShardStorage.computeFingerprint(road), segments, road.spans(), context.config());
        BridgeRangeCalculator.RangeResult bridgeRanges = frame.copyForUser();
        BridgeSegment bridgeSegment = new BridgeSegment(bridgeRanges.isBridge(), segments, profile,
                BridgeApproachVolumes.forRoad(road, bridgeRanges.isBridge(), profile, context.config(), frame));
        var bridgeVolumes = new BridgeConstructionVolumes(new BridgeConstructionVolumes.Geometry(
                segments, centers, profile, bridgeRanges, bridgeSegment), context, visitor, templatePierAudit, bridgeWater);

        for (int index = 0; index < segments.size(); index++) {
            // 后续道路可借用已有隧道，挖掘和施工体积仍归原隧道所有。

            if (masks.networkReuse[index] || masks.protectedGap[index]) continue;
            RoadSegmentPlacement segment = segments.get(index);
            if (bridgeRanges.isBridge()[index] && !bridgeRanges.skipSegments()[index]) {
                if (!bridgeVolumes.visit(index, snapshot)) return false;
                continue;
            }
            if (masks.tunnel[index] || masks.tunnelJunction[index]) {
                if (!visitTunnel(road, context, visitor, centers, profile, masks, snapshot, index)) return false;
                continue;
            }
            // 普通路的挖填和浮沙清理都在铺面列内，整幅所有列均远离建筑才省去定高和体积展开。
            if (snapshot != null && segment.positions() != null && segment.positions().stream()
                    .filter(java.util.Objects::nonNull)
                    .noneMatch(pos -> context.sanctuaries().contains(pos.getX(), pos.getZ())
                            || snapshot.insideAnyStructureBox(pos.getX(), pos.getZ()))) continue;
            if (!visitOrdinaryRoad(context, visitor, centers, profile, pavementMasks, segment, index)) return false;
        }
        return true;
    }

    private static boolean visitOrdinaryRoad(Context context,
                                             VolumeVisitor visitor,
                                             List<BlockPos> centers,
                                             int[] profile,
                                             ConstructionSpanMasks.Masks pavementMasks,
                                             RoadSegmentPlacement segment,
                                             int index) {
        List<BlockPos> positions = segment.positions();
        if (positions == null || positions.isEmpty()) return true;
        int[] terrain = sampleTerrain(context, positions);
        int[] heights = ordinaryRoadHeights(centers, profile, pavementMasks, segment, index);
        int clearHeight = Math.max(1, context.config().roadClearHeight());
        for (int columnIndex = 0; columnIndex < positions.size(); columnIndex++) {
            BlockPos column = positions.get(columnIndex);
            if (column == null) continue;
            int target = heights[columnIndex];
            int original = terrain[columnIndex];
            int minY = Math.min(original, target - 2);
            int maxY = Math.max(original - 1, target + clearHeight - 1);
            if (!visitor.visit(new ColumnVolume(index, Kind.ROAD,
                    column.getX(), column.getZ(), minY, maxY, target))) return false;
            if (!visitFallingCap(visitor, index, Kind.ROAD_FALLING_CAP,
                    column.getX(), column.getZ(), target, clearHeight)) return false;
        }
        return true;
    }

    /** 保护体积和填方预检共用逐列定稿高程与对角过渡，避免在两处推导不同的实际铺面。 */
    public static int[] ordinaryRoadHeights(List<BlockPos> centers, int[] profile,
            ConstructionSpanMasks.Masks pavementMasks, RoadSegmentPlacement segment, int index) {
        var diagonal = DiagonalPavement.transition(segment.positions(), index, centers, profile, pavementMasks, false, false);
        return ordinaryRoadHeights(centers, profile, segment.positions(), index, diagonal);
    }

    /** 铺面形状与逐列取高使用同一份对角过渡，避免对相同站序再投影一次。 */
    static int[] ordinaryRoadHeights(List<BlockPos> centers, int[] profile, List<BlockPos> positions,
            int index, int[] diagonal) {
        int[] heights = RoadHeightInterpolator.stationPavingHeights(positions, index, centers, profile);
        // 只重算对角接坡列，确保抬高或削低后的实际净空也受终验保护。
        if (diagonal != null) {
            for (int i = 0; i < heights.length; i++) {
                if (diagonal[i] != DiagonalPavement.UNCHANGED) heights[i] = DiagonalPavement.pavingHeight(diagonal[i]);
            }
        }
        return heights;
    }

    private static boolean visitTunnel(RoadData road, Context context,
                                       VolumeVisitor visitor,
                                       List<BlockPos> centers,
                                       int[] profile,
                                       SpanMasks masks,
                                       PlanningSnapshot snapshot,
                                       int index) {
        RoadSegmentPlacement segment = road.roadSegmentList().get(index);
        int spanStart = masks.tunnelStart[index] >= 0 ? masks.tunnelStart[index] : Math.max(0, index - 1);
        PlannedSection section = PlannedSectionBuilder.plannedSection(
                segment, index, centers, profile, spanStart);
        if (section == null) return true;
        boolean junction = masks.tunnelJunction[index] || isTunnelJunction(road, index);
        boolean halfOpen = !junction && segment.openTunnelSide() != 0;
        var settings = TunnelBuildSettings.from(context.config());
        int roof = settings.roofOffset();
        // 包络覆盖洞口明挖、洞底封水、玻璃顶冠和最高落块扫描，不能只按洞内净空排除。
        // 挂壁洞仍须读取真实水体以确认断面有效。
        List<BlockPos> envelopeColumns = !halfOpen && snapshot != null
                ? TunnelConstructionFootprint.constructionColumns(section) : List.of();
        int bottom = envelopeColumns.stream().mapToInt(BlockPos::getY).min().orElse(0) - 2;
        int highestColumn = envelopeColumns.stream().mapToInt(BlockPos::getY).max().orElse(0);
        if (!halfOpen && snapshot != null) {
            int top = highestColumn
                    + Math.max(RoadTunnelBuilder.MAX_PORTAL_CLEAR_HEIGHT, roof + 2);
            top = AboveColumnClearer.fallingCapEndY(top, 1);
            final int highest = top;
            if (envelopeColumns.stream().noneMatch(pos -> context.mayIntersect(snapshot, pos, bottom, highest))) return true;
        }
        boolean portal = !junction && (context.level() == null
                ? !halfOpen && TunnelStationRoles.isPortal(section,
                    (x, z, roofY) -> context.terrain().sample(x, z) <= roofY, roof,
                    index == spanStart || index == masks.tunnelEnd[index])
                : TunnelStationRoles.isPortal(context.level(), road, section, index,
                    spanStart, masks.tunnelEnd[index], context.originalTunnelGround(), roof));
        if (!halfOpen && !portal && !junction && snapshot != null) {
            // 密封洞身不作洞口明挖或高空落块扫描，实际最高写入为观景玻璃顶冠。
            int highest = highestColumn + roof + 2;
            if (envelopeColumns.stream().noneMatch(pos -> context.mayIntersect(snapshot, pos, bottom, highest))) return true;
        }
        // 湿挂壁会使整稿无效，必须先查。其余断面的开挖、路面与必建墙体都不依赖观景角色。
        boolean checkWaterFirst = halfOpen || snapshot == null;
        boolean scenic = checkWaterFirst && TunnelConstructionVolumes.scenic(section, context.blockAt(), !halfOpen, roof);
        if (halfOpen && scenic) return false;
        Kind kind = junction ? Kind.TUNNEL_JUNCTION : portal ? Kind.TUNNEL_PORTAL : Kind.TUNNEL;
        Set<Long> paved = new HashSet<>();
        for (BlockPos roadColumn : section.road()) paved.add(roadColumn.asLong());

        for (BlockPos column : section.interior()) {
            int clearTo;
            if (junction) {
                clearTo = settings.roofOffset();
            } else if (portal) {
                int terrain = context.terrain().sample(column.getX(), column.getZ());
                clearTo = RoadTunnelBuilder.portalClearHeight(terrain, column.getY(), settings.clearHeight());
            } else {
                clearTo = roof;
            }
            int minY = paved.contains(column.asLong()) ? column.getY() - 1 : column.getY() + 1;
            if (!visitor.visit(new ColumnVolume(index, kind, column.getX(), column.getZ(),
                    minY, column.getY() + clearTo))) return false;
            // 洞口和洞内路口只挖到 clearTo，其上方的扫描遇实心顶板即停。
            if ((junction || portal) && !visitFallingCap(visitor, index, Kind.TUNNEL_FALLING_CAP, column.getX(), column.getZ(),
                    column.getY() + clearTo, 1)) return false;
        }
        if (junction) {
            for (BlockPos wall : section.walls()) {
                if (!visitor.visit(new ColumnVolume(index, kind, wall.getX(), wall.getZ(),
                        wall.getY() - 1, wall.getY() + roof))) return false;
            }
        }
        if (!portal && !junction) {
            for (BlockPos wall : section.walls()) {
                if (!visitor.visit(new ColumnVolume(index, kind, wall.getX(), wall.getZ(),
                        wall.getY(), wall.getY() + roof))) return false;
            }
        }
        if (!checkWaterFirst) {
            // 湿底、观景壳与四邻封水只会写入该高度带。高处落块已独立检查，不能再触发整列判水。
            if (!visitor.needsConditionalVolumes(index)
                    || !conditionalTunnelConflict(context, snapshot, envelopeColumns, bottom, highestColumn + roof + 2)) {
                return true;
            }
            scenic = TunnelConstructionVolumes.scenic(section, context.blockAt(), true, roof);
        }
        var plan = new TunnelPlan(section.interior(), section.walls(), section.lantern(), false,
                road, portal, junction, scenic, false, false, halfOpen, null, settings);
        return TunnelConstructionVolumes.visit(plan, context.blockAt(), position -> visitor.visit(new ColumnVolume(
                index, kind, position.getX(), position.getZ(), position.getY(), position.getY())));
    }

    /** 条件写入逐格保护。只有包络内所有列都无实际占用时才省略水体和旧玻璃读取。 */
    private static boolean conditionalTunnelConflict(Context context, PlanningSnapshot snapshot,
            List<BlockPos> columns, int minY, int maxY) {
        for (var column : columns) {
            int x = column.getX(), z = column.getZ();
            if (context.sanctuaries().contains(x, z) || snapshot.findCollision(x, z, minY, maxY) != null) return true;
        }
        return false;
    }

    /** 路口角色沿用定稿跨度标签，施工与体积规划不能一个按 junction 一个按普通洞身处理。 */
    private static boolean isTunnelJunction(RoadData road, int index) {
        if (road == null || road.roadSegmentList() == null || index < 0 || index >= road.roadSegmentList().size()) {
            return false;
        }
        var center = road.roadSegmentList().get(index).middlePos();
        if (road.spans() == null || center == null) return false;
        for (RoadSpan span : road.spans()) {
            if (span == null || span.type() != net.shiroha233.roadweaver.core.model.SpanType.TUNNEL_JUNCTION) continue;
            if (span.start() != null && span.end() != null
                    && (span.start().equals(center) || span.end().equals(center))) {
                // 端点列属于路口，洞身内部站仍按普通隧道检查。
                return true;
            }
        }
        return false;
    }

    static boolean visitFallingCap(VolumeVisitor visitor,
                                           int segmentIndex,
                                           Kind kind,
                                           int x,
                                           int z,
                                           int surfaceY,
                                           int clearHeight) {
        return visitor.visit(new ColumnVolume(
                segmentIndex, kind, x, z,
                AboveColumnClearer.fallingCapStartY(surfaceY, clearHeight),
                AboveColumnClearer.fallingCapEndY(surfaceY, clearHeight)));
    }

    private static int[] sampleTerrain(Context context, List<BlockPos> positions) {
        int[] result = new int[positions.size()];
        for (int i = 0; i < positions.size(); i++) {
            BlockPos pos = positions.get(i);
            result[i] = pos == null ? 0 : context.terrain().sample(pos.getX(), pos.getZ());
        }
        return result;
    }

    private static final class SpanMasks {
        private final boolean[] tunnel;
        private final boolean[] tunnelJunction;
        private final boolean[] networkReuse;
        private final boolean[] protectedGap;
        private final int[] tunnelStart;
        private final int[] tunnelEnd;

        private SpanMasks(int size) {
            tunnel = new boolean[size];
            tunnelJunction = new boolean[size];
            networkReuse = new boolean[size];
            protectedGap = new boolean[size];
            tunnelStart = new int[size];
            tunnelEnd = new int[size];
            Arrays.fill(tunnelStart, -1);
        }

        private static SpanMasks from(List<BlockPos> centers, List<RoadSpan> spans) {
            SpanMasks masks = new SpanMasks(centers.size());
            if (spans == null || spans.isEmpty()) return masks;
            // 保护终验必须和施工使用同一层的站号，否则会漏查真正要挖的洞口。
            var indices = new RoadSpanStationIndex();
            for (int i = 0; i < centers.size(); i++) indices.add(centers.get(i), i);
            for (RoadSpan span : spans) {
                if (span == null || span.start() == null || span.end() == null || span.type() == null) continue;
                Integer startIndex = indices.find(span.start());
                Integer endIndex = indices.find(span.end());
                if (startIndex == null || endIndex == null) continue;
                int from = Math.min(startIndex, endIndex);
                int to = Math.max(startIndex, endIndex);
                for (int index = from; index <= to; index++) {
                    switch (span.type()) {
                        case TUNNEL -> {
                            masks.tunnel[index] = true;
                            masks.tunnelStart[index] = from;
                            masks.tunnelEnd[index] = to;
                        }
                        case TUNNEL_JUNCTION -> masks.tunnelJunction[index] = true;
                        case NETWORK_REUSE -> masks.networkReuse[index] = true;
                        case PROTECTED_GAP -> masks.protectedGap[index] = true;
                        case ROAD_CROSSING -> {
                            // 短跨使用完整铺面几何，独立的水体净空由涉水校验负责。
                        }
                        default -> {
                        }
                    }
                }
            }
            return masks;
        }
    }

}
