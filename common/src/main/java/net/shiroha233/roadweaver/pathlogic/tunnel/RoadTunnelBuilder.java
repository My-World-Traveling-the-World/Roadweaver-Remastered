/* 文件职责：按定稿隧道角色预检并施工断面，临时缺列交由区块施工延后重试。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.decoration.ScenicGlassShell;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.util.WeakIdentityCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 按区块生成隧道截面、覆土、洞口、观景壳与灯具。 */
public final class RoadTunnelBuilder {
    static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    /** 隧道净空与铺路清空读取当前同一项配置。 */
    public static int clearHeight() {
        return Math.max(1, net.shiroha233.roadweaver.config.ConfigService.get()
                .roadAppearance().tunnelClearHeight());
    }

    /** 顶板在净空上方一格封口，避免将可步行净空算入实体屋顶。 */
    public static int roofOffset() { return clearHeight() + 1; }

    /** 明挖净空随地表抬升。终验和施工共用上限，以便提前排查会随开挖暴露的流体。 */
    static int portalClearHeight(int terrainY, int roadY) {
        return portalClearHeight(terrainY, roadY, clearHeight());
    }

    public static int portalClearHeight(int terrainY, int roadY, int clearHeight) {
        return Math.min(MAX_PORTAL_CLEAR_HEIGHT, Math.max(clearHeight + 1, terrainY - roadY + 1));
    }

    /** 覆土决定密封或开放口部，不能把地表薄层一律封成洞体。 */
    public static int minOverburden() { return roofOffset() + 1; }
    /** 顶板与开放水之间保留实岩层；海床高度须先扣顶板偏移再扣覆土，不能把水当岩石。 */
    public static final int ROCKS_ABOVE_ROOF = 2;
    static final int SIDE_CLEARANCE = 1;
    static final int WALL_OFFSET = 2;
    /** 隧道灯按站序间隔设置；该间隔并非严格世界格距离。 */
    static final int LANTERN_INTERVAL = 10;
    /** 观景隧道与水下跨越共用壳层尺寸，保持截面衔接。 */
    static final int DOME_RADIUS = ScenicGlassShell.RADIUS;
    /** 查询当前配置的起拱高度，已生成计划的施工使用计划自身的尺寸。 */
    static int domeSpring() {
        return roofOffset() + 2 - DOME_RADIUS;
    }
    /** 洞口只处理局部入口，不能以口部标记剥掉整座山。 */
    public static final int MAX_PORTAL_CLEAR_HEIGHT = 16;
    static final AtomicLong PORTAL_SECTIONS = new AtomicLong();
    static final AtomicLong BLOCKED_SECTIONS = new AtomicLong();
    static final AtomicLong PROTECTED_GAP_SECTIONS = new AtomicLong();
    /** 站索引反查允许的坐标漂移（格）；站序列被重建过时会漂 1~2 格。 */
    static final int STATION_XZ_FALLBACK_TOLERANCE = 4;
    static final AtomicLong STATION_FALLBACK_HITS = new AtomicLong();
    static final AtomicLong STATION_FALLBACK_MISSES = new AtomicLong();
    static final Map<net.minecraft.server.level.ServerLevel, WeakIdentityCache<RoadData, ConcurrentHashMap<SpanKey, SpanState>>> SPAN_STATES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private RoadTunnelBuilder() {
    }

    /** 单站预检输入，配置由施工片段入口冻结，区块只限定本次写入归属。 */
    public record SegmentRequest(RoadData road, RoadSegmentPlacement segment, int index,
            List<BlockPos> centers, int[] profile, boolean externalJunction,
            net.minecraft.world.level.ChunkPos chunk, TunnelBuildSettings settings) {}

    public static void processSegment(WorldGenLevel world, RoadData road, RoadSegmentPlacement segment,
            int segmentIndex, List<BlockPos> centers, int[] profile, Consumer<TunnelPlan> construction) {
        processSegment(world, road, segment, segmentIndex, centers, profile, false, construction);
    }

