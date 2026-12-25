/* 文件职责：落盘前对每条路做结构层面的最终校验（借用体积规划遍历全部列）。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.pathlogic.structures.StructureOwnerKey;
import net.shiroha233.roadweaver.pathlogic.structures.OwnedStructureBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.compat.StreamsReflowingCompat;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;

import java.util.concurrent.atomic.AtomicReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.structures.SnapshotOrchestrator;
import net.shiroha233.roadweaver.planning.PlanningUtils;

/** 落盘前检查最终带跨度的三维施工体积，不能只检查原始路线。 */
public final class FinalRoadStructureValidator {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final boolean AUDIT_FINAL_FOOTPRINT = "on".equalsIgnoreCase(
            System.getProperty("roadweaver.finalFootprintAudit", "off"));
    private FinalRoadStructureValidator() {
    }

    public static ValidationResult validate(ServerLevel level,
                                            RoadData road,
                                            TerrainSamplingCache cache,
                                            StreamsReflowingCompat.SamplingSession streams) {
        return validate(level, null, road, cache, streams);
    }

    public static ValidationResult validate(ServerLevel level,
                                            StructureConnection connection,
                                            RoadData road,
                                            TerrainSamplingCache cache,
                                            StreamsReflowingCompat.SamplingSession streams) {
        if (!ConfigService.routeSettings().structureAvoidanceEnabled()) return ValidationResult.success();
        if (level == null || road == null || cache == null) {
            return ValidationResult.failure("missing-final-validation-input", null);
        }
        SamplingTelemetry.reportRoadTaskOperation("road_structure_snapshot");
        PlanningSnapshot snapshot = snapshotForRoad(level, connection, road);
        SamplingTelemetry.reportRoadTaskOperation("road_structure_terrain");
        AccurateHeightSampler sampler = cache.getAccurateSampler(level);
        Map<Long, AccurateHeightSample> prefetched = prefetchMissingValidationColumns(road, sampler, cache, level);
        RoadConstructionVolumePlanner.Context context =
                RoadConstructionVolumePlanner.Context.forWorld(level, sampler, streams, prefetched, snapshot);
        if (!AUDIT_FINAL_FOOTPRINT) return validate(snapshot, road, context);
        // 巨树预留只有 X/Z，而且可能随新区块加载变化。先观察结果，不能把空中桥面或深洞当成已证实的撞树。
        var audit = new FootprintAudit((x, z) -> HugeTreeReservation.isReserved(level, x, z));
        ValidationResult result = validate(snapshot, road, context, audit);
        var hit = audit.firstHit();
        LOGGER.info("【最终施工占地与预留保护列交集审计】 " + "[FINAL-FOOTPRINT-AUDIT] roadId={} complete={} reservationOverlap={} segment={} kind={} pos={}",
                roadId(road), result.safe(), hit != null, hit == null ? -1 : hit.segmentIndex(),
                hit == null ? "-" : hit.kind(), hit == null ? "-" : hit.representativePos());
        var pier = audit.firstProtectedTemplatePier();
        if (pier != null) {
            LOGGER.info("【模板桥独立墩的可能占地触及结构，施工时按实际阻挡截停】 "
                            + "[TEMPLATE-PIER-AUDIT] roadId={} segment={} pos={} minY={} maxY={} owner={}",
                    roadId(road), pier.segmentIndex(), pier.position(), pier.minY(), pier.maxY(), pier.owner());
        }
        return result;
    }

    /** 使用同一最终体积和确有碰撞的保护盒；不要求建筑恰好来自单一的模板导入器。 */
    public static RoadData retainLocalizedSurfaceGaps(ServerLevel level, StructureConnection connection,
            RoadData road, TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams) {
        if (level == null || road == null || cache == null) return null;
        var snapshot = snapshotForRoad(level, connection, road);
        var sampler = cache.getAccurateSampler(level);
        var context = RoadConstructionVolumePlanner.Context.forWorld(level, sampler, streams,
                prefetchMissingValidationColumns(road, sampler, cache, level), snapshot);
        return retainLocalizedSurfaceGaps(snapshot, road, context);
    }

