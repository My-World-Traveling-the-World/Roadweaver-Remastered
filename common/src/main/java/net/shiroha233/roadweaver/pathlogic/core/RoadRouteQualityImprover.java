/* 文件职责：比较已可行道路的局部拉直候选，完整复验成功后才替换定稿。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.pathlogic.postprocess.SawtoothMetric;
import net.shiroha233.roadweaver.pathlogic.profile.ProfileGradeWindow;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 局部拉直只产生备选，坡长、全路幅、保护与流体继续由正式入口验收。 */
final class RoadRouteQualityImprover {
    private static final int WINDOW_STATIONS = 24;
    private static final int MAX_CANDIDATES = 3;
    private static final int MAX_WINDOW_MULTIPLE = 4;
    private static final int SAMPLES_PER_SIZE = 4;

    private record Shortcut(int first, int last, int savedRise, double savedLength, List<BlockPos> replacement) {}

    private RoadRouteQualityImprover() {}

    static RoadData improve(RoadData original, Function<List<BlockPos>, RoadData> rebuild,
                            Predicate<RoadData> validate) {
        return improve(original, ignored -> true, rebuild, validate);
    }

    static RoadData improve(RoadData original, Predicate<List<BlockPos>> fitsTerrain,
                            Function<List<BlockPos>, RoadData> rebuild, Predicate<RoadData> validate) {
        var source = original.roadSegmentList();
        if (source.size() != original.targetY().size() || source.size() < 12) return original;
        var profile = java.util.stream.IntStream.range(0, source.size())
                .mapToObj(index -> source.get(index).middlePos().atY(original.targetY().get(index))).toList();
        var blocked = blockedStations(original);
        var choices = shortcuts(profile, blocked);
        if (choices.isEmpty()) return original;
        int originalFlips = SawtoothMetric.countFlips(profile, 2);
        var seen = new HashSet<List<BlockPos>>();
        int tried = 0;
        int[] sampled = new int[MAX_WINDOW_MULTIPLE + 1];
        for (var choice : choices) {
            TaskFailures.throwIfInterrupted();
            if (tried == MAX_CANDIDATES) break;
            if (!fitsApproaches(profile, choice)) continue;
            // 同一座山可能挡住多条长弦。按窗口长度分配精采机会，给山脚短接留出余量。
            if (choice.savedRise() > 0) {
                int size = (choice.last() - choice.first()) / WINDOW_STATIONS;
                if (sampled[size] >= SAMPLES_PER_SIZE) continue;
                sampled[size]++;
                try {
                    if (!fitsTerrain.test(choice.replacement())) continue;
                } catch (RuntimeException failure) {
                    TaskFailures.rethrowIfCancelledOrFatal(failure);
                    Road.LOGGER.warn("【短接地形采样失败，保留原路】", failure);
                    return original;
                }
            }
            var candidate = new ArrayList<BlockPos>(profile.size());
            candidate.addAll(profile.subList(0, choice.first()));
            candidate.addAll(choice.replacement());
            candidate.addAll(profile.subList(choice.last() + 1, profile.size()));
            var frozen = List.copyOf(candidate);
            if (!seen.add(frozen)) continue;
            // 接缝也计入整路摆动，局部拉直不能让其余路段出现更多反向变化。
            int candidateFlips = SawtoothMetric.countFlips(frozen, 2);
            if (candidateFlips > originalFlips) {
                Road.LOGGER.info("【局部拉直增加整路反转，继续其它窗口】 [ROAD-QUALITY-CANDIDATE] owners={}->{} window={}..{} originalFlips={} candidateFlips={} result=quality_rejected",
                        original.ownerA2dKey(), original.ownerB2dKey(), choice.first(), choice.last(),
                        originalFlips, candidateFlips);
                continue;
            }
            tried++;
            long started = System.nanoTime();
            long rebuiltAt = 0;
            try {
                var rebuilt = rebuild.apply(frozen);
                rebuiltAt = System.nanoTime();
                boolean accepted = rebuilt != null && validate.test(rebuilt);
                String result = accepted ? "accepted" : "validation_rejected";
                Road.LOGGER.info("【局部拉直候选评估】 [ROAD-QUALITY-CANDIDATE] owners={}->{} candidate={} window={}..{} "
                                + "savedLength={} result={} rebuildUs={} validationUs={}",
                        original.ownerA2dKey(), original.ownerB2dKey(), tried, choice.first(), choice.last(),
                        choice.savedLength(), rebuilt == null ? "rebuild_rejected" : result,
                        (rebuiltAt - started) / 1_000L, rebuilt == null ? 0 : (System.nanoTime() - rebuiltAt) / 1_000L);
                if (accepted) return rebuilt;
            } catch (RuntimeException rejected) {
                TaskFailures.rethrowIfCancelledOrFatal(rejected);
                // 原定稿已通过验收，质量候选失败仍保留这份可行路线。
                Road.LOGGER.info("【局部拉直候选评估失败，保留原定稿】 [ROAD-QUALITY-CANDIDATE] owners={}->{} candidate={} "
                                + "window={}..{} result=evaluation_rejected stage={} elapsedUs={} cause={}",
                        original.ownerA2dKey(), original.ownerB2dKey(), tried, choice.first(), choice.last(),
                        rebuiltAt == 0 ? "rebuild" : "validation", (System.nanoTime() - started) / 1_000L, rejected.toString());
            }
        }
        return original;
    }

