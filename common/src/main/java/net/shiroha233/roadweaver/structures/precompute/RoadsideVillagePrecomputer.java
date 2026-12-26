/* 文件职责：道路正式落盘后，在安全普通路段的两侧预计算待注入的小型村庄。 */
package net.shiroha233.roadweaver.structures.precompute;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.shiroha233.roadweaver.core.model.CoordKeys;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.util.RandomSource;
import net.minecraft.core.Holder;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.config.sub.RoadsideVillageConfig;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.structures.data.BiomeCategory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 在安全普通路段筛选街区窗口，按地形布局两侧槽位并写入待注入村庄。 */
public final class RoadsideVillagePrecomputer {
    private RoadsideVillagePrecomputer() {}

    private static final Logger LOGGER = LoggerFactory.getLogger("RoadWeaver/RoadsideVillagePrecomputer");
    private static final String MOD_ID = "roadweaver";
    private static final ResourceLocation STRUCTURE_ID = ResourceLocation.fromNamespaceAndPath(MOD_ID, "roadside_village");

    public static int precomputeVillages(ServerLevel level,
                                         List<RoadSegmentPlacement> segments,
                                         List<RoadSpan> spans,
                                         int width,
                                         TerrainSamplingCache cache,
                                         PathTerrainField terrain,
                                         RandomSource random,
                                         List<Integer> targetY) {
        if (segments == null || targetY == null || segments.size() != targetY.size()) {
            return 0;
        }

        ModConfig cfg = ConfigService.get();
        if (!cfg.roadsideStructure().enabled()) {
            return 0;
        }

        RoadsideVillageConfig villageCfg = cfg.roadsideVillage();
        if (!villageCfg.enabled() || villageCfg.maxVillagesPerRoad() <= 0) {
            return 0;
        }

        if (random.nextDouble() >= villageCfg.spawnChance()) {
            return 0;
        }

        if (segments.size() < villageCfg.minRoadSegments()) {
            return 0;
        }

        Set<Integer> excludedIndices = collectExcludedIndices(segments, spans);
        VillageSite site = new VillageSite(level, segments, targetY, width, cache, terrain, villageCfg);
        long candidateStartNanos = System.nanoTime();
        List<WindowCandidate> candidates = site.chooseCandidateWindows(excludedIndices);
        long candidatesMs = (System.nanoTime() - candidateStartNanos) / 1_000_000L;
        if (candidates.isEmpty()) {
            return 0;
        }

        long placementStartNanos = System.nanoTime();
        int placementsTried = 0;
        int placedCount = 0;
        Set<Long> usedOriginChunks = new HashSet<>();
        List<BoundingBox> acceptedBounds = new ArrayList<>();
        for (WindowCandidate candidate : candidates) {
            placementsTried++;
            if (Thread.currentThread().isInterrupted()) return placedCount;
            if (placedCount >= villageCfg.maxVillagesPerRoad()) {
                break;
            }

            BlockPos center = segments.get(candidate.centerIndex()).middlePos();
            Holder<Biome> biome = cache.getBiome(level, center.getX(), center.getZ());
            ResourceLocation style = styleForBiome(BiomeCategory.fromBiome(biome));
            // 保留目标节点抽签的原有消耗，实际槽位沿两侧可用占地生成。
            randomNodeCount(villageCfg, random);
            SlotLayout layout = site.createSlots(candidate);
            List<PendingRoadsideVillageSlot> slots = layout.slots();
            if (slots.isEmpty()) {
                continue;
            }

            BoundingBox bounds = estimateBounds(layout.footprintBounds());
            if (intersectsAny(bounds, acceptedBounds)) {
                continue;
            }

            BlockPos villageCenter = new BlockPos(
                (bounds.minX() + bounds.maxX()) / 2,
                (bounds.minY() + bounds.maxY()) / 2,
                (bounds.minZ() + bounds.maxZ()) / 2
            );
            ChunkPos originChunk = new ChunkPos(villageCenter);
            if (!usedOriginChunks.add(originChunk.toLong())) {
                continue;
            }

            ResourceLocation placementId = ResourceLocation.fromNamespaceAndPath(
                MOD_ID,
                "roadside_village/" + originChunk.x + "_" + originChunk.z + "_" + candidate.startIndex()
            );

            PendingRoadsideVillage village = new PendingRoadsideVillage(
                placementId,
                STRUCTURE_ID,
                originChunk,
                candidate.startIndex(),
                candidate.endIndex(),
                style,
                random.nextLong(),
                bounds,
                List.copyOf(slots)
            );

            if (PendingRoadsideVillageStorage.addPendingVillage(level, village)) {
                acceptedBounds.add(bounds);
                placedCount++;
                LOGGER.debug("【沿路村庄布局预计算完成】 " + "Precomputed roadside village {} style={} slots={} window=[{}, {}] score={} chunk=[{}, {}]",
                    placementId, style, slots.size(), candidate.startIndex(), candidate.endIndex(), candidate.score(), originChunk.x, originChunk.z);
            }
        }

        // 分别记录候选选址和通过筛选后的槽位布局耗时。

        LOGGER.info("【沿路村庄候选筛选和布局耗时】 " + "RoadWeaver ROADSIDE_VILLAGE_BREAKDOWN candidatesMs={} candidates={} layoutMs={} tried={} placed={}",
                candidatesMs, candidates.size(), (System.nanoTime() - placementStartNanos) / 1_000_000L,
                placementsTried, placedCount);
        return placedCount;
    }

