/* 文件职责：执行单站桥隧、铺路和装饰编排；世界读写经端口，片段状态独立持有。 */
package net.shiroha233.roadweaver.pathlogic.construction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.decoration.system.DecorationPlanner;
import net.shiroha233.roadweaver.decoration.system.PlacementRules;
import net.shiroha233.roadweaver.decoration.system.RoadBlockPlacer;
import net.shiroha233.roadweaver.decoration.system.SurfacePlacementUtil;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew.PlacementResult;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlannerNew.PlacementRequest;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkSlice;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionFootprint;
import net.shiroha233.roadweaver.util.TaskFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.*;

import java.util.function.IntPredicate;
import java.util.function.IntConsumer;

public final class ConstructionStationWork implements java.util.function.IntConsumer {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");

    /** 首站涉及的铺面和净空类型统一在施工包登记。只初始化类，世界数据仍由施工线程读取。 */
    public static List<Class<?>> prewarmTypes() {
        return List.of(ConstructionStationWork.class, WorldConstructionStationAccess.class,
                ConstructionSliceState.class, ConstructionStationCursor.class, ConstructionChunkBounds.class,
                ConstructionGround.class, RoadFluidClearance.class, SegmentPaver.class,
                SegmentPavingWork.class, PavingMaterials.class, RoadsideClearance.class,
                PlacementRules.class, SurfacePlacementUtil.class, RoadBlockPlacer.class, AboveColumnClearer.class,
                it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap.class);
    }

    /** 仅归集本次准备结果；掩码和配置保持原引用语义，不宣称可跨tick冻结。 */
    public record Inputs(RoadData data,
            long roadFingerprint,
            ChunkPos currentChunk,
            RoadChunkSlice slice,
            ModConfig cfg,
            boolean bridgeEnabled,
            int roadType,
            int roadWidth,
            List<BlockState> materials,
            List<BlockState> slabMaterials,
            List<RoadSegmentPlacement> segments,
            List<BlockPos> middlePositions,
            boolean[] isBridge,
            List<int[]> bridgeRanges,
            boolean[] skipSegments,
            ConstructionSpanMasks.Masks spanMasks,
            boolean useBuoysInstead,
            boolean useBuoysWhenSkipped,
            boolean[] buoyMarkersForBridge,
            boolean[] buoyMarkersForSkipped,
            BridgeSegment bridgeSegment,
            BridgeSegmentPlanner.Context bridgeCtx,
            BuildFrame.Frames buildFrame) {}
    private final Inputs inputs;
    private final ConstructionSliceState state;
    private final ConstructionStationAccess access;
    private final IntPredicate claim;
    private final IntConsumer releaseClaim;
    private final Set<Decoration> decorations;
    private final RandomSource random;
    private final Map<Integer,String> refusals;
    private BitSet builtBridgeStations;
    private TunnelConstructionFootprint tunnelFootprint;
    public ConstructionStationWork(Inputs inputs, ConstructionSliceState state,
            ConstructionStationAccess access, IntPredicate claim, Set<Decoration> decorations,
            RandomSource random, Map<Integer,String> refusals) {
        this(inputs, state, access, claim, i -> {}, decorations, random, refusals);
    }
    public ConstructionStationWork(Inputs inputs, ConstructionSliceState state,
            ConstructionStationAccess access, IntPredicate claim, IntConsumer releaseClaim,
            Set<Decoration> decorations, RandomSource random, Map<Integer,String> refusals) {
        this.inputs = inputs;
        this.state = state;
        this.access = access;
        this.claim = claim;
        this.releaseClaim = releaseClaim;
        this.decorations = decorations;
        this.random = random;
        this.refusals = refusals;
    }

