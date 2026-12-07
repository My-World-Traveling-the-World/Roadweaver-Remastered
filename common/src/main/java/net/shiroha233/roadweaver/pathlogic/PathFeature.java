/* 文件职责：实现普通道路的世界生成入口。 */
package net.shiroha233.roadweaver.pathlogic;

// 日志保留原诊断标记与字段以兼容分析工具；中文主说明使用编译期常量，避免热路径翻译开销。

import static net.shiroha233.roadweaver.pathlogic.structures.WorldgenAvoidance.*;
import com.mojang.serialization.Codec;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.pathlogic.metrics.RoadBuildEvidence;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeBuilder;
import net.shiroha233.roadweaver.pathlogic.bridge.SharedBridgeConstruction;
import net.shiroha233.roadweaver.config.PathFeatureConfig;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import net.shiroha233.roadweaver.decoration.system.DecorationExecutor;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeRangeCalculator;
import net.shiroha233.roadweaver.pathlogic.construction.BuildFrame;
import net.shiroha233.roadweaver.pathlogic.construction.BridgeApproachVolumes;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegmentPlanner;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.pathlogic.construction.RoadFluidClearance;
import net.shiroha233.roadweaver.pathlogic.pathcalc.HeightProfileService;
import net.shiroha233.roadweaver.pathlogic.bridge.BuoyMarkerPlanner;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkSlice;
import net.shiroha233.roadweaver.worldgen.road.RoadWorldgenPlanCache;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.core.model.ConstructionGapReport;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 道路世界生成 Feature
 */
public class PathFeature extends Feature<PathFeatureConfig> {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    /** T-20C: 空计划(擦边)chunk 聚合诊断计数与周期性摘要窗口。 */
    private static final java.util.concurrent.atomic.AtomicLong EMPTY_WORLDGEN_PLAN_CHUNKS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong EMPTY_WORLDGEN_PLAN_SUMMARY_AT =
            new java.util.concurrent.atomic.AtomicLong();
    private static final long EMPTY_WORLDGEN_PLAN_SUMMARY_INTERVAL_MS = 60_000L;
    /**
     * T-25 终态:施工拒绝且局部修复(PROTECTED_GAP)不可用、已被标记为永久放弃的
     * chunk 计数与摘要窗口。用于确认"不再重试"是否真的生效(该值应收敛而非单调增长)。
     */
    private static final java.util.concurrent.atomic.AtomicLong ROAD_CHUNKS_ABANDONED =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong ROAD_CHUNKS_ABANDONED_SUMMARY_AT =
            new java.util.concurrent.atomic.AtomicLong();
    private static final long ROAD_CHUNKS_ABANDONED_SUMMARY_INTERVAL_MS = 60_000L;

    public PathFeature(Codec<PathFeatureConfig> codec) {
        super(codec);
    }

    @Override
    public boolean place(FeaturePlaceContext<PathFeatureConfig> ctx) {
        WorldGenLevel world = ctx.level();
        Level lvl = world.getLevel();
        if (!(lvl instanceof ServerLevel server) || !Level.OVERWORLD.equals(server.dimension()))
            return false;

        return placeChunk(world, server, new ChunkPos(ctx.origin()), ctx.random());
    }

    /** 世界生成和已加载区块回填共用施工入口，避免两条规则链漂移。 */
    public static boolean placeChunk(WorldGenLevel world,
                                     ServerLevel server,
                                     ChunkPos currentChunk,
                                     RandomSource random) {
        if (world == null || server == null || currentChunk == null || random == null
                || !Level.OVERWORLD.equals(server.dimension())) return false;

        ModConfig cfg = ConfigService.get();
        if (!cfg.roadAppearance().roadsEnabled()) return false;
        try { return placeChunk(world, server, currentChunk, random, cfg, null); }
        catch (RoadChunkPlan.Deferred unavailable) { return false; }
    }

    public enum LoadedPlacement { PLACED, EMPTY_PLAN, NO_PLACEMENT, DEFERRED }