    public static void processSegment(WorldGenLevel world, RoadData road, RoadSegmentPlacement segment,
            int segmentIndex, List<BlockPos> centers, int[] profile, boolean externalJunction,
            Consumer<TunnelPlan> construction) {
        processSegment(world, road, segment, segmentIndex, centers, profile, externalJunction, construction, null);
    }

    public static void processSegment(WorldGenLevel world, RoadData road, RoadSegmentPlacement segment,
            int segmentIndex, List<BlockPos> centers, int[] profile, boolean externalJunction,
            Consumer<TunnelPlan> construction, net.minecraft.world.level.ChunkPos currentChunk) {
        processSegment(world, new SegmentRequest(road, segment, segmentIndex, centers, profile,
                externalJunction, currentChunk, TunnelBuildSettings.from(ConfigService.get())), construction);
    }

    public static void processSegment(WorldGenLevel world, SegmentRequest request, Consumer<TunnelPlan> construction) {
        if (construction == null) return;
        var road = request.road();
        var segment = request.segment();
        int segmentIndex = request.index();
        var centers = request.centers();
        var profile = request.profile();
        boolean externalJunction = request.externalJunction();
        Span span = PlannedSectionBuilder.findSpan(road == null ? null : road.spans(), centers, segmentIndex);
        boolean junction = externalJunction || PlannedSectionBuilder.isInSpan(road == null ? null : road.spans(), centers,
                segmentIndex, SpanType.TUNNEL_JUNCTION);
        if (span == null && junction) {
            span = new Span(Math.max(0, segmentIndex - 1), Math.min(centers.size() - 1, segmentIndex + 1));
        }
        if (span == null || world == null) {
            construction.accept(TunnelPlan.none());
            return;
        }
        LOGGER.info("【当前隧道跨度和路口位置】 " + "RoadWeaver tunnel span segment={} span={}..{} len={} center={},{} junction={}",
                segmentIndex, span.start(), span.end(), span.length(centers),
                segment == null || segment.middlePos() == null ? -1 : segment.middlePos().getX(),
                segment == null || segment.middlePos() == null ? -1 : segment.middlePos().getZ(),
                junction);
        SpanState state = PlannedSectionBuilder.spanState(world.getLevel(), road, span, request.settings().clearHeight());
        TunnelPlan plan;
        // 消费者可能立即铺路；先结束只读阶段的计时，避免把落块计进探测。
        try (var timing = TunnelReadTiming.begin("probe", segment == null ? null : segment.middlePos())) {
            prepareSpanState(state, road, centers, profile, span, request.settings());
            plan = preflight(world, request, span, state, junction);
            if (timing != null) timing.completed = true;
        }
        construction.accept(plan);
    }

    static void prepareSpanState(WorldGenLevel world, SpanState state, RoadData road,
            List<BlockPos> centers, int[] profile, Span span) {
        prepareSpanState(state, road, centers, profile, span, TunnelBuildSettings.from(ConfigService.get()));
    }

    private static void prepareSpanState(SpanState state, RoadData road, List<BlockPos> centers,
            int[] profile, Span span, TunnelBuildSettings settings) {
        synchronized (state.lock) {
            state.prepareLanterns(road, centers, profile, span, settings.clearHeight());
        }
    }

    static TunnelPlan preflight(WorldGenLevel world, RoadData road, RoadSegmentPlacement segment,
            int segmentIndex, List<BlockPos> centers, int[] profile, Span span, SpanState state,
            boolean junction, boolean externalJunction) {
        return preflight(world, new SegmentRequest(road, segment, segmentIndex, centers, profile,
                externalJunction, null, TunnelBuildSettings.from(ConfigService.get())), span, state, junction);
    }