    /** 只在有共桥候选的区块收集真实完成的桥站，供同一轮后续切片读取。 */
    public void recordBuiltBridgeStations(BitSet stations) {
        builtBridgeStations = stations;
    }
    /** 依次判断本站归属、读取中心高程、施工和规划装饰；事务统一处理落地与结案。 */
    @Override
    public void accept(int i) {
        var spanMasks = inputs.spanMasks();
        // 共用站的实体和装饰由所有者道路施工，保护缺口沿用定稿。
        if (spanMasks.networkReuseAt(i) || spanMasks.protectedGapAt(i)) return;
        var middlePositions = inputs.middlePositions();
        BlockPos middle = middlePositions.get(i);
        boolean centerOwned = contains(inputs.currentChunk(), middle);
        boolean localPavement = centerOwned;
        boolean bridge = inputs.bridgeEnabled() && inputs.isBridge()[i];
        if (!centerOwned && !bridge) {
            localPavement = inputs.segments().get(i).positions().stream()
                    .anyMatch(pos -> contains(inputs.currentChunk(), pos));
            if (!localPavement) {
                // 洞壳索引属于当前施工事务，邻块站共用同一份定稿索引。
                if (tunnelFootprint == null) tunnelFootprint = TunnelConstructionFootprint.of(inputs.data());
                if (!tunnelFootprint.stationTouchesChunk(i, inputs.currentChunk(), inputs.slice().isTunnelJunction(i))) return;
            }
        }
        if (!claim.test(i)) return;

        int segmentIndex = Math.max(0, Math.min(inputs.segments().size() - 2, i));
        BlockPos prev = middlePositions.get(Math.max(0, i - 2));
        BlockPos next = middlePositions.get(Math.min(middlePositions.size() - 1, i + 2));
        int[] profile = state.profile();
        int baseY = profile != null ? profile[i] : middle.getY();
        BlockPos averaged = null;
        if (centerOwned) {
            int sea = access.seaLevel();
            int motion = access.height(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, middle.getX(), middle.getZ());
            int surface = access.height(Heightmap.Types.WORLD_SURFACE_WG, middle.getX(), middle.getZ());
            int topY = motion > sea + 2 ? motion : surface;
            averaged = middle.atY(topY);
            if (profile == null) baseY = topY;
        }
        if (placeBuoyIfSkipped(i, middle, centerOwned)) return;
        if (bridge) {
            buildBridge(i, segmentIndex, baseY, centerOwned);
            return;
        }
        if (!buildPavement(i)) return;
        if (localPavement) state.markPaved();
        if (!centerOwned) return;

        // 路面已经铺好，路牌或灯位找不到可用地块时仍允许本站提交。
        try {
            ModConfig cfg = inputs.cfg();
            if (cfg.roadAppearance().roadSignsEnabled()) {
                access.bankSign(decorations, averaged, next, prev, inputs.roadWidth(), inputs.skipSegments(), i);
            }
            if (spanMasks.directCrossingAt(i) || inputs.isBridge()[i] || spanMasks.tunnelAt(i) || state.refused(i)) return;
            int lampInterval = Math.max(1, cfg.lampInterval());
            access.decorate(new DecorationPlanner.PlacementRequest(decorations, middle.atY(baseY), segmentIndex,
                    next, prev, middlePositions, inputs.roadWidth(), random,
                    inputs.buildFrame().stationSpacing().nearestToMultiple(segmentIndex, lampInterval),
                    lampInterval, inputs.roadType() == 0 ? DecorationPlanner.Mode.ARTIFICIAL : DecorationPlanner.Mode.NATURAL));
        } catch (RuntimeException failure) {
            handleDecorationFailure(inputs, "本站装饰 station=" + i, failure);
        }
    }

    /** 装饰可以跳过，计划待补和任务中断必须交回区块调度器。 */
    static void handleDecorationFailure(Inputs inputs, String action, RuntimeException failure) {
        TaskFailures.rethrowIfCancelledOrFatal(failure);
        if (TaskFailures.unwrap(failure) instanceof RoadChunkPlan.Deferred deferred) throw deferred;
        LOGGER.warn("【跳过装饰操作】 road={} chunk={} action={}",
                inputs.roadFingerprint(), inputs.currentChunk(), action, failure);
    }