    /** 回填先看当前计划再直接消费同一版本，不在两层各查一次 LRU。 */
    public static LoadedPlacement replayLoadedChunk(ServerLevel server, ChunkPos chunk, long randomSeed) {
        if (!RoadConstructionLedger.isAvailable(server)) return LoadedPlacement.DEFERRED;
        ModConfig cfg = ConfigService.get();
        return replayPlan(() -> RoadWorldgenPlanCache.get(server, chunk, cfg),
                plan -> placeChunk(server, server, chunk, RandomSource.create(randomSeed), cfg, plan));
    }

    static LoadedPlacement replayPlan(Supplier<RoadChunkPlan> load, Predicate<RoadChunkPlan> place) {
        RoadChunkPlan plan = load.get();
        if (!plan.isAvailable()) return LoadedPlacement.DEFERRED;
        // 空计划不用进入施工，也不能提前释放仍供世界生成使用的预留。
        if (plan.slices().isEmpty()) return LoadedPlacement.EMPTY_PLAN;
        try { return place.test(plan) ? LoadedPlacement.PLACED : LoadedPlacement.NO_PLACEMENT; }
        catch (RoadChunkPlan.Deferred unavailable) { return LoadedPlacement.DEFERRED; }
    }

    private static boolean placeChunk(WorldGenLevel world, ServerLevel server, ChunkPos currentChunk,
                                      RandomSource random, ModConfig cfg, RoadChunkPlan checkedPlan) {
        // 世界生成和回填都走这里，读失败必须在准备邻块和写第一块之前拒绝。
        if (!RoadConstructionLedger.isAvailable(server)) return false;
        // 事务所有者统一保证：新鲜计划最多重跑一次，装饰先于台账，所有出口释放保护预留。
        return new net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkTransaction<>(
                new net.shiroha233.roadweaver.pathlogic.construction.ConstructionChunkTransaction.Access<RoadChunkPlan>() {
            int averagingRadius;
            Set<ProcessedSegment> processedSegments;
            Set<Decoration> decorations;
            Set<Long> completedRoads;
            Set<Long> incompleteRoads;
            Map<Long, Object> constructionVersions;
            Map<Long, RefusalAccumulator> refusals;
            boolean refusalWriteFailed;

            @Override public RoadChunkPlan loadInitial() {
                return checkedPlan == null ? RoadWorldgenPlanCache.get(server, currentChunk, cfg) : checkedPlan;
            }
            @Override public boolean isEmpty(RoadChunkPlan plan) {
                plan.requireAvailable();
                return plan.slices().isEmpty();
            }
            @Override public void emptyPlan() {
                // A chunk that still lists road shards but compiles to an empty
                // plan means the worldgen plan cache is stale or the compiler
                // pruned the road here. This is the missing-construction case.
                var shards = RoadShardStorage.queryChunk(server, currentChunk);
                if (shards != null && !shards.isEmpty()) {
                    // Task 4: shard archives cover the width-radius disc around
                    // every station (RoadFootprint.addDisk), so a chunk touched
                    // only by that disc — or by a corridor replanned elsewhere
                    // since — compiles to an empty plan without being a gap.
                    // A real gap shows up in the compiler's 'produced 0
                    // localIndices' diagnostic with nonzero maskHits or
                    // chunkIntersects=true. Those compiler-internal counters
                    // are unavailable at this call site; the shard fingerprints
                    // and span counts below identify the roads to cross-check.
                    // T-20C: 明细降级为 debug(仅在 debug 开启时承担指纹计算
                    // 成本),WARN 洪峰改为周期性一条聚合 INFO。
                    if (LOGGER.isDebugEnabled()) {
                        for (RoadData shardRoad : shards) {
                            if (shardRoad == null) continue;
                            LOGGER.debug("【区块编译计划为空的道路分片明细】 " + "RoadWeaver empty worldgen plan detail chunk={},{} shardRoadId={} "
                                            + "stations={} spans={} compilerMaskHits=unavailable "
                                            + "compilerChunkIntersects=unavailable compilerLocalIndices=unavailable",
                                    currentChunk.x, currentChunk.z,
                                    RoadShardStorage.computeFingerprint(shardRoad),
                                    shardRoad.roadSegmentList() == null ? 0 : shardRoad.roadSegmentList().size(),
                                    shardRoad.spans() == null ? 0 : shardRoad.spans().size());
                        }
                        LOGGER.debug("【区块有道路分片但无施工计划，可能仅擦边或路线已迁移】 " + "RoadWeaver chunk has {} road shard(s) but empty worldgen plan chunk={},{} "
                                        + "(benign when the road disc only grazes this chunk or the route moved; "
                                        + "cross-check the compiler 'produced 0 localIndices' diagnostic)",
                                shards.size(), currentChunk.x, currentChunk.z);
                    }
                    EMPTY_WORLDGEN_PLAN_CHUNKS.incrementAndGet();
                    logEmptyWorldgenPlanSummary();
                }

            }
            @Override public void prepare(RoadChunkPlan plan) {
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("【当前区块施工计划版本与片段数】 " + "RoadWeaver chunk plan chunk={},{} slices={} revision={}",
                        currentChunk.x, currentChunk.z, plan.slices().size(),
                        plan.revision());
            }
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    prepareConstructionChunk(
                            world, new ChunkPos(currentChunk.x + dx, currentChunk.z + dz));
                }
            }
            averagingRadius = Math.max(0, cfg.averagingRadius());
            processedSegments = new HashSet<>();
            decorations = new HashSet<>();
            completedRoads = new HashSet<>();
            incompleteRoads = new HashSet<>();
            constructionVersions = new HashMap<>();
            refusals = new LinkedHashMap<>();
            }
            @Override public void process(RoadChunkPlan plan) {
            processRoadSlices(world, server, currentChunk, plan.slices(), cfg, random,
                    averagingRadius, processedSegments, decorations, completedRoads, incompleteRoads,
                    constructionVersions, refusals);
            }
            @Override public boolean repairRefusals() {
                RefusalRepair result = persistConstructionRefusalGaps(server, refusals);
                // 写盘故障允许下一轮再试，不能把一次 I/O 失败记成永久缺口。
                refusalWriteFailed = result == RefusalRepair.WRITE_FAILED;
                return result == RefusalRepair.APPLIED;
            }
            @Override public RoadChunkPlan loadRefreshed() {
                // 缺口提交改变版本，不能继续消费回填预检或第一轮计划。
                return RoadWorldgenPlanCache.get(server, currentChunk, cfg);
            }
            @Override public void resetRefusals() {
                // 缺口已经落盘仍须保留危险拒建原因，重放跳站不能把本块改记成实际完工。
                for (RefusalAccumulator refusal : refusals.values()) {
                    refusal.stations().values().removeIf(reason -> !mustRemainUnbuilt(reason));
                }
                refusals.values().removeIf(refusal -> refusal.stations().isEmpty());
            }
            @Override public void decorate() { DecorationExecutor.tryPlaceDecorations(decorations); }
            @Override public void commitCompleted() {
                for (long roadFingerprint : completedRoads) {
                    markCurrentConstruction(roadFingerprint,
                            () -> RoadConstructionLedger.markComplete(server, currentChunk, roadFingerprint));
                }
            }
            private void markCurrentConstruction(long roadFingerprint, Runnable mark) {
                // 计划编译和落块期间可能已发布新路，旧任务不能抢回同指纹的完工或放弃记录。
                if (!RoadShardStorage.commitConstruction(server, roadFingerprint,
                        constructionVersions.get(roadFingerprint), mark))
                    throw new RoadChunkPlan.Deferred();
            }
            @Override public boolean finish(RoadChunkPlan evidencePlan, boolean gapRepairApplied) {
            // T-25 终态:局部修复(PROTECTED_GAP 原位替换)没能救回来时不再重试。
            //
            // 2026-09-16 真机事故:某条路的隧道 span 因 fluid-in-wall-volume 被拒,
            // 地表回退又因 fill-too-deep 失败,而失败站全部落在既有 TUNNEL span 的
            // covered 掩码内 —— 于是 withConstructionRefusalGapSpans() 返回 null,
            // 缺口一个都加不上,chunk 永远 incomplete。后果是每 60 秒重规划一次、
            // 每次刷 168 行 WARN(单存档累计 13224 次 tunnel rejected),主线程被
            // 日志 I/O 拖死;重启后 recover() 又按台账把这些 chunk 捞回队列,
            // 形成跨会话死循环。
            //
            // 用户定的停止准则:「留个缺口,局部修复救不了就不救了」。
            //
            // 🔴 关键设计:终态必须写进 RoadConstructionLedger(有持久化),而不是
            // DeferredInitialRoadConstructionService.NO_CONSTRUCTION_REQUIRED(纯
            // 内存态)。因为「是否还需要施工」的三处判定全部只读 ledger:
            //   ① DeferredInitialRoadConstructionService.recover()  —— 重启后重入队
            //   ② LoadedChunkRoadBackfill.isConstructionComplete()   —— 每 60 秒回填
            // 写进 ledger 后两处自动跳过,且重启不再复活;若只写内存态,①会复活死循环。
            //
            // （原列表还有第 ② 项 InitialRoadConstructionService.verifyConstruction()，
            //   那个类 2026-11-15 已作为死代码物理删除 —— 它从来没被接线，所以
            //   「开局校验会抛异常」这条风险现在不存在。① 的死循环风险仍然成立。）
            Set<Long> abandoned = Set.of();
            if (!refusalWriteFailed && !refusals.isEmpty()) {
                abandoned = new HashSet<>();
                for (var refusal : refusals.values()) {
                    long roadFingerprint = refusal.fingerprint();
                    // 同区块的道路独立结案，拒建记录不得连带终止未给出原因的其它道路。
                    // 超限填方或岩浆导致的断口仍记为未完工，免得重放后记成已通行。
                    if (incompleteRoads.contains(roadFingerprint)
                            && (!gapRepairApplied || refusal.stations().values().stream().anyMatch(PathFeature::mustRemainUnbuilt))) {
                        markCurrentConstruction(roadFingerprint,
                                () -> RoadConstructionLedger.markAbandoned(server, currentChunk, roadFingerprint));
                        abandoned.add(roadFingerprint);
                    }
                }
            }
            if (!abandoned.isEmpty()) {
                ROAD_CHUNKS_ABANDONED.incrementAndGet();
                LOGGER.warn("【道路真实断口已结案为未施工】 RoadWeaver chunk={},{} roads={} gapRepairApplied={} action=unbuilt_settled",
                        currentChunk.x, currentChunk.z, abandoned.size(), gapRepairApplied);
                logAbandonedSummary();
            } else if (!incompleteRoads.isEmpty() && completedRoads.isEmpty() && !gapRepairApplied) {
                LOGGER.warn("【区块道路片段均未结案，需检查隧道或体积拒绝原因】 " + "RoadWeaver chunk={},{} has road slice(s) but none completed; "
                                + "likely tunnel/volume rejected",
                        currentChunk.x, currentChunk.z);
            }
            if (RoadBuildEvidence.enabled()) {
                // 仅用本次实际处理集合判状态；台账可能记录放弃，不能借此冒报成功落块。
                Set<Long> reported = new HashSet<>();
                for (var slice : evidencePlan.slices()) {
                    long fingerprint = slice.fingerprint();
                    if (!reported.add(fingerprint)) continue;
                    var outcome = RoadBuildEvidence.outcome(completedRoads.contains(fingerprint),
                            incompleteRoads.contains(fingerprint), abandoned.contains(fingerprint));
                    LOGGER.info("【道路区块施工结案证据】 " + "{}", RoadBuildEvidence.chunk(server.dimension().location().toString(),
                            server.getSeed(), slice.road(), fingerprint, currentChunk.x, currentChunk.z,
                            slice.segmentCount(), outcome, gapRepairApplied));
                }
            }
            // 远景只在真实切片完成后刷新；台账中的终态放弃不能冒充完整落块。
            if(!completedRoads.isEmpty()&&incompleteRoads.isEmpty())
                net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi.completed(server,currentChunk.x,currentChunk.z);
            // 调度通过台账识别终态；返回值单独报告实际施工。
            return !completedRoads.isEmpty();
            }
            @Override public void release() { HugeTreeReservation.releaseChunk(server, currentChunk); }
        // 维度与区块一起标识样本，不能把多维度的同坐标耗时混在一组。
        }).run(server.dimension().location()+":"+currentChunk.x+","+currentChunk.z);
    }

    /** T-24: 单次 placeChunk 的切片处理循环(替换后用新鲜计划重跑一次)。 */
    private static void processRoadSlices(WorldGenLevel world,
            ServerLevel server,
            ChunkPos currentChunk,
            List<RoadChunkSlice> slices,
            ModConfig cfg,
            RandomSource random,
            int averagingRadius,
            Set<ProcessedSegment> processedSegments,
            Set<Decoration> decorations,
            Set<Long> completedRoads,
            Set<Long> incompleteRoads,
            Map<Long, Object> constructionVersions,
            Map<Long, RefusalAccumulator> refusals) {
        // 共用证据仅在本次区块落块中有效，跨区块和跨重试绝不缓存。
        var sharedBridges = slices.size() > 1 && cfg.bridgeShareRadius() > 0 ? new SharedBridgeConstruction() : null;
        for (RoadChunkSlice slice : slices) {
            long roadFingerprint = slice.fingerprint();
            if (slice.source() == null || !RoadShardStorage.isCurrentConstruction(server, roadFingerprint,
                    slice.source().version())) throw new RoadChunkPlan.Deferred();
            if (RoadConstructionLedger.isSettled(server, currentChunk, roadFingerprint)) continue;
            constructionVersions.put(roadFingerprint, slice.source().version());
            boolean completed = processRoadSlice(world, server, currentChunk, slice,
                    processedSegments, decorations, random, cfg, averagingRadius, refusals, sharedBridges);
            if (completed) {
                completedRoads.add(roadFingerprint);
                incompleteRoads.remove(roadFingerprint);
            } else {
                incompleteRoads.add(roadFingerprint);
                completedRoads.remove(roadFingerprint);
            }
        }
    }

    /**
     * T-24: 把施工拒绝的连续站合并为 PROTECTED_GAP span 并原位替换道路数据
     * (每条路至多一次)。替换使计划缓存按受影响 chunk 失效;带缺口 span 的
     * chunk 重新编译后跳过这些站,施工台账按完成记账。水/结构校验自身的
     * 保护缺口语义不受影响。
     */
    private enum RefusalRepair { NO_REPLACEMENT, APPLIED, WRITE_FAILED }

    private static RefusalRepair persistConstructionRefusalGaps(ServerLevel server,
                                                          Map<Long, RefusalAccumulator> refusals) {
        if (refusals.isEmpty()) return RefusalRepair.NO_REPLACEMENT;
        var reports = new LinkedHashMap<Long, java.util.function.UnaryOperator<RoadData>>(refusals.size());
        for (var accumulator : refusals.values()) {
            if (accumulator.stations().isEmpty()) continue;
            // 所有真实断口均写入道路，供地图与借道读取；未施工原因另由事务保留到结案。
            var gapStations = List.copyOf(accumulator.stations().keySet());
            if (!gapStations.isEmpty()) {
                var report = new ConstructionGapReport(accumulator.road(), gapStations);
                reports.put(accumulator.fingerprint(), report::mergeInto);
            }
        }
        if (reports.isEmpty()) return RefusalRepair.NO_REPLACEMENT;
        try {
            return switch (RoadShardStorage.mergeConstructionGaps(server, reports)) {
                case APPLIED -> RefusalRepair.APPLIED;
                case UNCHANGED -> RefusalRepair.NO_REPLACEMENT;
                case FAILED -> RefusalRepair.WRITE_FAILED;
            };
        } catch (RuntimeException failure) {
            // 写入失败保留重试资格。版本冲突也不能把尚未保存的缺口按终态放弃。
            LOGGER.warn("【施工拒绝缺口写入失败】 区块涉及道路={}", refusals.keySet(), failure);
            return RefusalRepair.WRITE_FAILED;
        }
    }

    private static boolean mustRemainUnbuilt(String reason) {
        // 现场新增水、岩浆和超限填方都是真正的施工断口，终止补建时也不能冒充完工。
        return "fill-too-deep".equals(reason) || "fill-too-deep-center".equals(reason)
                || "scenic-seal-conflicts-planned-road".equals(reason)
                || RoadFluidClearance.REFUSAL.equals(reason) || RoadFluidClearance.WATER_REFUSAL.equals(reason);
    }

    /** 道路切片含临时共用跨度，按冻结的存档输入合并拒建。 */
    private record RefusalAccumulator(RoadData road, long fingerprint, java.util.TreeMap<Integer, String> stations) {
        RefusalAccumulator(RoadData road, long fingerprint) {
            this(road, fingerprint, new java.util.TreeMap<>());
        }
    }

    private static boolean processRoadSlice(WorldGenLevel world,
            ServerLevel server,
            ChunkPos currentChunk,
            RoadChunkSlice slice,
            Set<ProcessedSegment> processedSegments,
            Set<Decoration> decorations,
            RandomSource random,
            ModConfig cfg,
            int averagingRadius,
            Map<Long, RefusalAccumulator> refusals, SharedBridgeConstruction sharedBridges) {
        if (!cfg.roadAppearance().roadsEnabled()) {
            return true;
        }

        // 正常旧NBT已由存储层归一；直接传入空target_y的兼容调用也须给各块同一整路剖面。
        RoadData data = slice.road().targetY().size() == slice.road().roadSegmentList().size() ? slice.road()
                : constructionProfile(slice.road(), cfg, averagingRadius,
                        net.shiroha233.roadweaver.pathlogic.construction.OriginalConstructionTerrain.source(server));
        long roadFingerprint = slice.fingerprint();
        RefusalAccumulator refusalSink = refusals.computeIfAbsent(roadFingerprint,
                ignored -> new RefusalAccumulator(slice.source().road(), roadFingerprint));

        boolean bridgeEnabled = cfg.bridgeEnabled();
        int roadType = data.roadType();
        if (roadType != 0 && roadType != 1) {
            LOGGER.warn("【道路类型不支持，拒绝无效施工片段】 " + "RoadWeaver rejected malformed road slice with unsupported roadType={} chunk={} road={}",
                    roadType, currentChunk, roadFingerprint);
            return false;
        }

        int roadWidth = Math.max(1, data.width());
        List<BlockState> materials = data.materials();
        List<BlockState> slabMaterials = data.slabMaterials();
        List<RoadSegmentPlacement> segments = data.roadSegmentList();
        if (segments == null || segments.size() < 5) {
            LOGGER.warn("【站点数不足，拒绝无效施工片段】 " + "RoadWeaver rejected malformed road slice with too few segments chunk={} road={} segments={}",
                    currentChunk, roadFingerprint, segments == null ? 0 : segments.size());
            return false;
        }
        // 可变状态按片段持有；纯跨度和里程仍单独只读复用，不把世界塞进状态对象。
        var state = new net.shiroha233.roadweaver.pathlogic.construction.ConstructionSliceState(
                segments.size(), slice.segmentCount(), slice::segmentIndexAt);

        // 中心线与规划期桥范围对同一条路恒定不变（compute 是纯函数、RoadData 不可变），
        // 按「内容指纹 + 配置」缓存一次，避免每个区块都 O(站数) 重扫全条路。
        // copyForUser() 会深拷贝掩码 —— 区块生成会就地改掩码，共享同一份数组会串味。
        BuildFrame.Frames buildFrame = BuildFrame.of(roadFingerprint, segments, data.spans(), cfg);
        List<BlockPos> middlePositions = buildFrame.middlePositions();
        // 区块施工只读取已发布跨度，现场新增水体按拒建记账，不能另选桥端或改高。
        BridgeRangeCalculator.RangeResult res = buildFrame.copyForUser();
        boolean[] isBridge = res.isBridge();
        List<int[]> bridgeRanges = res.mergedRanges();
        boolean[] skipSegments = res.skipSegments();
        // 只读跨度按定稿复用，区块单独持有施工状态。
        var spanMasks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.of(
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

        var targetY = data.targetY();
        boolean slopeLimitEnabled = cfg.slopeLimitEnabled();
        HeightProfileService.HeightProfile hp = HeightProfileService.build(
                world,
                middlePositions,
                currentChunk,
                averagingRadius,
                slopeLimitEnabled,
                cfg.maxSlopeStepPerTwoSegments(),
                targetY);
        boolean usePersisted = hp.usePersisted();
        int[] smoothedYArr = hp.smoothedY();
        int[] baseYArr;
        if (usePersisted && targetY != null && targetY.size() == middlePositions.size()) {
            baseYArr = targetY.stream().mapToInt(Integer::intValue).toArray();
        } else {
            baseYArr = smoothedYArr;
        }
        BridgeSegment bridgeSegment = new BridgeSegment(isBridge, segments, baseYArr,
                BridgeApproachVolumes.forRoad(data, isBridge, baseYArr, cfg, buildFrame));
        int deckY = server.getSeaLevel() + cfg.bridgeDeckClearance();
        // 只有直接消费定稿时，两侧才共享完整的桥梁跨度和高程，可按落列归属施工。
        BridgeSegmentPlanner.Context bridgeCtx = BridgeSegmentPlanner.newContext(
                currentChunk, segments, bridgeSegment, slice.segmentCount(), slice::segmentIndexAt,
                usePersisted,
                net.shiroha233.roadweaver.pathlogic.bridge.BridgeConstructionWater.originalTerrain(server));

        // 先接同序同步执行器，完整站之间可恢复；跨tick启用必须另验装饰、台账及巨树租约。
        var inputs = new net.shiroha233.roadweaver.pathlogic.construction.ConstructionStationWork.Inputs(
                data, roadFingerprint, currentChunk, slice, cfg, bridgeEnabled, roadType, roadWidth, materials, slabMaterials, segments, middlePositions, isBridge, bridgeRanges, skipSegments, spanMasks, useBuoysInstead, useBuoysWhenSkipped, buoyMarkersForBridge, buoyMarkersForSkipped, bridgeSegment, deckY, bridgeCtx, buildFrame);
        state.profile(baseYArr);
        var work = new net.shiroha233.roadweaver.pathlogic.construction.ConstructionStationWork(inputs, state,
                new net.shiroha233.roadweaver.pathlogic.construction.WorldConstructionStationAccess(world, server),
                i -> processedSegments.add(new ProcessedSegment(slice.source().version(), i)),
                i -> processedSegments.remove(new ProcessedSegment(slice.source().version(), i)),
                decorations, random, refusalSink.stations());
        boolean stableBridge = sharedBridges != null && bridgeEnabled && usePersisted
                && !useBuoysInstead && !bridgeRanges.isEmpty();
        boolean finishLanding = bridgeEnabled && usePersisted
                && !useBuoysInstead && bridgeSegment.hasLandingPavement();
        var built = stableBridge || finishLanding ? new BitSet() : null;
        if (built != null) work.recordBuiltBridgeStations(built);
        // 落块先成功才接受复用。格式上保留双桥，使保护拒建或主人不在本块时仍能各自施工。
        if (stableBridge) {
            var covered = sharedBridges.covered(data, bridgeRanges, spanMasks, slice.segmentCount(), slice::segmentIndexAt);
            state.cursor().runAll(i -> {
                if (!covered.get(i)) work.accept(i);
            });
        } else {
            state.cursor().runAll(work);
        }
        if (!refusalSink.stations().isEmpty()) {
            // 首批告警会节流，分块汇总保留每个拒建站及现场原因，避免把未铺站误诊成接坡坏了。
            LOGGER.warn("【当前区块道路拒建站明细】 [ROAD-CONSTRUCTION-REFUSALS] road={} chunk={} stations={}",
                    roadFingerprint, currentChunk, refusalSink.stations());
        }
        // 坡道必须在模板重复投影结束后落块。共享桥段仍由首次成功建成的一侧负责。
        // 普通站拒建不能拦住本块已铺桥段的接坡，否则重试会跳过已认领的桥站并遗留整格断层。
        if (finishLanding && !BridgeBuilder.finishLandingPavement(world, currentChunk, data, cfg, bridgeSegment, built)) {
            state.fail();
            // 收尾本身失败时撤回桥站认领，避免同次缺口重试误把未完成的半格铺面当作已完成。
            for (int index = built.nextSetBit(0); index >= 0; index = built.nextSetBit(index + 1)) {
                processedSegments.remove(new ProcessedSegment(slice.source().version(), index));
            }
        }
        boolean completed = state.completed()
                && refusalSink.stations().values().stream().noneMatch(PathFeature::mustRemainUnbuilt);
        if (stableBridge && completed) sharedBridges.recordCompleted(data, bridgeRanges, spanMasks, built);
        LOGGER.info("【道路区块片段施工结果】 " + "RoadWeaver road slice result road={} chunk={} segments={} bridge={} tunnel={} "
                        + "reuse={} gap={} completed={}",
                roadFingerprint, currentChunk, slice.segmentCount(),
                countMask(isBridge), spanMasks.tunnelCount(),
                spanMasks.networkReuseCount(), spanMasks.protectedGapCount(), completed);
        if (!completed) {
            int tunnelStations = 0;
            int tunnelJunctionStations = 0;
            for (int index = 0; index < isBridge.length; index++) {
                if (index < spanMasks.size() && spanMasks.tunnelAt(index)) tunnelStations++;
                if (slice.isTunnelJunction(index)) tunnelJunctionStations++;
            }
            LOGGER.warn("【道路区块施工尚未完成】 " + "RoadWeaver chunk construction incomplete road={} chunk={} tunnelStations={} "
                            + "tunnelJunctionStations={} segments={}",
                    roadFingerprint, currentChunk, tunnelStations, tunnelJunctionStations, segments.size());
        }
        return completed;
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


    /** T-20C: 每 60 秒至多一条聚合 INFO,替代原先每 chunk 一条的 WARN 洪峰。 */
    private static void logEmptyWorldgenPlanSummary() {
        long now = System.currentTimeMillis();
        long last = EMPTY_WORLDGEN_PLAN_SUMMARY_AT.get();
        if (now - last < EMPTY_WORLDGEN_PLAN_SUMMARY_INTERVAL_MS) return;
        if (!EMPTY_WORLDGEN_PLAN_SUMMARY_AT.compareAndSet(last, now)) return;
        LOGGER.info("【空区块施工计划累计统计，逐块细节见调试日志】 " + "RoadWeaver empty worldgen plan chunks observed: total={} (benign grazing discs or moved routes; "
                + "per-chunk detail at debug level)", EMPTY_WORLDGEN_PLAN_CHUNKS.get());
    }

    /** T-25: 每 60 秒至多一条终态放弃的聚合 INFO，替代每 chunk 重复刷 WARN。 */
    private static void logAbandonedSummary() {
        long now = System.currentTimeMillis();
        long last = ROAD_CHUNKS_ABANDONED_SUMMARY_AT.get();
        if (now - last < ROAD_CHUNKS_ABANDONED_SUMMARY_INTERVAL_MS) return;
        if (!ROAD_CHUNKS_ABANDONED_SUMMARY_AT.compareAndSet(last, now)) return;
        LOGGER.info("RoadWeaver 终态放弃的施工 chunk 累计: {} (局部修复不可用,已留缺口并退出重试;"
                + "该值应停止增长)", ROAD_CHUNKS_ABANDONED.get());
    }

    /**
     * T-24: 去重键。roadFingerprint 是内容指纹(与 RoadShardStorage 一致),
     * 原位替换前后保持稳定,因此重跑轮次不会对已处理站点二次铺装。
     */
    // 当前事务自己的缺口刷新仍复用已落块的站，外部替换后的站则要重新施工。
    private record ProcessedSegment(Object constructionVersion, int segmentIndex) {
    }


    private static int countMask(boolean[] mask) {
        if (mask == null) return 0;
        int count = 0;
        for (boolean value : mask) {
            if (value) count++;
        }
        return count;
    }

}
