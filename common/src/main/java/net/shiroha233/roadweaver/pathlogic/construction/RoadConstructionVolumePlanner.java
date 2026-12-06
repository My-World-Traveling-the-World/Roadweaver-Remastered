/* 文件职责：纯几何 —— 算出最终道路会改动的每一个方块列（体积），不做施工、不判安全。
 *
 * 「纯几何」是它和 SegmentPaver 的分界：这里只回答「哪些列、什么高度区间」，
 * 至于「能不能放、要不要跳过」由施工侧按世界状态决定。
 */
package net.shiroha233.roadweaver.pathlogic.construction;

import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSection;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionFootprint;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionVolumes;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeConstructionWater;
import net.shiroha233.roadweaver.pathlogic.bridge.ScenicBridgeShell;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeRangeCalculator;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew;
import net.shiroha233.roadweaver.pathlogic.pathcalc.RoadHeightInterpolator;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.util.Line;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelStationRoles;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;

/** 统一枚举最终道路可能修改的列，供保护与施工体积校验共用。 */
public final class RoadConstructionVolumePlanner {
    private static final int BRIDGE_BODY_PERIOD = 7;
    private static final int BRIDGE_SUPPORT_PHASE = 3;

    private RoadConstructionVolumePlanner() {
    }

    public enum Kind {
        ROAD,
        ROAD_FALLING_CAP,
        TUNNEL,
        TUNNEL_PORTAL,
        TUNNEL_JUNCTION,
        BRIDGE_DECK,
        BRIDGE_HEADROOM,
        BRIDGE_FALLING_CAP,
        BRIDGE_TEMPLATE,
        BRIDGE_GLASS,
        BRIDGE_SUPPORT,
        BRIDGE_PIER
    }