    /** 普通路和桥隧碰撞在同一稿内结算，避免两套恢复互相要求对方先无冲突。 */
    public static RoadData retainConstructionGaps(ServerLevel level, StructureConnection connection,
            RoadData road, TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams) {
        if (level == null || road == null || cache == null) return null;
        if (!ConfigService.routeSettings().structureAvoidanceEnabled()) return road;
        var snapshot = snapshotForRoad(level, connection, road);
        var sampler = cache.getAccurateSampler(level);
        var context = RoadConstructionVolumePlanner.Context.forWorld(level, sampler, streams,
                prefetchMissingValidationColumns(road, sampler, cache, level), snapshot);
        return retainConstructionGaps(snapshot, road, context, collision ->
                StructureAvoidanceService.isVerifiedBuildingCollision(level, connection, collision.owner(),
                        collision.position(), collision.minY(), collision.maxY()));
    }

    static RoadData retainConstructionGaps(PlanningSnapshot snapshot, RoadData road,
            RoadConstructionVolumePlanner.Context context, java.util.function.Predicate<Collision> verified) {
        RoadData current = road;
        var checks = new VolumeRechecks(snapshot, context);
        while (true) {
            var gaps = new LocalizedSurfaceGaps(current);
            boolean complete = RoadConstructionVolumePlanner.visitForStructures(current, context, snapshot, volume -> {
                if (!isRoadBodyVolume(volume.kind())) return true;
                var hit = checks.find(volume);
                if (hit == null || gaps.record(hit)) return true;
                if (!verified.test(hit)) return false;
                gaps.hit.set(hit.segmentIndex());
                return true;
            }, null);
            if (!complete) return null;
            if (gaps.hit.isEmpty()) return RoadDataValidator.validateFinalRoad(current).valid() ? current : null;
            var candidate = gaps.finish();
            if (candidate == null) return null;
            current = smoothProtectedGapApproaches(candidate);
            if (!RoadDataValidator.validateFinalRoad(current).valid()) return null;
        }
    }

