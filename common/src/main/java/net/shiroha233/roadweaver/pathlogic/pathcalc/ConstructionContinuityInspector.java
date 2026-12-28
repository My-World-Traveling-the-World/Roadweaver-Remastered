/* 文件职责：采样实际施工列，按站记录中心及两侧路肩的挖填约束。 */
package net.shiroha233.roadweaver.pathlogic.pathcalc;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.PlannedPathKey;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.OrdinaryFillPreflight;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class ConstructionContinuityInspector {
    private ConstructionContinuityInspector() {}

    static RoadPathCalculator.ConstructionContinuity inspect(RoadData road, ServerLevel level,
                                                               TerrainSamplingCache cache,
                                                               boolean recordConflict) {
        return new Scan(road, level, cache, recordConflict).run();
    }

    /** 局修候选复用正式铺面与挖填规则，采样来自当前窗口，不写正式路线的冲突提示。 */
    static RoadPathCalculator.ConstructionContinuity inspect(RoadData road, AccurateHeightSampler sampler) {
        var scan = new Scan(road, null, null, false);
        scan.accurate = sampler;
        return scan.run();
    }

    private static final class Scan {
        private final RoadData road;
        private final ServerLevel level;
        private final TerrainSamplingCache cache;
        private final boolean recordConflict;
        private final int segmentCount;
        private final int[] minimumTerrain;
        private final Long2ObjectLinkedOpenHashMap<BlockPos> uniqueColumns = new Long2ObjectLinkedOpenHashMap<>();
        private boolean[] bypass;
        private AccurateHeightSampler accurate;
        private Map<Long, AccurateHeightSample> samples;
        private List<BlockPos> centers;
        private int[] profile;
        private ConstructionSpanMasks.Masks masks;
        private boolean canInterpolate;
        private int maxFill;
        private int maxCut;
        private int conflictSegment = -1;
        private BlockPos conflictColumn;
        private int conflictTerrainY;
        private int conflictPavingY;
        private int largestExcess = Integer.MIN_VALUE;
        private int sideConflictStation = -1;
        private int reliefStation = -1;
        private int reliefLift;
        private OrdinaryFillPreflight.Conflict sideConflict;
        private int[] sideCaps;
        private int[] sideFloors;

        private Scan(RoadData road, ServerLevel level, TerrainSamplingCache cache, boolean recordConflict) {
            this.road = road;
            this.level = level;
            this.cache = cache;
            this.recordConflict = recordConflict;
            this.segmentCount = road == null || road.roadSegmentList() == null
                    ? 0 : road.roadSegmentList().size();
            this.minimumTerrain = new int[segmentCount];
            Arrays.fill(minimumTerrain, Integer.MAX_VALUE);
        }

        private RoadPathCalculator.ConstructionContinuity run() {
            if (segmentCount == 0 || accurate == null && (level == null || cache == null)) {
                return result(false, 0);
            }
            bypass = RoadPathCalculator.physicalBypassMask(road);
            collectSampleColumns();
            if (accurate == null) accurate = cache.getAccurateSampler(level);
            samples = accurate.samplePositions(uniqueColumns.values());
            prepareInterpolation();
            inspectStations();
            recordEarthworkConflict();
            boolean requiresRepair = sideConflict != null
                    || maxFill > RoadPathCalculator.MAX_CONSTRUCTION_FILL_BEFORE_REPAIR
                    || maxCut > RoadConstructionSafety.MAX_CUT_DEPTH;
            recordConflictHint(requiresRepair);
            return result(requiresRepair, uniqueColumns.size());
        }

        private void collectSampleColumns() {
            for (int index = 0; index < segmentCount; index++) {
                RoadSegmentPlacement segment = road.roadSegmentList().get(index);
                if (segment == null || segment.middlePos() == null) continue;
                BlockPos center = segment.middlePos();
                addColumn(center);
                // 只补普通路实际落块的列，不扩到走廊或整片区块。
                if (!bypass[index] && segment.positions() != null) {
                    for (BlockPos column : segment.positions()) {
                        if (column != null) addColumn(column);
                    }
                }
            }
        }

        private void addColumn(BlockPos position) {
            uniqueColumns.putIfAbsent(AccurateHeightSample.key(position.getX(), position.getZ()), position);
        }

        private void prepareInterpolation() {
            centers = road.roadSegmentList().stream()
                    .map(segment -> segment == null ? null : segment.middlePos()).toList();
            canInterpolate = centers.stream().noneMatch(Objects::isNull)
                    && road.targetY().stream().noneMatch(Objects::isNull);
            profile = canInterpolate ? road.targetY().stream().mapToInt(Integer::intValue).toArray() : null;
            masks = canInterpolate
                    ? ConstructionSpanMasks.of(road, ConfigService.routeSettings().bridgeRampSegments()) : null;
        }

        private void inspectStations() {
            for (int index = 0; index < segmentCount; index++) {
                RoadSegmentPlacement segment = road.roadSegmentList().get(index);
                Integer targetY = road.targetY().get(index);
                if (segment == null || targetY == null || segment.middlePos() == null) continue;
                inspectStation(index, segment, targetY);
            }
        }

        private void inspectStation(int index, RoadSegmentPlacement segment, int targetY) {
            BlockPos center = segment.middlePos();
            AccurateHeightSample sample = samples.get(AccurateHeightSample.key(center.getX(), center.getZ()));
            if (sample == null) return;
            int terrainY = accurate.surfaceHeight(sample);
            minimumTerrain[index] = Math.min(minimumTerrain[index], terrainY);
            if (bypass[index]) return;

            int fillDepth = Math.max(0, targetY - terrainY);
            if (fillDepth > maxFill) {
                maxFill = fillDepth;
                noteConflict(index, center, terrainY, targetY, fillDepth - RoadPathCalculator.MAX_BUILDABLE_CENTER_FILL_DEPTH);
            }
            int cutDepth = Math.max(0, terrainY - targetY);
            if (cutDepth > maxCut) {
                maxCut = cutDepth;
                noteConflict(index, center, terrainY, targetY, cutDepth - RoadPathCalculator.MAX_BUILDABLE_CENTER_CUT_DEPTH);
            }
            if (canInterpolate && segment.positions() != null && segment.positions().size() > 1
                    && segment.positions().stream().noneMatch(Objects::isNull)) {
                inspectPavingColumns(index, segment, targetY);
            }
        }

        /** 按超限量选绕行中心，避免可施工的十格路堑掩盖九格深填方。 */
        private void noteConflict(int index, BlockPos column, int terrainY, int pavingY, int excess) {
            if (excess > largestExcess) {
                conflictColumn = column;
                conflictTerrainY = terrainY;
                conflictPavingY = pavingY;
                largestExcess = excess;
                conflictSegment = index;
            }
        }

        private void inspectPavingColumns(int index, RoadSegmentPlacement segment, int targetY) {
            var heights = RoadConstructionVolumePlanner.ordinaryRoadHeights(
                    centers, profile, masks, segment, index);
            // 侧列按施工插值的路面高度算挖深，不能用中心高度代替弯道内外侧。
            for (int i = 0; i < heights.length; i++) {
                BlockPos column = segment.positions().get(i);
                var ground = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
                if (ground == null || ground.worldSurfaceWg() > ground.oceanFloorWg()) continue;
                int depth = accurate.surfaceHeight(ground) - heights[i];
                int excess = depth - RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH;
                if (excess > 0) {
                    // 记录抬高这站所需的下界。弯道外侧铺面可能低于中心，不能只看全路最大值。
                    if (sideFloors == null) {
                        sideFloors = new int[segmentCount];
                        Arrays.fill(sideFloors, Integer.MIN_VALUE);
                    }
                    sideFloors[index] = Math.max(sideFloors[index], targetY + excess);
                }
                if (depth > maxCut) {
                    maxCut = depth;
                    noteConflict(index, column, heights[i] + depth, heights[i], excess);
                }
            }
            var unsafe = OrdinaryFillPreflight.deepestConflict(segment.middlePos(), segment.positions(), heights, column -> {
                AccurateHeightSample ground = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
                return ground == null || ground.worldSurfaceWg() > ground.oceanFloorWg()
                        ? Integer.MAX_VALUE : accurate.surfaceHeight(ground);
            });
            if (unsafe == null) return;
            if (sideCaps == null) sideCaps = profile.clone();
            sideCaps[index] = targetY - (unsafe.depth() - unsafe.limit());
            if (reliefLift == 0 && unsafe.reliefLift() > 0
                    && (level == null || targetY + unsafe.reliefLift() < level.getMaxBuildHeight())) {
                reliefStation = index;
                reliefLift = unsafe.reliefLift();
            }
            if (sideConflict == null || unsafe.depth() - unsafe.limit()
                    > sideConflict.depth() - sideConflict.limit()) {
                sideConflictStation = index;
                sideConflict = unsafe;
            }
        }

        private void recordEarthworkConflict() {
            if (sideConflict != null) {
                conflictSegment = sideConflictStation;
                maxFill = Math.max(maxFill, sideConflict.depth());
                conflictColumn = sideConflict.pavingColumn();
                conflictTerrainY = sideConflict.terrainY();
                conflictPavingY = conflictTerrainY + sideConflict.depth();
                largestExcess = sideConflict.depth() - sideConflict.limit();
            }
            if (!recordConflict || largestExcess <= 0) return;
            var center = centers.get(conflictSegment);
            boolean shoulder = center.getX() != conflictColumn.getX() || center.getZ() != conflictColumn.getZ();
            int depth = Math.abs(conflictPavingY - conflictTerrainY);
            RoadPathCalculator.LOGGER.info("【普通道路挖填超限】 [ROAD-EARTHWORK] kind={} side={} station={} pos={} terrainY={} pavingY={} depth={} limit={}",
                    conflictPavingY > conflictTerrainY ? "fill" : "cut", shoulder ? "shoulder" : "center",
                    conflictSegment, conflictColumn, conflictTerrainY, conflictPavingY, depth, depth - largestExcess);
        }

        private void recordConflictHint(boolean requiresRepair) {
            if (!recordConflict || !requiresRepair || !road.hasOwnerPair() || conflictSegment < 0
                    || conflictSegment >= road.roadSegmentList().size()) return;
            BlockPos conflict = road.roadSegmentList().get(conflictSegment).middlePos();
            if (conflict == null) return;
            RoadPathCalculator.CONSTRUCTION_CONFLICT_HINTS.put(
                    PlannedPathKey.of(PlanningUtils.posFrom2dKey(road.ownerA2dKey()),
                            PlanningUtils.posFrom2dKey(road.ownerB2dKey())), conflict);
        }

        private RoadPathCalculator.ConstructionContinuity result(boolean requiresRepair, int sampledColumns) {
            return new RoadPathCalculator.ConstructionContinuity(requiresRepair, sideCaps, reliefStation,
                    reliefLift, maxFill, maxCut, conflictSegment, sampledColumns, minimumTerrain, sideFloors);
        }
    }
}