    private static TunnelPlan preflight(WorldGenLevel world, SegmentRequest request,
            Span span, SpanState state, boolean junction) {
        var road = request.road();
        var segment = request.segment();
        int segmentIndex = request.index();
        var centers = request.centers();
        var profile = request.profile();
        var settings = request.settings();
        var currentChunk = request.chunk();
        if (world == null || road == null || segment == null || centers == null || profile == null || span == null) {
            return TunnelPlan.blockedPlan("missing-tunnel-input");
        }
        PlannedSection section = PlannedSectionBuilder.plannedSection(segment, segmentIndex, centers, profile, span.start());
        if (section == null) {
            return reject(world, road, centers, span, segmentIndex, "invalid-section", null);
        }
        // 完整断面决定角色与安全，缺邻列要在首次世界读取前等待，不能把加载失败容忍成可挖。
        if (currentChunk != null) for (var column : TunnelConstructionFootprint.constructionColumns(section)) {
            net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds
                    .requireAvailable(world, currentChunk, column, segmentIndex);
        }
        boolean scenicWater = ScenicDomeBuilder.containsWater(world, section.interior(), settings.roofOffset())
                || ScenicDomeBuilder.containsWater(world, section.walls(), settings.roofOffset());
        boolean halfOpen = !junction && segment.openTunnelSide() != 0;
        if (halfOpen && scenicWater) {
            return reject(world, road, centers, span, segmentIndex, "fluid-in-half-open-section", segment.middlePos());
        }
        if (!halfOpen && !scenicWater && ScenicDomeBuilder.hasScenicShell(world, section, settings.roofOffset())) {
            scenicWater = true;
            LOGGER.info("【复建保留已排干观景隧道的封水壳】 [ROAD-TUNNEL-SEAL] segment={} center={} source=existing-glass",
                    segmentIndex, segment.middlePos());
        }
        // 与终验共用定稿断面，邻块施工顺序不会改变洞口和洞身。
        boolean portal = !junction && TunnelStationRoles.isPortal(world.getLevel(), road, centers,
                profile, segmentIndex, span.start(), span.end(), null, settings.roofOffset());
        var proposed = new TunnelPlan(section.interior(), section.walls(), section.lantern(),
                segmentIndex % LANTERN_INTERVAL == 0, road, portal, junction,
                scenicWater, false, false, halfOpen, null, settings);
        var sealConflict = ScenicDomeBuilder.requiredSealConflict(world, proposed, TunnelBoreFootprint.of(road, settings));
        if (sealConflict != null) {
            LOGGER.warn("【观景必需封水壳与定稿道路净空冲突，本站拒建】 [ROAD-SCENIC-CLEARANCE] role=required segment={} roadStation={} pos={} reason=scenic-seal-conflicts-planned-road",
                    segmentIndex, sealConflict.roadStation(), sealConflict.position());
            return TunnelPlan.blockedPlan("scenic-seal-conflicts-planned-road");
        }
        SafetyCheck check;
        if (junction) {
            check = PortalSafetyRules.junctionSafe(world, road, section, state, request.externalJunction(), settings);
        } else if (portal) {
            check = PortalSafetyRules.portalSafe(world, road, section, state, settings);
        } else {
            check = sectionSafe(world, road, section, state, halfOpen, settings.roofOffset());
        }
        if (!check.safe()) {
            if (isHardProtectionFailure(check.reason())) {
                if (!isHeadroomOnly(check.reason())) {
                    return protectedGapPlan(road, centers, span, segmentIndex,
                            check.reason(), check.position());
                }
                // N-10 乙：`protected-headroom` 只是
                // **头顶净空被一个方块挡住**，它没有理由让整站消失 —— 整站跳过等于在隧道墙上
                // 破一个 2 格宽的洞（真机 N-10：一个方块 (-143,97,208) 卡死连续两站 1151/1152）。
                // 改为照常建洞身：apply() 的逐列清障本来就会在这一列停在保护方块之前，
                // 那一列的顶板也随之被跳过 —— 结果从「墙上一个洞」变成「头顶一块石头没清」。
                // 注意：不要把它改回 protectedGapPlan，也不要退回 T-22 之前的整段降级
                // （那会产生「洞→未挖墙→洞」的残墙，是这条线最差的一档）。
                LOGGER.info("【洞顶净空否决已保留为洞身，跳过屋顶】 " + "RoadWeaver tunnel headroom veto kept as bore segment={} reason={} pos={} "
                                + "action=keep_bore_skip_roof",
                        segmentIndex, check.reason(), check.position());
            } else {
                return reject(world, road, centers, span, segmentIndex, check.reason(), check.position());
            }
        }
        if (LOGGER.isInfoEnabled()) {
            BlockPos center = segment == null ? null : segment.middlePos();
            int roadY = profile == null || segmentIndex < 0 || segmentIndex >= profile.length
                    ? -1 : profile[segmentIndex];
            int terrainY = center == null ? -1 :
                    TunnelReadTiming.terrain(world, center.getX(), center.getZ());
            LOGGER.info("【隧道断面角色和覆土高度】 " + "RoadWeaver tunnel section segment={} role={} roadY={} terrainY={} "
                            + "overburden={} center={},{}",
                    segmentIndex,
                    halfOpen ? "HALF_OPEN" : junction ? "JUNCTION" : (portal ? "PORTAL" : "SEALED"),
                    roadY, terrainY, terrainY - roadY,
                    center == null ? -1 : center.getX(),
                    center == null ? -1 : center.getZ());
        }
        return proposed;
    }