    /** 合路、村口接驳和局修均可能移动最终足迹，终验统一先补齐实际路径的保护证据。 */
    private static PlanningSnapshot snapshotForRoad(ServerLevel level, StructureConnection connection, RoadData road) {
        StructureConnection owner = connection;
        if (owner == null) {
            if (!road.hasOwnerPair()) return StructureAvoidanceService.requirePlanningSnapshot(level, road);
            owner = new StructureConnection(PlanningUtils.posFrom2dKey(road.ownerA2dKey()),
                    PlanningUtils.posFrom2dKey(road.ownerB2dKey()));
        }
        var path = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos)
                .filter(java.util.Objects::nonNull).toList();
        var cached = StructureAvoidanceService.findCoveredPlanningSnapshot(level, owner, path);
        if (cached != null) return cached;
        var prepared = SnapshotOrchestrator.preparePlanningSnapshotForPathAsync(level, owner, path);
        return PathMetricsOps.awaitPlanningSnapshot(prepared, level.getServer());
    }

    static RoadData retainLocalizedSurfaceGaps(PlanningSnapshot snapshot, RoadData road,
            RoadConstructionVolumePlanner.Context context) {
        var gaps = new LocalizedSurfaceGaps(road);
        var checks = new VolumeRechecks(snapshot, context);
        boolean allLocal = RoadConstructionVolumePlanner.visitForStructures(road, context, snapshot, volume -> {
            if (!isRoadBodyVolume(volume.kind())) return true;
            Collision hit = checks.find(volume);
            return hit == null || gaps.record(hit);
        }, null);
        if (!allLocal) return null;
        var candidate = gaps.finish();
        // 扫全量碰撞后再核实施工端确实跳过它们；其他保留站必须仍是合法产物。
        return candidate != null && RoadDataValidator.validateFinalRoad(candidate).valid()
                && validate(snapshot, candidate, context, null, checks).safe() ? candidate : null;
    }

    /** 从共享地形缓存补齐最终体积校验所缺的列。 */
    static Map<Long, AccurateHeightSample> prefetchMissingValidationColumns(
            RoadData road, AccurateHeightSampler sampler) {
        return prefetchMissingValidationColumns(road, sampler, null, null);
    }

    private static Map<Long, AccurateHeightSample> prefetchMissingValidationColumns(
            RoadData road, AccurateHeightSampler sampler, TerrainSamplingCache cache, ServerLevel level) {
        SamplingTelemetry.reportRoadTaskOperation("road_structure_terrain");
        if (road.roadSegmentList() == null || road.roadSegmentList().isEmpty()) return Map.of();
        List<BlockPos> positions = validationColumns(
                RoadConstructionVolumePlanner.terrainSamplePositions(road), road.roadSegmentList());
        if (positions.isEmpty()) return Map.of();
        // 从首轮查盘结果直接补缺列，补采失败时仍记录缺口量，成功后才结算来源。
        var timing = DetailedRoadGenerationStats.routeTiming();
        SamplingTelemetry.reportRoadTaskWaiting("final_structure_terrain_columns");
        AccurateHeightSampler.ValidationColumns batch;
        try {
            java.util.function.IntConsumer reportLookup = missing -> {
                if (missing > 0) {
                    LOGGER.info("【最终校验正在补齐缺失地形列】 " + "RoadWeaver final validation filling missing terrain columns: roadId={} totalColumns={} missingColumns={} backend={} device={}",
                            roadId(road), positions.size(), missing, sampler.backendName(), sampler.deviceName());
                }
                if (timing != null) timing.addMissingColumns(positions.size(), missing);
            };
            batch = cache == null ? sampler.sampleValidationColumns(positions, reportLookup)
                    : cache.sampleValidationColumns(level, positions, reportLookup);
        } catch (RuntimeException | Error failure) {
            SamplingTelemetry.reportRoadTaskOperation("road_structure_terrain_failed");
            throw failure;
        }
        SamplingTelemetry.reportRoadTaskOperation("road_structure_scan");
        if (timing != null) timing.addColumnSource(positions.size() - batch.missing(), 0, batch.missing());
        return batch.samples();
    }

    /** 按完整施工占地去重 X/Z 列，同一站的桥面、路幅和地形高度只采一次。 */
    static List<BlockPos> validationColumns(List<BlockPos> volume, List<RoadSegmentPlacement> segments) {
        var unique = new Long2ObjectLinkedOpenHashMap<BlockPos>();
        for (BlockPos position : volume) addColumn(unique, position);
        for (var segment : segments) {
            if (segment == null) continue;
            addColumn(unique, segment.middlePos());
            if (segment.positions() != null) {
                for (BlockPos position : segment.positions()) addColumn(unique, position);
            }
        }
        return new ArrayList<>(unique.values());
    }

    private static void addColumn(Long2ObjectLinkedOpenHashMap<BlockPos> unique, BlockPos pos) {
        if (pos != null) unique.putIfAbsent(AccurateHeightSample.key(pos.getX(), pos.getZ()), pos);
    }

    static ValidationResult validate(PlanningSnapshot snapshot,
                                     RoadData road,
                                     RoadConstructionVolumePlanner.Context context) {
        return validate(snapshot, road, context, null);
    }

    static ValidationResult validate(PlanningSnapshot snapshot, RoadData road,
                                     RoadConstructionVolumePlanner.Context context, FootprintAudit audit) {
        return validate(snapshot, road, context, audit, null);
    }

    private static ValidationResult validate(PlanningSnapshot snapshot, RoadData road,
            RoadConstructionVolumePlanner.Context context, FootprintAudit audit, VolumeRechecks checks) {
        if (snapshot == null || snapshot == PlanningSnapshot.EMPTY) {
            throw new PlanningSnapshotUnavailableException(
                    "Final road validation requires a complete structure snapshot");
        }
        AtomicReference<Collision> collision = new AtomicReference<>();
        var rechecks = checks == null ? new VolumeRechecks(snapshot, context) : checks;
        SamplingTelemetry.reportRoadTaskOperation("road_structure_scan");
        int[] scanned = {0};
        boolean completed = RoadConstructionVolumePlanner.visitForStructures(road, context,
                audit == null ? snapshot : null, volume -> {
            if ((++scanned[0] & 255) == 0) SamplingTelemetry.reportRoadTaskOperation("road_structure_scan");
            // 净空与实体共同决定道路能否施工。落块另按能否被清除的规则判定，保留挡得住下落的实心块。
            if (volume.kind() == RoadConstructionVolumePlanner.Kind.BRIDGE_PIER && audit != null)
                audit.visitTemplatePier(snapshot, volume);
            if (!isRoadBodyVolume(volume.kind())) return true;
            if (audit != null) audit.visit(volume);
            Collision hit = rechecks.find(volume);
            if (hit == null) return true;
            collision.set(hit);
            return false;
        }, audit == null ? null : volume -> audit.visitTemplatePier(snapshot, volume));
        if (!completed && collision.get() == null) {
            return ValidationResult.failure("invalid-final-construction-volume", null);
        }
        return collision.get() == null
                ? ValidationResult.success()
                : ValidationResult.failure("protected-structure-intersection", collision.get());
    }

    /** 端点归属允许普通路与既有村道平接。重建路幅后仍要复核路面上方的真实建筑。 */
    private static Collision findCollision(PlanningSnapshot snapshot,
            RoadConstructionVolumePlanner.ColumnVolume volume, RoadConstructionVolumePlanner.Context context) {
        OwnedStructureBox owned = switch (volume.kind()) {
            case ROAD_FALLING_CAP, BRIDGE_FALLING_CAP, TUNNEL_FALLING_CAP ->
                    findFallingCollision(snapshot, volume, context);
            default -> snapshot.findConstructionCollision(volume.x(), volume.z(), volume.minY(),
                    volume.maxY(), volume.villageMinY());
        };
        if (owned == null) return null;
        return new Collision(volume.segmentIndex(), volume.kind(), volume.representativePos(),
                volume.minY(), volume.maxY(), owned.owner(), owned.box());
    }

    /** 模板先定位潜在碰撞，再按施工相同的实际列扫描，天然岩盖会阻止上方落块被移除。 */
    private static OwnedStructureBox findFallingCollision(PlanningSnapshot snapshot,
            RoadConstructionVolumePlanner.ColumnVolume volume, RoadConstructionVolumePlanner.Context context) {
        var potential = snapshot.findFallingCapCollision(volume.x(), volume.z(), volume.minY(), volume.maxY());
        if (potential == null || context == null || !context.hasBlockEvidence()) return potential;
        int firstProtectedY = volume.minY();
        while (firstProtectedY < volume.maxY() && snapshot.findFallingCapCollision(
                volume.x(), volume.z(), firstProtectedY, firstProtectedY) == null) firstProtectedY++;
        final int protectedY = firstProtectedY;
        // 未落地模板仍会覆盖天然方块。只用所有结构盒之外的天然岩盖作停止证据，
        // 到达已确认结构落块的一层时继续保留保护，不能因原始噪声列为空而放行。
        boolean[] fallingChain = {false};
        var scan = AboveColumnClearer.inspectFallingCap(
                new BlockPos(volume.x(), volume.minY() - 1, volume.z()), 1, protectedY + 1, protectedY + 1,
                y -> {
                    if (y == protectedY) return net.minecraft.world.level.block.Blocks.GRAVEL.defaultBlockState();
                    // 已进入落块链时，尚未落地的模板内部不能充当确定的空气断点。
                    if (snapshot.insideAnyStructureBox(volume.x(), volume.z(), y, y))
                        return fallingChain[0] ? net.minecraft.world.level.block.Blocks.GRAVEL.defaultBlockState()
                                : net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
                    var state = context.blockAt().get(new BlockPos(volume.x(), y, volume.z()));
                    if (AboveColumnClearer.isFallingBlock(state)) fallingChain[0] = true;
                    return state;
                });
        for (var removal : scan.removals()) {
            if (removal.getY() == protectedY) return potential;
        }
        return null;
    }

    /**
     * 同一快照与输入内复用已确认无碰撞的三维查询。每轮仍重新枚举真实施工体积，
     * 改高、村口净空或落块语义变化会重新核对，碰撞结果保留当前站号和工程种类。
     */
    static final class VolumeRechecks {
        private static final int CAPACITY = 65_536;
        private final PlanningSnapshot snapshot;
        private final RoadConstructionVolumePlanner.Context context;
        private final java.util.Set<Query> safe = new java.util.HashSet<>();
        private int checks;

        private record Query(int x, int z, int minY, int maxY, int villageMinY, boolean fallingCap) {
            static Query of(RoadConstructionVolumePlanner.ColumnVolume volume) {
                boolean falling = switch (volume.kind()) {
                    case ROAD_FALLING_CAP, BRIDGE_FALLING_CAP, TUNNEL_FALLING_CAP -> true;
                    default -> false;
                };
                // 普通实体查询只消费村口净空与三维范围，落块查询另有沿列停止规则。
                return new Query(volume.x(), volume.z(), volume.minY(), volume.maxY(),
                        falling ? volume.minY() : volume.villageMinY(), falling);
            }
        }

        VolumeRechecks(PlanningSnapshot snapshot) { this(snapshot, null); }

        VolumeRechecks(PlanningSnapshot snapshot, RoadConstructionVolumePlanner.Context context) {
            this.snapshot = snapshot;
            this.context = context;
        }

        Collision find(RoadConstructionVolumePlanner.ColumnVolume volume) {
            var query = Query.of(volume);
            if (safe.contains(query)) return null;
            checks++;
            Collision hit = findCollision(snapshot, volume, context);
            if (hit == null && safe.size() < CAPACITY) safe.add(query);
            return hit;
        }

        int exactChecks() { return checks; }
    }

    private static long roadId(RoadData road) {
        // 与缺列预取日志使用同一标识，便于串联一条路的前后阶段。
        return net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage.computeFingerprint(road);
    }

    @FunctionalInterface
    interface ReservationLookup {
        boolean contains(int x, int z);
    }

    static final class FootprintAudit {
        private final ReservationLookup reservation;
        private RoadConstructionVolumePlanner.ColumnVolume firstHit;
        private Collision firstProtectedTemplatePier;

        FootprintAudit(ReservationLookup reservation) {
            this.reservation = reservation;
        }

        void visit(RoadConstructionVolumePlanner.ColumnVolume volume) {
            // 只记录首次命中即可确认非空交集，并让未施工缺口沿用同一个体积遍历规则。
            if (firstHit == null && reservation.contains(volume.x(), volume.z())) firstHit = volume;
        }

        RoadConstructionVolumePlanner.ColumnVolume firstHit() {
            return firstHit;
        }

        void visitTemplatePier(PlanningSnapshot snapshot, RoadConstructionVolumePlanner.ColumnVolume volume) {
            // 独立墩会在保护前截停，这里只留下结构占地证据，决策仍由桥面实体和净空决定。
            if (firstProtectedTemplatePier == null) firstProtectedTemplatePier = findCollision(snapshot, volume, null);
        }

        Collision firstProtectedTemplatePier() {
            return firstProtectedTemplatePier;
        }
    }

    /**
     * 定义结构检查覆盖的路体体积，包含与施工相同高度带的落块清理。落块扫描遇实岩即停止，仅报告会被移除的建筑体素。
     */
    static boolean isRoadBodyVolume(RoadConstructionVolumePlanner.Kind kind) {
        return switch (kind) {
            // 模板净空决定桥面是否可走，与实体甲板一样使用最终结构占地校验。
            case ROAD, TUNNEL, TUNNEL_PORTAL, TUNNEL_JUNCTION, BRIDGE_DECK, BRIDGE_HEADROOM -> true;
            case ROAD_FALLING_CAP, BRIDGE_FALLING_CAP, TUNNEL_FALLING_CAP -> true;
            case BRIDGE_TEMPLATE, BRIDGE_GLASS -> true;
            // 独立墩和短支撑施工会在实物保护前截停，不能用可选支撑拒收桥面。
            case BRIDGE_PIER, BRIDGE_SUPPORT -> false;
        };
    }

    /** 仅对已确认实物建筑保留保护缺口。 */
    public static RoadData retainVerifiedBuildingGaps(ServerLevel level,
                                                      StructureConnection connection,
                                                      RoadData road,
                                                      TerrainSamplingCache cache,
                                                      StreamsReflowingCompat.SamplingSession streams) {
        if (level == null || road == null || road.roadSegmentList().size() < 3) return null;
        if (!ConfigService.routeSettings().structureAvoidanceEnabled()) return road;
        var snapshot = snapshotForRoad(level, connection, road);
        var sampler = cache.getAccurateSampler(level);
        var context = RoadConstructionVolumePlanner.Context.forWorld(level, sampler, streams,
                prefetchMissingValidationColumns(road, sampler, cache, level), snapshot);
        return retainVerifiedBuildingGaps(snapshot, road, context,
                collision -> StructureAvoidanceService.isVerifiedBuildingCollision(
                        level, connection, collision.owner(), collision.position(), collision.minY(), collision.maxY()));
    }

    static RoadData retainVerifiedBuildingGaps(PlanningSnapshot snapshot, RoadData road,
            RoadConstructionVolumePlanner.Context context, java.util.function.Predicate<Collision> verified) {
        RoadData current = road;
        int count = road.roadSegmentList().size();
        var marked = new java.util.BitSet(count);
        var checks = new VolumeRechecks(snapshot, context);
        while (true) {
            // 施工体积先全扫一次，坡道真的改变并产生新碰撞时才需要新一轮。
            var additions = new java.util.BitSet(count);
            boolean complete = RoadConstructionVolumePlanner.visitForStructures(current, context, snapshot, volume -> {
                if (!isRoadBodyVolume(volume.kind())) return true;
                Collision hit = checks.find(volume);
                if (hit == null || additions.get(hit.segmentIndex())) return true;
                int index = hit.segmentIndex();
                if (index <= 0 || index >= count - 1 || marked.get(index) || !verified.test(hit)) return false;
                additions.set(index);
                return true;
            }, null);
            if (!complete) return null;
            if (additions.isEmpty()) return current;
            marked.or(additions);
            current = smoothProtectedGapApproaches(withProtectedGaps(current, additions));
            if (!RoadDataValidator.validateFinalRoad(current).valid()) return null;
        }
    }

    /** 依跨度顺序接坡。所有缺口共用一份试算剖面，任一缺口仍有断层时整批回退。 */
    static RoadData smoothProtectedGapApproaches(RoadData road) {
        if (road == null || road.roadSegmentList().size() < 3
                || road.targetY().size() != road.roadSegmentList().size() || !road.hasProtectedGap()) return road;
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        int n = segments.size();
        var indices = RoadSpanStationIndex.firstMatch(segments.stream().map(RoadSegmentPlacement::middlePos).toList());
        var ranges = protectedGapRanges(road, indices);
        if (ranges.isEmpty()) return road;
        int[] profile = new int[n];
        for (int i = 0; i < n; i++) profile[i] = road.targetY().get(i);
        boolean[] gapMask = new boolean[n];
        for (var gap : ranges) Arrays.fill(gapMask, gap.from(), gap.to() + 1, true);
        boolean[] frozen = fixedApproachStations(road, indices);
        int stepsBefore = ordinaryHeightSteps(profile, gapMask, 0, n - 1);
        int affectedStart = n;
        int affectedEnd = -1;
        for (var gap : ranges) {
            var window = lowerGapApproaches(gap, profile, frozen, gapMask);
            if (window == null) continue;
            affectedStart = Math.min(affectedStart, window.from());
            affectedEnd = Math.max(affectedEnd, window.to());
        }
        if (affectedEnd < 0) return road;

        // 统计所有改动窗口之间的普通站和外侧邻边，避免在窗口交界处留下断层。
        int stepsAfter = ordinaryHeightSteps(profile, gapMask, affectedStart - 1, affectedEnd + 1);
        if (stepsAfter != 0 || !gapEdgesConnected(ranges, profile)) {
            LOGGER.warn("【坡道窗口不足以消除全部缺口高差，保留原纵断面】 " + "RoadWeaver protected-gap smoothing could not flatten every gap "
                            + "(descent does not fit the ramp window); keeping the original profile "
                            + "heightSteps={} -> affectedSteps={}",
                    stepsBefore, stepsAfter);
            return road;
        }
        List<Integer> newTargetY = new ArrayList<>(n);
        for (int value : profile) newTargetY.add(value);
        LOGGER.info("【保护缺口接近段平滑结果】 " + "RoadWeaver protected-gap approaches smoothed gaps={} heightSteps={} -> {}",
                ranges.size(), stepsBefore, stepsAfter);
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, road.spans(), newTargetY,
                road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 首尾均包含在内，接坡窗口可延伸至道路端点之外。 */
    private record StationRange(int from, int to) {}

    private static List<StationRange> protectedGapRanges(RoadData road, RoadSpanStationIndex indices) {
        List<StationRange> ranges = new ArrayList<>();
        for (RoadSpan span : road.spans()) {
            if (span.type() != SpanType.PROTECTED_GAP) continue;
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start != null && end != null) ranges.add(new StationRange(Math.min(start, end), Math.max(start, end)));
        }
        return ranges;
    }

    /** 端点、桥涵、隧道、借道和路口都已有工程高度，降坡时保留这些站。 */
    private static boolean[] fixedApproachStations(RoadData road, RoadSpanStationIndex indices) {
        boolean[] frozen = new boolean[road.roadSegmentList().size()];
        frozen[0] = true;
        frozen[frozen.length - 1] = true;
        for (RoadSpan span : road.spans()) {
            if (span.type() == null || span.type() == SpanType.PROTECTED_GAP) continue;
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start == null || end == null) continue;
            Arrays.fill(frozen, Math.min(start, end), Math.max(start, end) + 1, true);
        }
        return frozen;
    }

    /** 缺口与两缘先对齐到低侧，返回两侧接坡的检查范围。固定站与座面冲突时跳过本次试算。 */
    private static StationRange lowerGapApproaches(StationRange gap, int[] profile, boolean[] frozen, boolean[] gapMask) {
        int left = gap.from() - 1;
        int right = gap.to() + 1;
        if (left < 0 || right >= profile.length || frozen[left] || frozen[right]) return null;
        int seat = Math.min(profile[left], profile[right]);
        int descent = Math.max(profile[left], profile[right]) - seat;
        if (descent <= 1) return null;
        for (int i = gap.from(); i <= gap.to(); i++) {
            if (frozen[i] && profile[i] != seat) return null;
        }
        Arrays.fill(profile, left, right + 1, seat);
        int window = Math.max(8, Math.min(48, descent + 2));
        rampOntoSeat(profile, left - window, left, frozen, gapMask);
        rampOntoSeat(profile, right, right + window, frozen, gapMask);
        return new StationRange(left - window, right + window);
    }

    private static boolean gapEdgesConnected(List<StationRange> ranges, int[] profile) {
        for (var gap : ranges) {
            int left = gap.from() - 1;
            int right = gap.to() + 1;
            if (left >= 0 && right < profile.length && Math.abs(profile[left] - profile[right]) > 1) return false;
        }
        return true;
    }

    /** 双向压低普通站，把相邻高差限制在一格。扫坡跳过其他缺口和固定站。 */
    private static void rampOntoSeat(int[] profile, int from, int to, boolean[] frozen, boolean[] gapMask) {
        int start = Math.max(0, from);
        int end = Math.min(profile.length - 1, to);
        for (int i = end - 1; i >= start; i--) {
            if (frozen[i] || gapMask[i]) continue;
            profile[i] = Math.min(profile[i], profile[i + 1] + 1);
        }
        for (int i = start + 1; i <= end; i++) {
            if (frozen[i] || gapMask[i]) continue;
            profile[i] = Math.min(profile[i], profile[i - 1] + 1);
        }
    }

    /** 接坡窗口要求普通邻站高差至多一格，缺口相邻边另按两缘高度检查。 */
    private static int ordinaryHeightSteps(int[] profile, boolean[] gapMask, int from, int to) {
        int steps = 0;
        int start = Math.max(1, from);
        int end = Math.min(profile.length - 1, to);
        for (int i = start; i <= end; i++) {
            if (Math.abs(profile[i] - profile[i - 1]) > 1 && !gapMask[i] && !gapMask[i - 1]) steps++;
        }
        return steps;
    }

    private static RoadData withProtectedGaps(RoadData road, java.util.BitSet additions) {
        List<RoadSpan> spans = new ArrayList<>(road.spans() == null ? List.of() : road.spans());
        // 连续命中的站合为一个缺口，接坡只处理真正保留的两端。
        for (int start = additions.nextSetBit(0); start >= 0; ) {
            int end = additions.nextClearBit(start);
            spans.add(new RoadSpan(road.roadSegmentList().get(start).middlePos(),
                    road.roadSegmentList().get(end - 1).middlePos(), SpanType.PROTECTED_GAP, "building-protection"));
            start = additions.nextSetBit(end);
        }
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                road.roadSegmentList(), List.copyOf(spans), road.targetY(),
                road.ownerA2dKey(), road.ownerB2dKey());
    }

    public record Collision(int segmentIndex,
                            RoadConstructionVolumePlanner.Kind kind,
                            BlockPos position,
                            int minY,
                            int maxY,
                            StructureOwnerKey owner,
                            BoundingBox componentBox) {
    }

    public record ValidationResult(boolean safe, String reason, Collision collision) {
        public static ValidationResult success() {
            return new ValidationResult(true, "ok", null);
        }

        private static ValidationResult failure(String reason, Collision collision) {
            return new ValidationResult(false, reason, collision);
        }
    }

    /** 普通路的碰撞站按实际范围停铺，首尾和连续长度不影响其余路段的保留。 */
    private static final class LocalizedSurfaceGaps {
        private final BitSet hit = new BitSet();
        private final ConstructionSpanMasks.Masks spans;
        private final RoadData road;

        LocalizedSurfaceGaps(RoadData road) {
            this.road = road;
            this.spans = ConstructionSpanMasks.of(road, 0);
        }

        boolean record(FinalRoadStructureValidator.Collision collision) {
            int i = collision.segmentIndex();
            // 桥隧有站外体素，交给完整建筑缺口恢复；普通路端点与内部站使用同一停铺语义。
            boolean ordinary = collision.kind() == RoadConstructionVolumePlanner.Kind.ROAD
                    || collision.kind() == RoadConstructionVolumePlanner.Kind.ROAD_FALLING_CAP;
            if (!ordinary || spans.preserveGradeAt(i) || spans.directCrossingAt(i) || spans.tunnelAt(i)
                    || spans.networkReuseAt(i)) return false;
            hit.set(i);
            return true;
        }

        RoadData finish() {
            if (hit.isEmpty()) return null;
            boolean hasRemainingConstruction = false;
            for (int i = 0; i < spans.size(); i++) {
                if (!hit.get(i) && !spans.protectedGapAt(i) && !spans.networkReuseAt(i)) {
                    hasRemainingConstruction = true;
                    break;
                }
            }
            // 整路都没有可施工站时交回失败；只要还有合法部分，就保存它与真实缺口。
            if (!hasRemainingConstruction) return null;
            var modified = new ArrayList<>(road.spans());
            for (int from = hit.nextSetBit(0); from >= 0; ) {
                int to = hit.nextClearBit(from);
                modified.add(new RoadSpan(road.roadSegmentList().get(from).middlePos(),
                        road.roadSegmentList().get(to - 1).middlePos(), SpanType.PROTECTED_GAP, "building-protection"));
                from = hit.nextSetBit(to);
            }
            return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                    road.roadSegmentList(), modified, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        }
    }
}
