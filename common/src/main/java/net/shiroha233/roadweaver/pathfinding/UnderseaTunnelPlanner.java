/* 文件职责：长海桥改海底隧道 —— 桥太长就沉到海底走隧道。 */
package net.shiroha233.roadweaver.pathfinding;

import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.SurfaceWaterClassifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

// 仍留在其它同包类里的常量与工具（包内可见）。

/**
 * 超长海桥 -> 海底隧道。
 *
 * <h2>为什么要有这一条</h2>
 * <p>跨海的桥如果太长，桥墩会非常密集、观感也很差；改成海底隧道反而更自然。
 * 判据是「桥长超过阈值 + 水深够（{@code effectiveBridgeMinDepth}）」，
 * 两个条件都满足才改。</p>
 *
 * <h2>★ 改完之后必须平滑接近段</h2>
 * <p>隧道口有落差，直接把两端站点接上会出现「垂直墙」。
 * {@code smoothUnderseaApproach} 把接近段逐站插值 —— 这是观感问题，
 * 但没有它整条路就没法走。</p>
 *
 */
public final class UnderseaTunnelPlanner {
    public static List<RoadSpan> convertLongOceanBridgesToUnderseaTunnels(
            List<RoadSpan> existing,
            List<RoadSegmentPlacement> segments,
            ServerLevel level,
            TerrainSamplingCache cache,
            Map<Long, AccurateHeightSample> sampledCenters) {
        if (existing == null || existing.isEmpty() || segments == null
                || segments.size() < 3 || level == null || cache == null) {
            return existing == null ? List.of() : List.copyOf(existing);
        }
        List<BlockPos> centers = new ArrayList<>(segments.size());
        for (RoadSegmentPlacement segment : segments) {
            if (segment == null || segment.middlePos() == null) return List.copyOf(existing);
            centers.add(segment.middlePos());
        }
        Map<Long, AccurateHeightSample> centerSamples = sampledCenters == null ? Map.of() : sampledCenters;
        List<RoadSpan> result = new ArrayList<>();
        int converted = 0;
        RoadSpanStationIndex centerIndex = null;
        for (RoadSpan span : existing) {
            if (span == null || span.type() != SpanType.BRIDGE) {
                if (span != null) result.add(span);
                continue;
            }
            // 每轮转换只建一份索引，普通无桥路线不承担这份全路分配。
            if (centerIndex == null) {
                centerIndex = RoadSpanStationIndex.firstMatch(centers);
            }
            Integer start = centerIndex.find(span.start());
            Integer end = centerIndex.find(span.end());
            if (start == null || end == null) {
                result.add(span);
                continue;
            }
            int from = Math.min(start, end);
            int to = Math.max(start, end);
            if (PathSpanExtractor.crossingWidthBlocks(centers, from, to) < PathSpanExtractor.UNDERSEA_TUNNEL_MIN_LENGTH_BLOCKS) {
                result.add(span);
                continue;
            }
            if (!chooseUnderseaTunnel(span, centers)) {
                result.add(span);
                PathSpanExtractor.LOGGER.info("【按既有半数选择规则保留长海桥】 " + "RoadWeaver retained long ocean bridge by 50%% selection range={}..{}",
                        from, to);
                continue;
            }
            int oceanColumns = 0;
            int waterColumns = 0;
            int minimumBed = Integer.MAX_VALUE;
            int maximumDepth = 0;
            for (int index = from; index <= to; index++) {
                BlockPos center = centers.get(index);
                AccurateHeightSample sample = centerSamples.get(
                        AccurateHeightSample.key(center.getX(), center.getZ()));
                if (sample == null) continue;
                boolean ocean = cache.getBiome(level, center.getX(), center.getZ()).is(BiomeTags.IS_OCEAN);
                boolean water = SurfaceWaterClassifier.isWaterColumn(
                        sample.worldSurfaceWg(), sample.oceanFloorWg(), ocean, level.getSeaLevel());
                if (!ocean || !water) continue;
                oceanColumns++;
                waterColumns++;
                minimumBed = Math.min(minimumBed, sample.oceanFloorWg());
                maximumDepth = Math.max(maximumDepth,
                        SurfaceWaterClassifier.waterDepth(sample.worldSurfaceWg(), sample.oceanFloorWg(),
                                ocean, level.getSeaLevel(), true));
            }
            int spanColumns = Math.max(1, to - from + 1);
            if (oceanColumns < Math.max(3, Math.ceilDiv(spanColumns * 3, 4))
                    || waterColumns != oceanColumns
                    || maximumDepth < PathSpanExtractor.UNDERSEA_TUNNEL_MIN_DEPTH_BLOCKS
                    || minimumBed == Integer.MAX_VALUE) {
                result.add(span);
                continue;
            }
            int tunnelFrom = extendIndexByDistance(centers, from, -1, PathSpanExtractor.UNDERSEA_APPROACH_TUNNEL_BLOCKS);
            int tunnelTo = extendIndexByDistance(centers, to, 1, PathSpanExtractor.UNDERSEA_APPROACH_TUNNEL_BLOCKS);
            result.add(new RoadSpan(centers.get(tunnelFrom), centers.get(tunnelTo), SpanType.TUNNEL));
            converted++;
            PathSpanExtractor.LOGGER.info("【长海桥已转换为海底隧道】 " + "RoadWeaver converted long ocean bridge to undersea tunnel range={}..{} approach={} lengthBlocks={} minBedY={} maxDepth={}",
                    tunnelFrom, tunnelTo, PathSpanExtractor.UNDERSEA_APPROACH_TUNNEL_BLOCKS,
                    PathSpanExtractor.crossingWidthBlocks(centers, from, to), minimumBed, maximumDepth);
        }
        return converted == 0 ? List.copyOf(existing) : SpanConflictResolver.normalizeTunnelSpans(result, centers);
    }

