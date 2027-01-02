/* 文件职责：落盘前对每条路做结构层面的最终校验（借用体积规划遍历全部列）。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;
import net.shiroha233.roadweaver.pathlogic.structures.StructureOwnerKey;
import net.shiroha233.roadweaver.pathlogic.structures.OwnedStructureBox;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.compat.SanctuaryRoadGuard;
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
import java.util.function.BiFunction;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;
import net.shiroha233.roadweaver.runtime.progress.SamplingTelemetry;
import net.shiroha233.roadweaver.runtime.SamplingWaitTime;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathlogic.structures.SnapshotOrchestrator;
import net.shiroha233.roadweaver.planning.PlanningUtils;

/** 落盘前检查最终带跨度的三维施工体积，不能只检查原始路线。 */
public final class FinalRoadStructureValidator {
    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final int MAX_APPROACH_STATIONS_AFTER_EDGE = 48;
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
        return validate(level, connection, road, cache, streams, false, false, Set.of());
    }

    public static ValidationResult validateForRepair(ServerLevel level, StructureConnection connection,
            RoadData road, TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams) {
        return validateForRepair(level, connection, road, cache, streams, Set.of());
    }

    /** 已试过的建筑只降低局修优先级。它们仍参与本次复核，不能因未找到其他碰撞而放行。 */
    public static ValidationResult validateForRepair(ServerLevel level, StructureConnection connection,
            RoadData road, TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams,
            Set<BoundingBox> deferred) {
        return validate(level, connection, road, cache, streams, false, true, deferred);
    }

    /** 合路会在提交线程同步复核已改写候选，单独记录各项墙钟耗时。 */
    public static ValidationResult validateForMerge(ServerLevel level, RoadData road,
            TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams) {
        return validate(level, null, road, cache, streams, true, false, Set.of());
    }

    private static ValidationResult validate(ServerLevel level, StructureConnection connection,
            RoadData road, TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams,
            boolean merging, boolean preferInterior, Set<BoundingBox> deferred) {
        if (!ConfigService.routeSettings().structureAvoidanceEnabled()
                && !SanctuaryRoadGuard.forLevel(level).hasBounds()) return ValidationResult.success();
        if (level == null || road == null || cache == null) {
            return ValidationResult.failure("missing-final-validation-input", null);
        }
        // 巨树预留只有 X/Z，而且可能随新区块加载变化。先观察结果，不能把空中桥面或深洞当成已证实的撞树。
        var audit = AUDIT_FINAL_FOOTPRINT ? new FootprintAudit((x, z) -> HugeTreeReservation.isReserved(level, x, z)) : null;
        ValidationResult result = checkWorld(level, connection, road, cache, streams, merging ? "merge" : "validate",
                (snapshot, context) -> validate(snapshot, road, context, audit, preferInterior, deferred));
        if (audit == null) return result;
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

    /** 普通路和桥隧碰撞在同一稿内结算，避免两套恢复互相要求对方先无冲突。 */
    public static RoadData retainConstructionGaps(ServerLevel level, StructureConnection connection,
            RoadData road, TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams) {
        if (level == null || road == null || cache == null) return null;
        if (!ConfigService.routeSettings().structureAvoidanceEnabled()
                && !SanctuaryRoadGuard.forLevel(level).hasBounds()) return road;
        return checkWorld(level, connection, road, cache, streams, "retain_gaps",
                (snapshot, context) -> retainConstructionGaps(snapshot, road, context));
    }

    public static RoadData fitOrdinaryShoulders(ServerLevel level, StructureConnection connection,
            RoadData road, TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams) {
        return checkWorld(level, connection, road, cache, streams, "fit_shoulders",
                (snapshot, context) -> fitOrdinaryShoulders(snapshot, road, context));
    }

    /** 求坡和单位站补齐可能重新铺回已裁掉的圆头。仅收窄实际触楼的普通路外缘，保留中心和两侧通行列。 */
    static RoadData fitOrdinaryShoulders(PlanningSnapshot snapshot, RoadData road,
            RoadConstructionVolumePlanner.Context context) {
        var masks = ConstructionSpanMasks.of(road, context.config().bridgeRampSegments());
        var cuts = new java.util.HashMap<Integer, LongOpenHashSet>();
        boolean complete = RoadConstructionVolumePlanner.visitForStructures(road, context, snapshot, volume -> {
            int station = volume.segmentIndex();
            if (volume.kind() != RoadConstructionVolumePlanner.Kind.ROAD || masks.fixedGradeAt(station)) return true;
            var center = road.roadSegmentList().get(station).middlePos();
            if (Math.abs(center.getX() - volume.x()) <= 1 && Math.abs(center.getZ() - volume.z()) <= 1) return true;
            var hit = findCollision(snapshot, volume, context);
            if (hit != null && hit.owner() != null) {
                cuts.computeIfAbsent(station, ignored -> new LongOpenHashSet())
                        .add(AccurateHeightSample.key(volume.x(), volume.z()));
            }
            return true;
        }, null);
        if (!complete || cuts.isEmpty()) return road;
        return trimShoulders(road, cuts);
    }

    private static RoadData trimShoulders(RoadData road, Map<Integer, LongOpenHashSet> cuts) {
        var segments = new ArrayList<>(road.roadSegmentList());
        for (var cut : cuts.entrySet()) {
            var station = segments.get(cut.getKey());
            var center = station.middlePos();
            if (cut.getValue().contains(AccurateHeightSample.key(center.getX(), center.getZ()))) continue;
            var kept = connectedShoulder(station, cut.getValue());
            if (kept.size() < 3 || kept.size() == station.positions().size()) continue;
            segments.set(cut.getKey(), new RoadSegmentPlacement(station.middlePos(), kept,
                    station.steepGrade(), station.openTunnelSide()));
        }
        if (segments.equals(road.roadSegmentList())) return road;
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(), segments,
                road.spans(), road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 宽路裁去一列后，柱子外侧偶尔还剩孤立铺面。保留从中心可沿横断面到达的列，含斜向相邻。 */
    private static List<BlockPos> connectedShoulder(RoadSegmentPlacement station, LongOpenHashSet cuts) {
        var reached = new LongOpenHashSet();
        reached.add(AccurateHeightSample.key(station.middlePos().getX(), station.middlePos().getZ()));
        int previous;
        do {
            previous = reached.size();
            for (var p : station.positions()) {
                long key = AccurateHeightSample.key(p.getX(), p.getZ());
                if (cuts.contains(key) || reached.contains(key)) continue;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (reached.contains(AccurateHeightSample.key(p.getX() + dx, p.getZ() + dz))) reached.add(key);
                    }
                }
            }
        } while (reached.size() > previous);
        return station.positions().stream().filter(p -> reached.contains(AccurateHeightSample.key(p.getX(), p.getZ()))).toList();
    }

    /** 留缺口时会多次扫描同一份施工证据，与单次终验使用相同的取样入口和计时边界。 */
    private static <T> T checkWorld(ServerLevel level, StructureConnection connection, RoadData road,
            TerrainSamplingCache cache, StreamsReflowingCompat.SamplingSession streams, String phase,
            BiFunction<PlanningSnapshot, RoadConstructionVolumePlanner.Context, T> check) {
        long started = System.nanoTime();
        SamplingTelemetry.reportRoadTaskOperation("road_structure_snapshot");
        var snapshot = ConfigService.routeSettings().structureAvoidanceEnabled()
                ? snapshotForRoad(level, connection, road) : PlanningSnapshot.EMPTY;
        long snapshotDone = System.nanoTime();
        SamplingTelemetry.reportRoadTaskOperation("road_structure_terrain");
        var sampler = cache.getAccurateSampler(level);
        var prefetched = prefetchMissingValidationColumns(road, sampler, cache, level);
        long terrainDone = System.nanoTime();
        var context = RoadConstructionVolumePlanner.Context.forWorld(level, sampler, streams, prefetched, snapshot);
        long contextDone = System.nanoTime();
        try {
            return check.apply(snapshot, context);
        } finally {
            long finished = System.nanoTime();
            if ("merge".equals(phase) || finished - started >= 250_000_000L) {
                LOGGER.info("【结构终验各阶段耗时】 [ROAD-STRUCTURE-TIMING] owners={}->{} phase={} columns={} "
                                + "snapshotUs={} terrainUs={} contextUs={} scanUs={}",
                        road.ownerA2dKey(), road.ownerB2dKey(), phase, prefetched.size(),
                        (snapshotDone - started) / 1_000L, (terrainDone - snapshotDone) / 1_000L,
                        (contextDone - terrainDone) / 1_000L, (finished - contextDone) / 1_000L);
            }
        }
    }

    static RoadData retainConstructionGaps(PlanningSnapshot snapshot, RoadData road,
            RoadConstructionVolumePlanner.Context context) {
        RoadData current = road;
        var checks = new VolumeRechecks(snapshot, context);
        var stopped = new BitSet();
        while (true) {
            var hits = new BitSet();
            var sanctuaryHits = new BitSet();
            // 绕行后仍贴楼的普通路可以把通道偏到另一侧。只删真实冲突列，保持中心和至少三格相连铺面。
            var sideCuts = new java.util.HashMap<Integer, LongOpenHashSet>();
            var segments = current.roadSegmentList();
            var visitor = new RoadConstructionVolumePlanner.VolumeVisitor() {
                @Override public boolean visit(RoadConstructionVolumePlanner.ColumnVolume volume) {
                    int station = volume.segmentIndex();
                    if (!isRoadBodyVolume(volume.kind())) return true;
                    boolean ordinary = volume.kind() == RoadConstructionVolumePlanner.Kind.ROAD;
                    if ((!hits.get(station) || ordinary) && checks.find(volume) != null) {
                        hits.set(station);
                        if (context.sanctuaries().contains(volume.x(), volume.z())) sanctuaryHits.set(station);
                        if (ordinary && road.width() >= 5) {
                            var center = segments.get(station).middlePos();
                            if (Math.abs(center.getX() - volume.x()) <= 1 && Math.abs(center.getZ() - volume.z()) <= 1)
                                sideCuts.computeIfAbsent(station, ignored -> new LongOpenHashSet())
                                        .add(AccurateHeightSample.key(volume.x(), volume.z()));
                        }
                    }
                    return true;
                }

                @Override public boolean needsConditionalVolumes(int station) { return !hits.get(station); }
            };
            boolean complete = RoadConstructionVolumePlanner.visitForStructures(current, context, snapshot, visitor, null);
            // 旧档可能重复同一坐标。跨度若无法命中实际碰撞站，重复留缺口也不会推进。
            if (!complete || hits.intersects(stopped)) return null;
            if (hits.isEmpty()) return RoadDataValidator.validateFinalRoad(current).valid() ? current : null;
            var spans = ConstructionSpanMasks.of(current, context.config().bridgeRampSegments());
            if (!sideCuts.isEmpty()) {
                sideCuts.keySet().removeIf(i -> sanctuaryHits.get(i) || spans.fixedGradeAt(i));
                var narrowed = trimShoulders(current, sideCuts);
                if (narrowed != current) {
                    // 裁切会改变斜向铺面的取高，整稿重新验算后再决定哪些站需要停铺。
                    current = narrowed;
                    continue;
                }
            }
            if (!hasRemainingConstruction(spans, hits)) return null;
            stopped.or(hits);
            // 停铺后重新展开剩余站的实际路肩、桥体和洞壳。接坡改高时也在同一快照上复查。
            current = smoothProtectedGapApproaches(withProtectedGaps(current, hits, sanctuaryHits));
            if (!RoadDataValidator.validateFinalRoad(current).valid()) return null;
        }
    }

    private static boolean hasRemainingConstruction(ConstructionSpanMasks.Masks spans, BitSet hits) {
        for (int i = hits.nextClearBit(0); i < spans.size(); i = hits.nextClearBit(i + 1)) {
            if (!spans.protectedGapAt(i) && !spans.networkReuseAt(i)) return true;
        }
        return false;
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

    /** 从共享地形缓存补齐最终体积校验所缺的列。 */
    static Map<Long, AccurateHeightSample> prefetchMissingValidationColumns(
            RoadData road, AccurateHeightSampler sampler) {
        return prefetchMissingValidationColumns(road, sampler, null, null);
    }

    private static Map<Long, AccurateHeightSample> prefetchMissingValidationColumns(
            RoadData road, AccurateHeightSampler sampler, TerrainSamplingCache cache, ServerLevel level) {
        SamplingTelemetry.reportRoadTaskOperation("road_structure_terrain");
        if (road.roadSegmentList() == null || road.roadSegmentList().isEmpty()) return Map.of();
        long started = System.nanoTime();
        List<BlockPos> positions = validationColumns(
                RoadConstructionVolumePlanner.terrainSamplePositions(road), road.roadSegmentList());
        if (positions.isEmpty()) return Map.of();
        long enumerated = System.nanoTime();
        long[] lookupDone = {enumerated};
        // 从首轮查盘结果直接补缺列，补采失败时仍记录缺口量，成功后才结算来源。
        var timing = DetailedRoadGenerationStats.routeTiming();
        SamplingTelemetry.reportRoadTaskWaiting("final_structure_terrain_columns");
        AccurateHeightSampler.ValidationColumns batch;
        var waits = new SamplingWaitTime();
        try (waits) {
            java.util.function.IntConsumer reportLookup = missing -> {
                lookupDone[0] = System.nanoTime();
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
        long finished = System.nanoTime();
        if (finished - started >= 250_000_000L) {
            LOGGER.info("【终验地形列慢批次】 [ROAD-VALIDATION-COLUMNS] roadId={} columns={} missing={} "
                            + "enumerateUs={} lookupAndWaitUs={} completeUs={} interactionUs={} recoveryUs={} "
                            + "pressureUs={} otherPermitUs={} completeExcludingPermitUs={}",
                    roadId(road), positions.size(), batch.missing(), (enumerated - started) / 1_000L,
                    (lookupDone[0] - enumerated) / 1_000L, (finished - lookupDone[0]) / 1_000L,
                    waits.interactionUs(), waits.recoveryUs(), waits.pressureUs(), waits.otherPermitUs(),
                    waits.activeUs(finished - lookupDone[0]));
        }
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
        return validate(snapshot, road, context, audit, false);
    }

    static ValidationResult validate(PlanningSnapshot snapshot, RoadData road,
            RoadConstructionVolumePlanner.Context context, FootprintAudit audit, boolean preferInterior) {
        return validate(snapshot, road, context, audit, preferInterior, Set.of());
    }

    static ValidationResult validate(PlanningSnapshot snapshot, RoadData road,
            RoadConstructionVolumePlanner.Context context, FootprintAudit audit, boolean preferInterior,
            Set<BoundingBox> deferred) {
        if (snapshot == null || snapshot == PlanningSnapshot.EMPTY
                && (context == null || context.config().structureAvoidanceEnabled() || !context.sanctuaries().hasBounds())) {
            throw new PlanningSnapshotUnavailableException(
                    "Final road validation requires a complete structure snapshot");
        }
        AtomicReference<Collision> collision = new AtomicReference<>();
        var rechecks = new VolumeRechecks(snapshot, context);
        SamplingTelemetry.reportRoadTaskOperation("road_structure_scan");
        int[] scanned = {0};
        int[] blockedPrefix = {-1};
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
            // 首站不能搬动。记录整段连续占用，再找后方首个有独立接点的建筑。其余站畅通时仍返回首站碰撞。
            if (preferInterior && hit.segmentIndex() <= blockedPrefix[0] + 1) {
                blockedPrefix[0] = hit.segmentIndex();
                collision.compareAndSet(null, hit);
                return true;
            }
            if (hit.componentBox() != null && deferred.contains(hit.componentBox())) {
                collision.compareAndSet(null, hit);
                return true;
            }
            if (collision.get() != null && (hit.owner() == null || hit.segmentIndex() == road.roadSegmentList().size() - 1)) {
                return true;
            }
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
        // 只以展开后的实际列判冲突，矩形粗筛和可在边界截停的桥墩不决定整站停铺。
        if (context != null && context.sanctuaries().contains(volume.x(), volume.z())) {
            return new Collision(volume.segmentIndex(), volume.kind(), volume.representativePos(),
                    volume.minY(), volume.maxY(), null, null);
        }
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

    /** 按站序逐处接坡。相连的保护跨度共用两缘，原始停铺原因保存在各自跨度中。 */
    static RoadData smoothProtectedGapApproaches(RoadData road) {
        if (road == null || road.roadSegmentList().size() < 3
                || road.targetY().size() != road.roadSegmentList().size() || !road.hasProtectedGap()) return road;
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        int n = segments.size();
        var indices = RoadSpanStationIndex.firstMatch(segments.stream().map(RoadSegmentPlacement::middlePos).toList());
        var gaps = new BitSet(n);
        for (RoadSpan span : road.spans()) {
            if (span.type() != SpanType.PROTECTED_GAP) continue;
            Integer start = indices.find(span.start());
            Integer end = indices.find(span.end());
            if (start != null && end != null) gaps.set(Math.min(start, end), Math.max(start, end) + 1);
        }
        if (gaps.isEmpty()) return road;
        int[] profile = new int[n];
        for (int i = 0; i < n; i++) profile[i] = road.targetY().get(i);
        boolean[] frozen = fixedApproachStations(road, indices);
        int repaired = 0;
        for (int start = gaps.nextSetBit(0); start >= 0; ) {
            int right = gaps.nextClearBit(start);
            if (lowerGapApproach(start - 1, right, profile, frozen, gaps)) repaired++;
            start = gaps.nextSetBit(right);
        }
        if (repaired == 0) return road;
        List<Integer> newTargetY = new ArrayList<>(n);
        for (int value : profile) newTargetY.add(value);
        LOGGER.info("【保护缺口接近段平滑结果】 RoadWeaver protected-gap approaches smoothed gaps={}", repaired);
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                segments, road.spans(), newTargetY,
                road.ownerA2dKey(), road.ownerB2dKey());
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

    /** 从高侧向外找原路接点，找到可接的一格坡后再落笔。低侧已在目标高度，允许它是固定站。 */
    private static boolean lowerGapApproach(int left, int right, int[] profile, boolean[] frozen, BitSet gaps) {
        if (left < 0 || right >= profile.length) return false;
        int seat = Math.min(profile[left], profile[right]);
        int high = profile[left] > profile[right] ? left : right;
        int descent = profile[high] - seat;
        if (descent <= 1) return false;
        for (int i = left; i <= right; i++) {
            if (frozen[i] && profile[i] != seat) return false;
        }
        int direction = high == right ? 1 : -1;
        // 高侧原路也可能在爬坡。逐站找第一个接点，窗口外多读一站以核对末端坡差。
        for (int distance = 1; distance <= MAX_APPROACH_STATIONS_AFTER_EDGE + 1; distance++) {
            int index = high + direction * distance;
            if (index < 0 || index >= profile.length || gaps.get(index)) return false;
            if (profile[index] > seat + distance) {
                if (frozen[index]) return false;
                continue;
            }
            if (profile[index] < seat + distance - 2) return false;
            Arrays.fill(profile, left, right + 1, seat);
            for (int step = 1; step < distance; step++) profile[high + direction * step] = seat + step;
            return true;
        }
        return false;
    }

    private static RoadData withProtectedGaps(RoadData road, BitSet additions, BitSet sanctuaryHits) {
        List<RoadSpan> spans = new ArrayList<>(road.spans());
        // 连续命中的同类站合为一个缺口，保留建筑与巨构各自的停铺原因。
        for (int start = additions.nextSetBit(0); start >= 0; ) {
            boolean sanctuary = sanctuaryHits.get(start);
            int end = start + 1;
            while (additions.get(end) && sanctuaryHits.get(end) == sanctuary) end++;
            spans.add(new RoadSpan(road.roadSegmentList().get(start).middlePos(),
                    road.roadSegmentList().get(end - 1).middlePos(), SpanType.PROTECTED_GAP,
                    sanctuary ? "sanctuary" : "building-protection"));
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
}
