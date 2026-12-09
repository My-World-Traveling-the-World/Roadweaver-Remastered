/* 文件职责：在已可行道路上比较短距离去抖候选，完整复验成功后才替换定稿。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.pathlogic.postprocess.SawtoothMetric;

/** 局部拉直只产生备选，坡长、全路幅、保护与流体继续由正式入口验收。 */
final class RoadRouteQualityImprover {
    private static final int WINDOW_STATIONS = 24;
    private static final int MAX_CANDIDATES = 3;

    private record Shortcut(int first, int last, double savedLength, List<BlockPos> replacement) {}

    private RoadRouteQualityImprover() {}

    static RoadData improve(RoadData original, Function<List<BlockPos>, RoadData> rebuild,
                            Predicate<RoadData> validate) {
        var source = original.roadSegmentList();
        if (source.size() != original.targetY().size() || source.size() < 12) return original;
        var profile = java.util.stream.IntStream.range(0, source.size())
                .mapToObj(index -> source.get(index).middlePos().atY(original.targetY().get(index))).toList();
        var blocked = blockedStations(original);
        var choices = shortcuts(profile, blocked);
        var originalQuality = SawtoothMetric.measure(profile, 2);
        var seen = new HashSet<List<BlockPos>>();
        int tried = 0;
        for (var choice : choices) {
            if (tried == MAX_CANDIDATES) break;
            var candidate = new ArrayList<BlockPos>(profile.size());
            candidate.addAll(profile.subList(0, choice.first()));
            candidate.addAll(choice.replacement());
            candidate.addAll(profile.subList(choice.last() + 1, profile.size()));
            var frozen = List.copyOf(candidate);
            if (!seen.add(frozen)) continue;
            // 接缝也计入整路摆动，局部拉直不能让其余路段出现更多反向变化。
            var candidateQuality = SawtoothMetric.measure(frozen, 2);
            if (candidateQuality.flips() > originalQuality.flips()) {
                Road.LOGGER.info("【短距离摆动候选增加整路反转，继续其它窗口】 [ROAD-QUALITY-CANDIDATE] owners={}->{} window={}..{} originalFlips={} candidateFlips={} result=quality_rejected",
                        original.ownerA2dKey(), original.ownerB2dKey(), choice.first(), choice.last(),
                        originalQuality.flips(), candidateQuality.flips());
                continue;
            }
            tried++;
            try {
                var rebuilt = rebuild.apply(frozen);
                boolean accepted = rebuilt != null && validate.test(rebuilt);
                Road.LOGGER.info("【短距离摆动候选经完整施工规则复验】 [ROAD-QUALITY-CANDIDATE] owners={}->{} candidate={} window={}..{} savedLength={} result={}",
                        original.ownerA2dKey(), original.ownerB2dKey(), tried, choice.first(), choice.last(),
                        choice.savedLength(), accepted ? "accepted" : "validation_rejected");
                if (accepted) return rebuilt;
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException rejected) {
                // 原定稿已通过验收，质量候选失败仍保留这份可行路线。
                Road.LOGGER.info("【短距离摆动候选评估失败，保留原定稿】 [ROAD-QUALITY-CANDIDATE] owners={}->{} candidate={} window={}..{} result=evaluation_rejected cause={}",
                        original.ownerA2dKey(), original.ownerB2dKey(), tried, choice.first(), choice.last(), rejected.toString());
            }
        }
        return original;
    }

    private static BitSet blockedStations(RoadData road) {
        int size = road.roadSegmentList().size();
        var blocked = new BitSet(size);
        var centers = road.roadSegmentList().stream().map(station -> station.middlePos()).toList();
        var spanIndex = RoadSpanStationIndex.firstMatch(centers);
        for (var span : road.spans()) {
            Integer first;
            Integer last;
            try {
                first = spanIndex.find(span.start());
                last = spanIndex.find(span.end());
            } catch (ProfileConflict.Rejected ambiguous) {
                blocked.set(0, size);
                return blocked;
            }
            if (first == null || last == null) {
                // 无法重定位的旧跨度保留原几何，质量优化不能丢失其归属。
                blocked.set(0, size);
                return blocked;
            }
            blocked.set(Math.max(0, Math.min(first, last) - 3), Math.min(size, Math.max(first, last) + 4));
        }
        for (int station = 0; station < size; station++) {
            var segment = road.roadSegmentList().get(station);
            if (segment.steepGrade() || segment.openTunnelSide() != 0) {
                blocked.set(Math.max(0, station - 3), Math.min(size, station + 4));
            }
        }
        blocked.set(0, Math.min(3, size));
        blocked.set(Math.max(0, size - 3), size);
        return blocked;
    }

    private static List<Shortcut> shortcuts(List<BlockPos> profile, BitSet blocked) {
        var choices = new ArrayList<Shortcut>();
        for (int first = 3; first + 8 < profile.size() - 3; first += 4) {
            int last = Math.min(profile.size() - 4, first + WINDOW_STATIONS);
            int obstruction = blocked.nextSetBit(first);
            if (obstruction >= 0) last = Math.min(last, obstruction - 1);
            if (last - first < 8) continue;
            var window = profile.subList(first, last + 1);
            var quality = SawtoothMetric.measure(window, 2);
            if (!quality.zigzag()) continue;
            int minY = window.stream().mapToInt(BlockPos::getY).min().orElseThrow();
            int maxY = window.stream().mapToInt(BlockPos::getY).max().orElseThrow();
            // 长坡和盘山回头保留爬升距离；本入口先处理几乎等高的短促摆动。
            if ((long) maxY - minY > 1) continue;
            var replacement = straight(window.getFirst(), window.getLast());
            double saved = quality.arcLength() - length(replacement);
            if (replacement.size() < 5 || saved < 1 || replacement.equals(window)) continue;
            choices.add(new Shortcut(first, last, saved, replacement));
        }
        choices.sort(Comparator.comparingDouble(Shortcut::savedLength).reversed());
        return choices;
    }

    private static List<BlockPos> straight(BlockPos from, BlockPos to) {
        int steps = Math.max(Math.abs(to.getX() - from.getX()), Math.abs(to.getZ() - from.getZ()));
        if (steps == 0) return List.of(from);
        var result = new ArrayList<BlockPos>(steps + 1);
        for (int step = 0; step <= steps; step++) {
            double fraction = (double) step / steps;
            result.add(new BlockPos((int) Math.round(from.getX() + (to.getX() - from.getX()) * fraction),
                    (int) Math.round(from.getY() + (to.getY() - from.getY()) * fraction),
                    (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * fraction)));
        }
        return List.copyOf(result);
    }

    private static double length(List<BlockPos> route) {
        double result = 0;
        for (int index = 1; index < route.size(); index++) {
            var first = route.get(index - 1);
            var last = route.get(index);
            result += Math.hypot((double) last.getX() - first.getX(), (double) last.getZ() - first.getZ());
        }
        return result;
    }
}