    /** 缩短水平距离后，跨越接头的长坡窗口也必须保留足够坡长。 */
    private static boolean fitsApproaches(List<BlockPos> profile, Shortcut choice) {
        var mode = GradeCap.current();
        int run = GradeCap.riseStations(mode);
        var local = new ArrayList<>(profile.subList(Math.max(0, choice.first() - run), choice.first()));
        local.addAll(choice.replacement());
        int after = choice.last() + 1;
        local.addAll(profile.subList(after, Math.min(profile.size(), after + run)));
        var window = ProfileGradeWindow.from(local, null, null, mode);
        int[] ends = window.endStations(), rises = window.maxRises();
        for (int i = 0; i < ends.length; i++) {
            if (ends[i] >= 0 && Math.abs(local.get(i).getY() - local.get(ends[i]).getY()) > rises[i]) return false;
        }
        for (var edge : window.extraEdges()) {
            if (Math.abs(local.get(edge.start()).getY() - local.get(edge.end()).getY()) > edge.rise()) return false;
        }
        return true;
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
            // 这里按两格尺度筛选局部摆动，原线网格步长只用于后处理形状日志。
            var quality = SawtoothMetric.measure(window, 2);
            if (!quality.zigzag()) continue;
            int minY = window.stream().mapToInt(BlockPos::getY).min().orElseThrow();
            int maxY = window.stream().mapToInt(BlockPos::getY).max().orElseThrow();
            // 长坡和盘山回头保留爬升距离；本入口先处理几乎等高的短促摆动。
            if ((long) maxY - minY > 1) continue;
            var replacement = straight(window.getFirst(), window.getLast());
            double saved = quality.arcLength() - length(replacement);
            if (replacement.size() < 5 || saved < 1 || replacement.equals(window)) continue;
            choices.add(new Shortcut(first, last, 0, saved, replacement));
        }
        addReliefShortcuts(profile, blocked, choices);
        choices.sort(Comparator.comparingInt(Shortcut::savedRise).thenComparingDouble(Shortcut::savedLength).reversed());
        return choices;
    }

    /** 找出先爬再降或先降再爬的绕行。两侧各留一段坡长，避免直连后把坡压在接头上。 */
    private static void addReliefShortcuts(List<BlockPos> profile, BitSet blocked, List<Shortcut> choices) {
        int run = GradeCap.riseStations(GradeCap.current());
        int[] climb = new int[profile.size()];
        for (int i = 1; i < profile.size(); i++) {
            climb[i] = climb[i - 1] + Math.abs(profile.get(i).getY() - profile.get(i - 1).getY());
        }
        for (int first = 3; first + 2 * WINDOW_STATIONS < profile.size() - 3; first += 8) {
            int stop = Math.min(first + MAX_WINDOW_MULTIPLE * WINDOW_STATIONS, blocked.nextSetBit(first) - 1);
            for (int last = first + 2 * WINDOW_STATIONS; last <= stop; last += WINDOW_STATIONS) {
                BlockPos from = profile.get(first), to = profile.get(last);
                int rise = Math.abs(to.getY() - from.getY());
                int savedRise = climb[last] - climb[first] - rise;
                if (savedRise < 2) continue;
                int steps = Math.max(Math.abs(to.getX() - from.getX()), Math.abs(to.getZ() - from.getZ()));
                if (steps < (rise + 1L) * run || steps >= last - first) continue;
                var replacement = straight(from, to);
                double saved = length(profile.subList(first, last + 1)) - length(replacement);
                if (saved < 1) continue;
                choices.add(new Shortcut(first, last, savedRise, saved, replacement));
            }
        }
    }

    private static List<BlockPos> straight(BlockPos from, BlockPos to) {
        int steps = Math.max(Math.abs(to.getX() - from.getX()), Math.abs(to.getZ() - from.getZ()));
        if (steps == 0) return List.of(from);
        var result = new ArrayList<BlockPos>(steps + 1);
        int rise = Math.abs(to.getY() - from.getY());
        int direction = Integer.compare(to.getY(), from.getY());
        for (int step = 0; step <= steps; step++) {
            double fraction = (double) step / steps;
            // 每个高度占一段等长平台，按边中点安排升降，首尾平台与中间平台同宽。
            int climbed = rise <= 1 ? (int) Math.round(fraction * rise)
                    : (int) Math.max(0, (step - 0.5) * (rise + 1) / steps);
            result.add(new BlockPos((int) Math.round(from.getX() + (to.getX() - from.getX()) * fraction),
                    from.getY() + direction * climbed,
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