    /** 定稿角色决定洞身形式；逐列检查流体与保护，薄覆土不提前结束安全检查。 */
    static SafetyCheck sectionSafe(WorldGenLevel world, RoadData road, PlannedSection section, SpanState state, boolean halfOpen) {
        return sectionSafe(world, road, section, state, halfOpen, roofOffset());
    }

    private static SafetyCheck sectionSafe(WorldGenLevel world, RoadData road, PlannedSection section,
            SpanState state, boolean halfOpen, int roofOffset) {
        SafetyCheck roadbed = PortalSafetyRules.roadbedSafe(world, road, section);
        if (!roadbed.safe()) return roadbed;
        for (BlockPos column : section.interior()) {
            if (!PlannedSectionBuilder.columnAvailableWithoutLoading(world, column)) {
                throw new net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan.Deferred();
            }
            int terrain = TunnelReadTiming.terrain(world, column.getX(), column.getZ());
            if (column.getY() < world.getMinBuildHeight()
                    || column.getY() + roofOffset >= world.getMaxBuildHeight()) {
                return SafetyCheck.failure("invalid-section-height", column);
            }
            int fromDy = section.isRoadColumn(column) ? 0 : 1;
            for (int dy = fromDy; dy <= roofOffset; dy++) {
                BlockPos volume = column.above(dy);
                BlockState block = TunnelReadTiming.block(world, volume);
                if (!block.getFluidState().isEmpty()
                        && (halfOpen || !block.getFluidState().is(FluidTags.WATER))) {
                    return SafetyCheck.failure("fluid-in-volume", volume);
                }
                if (PortalSafetyRules.isProtectedTunnelBlock(world, road, volume, block, state, terrain)) {
                    // T-22 分级净空:洞顶层(dy>=3)的保护方块不阻断贯通 ——
                    // apply() 只清空到保护块下方,dy=1..2 的空气层保留
                    // ≥2 格通行净空,该列放弃人工顶板。dy<=2(通行空间内)
                    // 的保护仍然拒绝,由逐站 PROTECTED_GAP 兜底。
                    if (dy >= 3) continue;
                    return SafetyCheck.failure("protected-block", volume);
                }
            }
        }
        for (BlockPos wall : section.walls()) {
            if (!PlannedSectionBuilder.columnAvailableWithoutLoading(world, wall)) {
                throw new net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan.Deferred();
            }
            if (wall.getY() < world.getMinBuildHeight()
                    || wall.getY() + roofOffset >= world.getMaxBuildHeight()) {
                return SafetyCheck.failure("invalid-wall-height", wall);
            }
            for (int dy = 0; dy <= roofOffset; dy++) {
                BlockPos volume = wall.above(dy);
                BlockState block = TunnelReadTiming.block(world, volume);
                if (!block.getFluidState().isEmpty()
                        && !block.getFluidState().is(FluidTags.WATER)) {
                    return SafetyCheck.failure("fluid-in-wall-volume", volume);
                }
                // 洞壳处的硬保护逐体素跳过，保留洞内站点的可施工部分。

            }
        }
        return SafetyCheck.success();
    }