    public record ColumnVolume(int segmentIndex, Kind kind, int x, int z, int minY, int maxY) {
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
                          TunnelConstructionVolumes.BlockLookup blockAt) {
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

        public Context {
            // 0.8.345：**不要对传进来的 config 调 sanitize()**。
            // 此前 forWorld 传的是 ConfigService.get()（全局单例），而紧凑构造器里的
            // config.sanitize() 会**在 worker 线程上改写全局配置**，并与菜单 setter
            // 存在丢失更新窗口。调用方现在传副本（snapshot），这里只做 null 兜底。
            config = config == null ? new ModConfig() : config;
            terrain = terrain == null ? (x, z) -> 64 : terrain;
            foundation = foundation == null ? terrain : foundation;
            watercourse = watercourse == null ? (x, z) -> false : watercourse;
            templateBridgeProvider = templateBridgeProvider == null
                    ? station -> TemplateBridgePlan.none() : templateBridgeProvider;
            // 旧的纯高度夹具保持干燥几何语义，真实世界入口始终提供受候选精采范围约束的方块读取。
            blockAt = blockAt == null ? position -> Blocks.STONE.defaultBlockState() : blockAt;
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
            var samples = new ExactColumnReads(prefetched, sampler::cachedSample);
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
            // 0.8.345：传**副本**而非全局单例 —— 见紧凑构造器上的说明。
            return new Context(
                    ConfigService.get().snapshot(),
                    (x, z) -> cachedSurfaceHeight(level, sampler, samples, x, z),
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
                                // This is an optional shoulder-water probe,
                                // not the road-body validation. Unknown means
                                // skip the shoulder rather than reject the
                                // entire route or request a chunk here.
                                return true;
                            }
                            return RoadConstructionSafety.heightmapsContainSurfaceWater(
                                    cachedWorldSurface(level, samples, waterX, waterZ),
                                    cachedOceanFloor(level, samples, waterX, waterZ));
                        });
                    },
                    station -> {
                        BridgeSegmentPlannerNew.PlannedBridge planned = BridgeSegmentPlannerNew.plannedBridge(
                                level, station.line(), station.segment(), station.middle(), station.previous(),
                                station.deckY(), station.landing(), templateWater);
                        return new TemplateBridgePlan(planned.blocks(), planned.centerChunkHandles());
                     }, level, TunnelStationRoles.withCachedSurface((x, z) -> {
                         // 洞口角色必须用生成前的地表，防止已挖过的洞重进后变为明挖路堑。
                         var sample = samples.get(x, z);
                         return sample == null ? null : sample.worldSurfaceWg();
                     }, (x, z, roofY) -> {
                         throw new PlanningSnapshotUnavailableException("最终洞口角色缺少候选精采列 x=" + x + " z=" + z);
                     }), PlanningBlockReads.forWorld(level, prefetched.keySet(), session, snapshot));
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

    /** 预取校验实际会访问的路面、洞口、壳层及侧探列，纯几何枚举不触发区块Future。
 *
     * Enumerates every X/Z column whose terrain height may be consulted while
     * validating a road. This is geometry-only and deliberately does not read
     * the world or invoke a chunk future. It covers tunnel portals/shells and
     * shoulder probes that are not present in the persisted road center list.
     */
    public static List<BlockPos> terrainSamplePositions(RoadData road) {
        if (road == null || road.roadSegmentList() == null || road.roadSegmentList().isEmpty()) {
            return List.of();
        }
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        List<RoadSegmentPlacement> validSegments = new ArrayList<>(segments.size());
        List<BlockPos> centers = new ArrayList<>(segments.size());
        for (RoadSegmentPlacement segment : segments) {
            if (segment == null || segment.middlePos() == null) continue;
            validSegments.add(segment);
            centers.add(segment.middlePos());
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
        ModConfig config = ConfigService.get();
        // 与 PathFeature 共用同一份按路缓存；spans 已进入 BuildFrame 的缓存键。
        // validSegments 与 centers 一一对应，保持旧调用对空站点的过滤语义。
        var frame = BuildFrame.of(RoadShardStorage.computeFingerprint(road), validSegments, road.spans(), config);
        BridgeRangeCalculator.RangeResult bridgeRanges = frame.copyForUser();
        BridgeSegment bridgeSegment = new BridgeSegment(bridgeRanges.isBridge(), segments, profile,
                BridgeApproachVolumes.forRoad(road, bridgeRanges.isBridge(), profile, config, frame));
        LinkedHashMap<Long, BlockPos> unique = new LinkedHashMap<>();
        java.util.function.Consumer<BlockPos> add = position -> {
            if (position != null) unique.putIfAbsent(columnKey(position.getX(), position.getZ()), position);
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
                    TunnelConstructionFootprint.constructionColumns(section).forEach(add);
                }
                continue;
            }
            // 路肩列不再采样（见下方 visit 里的说明：路肩已停建）。
        }
        return List.copyOf(unique.values());
    }

    public static boolean visit(RoadData road, Context context, VolumeVisitor visitor) {
        return visit(road, context, visitor, null);
    }

    /** 可选独立墩在实心块或保护前停下，单独观察可能占地，避免推测的墩长成为拒路依据。 */
    public static boolean visit(RoadData road, Context context, VolumeVisitor visitor,
            Consumer<ColumnVolume> templatePierAudit) {
        var bridgeWater = context == null || context.level() == null ? null
                : BridgeConstructionWater.originalTerrain(context.level());
        return visit(road, context, visitor, templatePierAudit, bridgeWater);
    }

    static boolean visit(RoadData road, Context context, VolumeVisitor visitor,
            Consumer<ColumnVolume> templatePierAudit, BridgeConstructionWater bridgeWater) {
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
        var pierSweeps = templatePierAudit == null ? null : new TemplatePierSweeps(context, templatePierAudit);

        for (int index = 0; index < segments.size(); index++) {
            // A later road may follow an existing tunnel, but it must never
            // claim its excavation or construction volume.
            if (masks.networkReuse[index] || masks.protectedGap[index]) continue;
            RoadSegmentPlacement segment = segments.get(index);
            if (bridgeRanges.isBridge()[index] && !bridgeRanges.skipSegments()[index]) {
                if (!visitBridge(road, context, visitor, segments, centers, profile,
                        bridgeRanges, bridgeSegment, segment, index, pierSweeps, bridgeWater)) return false;
                continue;
            }
            if (masks.tunnel[index] || masks.tunnelJunction[index]) {
                if (!visitTunnel(road, context, visitor, centers, profile, masks, segment, index)) return false;
                continue;
            }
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
            int minY = Math.min(original, target - 1);
            int maxY = Math.max(original - 1, target + clearHeight - 1);
            if (!visitor.visit(new ColumnVolume(index, Kind.ROAD,
                    column.getX(), column.getZ(), minY, maxY))) return false;
            if (!visitFallingCap(visitor, index, Kind.ROAD_FALLING_CAP,
                    column.getX(), column.getZ(), target, clearHeight)) return false;
        }
        // 2026-11-15：路肩（SHOULDER）产出已删除。
        // 施工端 `SegmentPaver` 明确写着「Road shoulders are intentionally disabled」，
        // `RoadConstructionSafety.gradeShoulders` 全仓无调用方，
        // 而本类唯一消费方 `FinalRoadStructureValidator` 也把它排除
        // （`isRoadBodyVolume` 里 `case SHOULDER -> false`）。
        // 也就是说：每站白算两侧各 5 列的「水系查询 + 地形采样 + 体积产出」，
        // 拿到下游立刻被丢掉。删掉零行为变化，省掉这部分采样预算。
        return true;
    }

    /** 保护体积和填方预检共用逐列定稿高程与对角过渡，避免在两处推导不同的实际铺面。 */
    public static int[] ordinaryRoadHeights(List<BlockPos> centers, int[] profile,
            ConstructionSpanMasks.Masks pavementMasks, RoadSegmentPlacement segment, int index) {
        List<BlockPos> positions = segment.positions();
        int[] heights = RoadHeightInterpolator.stationPavingHeights(positions, index, centers, profile);
        // 只重算对角接坡列，确保抬高或削低后的实际净空也受终验保护。
        var diagonal = DiagonalPavement.transition(positions, index, centers, profile, pavementMasks, false, false);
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
                                       RoadSegmentPlacement segment,
                                       int index) {
        int spanStart = masks.tunnelStart[index] >= 0 ? masks.tunnelStart[index] : Math.max(0, index - 1);
        PlannedSection section = PlannedSectionBuilder.plannedSection(
                segment, index, centers, profile, spanStart);
        if (section == null) return true;
        boolean junction = masks.tunnelJunction[index];
        boolean halfOpen = !junction && segment.openTunnelSide() != 0;
        boolean portal = !junction && (context.level() == null
                ? index == spanStart || index == masks.tunnelEnd[index]
                    || !halfOpen && TunnelStationRoles.isPortal(section, (x, z, roofY) -> context.terrain().sample(x, z) <= roofY)
                : TunnelStationRoles.isPortal(context.level(), road, centers, profile, index,
                    spanStart, masks.tunnelEnd[index], context.originalTunnelGround()));
        boolean scenic = TunnelConstructionVolumes.scenic(section, context.blockAt(), !halfOpen);
        if (halfOpen && scenic) return false;
        Kind kind = junction ? Kind.TUNNEL_JUNCTION : portal ? Kind.TUNNEL_PORTAL : Kind.TUNNEL;
        Set<Long> paved = new HashSet<>();
        for (BlockPos roadColumn : section.road()) paved.add(roadColumn.asLong());

        for (BlockPos column : section.interior()) {
            int clearTo;
            if (junction) {
                clearTo = RoadTunnelBuilder.clearHeight();
            } else if (portal) {
                int terrain = context.terrain().sample(column.getX(), column.getZ());
                clearTo = Math.max(RoadTunnelBuilder.clearHeight(), terrain - column.getY() + 1);
            } else {
                clearTo = RoadTunnelBuilder.roofOffset();
            }
            int minY = paved.contains(column.asLong()) ? column.getY() - 1 : column.getY() + 1;
            if (!visitor.visit(new ColumnVolume(index, kind, column.getX(), column.getZ(),
                    minY, column.getY() + clearTo))) return false;
        }
        if (!portal && !junction) {
            for (BlockPos wall : section.walls()) {
                if (!visitor.visit(new ColumnVolume(index, kind, wall.getX(), wall.getZ(),
                        wall.getY(), wall.getY() + RoadTunnelBuilder.roofOffset()))) return false;
            }
        }
        return TunnelConstructionVolumes.visit(road, section, portal, junction, halfOpen, scenic,
                context.config().tunnelDrySeal(), context.blockAt(), position -> visitor.visit(new ColumnVolume(
                        index, kind, position.getX(), position.getZ(), position.getY(), position.getY())));
    }

    private static boolean visitBridge(RoadData road,
                                       Context context,
                                       VolumeVisitor visitor,
                                       List<RoadSegmentPlacement> segments,
                                       List<BlockPos> centers,
                                       int[] profile,
                                       BridgeRangeCalculator.RangeResult ranges,
                                       BridgeSegment bridgeSegment,
                                       RoadSegmentPlacement segment,
                                       int index,
                                       TemplatePierSweeps pierSweeps,
                                       BridgeConstructionWater bridgeWater) {
        BlockPos middle = centers.get(index);
        BlockPos previous = centers.get(Math.max(0, index - 2));
        Line line = bridgeSegment.getLine(index);
        if (bridgeWater != null && BridgeSegment.submerged(segment, line, profile[index], bridgeWater)) {
            // 确认淹没时施工走完整水廊，保护终验也要检查外侧玻璃，并跳过模板和桥墩。
            return visitScenicBridge(visitor, context, segment, line, previous,
                    centers.get(Math.min(centers.size() - 1, index + 2)), profile[index] - 1, index);
        }
        for (var landingPavement : bridgeSegment.gradePavements(index)) {
            BlockPos deck = landingPavement.deck();
            int bottom = deck.getY() - (landingPavement.halfStep() ? 1 : 0);
            int headroom = AboveColumnClearer.bridgeHeadroom(context.config());
            // 桥口最后写的半砖和支撑也要进入结构校验，即使模板已覆盖本区块。
            if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_DECK, deck.getX(), deck.getZ(),
                    bottom, deck.getY() + headroom))) return false;
            if (!visitFallingCap(visitor, index, Kind.BRIDGE_FALLING_CAP,
                    deck.getX(), deck.getZ(), deck.getY() + 1, headroom)) return false;
        }
        TemplateBridgePlan templatePlan = line == null ? TemplateBridgePlan.none()
                : context.templateBridgeProvider().plan(
                new BridgeStation(line, segment, middle, previous, profile[index], bridgeSegment.isLanding(index)));
        LongOpenHashSet templateChunks = null;
        if (templatePlan != null && !templatePlan.blocks().isEmpty()) {
            // 模板写入之前还会清理自己的路幅。只查模板实际接受的区块，避免把原弦或拒建块的净空算进去。
            templateChunks = new LongOpenHashSet();
            for (BlockPos block : templatePlan.blocks()) {
                if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_TEMPLATE,
                        block.getX(), block.getZ(), block.getY(), block.getY()))) return false;
                templateChunks.add(ChunkPos.asLong(block));
            }
            if (!visitTemplateHeadroom(line, segment, profile[index], index,
                    AboveColumnClearer.bridgeHeadroom(context.config()), templateChunks, visitor)) return false;
            if (pierSweeps != null) pierSweeps.visit(line, templateChunks, profile[index], index);
        }

        // 无河流规划源时跨度仍可能在区块施工时扩张，终验沿用中心块选择的工法。
        boolean sharedDeck = (context.level() == null || StreamsReflowingCompat.isAvailable())
                && road.targetY().size() == segments.size();
        if (!sharedDeck && templatePlan != null && templatePlan.centerChunkHandles()) return true;
        if (!sharedDeck) templateChunks = null;
        boolean centerUsesTemplate = sharedDeck && coveredByTemplate(templateChunks, middle);
        List<BlockPos> nextPositions = line == null ? segment.positions() : line.mapRoadPositions(segment.positions());
        if (nextPositions == null || nextPositions.isEmpty()) return true;
        // 程序桥和模板共用桥梁净空配置，普通路净空不能决定桥站能否落块。
        int deckBlockY = profile[index] - 1;
        int clearHeight = AboveColumnClearer.bridgeHeadroom(context.config());
        for (BlockPos position : nextPositions) {
            if (position == null || coveredByTemplate(templateChunks, position)) continue;
            if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_DECK,
                    position.getX(), position.getZ(), deckBlockY, deckBlockY + clearHeight))) return false;
            if (!visitFallingCap(visitor, index, Kind.BRIDGE_FALLING_CAP,
                    position.getX(), position.getZ(), deckBlockY + 1, clearHeight)) return false;
        }
        BlockPos next = centers.get(Math.min(centers.size() - 1, index + 2));
        if (line != null && line.isCurved()) {
            previous = line.mapRoadPosition(previous);
            next = line.mapRoadPosition(next);
        }
        int[] edgeRange = edgeProjectionRange(new RoadSegmentPlacement(segment.middlePos(), nextPositions), previous, next);
        int[] range = containingRange(ranges.mergedRanges(), index);
        boolean landing = range != null && (index == range[0] || index == range[1]);
        int phase = Math.floorMod(index, BRIDGE_BODY_PERIOD);
        if (phase == BRIDGE_SUPPORT_PHASE) {
            for (BlockPos position : nextPositions) {
                if (coveredByTemplate(templateChunks, position)) continue;
                int slot = widthSlot(edgeProjection(position, previous, next), edgeRange);
                if (slot != 1 && slot != 4) continue;
                int terrain = context.foundation().sample(position.getX(), position.getZ());
                for (int depth = 1; depth <= 3; depth++) {
                    int y = deckBlockY - depth;
                    if (y < terrain) break;
                    if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_SUPPORT,
                            position.getX(), position.getZ(), y, y))) return false;
                }
            }
        }
        if (!landing && edgeRange[0] != edgeRange[1]) {
            for (BlockPos position : nextPositions) {
                if (coveredByTemplate(templateChunks, position)) continue;
                int projection = edgeProjection(position, previous, next);
                if (projection != edgeRange[0] && projection != edgeRange[1]) continue;
                if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_DECK,
                        position.getX(), position.getZ(), deckBlockY + 1, deckBlockY + 1))) return false;
            }
        }

        int pierMaxHeight = Math.max(0, context.config().bridgePierMaxHeight());
        int interval = Math.max(3, context.config().bridgePierInterval());
        int segmentIndex = Math.max(0, Math.min(segments.size() - 2, index));
        // 程序桥墩沿用原来的中心站责任，宽墩可能探到甲板外的列。
        if (!centerUsesTemplate && pierMaxHeight > 0 && segmentIndex % interval == 0) {
            int pierWidth = context.watercourse().isWatercourse(middle.getX(), middle.getZ())
                    ? 1 : Math.max(1, context.config().bridgePierWidth());
            int half = Math.max(0, pierWidth - 1);
            BlockPos pierCenter = line == null ? middle : line.mapRoadPosition(middle);
            for (int dx = -half; dx <= half; dx++) {
                for (int dz = -half; dz <= half; dz++) {
                    int x = pierCenter.getX() + dx;
                    int z = pierCenter.getZ() + dz;
                    int terrain = context.foundation().sample(x, z);
                    int top = deckBlockY - 1;
                    int bottom = Math.max(terrain, top - pierMaxHeight + 1);
                    if (bottom <= top && !visitor.visit(new ColumnVolume(index, Kind.BRIDGE_PIER,
                            x, z, bottom, top))) return false;
                }
            }
        }
        return true;
    }

    private static boolean visitScenicBridge(VolumeVisitor visitor, Context context, RoadSegmentPlacement segment,
                                             Line line, BlockPos previous, BlockPos next, int deckY, int index) {
        boolean curved = line != null && line.isCurved();
        var deck = curved ? line.mapRoadPositions(segment.positions()) : segment.positions();
        int clearHeight = AboveColumnClearer.bridgeHeadroom(context.config());
        for (BlockPos column : deck) {
            if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_DECK, column.getX(), column.getZ(),
                    deckY, deckY + clearHeight))) return false;
            if (!visitFallingCap(visitor, index, Kind.BRIDGE_FALLING_CAP, column.getX(), column.getZ(),
                    deckY + 1, clearHeight)) return false;
        }
        return ScenicBridgeShell.visit(deck, curved ? line.mapRoadPosition(previous) : previous,
                curved ? line.mapRoadPosition(next) : next, deckY, clearHeight,
                (column, bottom, top) -> visitor.visit(new ColumnVolume(index, Kind.BRIDGE_GLASS,
                        column.getX(), column.getZ(), bottom, top)));
    }

    private static boolean coveredByTemplate(LongOpenHashSet templateChunks, BlockPos position) {
        return templateChunks != null && templateChunks.contains(ChunkPos.asLong(position));
    }

    private record PierSweep(Line line, long chunk, int deckY) {}

    /** 同一跨度相邻站往往扫到相同的区块和桥面高度，只计算一次。 */
    private static final class TemplatePierSweeps {
        private final Set<PierSweep> visited = new HashSet<>();
        private final Consumer<ColumnVolume> audit;
        private final int interval;
        private final int depth;
        private final int minBuildY;

        TemplatePierSweeps(Context context, Consumer<ColumnVolume> audit) {
            this.audit = audit;
            var bridge = context.config().bridge();
            interval = bridge.pierInterval();
            depth = bridge.pierMaxHeight();
            minBuildY = context.level() == null ? Integer.MIN_VALUE : context.level().getMinBuildHeight();
        }

        void visit(Line line, LongOpenHashSet chunks, int deckY, int index) {
            int bottom = BridgeSegmentPlannerNew.templatePierBottomY(deckY, depth, minBuildY);
            int top = deckY - 2;
            if (bottom > top) return;
            // 冷区块没有最终河床和模板体素，只记录探测区间，不额外加载地形。
            for (long chunk : chunks) {
                if (!visited.add(new PierSweep(line, chunk, deckY))) continue;
                BridgeSegmentPlannerNew.visitTemplatePierColumns(line, new ChunkPos(chunk), interval,
                        (x, z) -> audit.accept(new ColumnVolume(index, Kind.BRIDGE_PIER, x, z, bottom, top)));
            }
        }
    }

    private static boolean visitTemplateHeadroom(Line line, RoadSegmentPlacement segment, int deckY, int index,
            int headroom, LongOpenHashSet chunks, VolumeVisitor visitor) {
        // 甲板在脚底下一格。桥专用净空从脚底起算，顶端落块另按沙砾保护规则核对。
        var columns = line.mapRoadPositions(segment.positions());
        if (columns == null) return true;
        for (BlockPos column : columns) {
            if (column == null || !chunks.contains(ChunkPos.asLong(column))) continue;
            int x = column.getX(), z = column.getZ();
            if (!visitor.visit(new ColumnVolume(index, Kind.BRIDGE_HEADROOM, x, z, deckY, deckY + headroom - 1))
                    || !visitFallingCap(visitor, index, Kind.BRIDGE_FALLING_CAP, x, z, deckY, headroom)) return false;
        }
        return true;
    }

    private static boolean visitFallingCap(VolumeVisitor visitor,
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

    private static int[] containingRange(List<int[]> ranges, int index) {
        if (ranges == null) return null;
        for (int[] range : ranges) {
            if (range != null && range.length >= 2 && index >= range[0] && index <= range[1]) return range;
        }
        return null;
    }

    private static int[] edgeProjectionRange(RoadSegmentPlacement segment, BlockPos previous, BlockPos next) {
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (BlockPos pos : segment.positions()) {
            int projection = edgeProjection(pos, previous, next);
            min = Math.min(min, projection);
            max = Math.max(max, projection);
        }
        return new int[]{min, max};
    }

    private static int edgeProjection(BlockPos pos, BlockPos previous, BlockPos next) {
        int dx = Integer.compare(next.getX(), previous.getX());
        int dz = Integer.compare(next.getZ(), previous.getZ());
        return pos.getX() * -dz + pos.getZ() * dx;
    }

    private static int widthSlot(int projection, int[] range) {
        if (range[0] >= range[1]) return 3;
        double normalized = (projection - range[0]) / (double) (range[1] - range[0]);
        return Math.max(0, Math.min(6, (int) Math.round(normalized * 6.0D)));
    }

    private static long columnKey(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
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
                            // 2026-11-15：路口站不再需要体积侧特判。
                            // 施工侧 SegmentPaver 对所有非隧道站都压平横截面，
                            // 没有 roadCrossing 分支；这里跟着取消特判，
                            // 记录型字段 roadCrossing 也随之删除（它已无读取者）。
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