    public static boolean chooseUnderseaTunnel(RoadSpan span, List<BlockPos> centers) {
        if (span == null || centers == null) return false;
        long seed = 0x554E444552534541L;
        seed = seed * 31L + span.start().asLong();
        seed = seed * 31L + span.end().asLong();
        if (!centers.isEmpty()) seed ^= centers.get(0).asLong();
        double probability = ConfigService.get().terrainProfile().oceanUnderseaChance();
        return new SplittableRandom(seed).nextDouble() < probability;
    }

    public static int extendIndexByDistance(List<BlockPos> centers, int start, int direction, int blocks) {
        int index = Math.max(0, Math.min(centers.size() - 1, start));
        double travelled = 0.0D;
        while (travelled < blocks) {
            int next = index + direction;
            if (next < 0 || next >= centers.size()) break;
            travelled += PathSpanExtractor.horizontalDistance(centers.get(index), centers.get(next));
            index = next;
        }
        return index;
    }

    /** 海底转换后的目标高度必须低于已采海床，不能只从水面量深度。 */
    public static List<Integer> applyUnderseaTunnelProfile(
            List<Integer> targetY,
            List<RoadSpan> spans,
            List<RoadSegmentPlacement> segments,
            ServerLevel level,
            TerrainSamplingCache cache,
            Map<Long, AccurateHeightSample> sampledCenters,
            int clearHeight) {
        return applyUnderseaTunnelProfile(targetY, spans, segments, level, cache, sampledCenters, clearHeight,
                (station, maximumY) -> {});
    }

