/* 文件职责：落盘前对每条路做结构层面的最终校验（借用体积规划遍历全部列）。 */
package net.shiroha233.roadweaver.pathlogic.validation;

// 日志保留原诊断标记与字段以兼容分析工具；中文主说明使用编译期常量，避免热路径翻译开销。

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
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.generation.DetailedRoadGenerationStats;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;

import java.util.concurrent.atomic.AtomicReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.BitSet;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.structures.StructureAvoidanceService;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.construction.HugeTreeReservation;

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
        if (!ConfigService.get().structureAvoidanceEnabled()) return ValidationResult.success();
        if (level == null || road == null || cache == null) {
            return ValidationResult.failure("missing-final-validation-input", null);
        }
        PlanningSnapshot snapshot = connection == null
                ? StructureAvoidanceService.requirePlanningSnapshot(level, road)
                : StructureAvoidanceService.requirePlanningSnapshot(level, connection);
        AccurateHeightSampler sampler = cache.getAccurateSampler(level);
        Map<Long, AccurateHeightSample> prefetched = prefetchMissingValidationColumns(road, sampler);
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
        var snapshot = StructureAvoidanceService.requirePlanningSnapshot(level, connection);
        var sampler = cache.getAccurateSampler(level);
        var context = RoadConstructionVolumePlanner.Context.forWorld(level, sampler, streams,
                prefetchMissingValidationColumns(road, sampler), snapshot);
        return retainLocalizedSurfaceGaps(snapshot, road, context);
    }

    static RoadData retainLocalizedSurfaceGaps(PlanningSnapshot snapshot, RoadData road,
            RoadConstructionVolumePlanner.Context context) {
        var gaps = new LocalizedSurfaceGaps(road);
        boolean allLocal = RoadConstructionVolumePlanner.visit(road, context, volume -> {
            if (!isRoadBodyVolume(volume.kind())) return true;
            Collision hit = findCollision(snapshot, volume);
            return hit == null || gaps.record(hit);
        });
        if (!allLocal) return null;
        var candidate = gaps.finish();
        // 扫全量碰撞后再核实施工端确实跳过它们；其他保留站必须仍是合法产物。
        return candidate != null && RoadDataValidator.validateFinalRoad(candidate).valid()
                && validate(snapshot, candidate, context).safe() ? candidate : null;
    }

    /** 先预取体积遍历会触及的全部列；密集覆盖按块、稀疏部分按列，避免校验中反复世界采样。
 *
     * Final structure validation must not discover a cache miss after entering
     * the volume walk. Prefetch the road's actual footprint columns. The CPU
     * backend samples whole chunks into the shared chunk cache, so a column
     * requested here becomes reusable by every later road in the same region
     * (and by the volume walk itself via the chunk-derived sample). Columns
     * are therefore fetched per chunk when a chunk is sufficiently covered,
     * and the sparse remainder is filled column-by-column.
     */
    private static Map<Long, AccurateHeightSample> prefetchMissingValidationColumns(
            RoadData road, AccurateHeightSampler sampler) {
        if (road.roadSegmentList() == null || road.roadSegmentList().isEmpty()) return Map.of();
        List<BlockPos> positions = validationColumns(
                RoadConstructionVolumePlanner.terrainSamplePositions(road), road.roadSegmentList());
        if (positions.isEmpty()) return Map.of();
        // 批查询已经获得不可变的精确列值；直接交给同一次体积校验，避免丢掉后逐列再次查缓存。
        Map<Long, AccurateHeightSample> cached = sampler.cachedSamples(positions);
        Set<Long> known = cached.keySet();
        List<BlockPos> missing = new ArrayList<>();
        for (BlockPos position : positions) {
            long key = AccurateHeightSample.key(position.getX(), position.getZ());
            if (!known.contains(key)) missing.add(position);
        }
        if (missing.isEmpty()) {
            if (DetailedRoadGenerationStats.routeTiming() != null) {
                DetailedRoadGenerationStats.routeTiming().addMissingColumns(positions.size(), 0);
                DetailedRoadGenerationStats.routeTiming().addColumnSource(positions.size(), 0, 0);
            }
            return cached;
        }
        long roadId = roadId(road);
        LOGGER.info("【最终校验正在补齐缺失地形列】 " + "RoadWeaver final validation filling missing terrain columns: roadId={} totalColumns={} missingColumns={} backend={} device={}",
                roadId, positions.size(), missing.size(), sampler.backendName(), sampler.deviceName());
        if (DetailedRoadGenerationStats.routeTiming() != null) {
            DetailedRoadGenerationStats.routeTiming().addMissingColumns(positions.size(), missing.size());
        }
        // Group the missing columns by chunk. A chunk that needs several
        // columns is fetched whole: the CPU backend caches the full chunk, so
        // the volume walk and every later road in that chunk hit the shared
        // cache instead of resampling thousands of isolated columns. Sparse
        // chunks (a handful of columns) keep the cheap column path. Both paths
        // derive heights from the same NoiseChunk sampler, so the values are
        // identical — this changes caching only, never geometry.
        java.util.Map<Long, List<BlockPos>> byChunk = new java.util.LinkedHashMap<>();
        java.util.Map<Long, Integer> footprintByChunk = new java.util.LinkedHashMap<>();
        List<BlockPos> sparse = new ArrayList<>();
        for (BlockPos position : positions) {
            long footprintChunkKey = net.minecraft.world.level.ChunkPos.asLong(
                    Math.floorDiv(position.getX(), 16), Math.floorDiv(position.getZ(), 16));
            footprintByChunk.merge(footprintChunkKey, 1, Integer::sum);
        }
        for (BlockPos position : missing) {
            long chunkKey = net.minecraft.world.level.ChunkPos.asLong(
                    Math.floorDiv(position.getX(), 16), Math.floorDiv(position.getZ(), 16));
            byChunk.computeIfAbsent(chunkKey, ignored -> new ArrayList<>()).add(position);
        }
        java.util.Set<Long> wholeChunks = new java.util.LinkedHashSet<>();
        int wholeChunkColumns = 0;
        for (java.util.Map.Entry<Long, List<BlockPos>> entry : byChunk.entrySet()) {
            // 整块预取的判据：缺列 >=4，或"这条路的足迹在这个 chunk 里有一半以上缺列"。
            // 后者覆盖"宽路沿 chunk 边界穿过"的形态：只差 2~3 列也会整块取，
            // 让 volume walk 与后续同区块的路全部命中共享缓存。
            int missingInChunk = entry.getValue().size();
            int footprintInChunk = footprintByChunk.getOrDefault(entry.getKey(), missingInChunk);
            if (useWholeChunk(missingInChunk, footprintInChunk)) {
                wholeChunks.add(entry.getKey());
                wholeChunkColumns += missingInChunk;
            } else {
                sparse.addAll(entry.getValue());
            }
        }
        var samples = sampler.sampleSelectedColumns(cached, missing, wholeChunks, sparse);
        // 缺列来源：命中缓存（未进 missing）/ 整块预取（按 chunk 一次取整块）/ 逐列采样。
        if (DetailedRoadGenerationStats.routeTiming() != null) {
            DetailedRoadGenerationStats.routeTiming().addColumnSource(
                    positions.size() - missing.size(), wholeChunkColumns, sparse.size());
        }
        if (!wholeChunks.isEmpty()) {
            LOGGER.info("【最终校验整块预取和稀疏补样规模】 " + "RoadWeaver final validation chunk prefetch: roadId={} totalColumns={} wholeChunks={} coveredColumns={} "
                            + "sparseColumns={} cachedChunks={} cachedColumns={} backend={}",
                    roadId, positions.size(), wholeChunks.size(), wholeChunkColumns, sparse.size(),
                    sampler.cachedChunkCount(), sampler.cachedColumnCount(), sampler.backendName());
        }
        return samples;
    }

    /** 分子和分母必须是同一组 X/Z 列；同一站的桥面、路幅和地形高度不各算一列。 */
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

    /** 稀疏边界只以真实占地列计数，重复列不能把应整块预取的批次误判为逐列。 */
    static boolean useWholeChunk(int missingUnique, int footprintUnique) {
        return missingUnique >= 4 || 2L * missingUnique >= footprintUnique;
    }

    static ValidationResult validate(PlanningSnapshot snapshot,
                                     RoadData road,
                                     RoadConstructionVolumePlanner.Context context) {
        return validate(snapshot, road, context, null);
    }

    static ValidationResult validate(PlanningSnapshot snapshot, RoadData road,
                                     RoadConstructionVolumePlanner.Context context, FootprintAudit audit) {
        if (snapshot == null || snapshot == PlanningSnapshot.EMPTY) {
            throw new PlanningSnapshotUnavailableException(
                    "Final road validation requires a complete structure snapshot");
        }
        AtomicReference<Collision> collision = new AtomicReference<>();
        boolean completed = RoadConstructionVolumePlanner.visit(road, context, volume -> {
            // 净空与实体共同决定道路能否施工。落块另按能否被清除的规则判定，保留挡得住下落的实心块。
            if (!isRoadBodyVolume(volume.kind())) return true;
            if (audit != null) audit.visit(volume);
            Collision hit = findCollision(snapshot, volume);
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

    /** 验收与留缺口共用碰撞口径；连接自己的入口还是允许接入。 */
    private static Collision findCollision(PlanningSnapshot snapshot, RoadConstructionVolumePlanner.ColumnVolume volume) {
        OwnedStructureBox owned = switch (volume.kind()) {
            case ROAD_FALLING_CAP, BRIDGE_FALLING_CAP -> snapshot.findFallingCapCollision(
                    volume.x(), volume.z(), volume.minY(), volume.maxY());
            default -> snapshot.findCollision(volume.x(), volume.z(), volume.minY(), volume.maxY());
        };
        if (owned == null || snapshot.endpointOwners().contains(owned.owner())) return null;
        return new Collision(volume.segmentIndex(), volume.kind(), volume.representativePos(),
                volume.minY(), volume.maxY(), owned.owner(), owned.box());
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
            if (firstProtectedTemplatePier == null) firstProtectedTemplatePier = findCollision(snapshot, volume);
        }

        Collision firstProtectedTemplatePier() {
            return firstProtectedTemplatePier;
        }
    }

    /**
     * 0.8.365 (S3): which swept volumes count as the road body for structure
     * avoidance.
     *
     * <p>Falling caps are now validated. They always had a dedicated, more
     * permissive test in the visitor below ({@code findFallingCapCollision}:
     * it only reports a collision for a {@code REMOVABLE} structure voxel and
     * returns {@code null} as soon as it meets a {@code SOLID} one, matching the
     * runtime scan which simply stops at solid rock). That branch was dead
     * because this guard excluded the caps first, so a falling cap that would
     * delete part of a building passed planning and only failed during
     * construction as {@code protected-falling-cap}. Planning and construction
     * now use the same bands: both derive them from
     * {@code AboveColumnClearer.fallingCapStartY/EndY} with the same surface Y
     * and clear height.</p>
     *
     * <p><b>2026-11-15</b>：{@code SHOULDER} 这个种类已从
     * {@code RoadConstructionVolumePlanner.Kind} 里删除 ——
     * 路肩本来就不建（{@code SegmentPaver} 原文「Road shoulders are intentionally
     * disabled」，{@code RoadConstructionSafety.gradeShoulders} 全仓无调用方），
     * 而本校验器是体积规划的唯一消费方、又把这个种类直接排除，
     * 等于让 Planner 每站白算两侧各 5 列的水系查询与地形采样。
     * 现在源头不再产出，这里的排除分支也随之消失。</p>
     */
    static boolean isRoadBodyVolume(RoadConstructionVolumePlanner.Kind kind) {
        return switch (kind) {
            // 模板净空决定桥面是否可走，与实体甲板一样使用最终结构占地校验。
            case ROAD, TUNNEL, TUNNEL_PORTAL, TUNNEL_JUNCTION, BRIDGE_DECK, BRIDGE_HEADROOM -> true;
            case ROAD_FALLING_CAP, BRIDGE_FALLING_CAP -> true;
            case BRIDGE_TEMPLATE, BRIDGE_GLASS, BRIDGE_SUPPORT, BRIDGE_PIER -> true;
        };
    }

    /** 所有内部已确认建筑碰撞均标记明确不铺站，不能仅处理首个碰撞而漏掉侧列。
 *
     * Retains an otherwise usable route while marking every internal verified
     * building collision as an explicit unpaved station. Final construction
     * checks the complete swept volume, so handling only the first collision
     * can leave an adjacent shoulder or falling-cap collision unprotected.
     */
    public static RoadData retainVerifiedBuildingGaps(ServerLevel level,
                                                      StructureConnection connection,
                                                      RoadData road,
                                                      TerrainSamplingCache cache,
                                                      StreamsReflowingCompat.SamplingSession streams) {
        if (level == null || road == null || road.roadSegmentList().size() < 3) return null;
        if (!ConfigService.get().structureAvoidanceEnabled()) return road;
        var snapshot = StructureAvoidanceService.requirePlanningSnapshot(level, connection);
        var sampler = cache.getAccurateSampler(level);
        var context = RoadConstructionVolumePlanner.Context.forWorld(level, sampler, streams,
                prefetchMissingValidationColumns(road, sampler), snapshot);
        return retainVerifiedBuildingGaps(snapshot, road, context,
                collision -> StructureAvoidanceService.isVerifiedBuildingCollision(
                        level, connection, collision.owner(), collision.position(), collision.minY(), collision.maxY()));
    }

    static RoadData retainVerifiedBuildingGaps(PlanningSnapshot snapshot, RoadData road,
            RoadConstructionVolumePlanner.Context context, java.util.function.Predicate<Collision> verified) {
        RoadData current = road;
        int count = road.roadSegmentList().size();
        var marked = new java.util.BitSet(count);
        while (true) {
            // 施工体积先全扫一次，坡道真的改变并产生新碰撞时才需要新一轮。
            var additions = new java.util.BitSet(count);
            boolean complete = RoadConstructionVolumePlanner.visit(current, context, volume -> {
                if (!isRoadBodyVolume(volume.kind())) return true;
                Collision hit = findCollision(snapshot, volume);
                if (hit == null || additions.get(hit.segmentIndex())) return true;
                int index = hit.segmentIndex();
                if (index <= 0 || index >= count - 1 || marked.get(index) || !verified.test(hit)) return false;
                additions.set(index);
                return true;
            });
            if (!complete) return null;
            if (additions.isEmpty()) return current;
            marked.or(additions);
            current = smoothProtectedGapApproaches(withProtectedGaps(current, additions));
            if (!RoadDataValidator.validateFinalRoad(current).valid()) return null;
        }
    }

    /** 接受保护缺口前只降高侧接坡；物理跨度固定，窗口容纳不了的冲突保留失败原因交给上层策略。 */
    static RoadData smoothProtectedGapApproaches(RoadData road) {
        if (road == null || road.targetY() == null || road.roadSegmentList() == null
                || road.roadSegmentList().size() < 3
                || road.targetY().size() != road.roadSegmentList().size()) {
            return road;
        }
        List<RoadSegmentPlacement> segments = road.roadSegmentList();
        int n = segments.size();
        Map<Long, Integer> indices = new HashMap<>();
        for (int i = 0; i < n; i++) {
            RoadSegmentPlacement segment = segments.get(i);
            if (segment != null && segment.middlePos() != null) {
                indices.putIfAbsent(xzKey(segment.middlePos()), i);
            }
        }
        List<int[]> ranges = new ArrayList<>();
        for (RoadSpan span : road.spans()) {
            if (span == null || span.type() != SpanType.PROTECTED_GAP) continue;
            Integer start = indices.get(xzKey(span.start()));
            Integer end = indices.get(xzKey(span.end()));
            if (start == null || end == null) continue;
            ranges.add(new int[]{Math.min(start, end), Math.max(start, end)});
        }
        if (ranges.isEmpty()) return road;
        int[] profile = new int[n];
        for (int i = 0; i < n; i++) profile[i] = road.targetY().get(i);
        boolean[] gapMask = new boolean[n];
        for (int[] range : ranges) {
            for (int i = range[0]; i <= range[1]; i++) gapMask[i] = true;
        }
        // Bridge decks / crossings / tunnels inside a ramp window keep their
        // engineered heights: they anchor the ramp instead of being lowered.
        boolean[] frozen = gapMask.clone();
        for (RoadSpan span : road.spans()) {
            if (span == null || span.type() == null) continue;
            if (span.type() != SpanType.BRIDGE
                    && span.type() != SpanType.ROAD_CROSSING
                    && span.type() != SpanType.CULVERT
                    && span.type() != SpanType.TUNNEL
                    && span.type() != SpanType.TUNNEL_JUNCTION) continue;
            Integer start = indices.get(xzKey(span.start()));
            Integer end = indices.get(xzKey(span.end()));
            if (start == null || end == null) continue;
            for (int i = Math.min(start, end); i <= Math.max(start, end); i++) frozen[i] = true;
        }
        int stepsBefore = ordinaryHeightSteps(profile, gapMask, 0, n - 1);
        boolean changed = false;
        int affectedStart = Integer.MAX_VALUE;
        int affectedEnd = Integer.MIN_VALUE;
        for (int[] range : ranges) {
            int gapStart = range[0];
            int gapEnd = range[1];
            int left = gapStart - 1;
            int right = gapEnd + 1;
            // 缺口不得把紧邻的已定短跨（或其他已定结构）的路面压回低洼地。
            if (left < 0 || right >= n || frozen[left] || frozen[right]) continue;
            int leftY = profile[left];
            int rightY = profile[right];
            int seat = Math.min(leftY, rightY);
            if (Math.max(leftY, rightY) - seat <= 1) continue;
            int descent = Math.max(leftY, rightY) - seat;
            int window = Math.max(8, Math.min(48, descent + 2));
            // Seat the whole unpaved gap plus both edges; the ramps then pull
            // the surrounding ordinary stations down onto the seat at most one
            // block per station (prefer-cut: nothing is ever raised).
            for (int i = gapStart; i <= gapEnd; i++) profile[i] = seat;
            profile[left] = seat;
            profile[right] = seat;
            profile = rampOntoSeat(profile, left - window, left, seat, frozen);
            profile = rampOntoSeat(profile, right, right + window, seat, frozen);
            affectedStart = Math.min(affectedStart, left - window);
            affectedEnd = Math.max(affectedEnd, right + window);
            changed = true;
        }
        if (!changed) return road;
        // Acceptance: every processed gap must have its two pavement edges
        // seated onto one height, and the affected region (ramp windows plus
        // one boundary pair) must be free of >1-block ordinary steps. A
        // descent that could not fit its ramp window pushes its remaining
        // cliff just past the window — this check catches exactly that and
        // keeps the original profile, so the caller's failure path hands the
        // route to the topology fallback instead of persisting a cliff.
        int stepsAfter = ordinaryHeightSteps(profile, gapMask, affectedStart - 1, affectedEnd + 1);
        boolean allSeated = true;
        for (int[] range : ranges) {
            int left = range[0] - 1;
            int right = range[1] + 1;
            if (left >= 0 && right < n && Math.abs(profile[left] - profile[right]) > 1) {
                allSeated = false;
                break;
            }
        }
        if (!allSeated || stepsAfter != 0) {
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
                road.roadSegmentList(), road.spans(), List.copyOf(newTargetY),
                road.ownerA2dKey(), road.ownerB2dKey());
    }

    /** 两遍限幅只降低非冻结站并接到缺口边高程，不修改桥、隧道、跨越及缺口锚点。
 *
     * Forces [from..to] into a ≤1-block-per-station ramp that meets
     * {@code seat} at the window edge adjoining the gap. Two clamping passes
     * (outward from the seat, then back) leave every adjacent difference ≤ 1
     * while only ever lowering a station: the high side descends onto the
     * seat, the low side keeps its profile. Frozen stations (gap, bridge
     * decks, crossings, tunnels) are anchors and are never modified.
     */
    private static int[] rampOntoSeat(int[] profile, int from, int to, int seat,
                                      boolean[] frozen) {
        int start = Math.max(0, from);
        int end = Math.min(profile.length - 1, to);
        if (end - start < 1) return profile;
        for (int i = end - 1; i >= start; i--) {
            if (frozen[i]) continue;
            profile[i] = Math.min(profile[i], profile[i + 1] + 1);
        }
        for (int i = start + 1; i <= end; i++) {
            if (frozen[i]) continue;
            profile[i] = Math.min(profile[i], profile[i - 1] + 1);
        }
        return profile;
    }

    /** 局部坡差使用与结构校验相同的普通相邻规则，缺口邻接豁免不能扩大到整个窗口。
 * Same adjacent-pair rule as RoadDataValidator (gap-adjacent pairs exempt),
     * evaluated over [from..to] clamped to the profile. */
    private static int ordinaryHeightSteps(int[] profile, boolean[] gapMask, int from, int to) {
        int steps = 0;
        int start = Math.max(1, from);
        int end = Math.min(profile.length - 1, to);
        for (int i = start; i <= end; i++) {
            if (Math.abs(profile[i] - profile[i - 1]) > 1 && !gapMask[i] && !gapMask[i - 1]) steps++;
        }
        return steps;
    }

    private static long xzKey(BlockPos pos) {
        return ((long) pos.getX() << 32) ^ (pos.getZ() & 0xffffffffL);
    }

    private static RoadData withProtectedGaps(RoadData road, java.util.BitSet additions) {
        List<RoadSpan> spans = new ArrayList<>(road.spans() == null ? List.of() : road.spans());
        // 连续命中的站合为一个缺口，接坡只处理真正保留的两端。
        for (int start = additions.nextSetBit(0); start >= 0; ) {
            int end = additions.nextClearBit(start);
            spans.add(new RoadSpan(road.roadSegmentList().get(start).middlePos(),
                    road.roadSegmentList().get(end - 1).middlePos(), SpanType.PROTECTED_GAP));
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

    /** 只收集可以独立跳过的普通施工站；候选最终仍要过同一套体素验证。 */
    private static final class LocalizedSurfaceGaps {
        private static final int MAX_SKIPPED_STATIONS = 24;
        private final BitSet hit = new BitSet();
        private final ConstructionSpanMasks.Masks spans;
        private final RoadData road;

        LocalizedSurfaceGaps(RoadData road) {
            this.road = road;
            this.spans = ConstructionSpanMasks.of(road, 0);
        }

        boolean record(FinalRoadStructureValidator.Collision collision) {
            int i = collision.segmentIndex();
            // 连桥模板、隧道断面和端口有站外体素，不能靠掩掉中间一站保证不重叠。
            if (collision.kind() != RoadConstructionVolumePlanner.Kind.ROAD || i < 2 || i >= spans.size() - 2
                    || spans.preserveGradeAt(i) || spans.directCrossingAt(i) || spans.tunnelAt(i)
                    || spans.networkReuseAt(i)) return false;
            hit.set(i);
            // 同一个站有很多碰撞列，限额按站计；不给大范围冲突伪造一条看似完工的连接。
            return hit.cardinality() <= Math.min(MAX_SKIPPED_STATIONS, spans.size() / 4);
        }

        RoadData finish() {
            if (hit.isEmpty()) return null;
            var modified = new ArrayList<>(road.spans());
            for (int from = hit.nextSetBit(0); from >= 0; ) {
                int to = hit.nextClearBit(from);
                modified.add(new RoadSpan(road.roadSegmentList().get(from).middlePos(),
                        road.roadSegmentList().get(to - 1).middlePos(), SpanType.PROTECTED_GAP));
                from = hit.nextSetBit(to);
            }
            return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                    road.roadSegmentList(), modified, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
        }
    }
}
