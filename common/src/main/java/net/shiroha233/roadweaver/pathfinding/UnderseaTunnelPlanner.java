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
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelShellGeometry;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.SurfaceWaterClassifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/** 按跨海长度、海洋占比、水深和配置概率选洞，再按洞壳各列的海床高度限制路面并接坡。 */
public final class UnderseaTunnelPlanner {
    /** 只控制新海桥的转洞概率。已有洞身仍按真实海床验算覆土。 */
    public static double conversionChance() {
        var config = ConfigService.routeSettings();
        return config.tunnelEnabled() ? config.terrainProfile().oceanUnderseaChance() : 0.0D;
    }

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
        double chance = conversionChance();
        if (chance <= 0) return List.copyOf(existing);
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
            if (!chooseUnderseaTunnel(span, centers, chance)) {
                result.add(span);
                PathSpanExtractor.LOGGER.info("【按配置概率保留长海桥】 range={}..{}",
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
        return chooseUnderseaTunnel(span, centers, conversionChance());
    }

    /** 同一路段由端点和路线起点确定抽样值，定稿调用方可按整路冻结选洞概率。 */
    public static boolean chooseUnderseaTunnel(RoadSpan span, List<BlockPos> centers, double probability) {
        if (span == null || centers == null) return false;
        long seed = 0x554E444552534541L;
        seed = seed * 31L + span.start().asLong();
        seed = seed * 31L + span.end().asLong();
        if (!centers.isEmpty()) seed ^= centers.get(0).asLong();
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
            var shells = new ArrayList<List<TunnelShellGeometry.Column>>(to - from + 1);
            for (int i = from; i <= to; i++) {
                shells.add(TunnelShellGeometry.projectedShell(segments.get(i), i, centers));
            }
            samples.putAll(cache.getAccurateSampler(level).samplePositions(shells.stream().flatMap(List::stream)
                    .map(TunnelShellGeometry.Column::position).toList()));
            int firstWater = -1;
            int lastWater = -1;
            int waterCount = 0;
            Map<Integer, Integer> underwaterTargets = new java.util.LinkedHashMap<>();
            for (int index = from; index <= to; index++) {
                boolean wet = false;
                for (var support : shells.get(index - from)) {
                    BlockPos column = support.position();
                    AccurateHeightSample sample = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
                    if (sample == null || !cache.getBiome(level, column.getX(), column.getZ()).is(BiomeTags.IS_OCEAN)
                            || !SurfaceWaterClassifier.isWaterColumn(
                            sample.worldSurfaceWg(), sample.oceanFloorWg(), true, level.getSeaLevel())) continue;
                    // 末次修坡会改变邻站高差。将海床上界直接传给路缘插值用到的站，侧墙随路缘取高。
                    wet = true;
                    int limit = underseaRoadY(sample.oceanFloorWg(), safeClear);
                    for (int station = support.firstStation(); station <= support.lastStation(); station++) {
                        underwaterTargets.merge(station, limit, Math::min);
                    }
                }
                if (!wet) continue;
                if (firstWater < 0) firstWater = index;
                lastWater = index;
                waterCount++;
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