    /** 在铺路器写入选定甲板后调用，避免壳层覆盖或悬离实际路面。 */
    public static void apply(WorldGenLevel world, TunnelPlan plan) {
        apply(world, plan, null);
    }

    public static void apply(WorldGenLevel world, TunnelPlan plan, net.minecraft.world.level.ChunkPos currentChunk) {
        if (world == null || plan == null || !plan.active()) return;
        if (currentChunk != null) {
            var section = new PlannedSection(List.of(), plan.interior(), plan.walls(), plan.shell(), plan.lantern());
            for (var column : TunnelConstructionFootprint.constructionColumns(section)) {
                net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds
                        .requireAvailable(world, currentChunk, column, -1);
            }
        }
        try (var timing = TunnelReadTiming.begin("apply", plan.interior().isEmpty() ? null : plan.interior().get(0))) {
            applyActive(world, plan, currentChunk);
            if (timing != null) timing.completed = true;
        }
    }

    private static void applyActive(WorldGenLevel world, TunnelPlan plan, net.minecraft.world.level.ChunkPos currentChunk) {
        BlockState stone = Blocks.STONE_BRICKS.defaultBlockState();
        // 弯道两侧的截面会相交，必须先保留整条定稿隧道的通行体积，再落衬砌。
        var bore = TunnelBoreFootprint.of(plan.road(), plan.settings());
        // 水下浅埋段也可能被标作洞口，观景封水壳仍需连续顶板，不能等流体 tick 后回灌。
        boolean enclosed = plan.scenic() || (!plan.portal() && !plan.junction());
        BlockPos spanStart = plan.interior().isEmpty() ? null : plan.interior().get(0);
        double spanLength = ScenicDomeBuilder.scenicSpanLength(plan);
        int builtColumns = 0;
        int roofedColumns = 0;
        // 洞身净空到底清了多少格、有多少列没清到底、留了多少盏灯。
        // 用户方案要求「从地板往上清 tunnelClearHeight 格 × 断面宽，跳过灯笼」，
        // 这三个数就是这条要求唯一的可核对证据。
        int clearedCells = 0;
        int missedColumns = 0;
        int lanternsKept = 0;
        int pavementKept = 0;
        int driedFloorCells = 0;
        int minOverburden = Integer.MAX_VALUE;
        int maxOverburden = Integer.MIN_VALUE;
        for (BlockPos interior : plan.interior()) {
            if (!net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds.contains(currentChunk, interior)) continue;
            // 逐列计算颜色，使长隧道沿纵向连续渐变。
            BlockState glass = ScenicDomeBuilder.scenicGlassState(ScenicDomeBuilder.scenicProgress(interior, spanStart, spanLength));
            int terrain = TunnelReadTiming.terrain(world, interior.getX(), interior.getZ());
            // 使用岩面高度计算覆土，海面行走高度会虚增海底覆土。

            int rock = TunnelReadTiming.rock(world, interior.getX(), interior.getZ());
            int overburden = rock - interior.getY();
            minOverburden = Math.min(minOverburden, overburden);
            maxOverburden = Math.max(maxOverburden, overburden);
            // 扩出的侧向洞内列没有经过铺路器，底层水源也必须排干，含水半砖只去水而保留脚面。
            BlockState floor = TunnelReadTiming.block(world, interior);
            if (plan.scenic() && floor.getFluidState().is(FluidTags.WATER) && !PortalSafetyRules.isWallOwned(interior)
                    && !RoadConstructionSafety.isProtectedTunnelVolumeWithoutStructures(world, interior, terrain)) {
                world.setBlock(interior, floor.hasProperty(BlockStateProperties.WATERLOGGED)
                        ? floor.setValue(BlockStateProperties.WATERLOGGED, false) : Blocks.AIR.defaultBlockState(), 3);
                driedFloorCells++;
            }
            // 挖空范围连续覆盖到顶板下方，洞口与封闭段使用相同净空，避免残留内部岩墙。

            int clearTo = plan.settings().roofOffset();
            if (plan.portal() || plan.junction()) {
                AboveColumnClearer.stabilizeFallingCap(world, interior, plan.road(), clearTo + 1);
            }
            // T-22: 逐块保护防御。sectionSafe 已容忍洞顶层(dy>=3)的保护方块;
            // 清空到第一块真保护为止 —— 保留其下 dy>=1 的全部空气(≥2 格通行
            // 净空),其上保持原山体,该列不再放置人工顶板。
            int clearTop = 0;
            for (int dy = 1; dy <= clearTo; dy++) {
                BlockPos volume = interior.above(dy);
                // 净空里已经挂着的灯笼一律保留（用户明确要求「不要清除灯笼」）。
                // 以前这里无条件 setBlock(AIR)，相邻 section 交错到同一列时会把灯一起削掉。
                if (TunnelReadTiming.block(world, volume).is(Blocks.LANTERN)) {
                    lanternsKept++;
                    clearTop = dy;
                    continue;
                }
                if (RoadConstructionSafety.isProtectedTunnelVolumeWithoutStructures(world, volume, terrain)) {
                    break;
                }
                // 长城列不参与隧道清障：隧道贴墙走时不能把墙内体素清成空气。
                // 只读否决 —— 隧道走向与规划完全不受影响，只是这一列不再往上清。
                if (net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor(
                        net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.CUT,
                        volume.getX(), volume.getY(), volume.getZ())) {
                    break;
                }
                // 扩列的净空可能低于相邻站路面，只跳过实际计划铺面格，不能豁免整列或整段洞体。
                var pavementState = TunnelReadTiming.block(world, volume);
                boolean wetPavement = plan.scenic() && pavementState.getFluidState().is(FluidTags.WATER)
                        && pavementState.getBlock() instanceof net.minecraft.world.level.block.SlabBlock
                        && pavementState.hasProperty(BlockStateProperties.WATERLOGGED);
                var dryPavement = wetPavement ? pavementState.setValue(BlockStateProperties.WATERLOGGED, false) : pavementState;
                if (bore.preservesPavement(world, plan.road(), volume, dryPavement)) {
                    if (wetPavement) {
                        world.setBlock(volume, dryPavement, 3);
                        driedFloorCells++;
                    }
                    pavementKept++;
                    clearTop = dy;
                    continue;
                }
                world.setBlock(volume, Blocks.AIR.defaultBlockState(), 3);
                clearedCells++;
                clearTop = dy;
            }
            if (clearTop < clearTo) missedColumns++;
            // 山体足以覆盖顶板时才封顶，裸露洞口保持自然开口以接通外路。

            if (enclosed && clearTop == plan.settings().roofOffset()) {
                BlockPos roof = interior.above(plan.settings().roofOffset());
                if (!bore.contains(roof)
                        && !RoadConstructionSafety.isProtectedTunnelVolumeWithoutStructures(world, roof, terrain) && !PortalSafetyRules.isWallOwned(roof)) {
                    world.setBlock(roof, plan.scenic() ? glass : stone, 3);
                    roofedColumns++;
                }
            }
            builtColumns++;
        }
        if (plan.scenic()) {
            // 保留路面地板，以玻璃封闭两侧与顶部，形成水下观景管道。

            ScenicDomeBuilder.placeScenicDome(world, plan, bore, spanStart, spanLength, currentChunk);
            if (plan.settings().drySeal()) PortalSafetyRules.sealBore(world, plan, currentChunk);
        } else if (plan.portal()) {
            PortalSafetyRules.clearLegacyPortalWalls(world, plan, currentChunk);
        } else if (!plan.junction()) {
            for (BlockPos wall : plan.walls()) {
                if (!net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds.contains(currentChunk, wall)) continue;
                int terrain = TunnelReadTiming.terrain(world, wall.getX(), wall.getZ());
                // 仅当岩体终止且上方无敞水时跳过侧墙，避免山坡与海水交界漏封。

                // 半开放段已定稿人工侧墙，天然岩体只需承托墙基，余下墙高按图铺设。
                if (!plan.halfOpen() && TunnelReadTiming.rock(world, wall.getX(), wall.getZ())
                        < wall.getY() + plan.settings().roofOffset() && !PortalSafetyRules.isWaterAboveRoof(world, wall, plan.settings().roofOffset())) continue;
                for (int dy = 0; dy <= plan.settings().roofOffset(); dy++) {
                    BlockPos volume = wall.above(dy);
                    // 洞外壳遇硬保护时逐格保留原物，避免拒绝整个截面。

                    if (bore.contains(volume) || RoadConstructionSafety.isProtectedTunnelVolume(world, volume, plan.road(),
                            TunnelReadTiming.block(world, volume), terrain) || PortalSafetyRules.isWallOwned(volume)) {
                        continue;
                    }
                    world.setBlock(volume, stone, 3);
                }
            }
            // 封闭洞须同步止水，具体规则见sealBore。
            if (!plan.halfOpen() && plan.settings().drySeal()) PortalSafetyRules.sealBore(world, plan, currentChunk);
        }
        // 观景段由玻璃拱壳封闭，按海床被归为洞口时仍需布灯。
        //

        boolean litSection = plan.scenic() || (!plan.portal() && !plan.junction());
        if (litSection && plan.lantern() != null && plan.placeLantern()
                && net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkBounds.contains(currentChunk, plan.lantern())) {
            BlockPos lantern = plan.lantern().above(plan.settings().clearHeight());
            if (!RoadConstructionSafety.isProtectedTunnelVolumeWithoutStructures(world, lantern, terrainHeightAt(world, plan.lantern())) && !PortalSafetyRules.isWallOwned(lantern)) {
                world.setBlock(lantern,
                        Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, true), 3);
            }
        }
        BlockPos sample = plan.interior().get(0);
        LOGGER.info("【隧道断面落块、净空、灯笼及相邻铺面保留统计】 " + "RoadWeaver tunnel built role={} columns={} roofed={}/{} overburden={}..{} "
                        + "cleared={} missed={} lanternsKept={} pavementKept={} at {},{} y={} scenic={} enclosed={} driedFloorCells={}",
                plan.halfOpen() ? "HALF_OPEN" : plan.portal() ? "PORTAL" : (plan.junction() ? "JUNCTION" : "SEALED"),
                builtColumns, roofedColumns, plan.interior().size(),
                minOverburden, maxOverburden,
                clearedCells, missedColumns, lanternsKept, pavementKept,
                sample.getX(), sample.getZ(), sample.getY(), plan.scenic(), enclosed, driedFloorCells);
        if (plan.portal() && !plan.scenic()) {
            long count = PORTAL_SECTIONS.incrementAndGet();
            if (count <= 8 || count % 128 == 0) {
                BlockPos center = plan.interior().get(plan.interior().size() / 2);
                LOGGER.info("【隧道洞口断面已敞开】 " + "RoadWeaver opened tunnel portal section at {},{} y={} count={}",
                        center.getX(), center.getZ(), center.getY(), count);
            }
        }
    }

    /** 仅读取当前区域地形；无世界或位置返回未知哨兵，不触发加载。 */
    static int terrainHeightAt(WorldGenLevel world, BlockPos pos) {
        return pos == null || world == null
                ? Integer.MIN_VALUE
                : TunnelReadTiming.terrain(world, pos.getX(), pos.getZ());
    }

    /**
     * 将基岩、方块实体、禁替换标签、已确认建筑实块、地表预留树干和保护区视为硬保护。命中站点保留显式缺口，相邻站继续按隧道施工，包含洞口及交汇净空保护。
     */
    static boolean isHardProtectionFailure(String reason) {
        return "protected-block".equals(reason)
                || "protected-roadbed".equals(reason)
                // AboveColumnClearer 会把它写成 `protected-headroom:<blockId>`，
                // 把挡住净空的方块名带进日志（N-10 的取证需求），所以这里必须按前缀判。
                || (reason != null && reason.startsWith("protected-headroom"));
    }

    /** {@code protected-headroom[:blockId]} —— 只否掉头顶净空，不否掉整站（见 preflight 里的 N-10 乙）。 */
    static boolean isHeadroomOnly(String reason) {
        return reason != null && reason.startsWith("protected-headroom");
    }

    static TunnelPlan protectedGapPlan(RoadData road, List<BlockPos> centers, Span span,
            int segmentIndex, String reason, BlockPos position) {
        long count = PROTECTED_GAP_SECTIONS.incrementAndGet();
        if (count <= 32 || count % 128 == 0) {
            BlockPos center = centers != null && segmentIndex >= 0 && segmentIndex < centers.size()
                    ? centers.get(segmentIndex) : null;
            LOGGER.warn("【隧道站点受保护，跳过该站并保留隧道跨度类型】 " + "RoadWeaver tunnel PROTECTED_GAP road={}->{} segment={} span={}..{} reason={} center={} pos={} "
                            + "count={} action=skip_station span_stays_tunnel",
                    road == null ? RoadData.NO_OWNER_2D : road.ownerA2dKey(),
                    road == null ? RoadData.NO_OWNER_2D : road.ownerB2dKey(),
                    segmentIndex, span == null ? -1 : span.start(), span == null ? -1 : span.end(),
                    reason, center, position, count);
        }
        return TunnelPlan.protectedGapPlan();
    }

    static TunnelPlan reject(WorldGenLevel world, RoadData road, List<BlockPos> centers, Span span,
            int segmentIndex, String reason, BlockPos position) {
        long count = BLOCKED_SECTIONS.incrementAndGet();
        // 拒建只影响当前站，独立区块仍按定稿施工，受阻站可以由补建重试。
        if (count <= 32 || count % 128 == 0) {
            BlockPos center = centers != null && segmentIndex >= 0 && segmentIndex < centers.size()
                    ? centers.get(segmentIndex) : null;
            LOGGER.warn("【隧道断面施工被阻挡】 " + "RoadWeaver blocked tunnel section road={}->{} segment={} span={}..{} reason={} center={} pos={} count={}",
                    road == null ? RoadData.NO_OWNER_2D : road.ownerA2dKey(),
                    road == null ? RoadData.NO_OWNER_2D : road.ownerB2dKey(),
                    segmentIndex, span == null ? -1 : span.start(), span == null ? -1 : span.end(),
                    reason, center, position, count);
        }
        return TunnelPlan.blockedPlan(reason);
    }

    /** 从已有洞内坐标选最近点，避免以玻璃渐变进度误当最近距离。 */
    static BlockPos nearestInterior(BlockPos target, List<BlockPos> interior) {
        if (target == null || interior == null || interior.isEmpty()) return null;
        BlockPos nearest = null;
        long distance = Long.MAX_VALUE;
        for (BlockPos candidate : interior) {
            if (candidate == null) continue;
            long dx = (long) target.getX() - candidate.getX();
            long dz = (long) target.getZ() - candidate.getZ();
            long current = dx * dx + dz * dz;
            if (current < distance) {
                distance = current;
                nearest = candidate;
            }
        }
        return nearest;
    }

    /** 运行期回填可检查已加载区块，禁止为预检申请加载新区块。 */
    public static void clearForLevel(net.minecraft.server.level.ServerLevel level) {
        if (level == null) return;
        synchronized (SPAN_STATES) { SPAN_STATES.remove(level); }
    }

    public static void clearAll() {
        TunnelStationRoles.clear();
        synchronized (SPAN_STATES) { SPAN_STATES.clear(); }
        TunnelClearLedger.reset();
    }

}