    private static Set<Integer> collectExcludedIndices(List<RoadSegmentPlacement> segments, List<RoadSpan> spans) {
        Set<Integer> result = new HashSet<>();
        if (spans == null || spans.isEmpty()) {
            return result;
        }
        java.util.Map<Long, Integer> spanIndices = new java.util.HashMap<>();
        for (int i = 0; i < segments.size(); i++) {
            BlockPos middle = segments.get(i).middlePos();
            if (middle != null) spanIndices.put(xzKey(middle), i);
        }

        for (RoadSpan span : spans) {
            if (span.type() != SpanType.BRIDGE && span.type() != SpanType.ROAD_CROSSING && span.type() != SpanType.CULVERT
                    && span.type() != SpanType.TUNNEL && span.type() != SpanType.JUNCTION_ANCHOR
                    && span.type() != SpanType.TUNNEL_JUNCTION && span.type() != SpanType.NETWORK_REUSE
                    && span.type() != SpanType.PROTECTED_GAP) {
                continue;
            }
            Integer start = spanIndices.get(xzKey(span.start()));
            Integer end = spanIndices.get(xzKey(span.end()));
            if (start == null || end == null) continue;
            int buffer = span.type() == SpanType.TUNNEL ? 8 : 3;
            int from = Math.max(0, Math.min(start, end) - buffer);
            int to = Math.min(segments.size() - 1, Math.max(start, end) + buffer);
            for (int i = from; i <= to; i++) {
                result.add(i);
            }
        }
        return result;
    }