    /** 跳过段和浮标桥只处理中心所属块，命中后结束本站实体施工。 */
    private boolean placeBuoyIfSkipped(int i, BlockPos middle, boolean centerOwned) {
        boolean[] skipped = inputs.skipSegments();
        if (skipped != null && i >= 0 && i < skipped.length && skipped[i]) {
            boolean[] markers = inputs.buoyMarkersForSkipped();
            if (centerOwned && inputs.useBuoysWhenSkipped() && markers != null && i < markers.length && markers[i]) {
                placeBuoy(i, middle);
            }
            return true;
        }
        boolean[] bridges = inputs.isBridge();
        if (inputs.useBuoysInstead() && bridges != null && i >= 0 && i < bridges.length && bridges[i]) {
            boolean[] markers = inputs.buoyMarkersForBridge();
            if (centerOwned && markers != null && i < markers.length && markers[i]) {
                placeBuoy(i, middle);
            }
            return true;
        }
        return false;
    }

    /** 浮标属于跳过段的提示装饰，放置失败仍须让游标继续处理后续道路站。 */
    private void placeBuoy(int station, BlockPos middle) {
        try {
            access.buoy(middle, access.seaLevel(), random, inputs.cfg());
        } catch (RuntimeException failure) {
            handleDecorationFailure(inputs, "浮标 station=" + station, failure);
        }
    }

    /** 模板缺甲板时转程序桥，明确拒建则保留缺口；共桥台账只记录实际建成的站。 */
    private void buildBridge(int i, int segmentIndex, int actualDeckY, boolean centerOwned) {
        var data = inputs.data();
        var seg = inputs.segments().get(i);
        var middlePositions = inputs.middlePositions();
        BlockPos middle = middlePositions.get(i);
        BlockPos prev = middlePositions.get(Math.max(0, i - 2));
        BlockPos next = middlePositions.get(Math.min(middlePositions.size() - 1, i + 2));
        var bridgeSegment = inputs.bridgeSegment();
        var bridgeCtx = inputs.bridgeCtx();
        ModConfig cfg = inputs.cfg();
        var line = bridgeSegment.getLine(i);
        boolean ownsDeck = centerOwned || bridgeCtx.hasLocalDeck(seg, line);
        boolean waterCorridor = (ownsDeck || bridgeCtx.hasLocalShell(seg, prev, next, line))
                && bridgeCtx.plannedSubmerged(i, seg, line, actualDeckY);
        // 淹没站使用完整封护断面，同一模板不能只替换其中一块甲板。
        PlacementResult template = line == null || waterCorridor ? PlacementResult.NO_DECK
                : access.templateBridge(new PlacementRequest(inputs.currentChunk(), data, line, seg, middle, prev,
                        actualDeckY, bridgeSegment.isLanding(i), () -> bridgeCtx.drySpan(i)));
        // 仅有投影余量落在本块时不换工法，避免在模板旁另起程序桥或桥墩。
        if (template == PlacementResult.OUTSIDE) return;
        if (template == PlacementResult.BLOCKED) {
            refusals.putIfAbsent(i, "protected-bridge-template");
            state.refuse(i);
            releaseClaim.accept(i);
            LOGGER.warn("【模板桥遇到保护方块或净空受阻，站点暂未完工】 road={} segment={} pos={}",
                    inputs.roadFingerprint(), i, middle);
            return;
        }
        if (template == PlacementResult.NO_DECK) {
            BlockPos pierCenter = line == null ? middle : line.mapRoadPosition(middle);
            boolean localPier = cfg.bridgePierMaxHeight() > 0
                    && segmentIndex % Math.max(3, cfg.bridgePierInterval()) == 0
                    && bridgeCtx.hasLocalPier(pierCenter, cfg.bridgePierWidth());
            if (!ownsDeck && !waterCorridor && !localPier) return;
            BridgeSegmentPlanner.ConstructionResult result;
            try {
                result = access.proceduralBridgeResult(new BridgeSegmentPlanner.SegmentRequest(data, seg, middle, prev, next,
                        actualDeckY, segmentIndex, cfg, inputs.bridgeRanges(), i, bridgeCtx, line));
            } catch (RoadChunkPlan.Deferred unavailable) {
                releaseClaim.accept(i);
                throw unavailable;
            }
            if (result == BridgeSegmentPlanner.ConstructionResult.RETRY) {
                // 未落成的桥板不写永久缺口。下一次区块事务重新准备现场后补建。
                releaseClaim.accept(i);
                throw new RoadChunkPlan.Deferred();
            }
            if (result == BridgeSegmentPlanner.ConstructionResult.PROTECTED) {
                refusals.putIfAbsent(i, "protected-bridge-construction");
                state.refuse(i);
                releaseClaim.accept(i);
                LOGGER.warn("【桥梁站点施工失败】 RoadWeaver bridge segment construction failed road={} segment={} pos={}",
                        data.hasOwnerPair() ? data.ownerA2dKey() + "->" + data.ownerB2dKey() : "unknown", i, middle);
                return;
            }
        }
        if (ownsDeck && !state.paved()) {
            // 曲桥可能把本块的中线移到邻块，只按映射后确有甲板的区块报首块。
            var deck = line == null ? seg.positions() : line.mapRoadPositions(seg.positions());
            if (deck.stream().anyMatch(column -> contains(inputs.currentChunk(), column))) state.markPaved();
        }
        if (builtBridgeStations != null) builtBridgeStations.set(i);
    }