    /** 海底洞壳的逐站上界随剖面一起交付，后续修坡继续使用同一次全幅海床判据。 */
    public static List<Integer> applyUnderseaTunnelProfile(
            List<Integer> targetY, List<RoadSpan> spans, List<RoadSegmentPlacement> segments,
            ServerLevel level, TerrainSamplingCache cache, Map<Long, AccurateHeightSample> sampledCenters,
            int clearHeight, java.util.function.ObjIntConsumer<Integer> ceilings) {
        if (targetY == null || spans == null || segments == null || level == null || cache == null
                || targetY.size() != segments.size() || segments.size() < 3) {
            return targetY == null ? List.of() : List.copyOf(targetY);
        }
        List<BlockPos> centers = new ArrayList<>(segments.size());
        for (RoadSegmentPlacement segment : segments) {
            if (segment == null || segment.middlePos() == null) return List.copyOf(targetY);
            centers.add(segment.middlePos());
        }
        Map<Long, AccurateHeightSample> samples = new java.util.HashMap<>(sampledCenters == null ? Map.of() : sampledCenters);
        int[] heights = targetY.stream().mapToInt(Integer::intValue).toArray();
        var shells = new ArrayList<List<BlockPos>>(segments.size());
        for (int i = 0; i < segments.size(); i++) {
            var section = net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder.plannedSection(
                    segments.get(i), i, centers, heights, 0);
            shells.add(section == null ? segments.get(i).positions() : section.shell());
        }
        samples.putAll(cache.getAccurateSampler(level).samplePositions(shells.stream().flatMap(List::stream).toList()));
        ArrayList<Integer> result = new ArrayList<>(targetY);
        int safeClear = Math.clamp(clearHeight, 1, 16);
        RoadSpanStationIndex centerIndex = null;
        for (RoadSpan span : spans) {
            if (span == null || span.type() != SpanType.TUNNEL) continue;
            // 海底剖面逐跨度复用同一站序，保留同列漂移回退和重复提示拒绝语义。
            if (centerIndex == null) {
                centerIndex = RoadSpanStationIndex.firstMatch(centers);
            }
            Integer start = centerIndex.find(span.start());
            Integer end = centerIndex.find(span.end());
            if (start == null || end == null) continue;
            int from = Math.min(start, end);
            int to = Math.max(start, end);
            int firstWater = -1;
            int lastWater = -1;
            int waterCount = 0;
            Map<Integer, Integer> underwaterTargets = new java.util.LinkedHashMap<>();
            for (int index = from; index <= to; index++) {
                int stationTarget = Integer.MAX_VALUE;
                for (BlockPos column : shells.get(index)) {
                    AccurateHeightSample sample = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
                    if (sample == null || !cache.getBiome(level, column.getX(), column.getZ()).is(BiomeTags.IS_OCEAN)
                            || !SurfaceWaterClassifier.isWaterColumn(
                            sample.worldSurfaceWg(), sample.oceanFloorWg(), true, level.getSeaLevel())) continue;
                    // 斜向断面的列高与中心不同，先换算成该站路面的上界。
                    int limit = underseaRoadY(sample.oceanFloorWg(), safeClear) - (column.getY() - heights[index]);
                    stationTarget = Math.min(stationTarget, limit);
                }
                if (stationTarget == Integer.MAX_VALUE) continue;
                if (firstWater < 0) firstWater = index;
                lastWater = index;
                waterCount++;
                underwaterTargets.put(index, stationTarget);
            }
            if (firstWater < 0 || waterCount < Math.max(3, Math.ceilDiv(to - from + 1, 2))) continue;

            for (Map.Entry<Integer, Integer> target : underwaterTargets.entrySet()) {
                int index = target.getKey();
                ceilings.accept(index, target.getValue());
                result.set(index, Math.min(result.get(index), target.getValue()));
            }

            // 海底隧道两端用短坡接向海床，避免从海面桥面垂直下落。

            smoothUnderseaApproach(result, targetY, firstWater, -1, safeClear);
            smoothUnderseaApproach(result, targetY, lastWater, 1, safeClear);
        }
        return List.copyOf(result);
    }

    /** 海床高度图给出首个水格；扣除顶板偏移和岩层覆土后求路面上界，避免顶板浮在海床水中。 */
    public static int underseaRoadY(int oceanFloorWg) {
        return underseaRoadY(oceanFloorWg, RoadTunnelBuilder.clearHeight());
    }

    public static int underseaRoadY(int oceanFloorWg, int clearHeight) {
        return oceanFloorWg - 1 - (Math.clamp(clearHeight, 1, 16) + 1) - RoadTunnelBuilder.ROCKS_ABOVE_ROOF;
    }

    public static void smoothUnderseaApproach(List<Integer> result, List<Integer> original,
                                               int mouth, int direction, int clearHeight) {
        if (mouth < 0 || mouth >= result.size()) return;
        int underwater = result.get(mouth);
        int reference = original.get(mouth);
        int maxApproach = Math.max(16, Math.min(128, Math.abs(reference - underwater) * 2 + 16));
        int anchorIndex = mouth + direction * maxApproach;
        if (anchorIndex < 0 || anchorIndex >= original.size()) {
            anchorIndex = mouth + direction * Math.min(16, maxApproach);
        }
        anchorIndex = Math.max(0, Math.min(original.size() - 1, anchorIndex));
        int anchorY = original.get(anchorIndex);
        for (int distance = 1; distance <= maxApproach; distance++) {
            int index = mouth + direction * distance;
            if (index < 0 || index >= result.size()) break;
            double ratio = distance / (double) maxApproach;
            int ramp = (int) Math.round(underwater + (anchorY - underwater) * ratio);
            result.set(index, Math.min(result.get(index), ramp));
        }
    }
}