    /** 单次道路预计算共用最终站高、路幅、地形采样和村庄配置，负责窗口评分及槽位布局。 */
    private record VillageSite(ServerLevel level, List<RoadSegmentPlacement> segments, List<Integer> targetY,
            int width, TerrainSamplingCache cache, PathTerrainField terrain, RoadsideVillageConfig cfg) {
        // 只限制同时保留的候选占地，长路线按原有顺序分批走完。
        private static final int WINDOWS_PER_BATCH = 32;

        private List<WindowCandidate> chooseCandidateWindows(Set<Integer> excludedIndices) {
            int window = Math.min(cfg.windowSegments(), segments.size());
            if (window < 3) {
                return List.of();
            }

            List<WindowCandidate> candidates = new ArrayList<>();
            List<WindowSurvey> batch = new ArrayList<>(WINDOWS_PER_BATCH);
            int radius = Math.max(8, Math.min(16, cfg.roadBufferBlocks() + 2));
            int stride = Math.max(1, window / 8);
            for (int start = 0; start + window <= segments.size(); start += stride) {
                if (Thread.currentThread().isInterrupted()) return List.of();
                int end = start + window - 1;
                WindowSurvey survey = surveyWindow(excludedIndices, start, end, radius);
                if (survey == null) continue;
                batch.add(survey);
                if (batch.size() == WINDOWS_PER_BATCH) {
                    scoreWindows(batch, radius, candidates);
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) scoreWindows(batch, radius, candidates);
            candidates.sort((a, b) -> Double.compare(b.score(), a.score()));
            return candidates;
        }

        private WindowSurvey surveyWindow(Set<Integer> excludedIndices, int start, int end, int radius) {
            int minY = Integer.MAX_VALUE;
            int maxY = Integer.MIN_VALUE;
            for (int i = start; i <= end; i++) {
                if (Thread.currentThread().isInterrupted()) return null;
                if (excludedIndices.contains(i)) {
                    return null;
                }
                int y = targetY.get(i);
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
            }
            int roadHeightRange = maxY - minY;
            int extremeRoadRange = Math.max(8, Math.max(cfg.maxHeightDiff() * 4, cfg.maxLocalSlope() * 6));
            if (roadHeightRange > extremeRoadRange) {
                return null;
            }

            double curve = curveAngle(segments.get(start).middlePos(), segments.get((start + end) / 2).middlePos(), segments.get(end).middlePos());
            if (curve < cfg.minCurveAngle() || curve > cfg.maxCurveAngle()) {
                return null;
            }

            double roadFlatnessScore = 1.0 / (1.0 + roadHeightRange);
            double curveScore = 1.0 / (1.0 + Math.abs(curve - ((cfg.minCurveAngle() + cfg.maxCurveAngle()) * 0.5)));
            int probeCount = Math.max(3, Math.min(8, cfg.targetNodeCountMin()));
            int windowLength = end - start + 1;
            int offset = roadsideAnchorOffset(width, cfg);
            List<SlotProbe> probes = new ArrayList<>(probeCount * 2);

            for (int n = 0; n < probeCount; n++) {
                int index = start + Math.min(windowLength - 1, (int) Math.floor((n + 0.5) * windowLength / probeCount));
                for (PendingRoadsideVillageSlot.Side side : PendingRoadsideVillageSlot.Side.values()) {
                    SlotProbe probe = createSlotProbe(segments, index, side, offset, radius);
                    if (probe != null) probes.add(probe);
                }
            }
            return probes.isEmpty() ? null : new WindowSurvey(start, end, roadFlatnessScore + curveScore, probes);
        }

        private void scoreWindows(List<WindowSurvey> batch, int radius, List<WindowCandidate> candidates) {
            var columns = new FootprintColumns(radius);
            for (WindowSurvey window : batch) {
                for (SlotProbe probe : window.probes()) columns.request(probe);
            }
            columns.load();
            for (WindowSurvey window : batch) {
                if (Thread.currentThread().isInterrupted()) return;
                int usable = 0;
                double scoreSum = 0.0;
                for (SlotProbe probe : window.probes()) {
                    VillageFootprintScore score = scoreFootprint(probe, columns);
                    scoreSum += score.score();
                    if (score.usable()) usable++;
                }
                if (usable == 0) continue;
                double terrainScore = scoreSum / window.probes().size() + usable * 0.35;
                candidates.add(new WindowCandidate(window.start(), window.end(), (window.start() + window.end()) / 2,
                        window.geometryScore() + terrainScore));
            }
        }

        private SlotLayout createSlots(WindowCandidate window) {
            return new StreetLayout(window).createSlots();
        }

        /** 单个窗口共用左右占地和间隔设置，先布局左侧，再布局右侧，最后分配槽位角色。 */
        private final class StreetLayout {
            private static final int FOOTPRINT_RADIUS = 8;
            private final WindowCandidate window;
            private final FootprintColumns columns = new FootprintColumns(FOOTPRINT_RADIUS);
            private final List<BoundingBox> occupied = new ArrayList<>();
            private final int offset;
            private final int gapInterval;
            private final int maxStepHeight;

            private StreetLayout(WindowCandidate window) {
                this.window = window;
                offset = roadsideAnchorOffset(width, cfg);
                gapInterval = cfg.buildingGapInterval();
                maxStepHeight = cfg.maxStepHeight();
            }

            private SlotLayout createSlots() {
                var left = collectProbes(PendingRoadsideVillageSlot.Side.LEFT, 0);
                var right = collectProbes(PendingRoadsideVillageSlot.Side.RIGHT, gapInterval / 2);
                columns.load();
                List<PendingRoadsideVillageSlot> result = new ArrayList<>();
                buildStreetSide(PendingRoadsideVillageSlot.Side.LEFT, left, result);
                buildStreetSide(PendingRoadsideVillageSlot.Side.RIGHT, right, result);

                for (int i = 0; i < result.size(); i++) {
                    PendingRoadsideVillageSlot slot = result.get(i);
                    PendingRoadsideVillageSlot.SlotKind kind = slotKind(i, result.size());
                    PendingRoadsideVillageSlot newSlot = new PendingRoadsideVillageSlot(
                        slot.roadIndex(), slot.side(), slot.anchor(), slot.outward(), kind, slot.footprintRadius()
                    );
                    result.set(i, newSlot);
                }

                List<BoundingBox> footprints = new ArrayList<>();
                for (PendingRoadsideVillageSlot slot : result) {
                    footprints.add(slotBounds(slot.anchor(), slot.footprintRadius()));
                }
                return new SlotLayout(result, footprints);
            }

            private List<SlotProbe> collectProbes(PendingRoadsideVillageSlot.Side side, int phaseOffset) {
                var probes = new ArrayList<SlotProbe>();
                for (int i = window.startIndex() + phaseOffset; i <= window.endIndex(); i++) {
                    var probe = createSlotProbe(segments, i, side, offset, FOOTPRINT_RADIUS);
                    probes.add(probe);
                    if (probe != null) columns.request(probe);
                }
                return probes;
            }

            private void buildStreetSide(PendingRoadsideVillageSlot.Side side, List<SlotProbe> probes,
                                         List<PendingRoadsideVillageSlot> slots) {
                int lastHeight = Integer.MIN_VALUE;
                int buildingsSinceGap = 0;
                for (int idx = 0; idx < probes.size(); idx++) {
                    SlotProbe probe = probes.get(idx);
                    if (probe == null) continue;
                    VillageFootprintScore score = scoreFootprint(probe, columns);
                    if (!score.usable()) continue;

                    int currentHeight = (int) Math.round(score.meanHeight());
                    if (!isHeightStepAcceptable(lastHeight, currentHeight, maxStepHeight)) continue;

                    BlockPos anchor = new BlockPos(probe.anchorX(), currentHeight, probe.anchorZ());
                    BoundingBox footprint = slotBounds(anchor, FOOTPRINT_RADIUS);
                    if (intersectsAny(footprint, occupied, 1)) continue;

                    occupied.add(footprint);
                    PendingRoadsideVillageSlot slot = new PendingRoadsideVillageSlot(
                        probe.index(), side, anchor, probe.outward(),
                        PendingRoadsideVillageSlot.SlotKind.HOUSE, FOOTPRINT_RADIUS
                    );
                    slots.add(slot);
                    lastHeight = currentHeight;
                    buildingsSinceGap++;

                    idx++; // 一处入选后跳过紧邻的一站。

                    if (buildingsSinceGap >= gapInterval) {
                        buildingsSinceGap = 0;
                        idx += gapInterval;
                    }
                }

            }
        }

        /** 相邻窗口的圆形占地大量重叠。先复用已有走廊，越界列只精采一次，保留原来的水面判断。 */
        private final class FootprintColumns {
            private final List<BlockPos> offsets = new ArrayList<>();
            private final Long2ObjectLinkedOpenHashMap<BlockPos> pending = new Long2ObjectLinkedOpenHashMap<>();
            private final Long2ObjectOpenHashMap<TerrainSample> samples = new Long2ObjectOpenHashMap<>();

            FootprintColumns(int radius) {
                int step = footprintSampleStep(terrain, radius);
                for (int dz = -radius; dz <= radius; dz += step) {
                    for (int dx = -radius; dx <= radius; dx += step) {
                        if (dx * dx + dz * dz <= radius * radius) offsets.add(new BlockPos(dx, 0, dz));
                    }
                }
            }

            void request(SlotProbe probe) {
                for (BlockPos offset : offsets) {
                    int x = probe.footprintX() + offset.getX();
                    int z = probe.footprintZ() + offset.getZ();
                    long key = AccurateHeightSample.key(x, z);
                    if (samples.containsKey(key) || pending.containsKey(key)) continue;
                    if (terrain != null && terrain.contains(x, z)) {
                        samples.put(key, new TerrainSample(terrain.height(x, z), terrain.isColumnWater(x, z)));
                    } else {
                        pending.put(key, new BlockPos(x, 0, z));
                    }
                }
            }

            void load() {
                if (pending.isEmpty()) return;
                var accurate = cache.getAccurateSampler(level);
                var heights = accurate.samplePositions(pending.values());
                int sea = level.getSeaLevel();
                for (var entry : pending.long2ObjectEntrySet()) {
                    var column = heights.get(entry.getLongKey());
                    int height = accurate.surfaceHeight(column);
                    int floor = column.oceanFloorWg();
                    BlockPos pos = entry.getValue();
                    boolean shallow = height <= sea + 1 && floor < height - 1;
                    boolean water = shallow || (floor < sea && cache.isWaterLike(level, pos.getX(), pos.getZ()));
                    samples.put(entry.getLongKey(), new TerrainSample(height, water));
                }
            }
        }

        private VillageFootprintScore scoreFootprint(SlotProbe probe, FootprintColumns columns) {
            int roadY = targetY.get(probe.index());
            int sampleCount = 0;
            int waterCount = 0;
            int minHeight = Integer.MAX_VALUE;
            int maxHeight = Integer.MIN_VALUE;
            double heightSum = 0.0;
            double heightSquareSum = 0.0;
            List<Integer> heights = new ArrayList<>();

            for (BlockPos offset : columns.offsets) {
                int x = probe.footprintX() + offset.getX();
                int z = probe.footprintZ() + offset.getZ();
                TerrainSample sample = columns.samples.get(AccurateHeightSample.key(x, z));
                sampleCount++;
                if (sample.water()) waterCount++;
                int height = sample.height();
                heights.add(height);
                minHeight = Math.min(minHeight, height);
                maxHeight = Math.max(maxHeight, height);
                heightSum += height;
                heightSquareSum += (double) height * height;
            }

            if (sampleCount == 0) {
                return new VillageFootprintScore(0, 0, 0, 0, 0.0, 0.0, -1.0, false);
            }

            double mean = heightSum / sampleCount;
            double variance = Math.max(0.0, heightSquareSum / sampleCount - mean * mean);
            heights.sort(Comparator.naturalOrder());
            int q1 = heights.get(Math.max(0, heights.size() / 4));
            int q3 = heights.get(Math.min(heights.size() - 1, heights.size() * 3 / 4));
            int iqr = q3 - q1;
            int coreMin = heights.get(Math.max(0, heights.size() / 5));
            int coreMax = heights.get(Math.min(heights.size() - 1, heights.size() * 4 / 5));
            int coreRange = coreMax - coreMin;
            int heightRange = maxHeight - minHeight;
            double waterRatio = waterCount / (double) sampleCount;
            double roadDelta = Math.abs(mean - roadY);

            int maxRange = Math.max(cfg.maxLocalSlope() + 2, cfg.maxHeightDiff() + 3);
            double maxVariance = Math.max(2.5, cfg.maxLocalSlope() * cfg.maxLocalSlope() * 1.5);
            boolean usable = waterRatio <= 0.08
                && coreRange <= maxRange
                && iqr <= Math.max(2, cfg.maxLocalSlope() + 1)
                && variance <= maxVariance
                && roadDelta <= Math.max(cfg.maxDistanceFromCenter() / 2.0, cfg.maxHeightDiff() * 2.0);

            double rangeScore = 1.0 / (1.0 + coreRange);
            double varianceScore = 1.0 / (1.0 + variance);
            double roadDeltaScore = 1.0 / (1.0 + Math.min(roadDelta, cfg.maxDistanceFromCenter()));
            double waterPenalty = waterRatio * 4.0;
            double score = rangeScore * 1.8 + varianceScore + roadDeltaScore - waterPenalty - (heightRange > maxRange ? 0.5 : 0.0);
            return new VillageFootprintScore(sampleCount, waterCount, minHeight, maxHeight, mean, variance, score, usable);
        }

    }

    private static double curveAngle(BlockPos start, BlockPos center, BlockPos end) {
        double ax = center.getX() - start.getX();
        double az = center.getZ() - start.getZ();
        double bx = end.getX() - center.getX();
        double bz = end.getZ() - center.getZ();
        double al = Math.sqrt(ax * ax + az * az);
        double bl = Math.sqrt(bx * bx + bz * bz);
        if (al < 0.01 || bl < 0.01) {
            return 0.0;
        }
        double dot = (ax * bx + az * bz) / (al * bl);
        dot = Math.max(-1.0, Math.min(1.0, dot));
        return Math.toDegrees(Math.acos(dot));
    }

    private static int randomNodeCount(RoadsideVillageConfig cfg, RandomSource random) {
        int min = cfg.targetNodeCountMin();
        int max = Math.max(min, cfg.targetNodeCountMax());
        return min + random.nextInt(max - min + 1);
    }

    private static boolean isHeightStepAcceptable(int lastHeight, int currentHeight, int maxStepHeight) {
        if (lastHeight == Integer.MIN_VALUE) return true;
        return Math.abs(currentHeight - lastHeight) <= maxStepHeight;
    }



    private static BoundingBox slotBounds(BlockPos anchor, int radius) {
        return new BoundingBox(
            anchor.getX() - radius,
            anchor.getY() - 4,
            anchor.getZ() - radius,
            anchor.getX() + radius,
            anchor.getY() + 24,
            anchor.getZ() + radius
        );
    }

    private static PendingRoadsideVillageSlot.SlotKind slotKind(int ordinal, int total) {
        if (ordinal == total - 1) {
            return PendingRoadsideVillageSlot.SlotKind.VILLAGER;
        }
        if (ordinal % 4 == 3) {
            return PendingRoadsideVillageSlot.SlotKind.DECOR;
        }
        return PendingRoadsideVillageSlot.SlotKind.HOUSE;
    }

    private static SlotProbe createSlotProbe(List<RoadSegmentPlacement> segments,
                                             int index,
                                             PendingRoadsideVillageSlot.Side side,
                                             int anchorOffset,
                                             int footprintRadius) {
        BlockPos middle = segments.get(index).middlePos();
        BlockPos prev = segments.get(Math.max(0, index - 8)).middlePos();
        BlockPos next = segments.get(Math.min(segments.size() - 1, index + 8)).middlePos();

        double dirX = next.getX() - prev.getX();
        double dirZ = next.getZ() - prev.getZ();
        double len = Math.sqrt(dirX * dirX + dirZ * dirZ);
        if (len < 0.01) {
            return null;
        }
        dirX /= len;
        dirZ /= len;

        double perpX = side == PendingRoadsideVillageSlot.Side.LEFT ? -dirZ : dirZ;
        double perpZ = side == PendingRoadsideVillageSlot.Side.LEFT ? dirX : -dirX;
        int anchorX = middle.getX() + (int) Math.round(perpX * anchorOffset);
        int anchorZ = middle.getZ() + (int) Math.round(perpZ * anchorOffset);
        int footprintOffset = anchorOffset + Math.max(2, footprintRadius / 2);
        int footprintX = middle.getX() + (int) Math.round(perpX * footprintOffset);
        int footprintZ = middle.getZ() + (int) Math.round(perpZ * footprintOffset);
        return new SlotProbe(index, anchorX, anchorZ, footprintX, footprintZ, directionFromVector(perpX, perpZ));
    }

    private static int footprintSampleStep(PathTerrainField terrain, int radius) {
        int terrainStep = terrain != null ? Math.max(1, terrain.step()) : 4;
        int footprintStep = Math.max(2, radius / 2);
        return Math.max(2, Math.min(Math.min(terrainStep, 6), footprintStep));
    }

    private static int roadsideAnchorOffset(int width, RoadsideVillageConfig cfg) {
        int roadHalfWidth = Math.max(1, (width + 1) / 2);
        return roadHalfWidth + cfg.roadBufferBlocks();
    }

    private static Direction directionFromVector(double x, double z) {
        if (Math.abs(x) > Math.abs(z)) {
            return x >= 0 ? Direction.EAST : Direction.WEST;
        }
        return z >= 0 ? Direction.SOUTH : Direction.NORTH;
    }

    private static BoundingBox estimateBounds(List<BoundingBox> footprints) {
        if (footprints.isEmpty()) {
            return new BoundingBox(0, 0, 0, 0, 0, 0);
        }

        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;

        for (BoundingBox footprint : footprints) {
            minX = Math.min(minX, footprint.minX());
            minY = Math.min(minY, footprint.minY());
            minZ = Math.min(minZ, footprint.minZ());
            maxX = Math.max(maxX, footprint.maxX());
            maxY = Math.max(maxY, footprint.maxY());
            maxZ = Math.max(maxZ, footprint.maxZ());
        }

        return new BoundingBox(minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static boolean intersectsAny(BoundingBox bounds, List<BoundingBox> acceptedBounds) {
        return intersectsAny(bounds, acceptedBounds, 8);
    }

    private static boolean intersectsAny(BoundingBox bounds, List<BoundingBox> acceptedBounds, int inflateBy) {
        BoundingBox inflated = bounds.inflatedBy(inflateBy);
        for (BoundingBox accepted : acceptedBounds) {
            if (inflated.intersects(accepted)) {
                return true;
            }
        }
        return false;
    }

    private static ResourceLocation styleForBiome(BiomeCategory category) {
        return switch (category) {
            case DESERT, BADLANDS -> ResourceLocation.fromNamespaceAndPath("minecraft", "desert");
            case SAVANNA -> ResourceLocation.fromNamespaceAndPath("minecraft", "savanna");
            case TAIGA -> ResourceLocation.fromNamespaceAndPath("minecraft", "taiga");
            case SNOWY -> ResourceLocation.fromNamespaceAndPath("minecraft", "snowy");
            default -> ResourceLocation.fromNamespaceAndPath("minecraft", "plains");
        };
    }

    private record SlotLayout(
        List<PendingRoadsideVillageSlot> slots,
        List<BoundingBox> footprintBounds
    ) {}

    private record SlotProbe(int index, int anchorX, int anchorZ, int footprintX, int footprintZ, Direction outward) {}

    private record TerrainSample(int height, boolean water) {}

    private record VillageFootprintScore(
        int sampleCount,
        int waterCount,
        int minHeight,
        int maxHeight,
        double meanHeight,
        double variance,
        double score,
        boolean usable
    ) {}

    private record WindowSurvey(int start, int end, double geometryScore, List<SlotProbe> probes) {}

    private record WindowCandidate(int startIndex, int endIndex, int centerIndex, double score) {}

    private static long xzKey(net.minecraft.core.BlockPos pos) {
        return pos == null ? Long.MIN_VALUE : CoordKeys.blockXz(pos);
    }
}