    /** 隧道预检、求坡、铺面和洞壳写入在同一同步作用域内完成，只有全部成功才允许规划装饰。 */
    private boolean buildPavement(int i) {
        var data = inputs.data();
        var seg = inputs.segments().get(i);
        var middlePositions = inputs.middlePositions();
        int[] baseYArr = state.profile();
        ChunkPos currentChunk = inputs.currentChunk();
        // 端口同步消费计划，局部结果只用于把回调内的施工结论交回本站编排。
        boolean[] completed = {false};
        try {
            access.tunnel(data, seg, i, middlePositions, baseYArr, inputs.slice().isTunnelJunction(i), tunnel -> {
                if (tunnel.blocked()) {
                    String reason = tunnel.protectedGap() ? "protected-tunnel-volume" : tunnel.refusalReason();
                    if (tunnel.protectedGap()) {
                        LOGGER.warn("【隧道站点按保护缺口跳过，跨度仍保持隧道类型】 RoadWeaver tunnel station skipped as PROTECTED_GAP road={} segment={} pos={} action=skip_station span_stays_tunnel",
                                data != null && data.hasOwnerPair() ? data.ownerA2dKey() + "->" + data.ownerB2dKey() : "unknown",
                                i, middlePositions.get(i));
                    }
                    // 拒建保留原高程。区块事务统一持久化明确原因并重编译缺口。
                    if (reason != null) {
                        refusals.putIfAbsent(i, reason);
                        state.refuse(i);
                    } else {
                        state.fail();
                    }
                    releaseClaim.accept(i);
                    return;
                }
                SegmentPaver.SegmentGrade grade = access.grade(seg, i, middlePositions, baseYArr, tunnel.active(),
                        inputs.spanMasks().preserveGradeAt(i), currentChunk);
                boolean paved = access.pave(new SegmentPaver.PaveRequest(data, seg, i, middlePositions, baseYArr, grade,
                        inputs.roadType(), inputs.materials(), inputs.slabMaterials(), random, inputs.cfg(), refusals,
                        tunnel.portal(), tunnel.active(), currentChunk));
                if (!paved) {
                    if (refusals.containsKey(i)) state.refuse(i);
                    else state.fail();
                    // 失败站撤回认领，缺口重放仍须重验岩浆、净空及路基。
                    releaseClaim.accept(i);
                    return;
                }
                access.apply(tunnel, currentChunk);
                completed[0] = true;
            }, currentChunk);
        } catch (RoadChunkPlan.Deferred unavailable) {
            // 临时缺邻列交回事务等待，不能变成永久拒建原因。
            releaseClaim.accept(i);
            throw unavailable;
        }
        return completed[0];
    }

    private static boolean contains(ChunkPos chunk, BlockPos pos) {
        return pos.getX() >= chunk.getMinBlockX() && pos.getX() <= chunk.getMaxBlockX()
                && pos.getZ() >= chunk.getMinBlockZ() && pos.getZ() <= chunk.getMaxBlockZ();
    }
}
