/* 文件职责：全批次两两「并排重叠（麻花）」判定——只读、无世界访问、可单测。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.postprocess.EndpointConnectOps;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 按定稿高程检查并排路段。批量合并后，未吸附到主路的次路仍可能与其它路共用走廊。
 * 对每站先排除上下分层的主路站，再取水平切比雪夫距离最近者。连续贴靠至少六站后，
 * 以局部方向点积的绝对值投票，包含完全平行的双桥。改线由 {@link ParallelOverlapResolver} 决定。
 */
public final class RoadBraidDetector {
    /** 连续多少站才算「一整段并排」。与 {@code OVERLAP_MERGE_MIN_RUN} 一致。 */
    public static final int MIN_RUN = 6;
    /** 方向采样点数，与 {@code PARALLEL_CORRIDOR_HEADING_SAMPLES} 一致。 */
    public static final int HEADING_SAMPLES = 5;
    /** 站距上限，与 {@code OVERLAP_MERGE_MAX_DISTANCE}／{@code ROAD_SNAP_THRESHOLD} 一致。 */
    public static final int MAX_DISTANCE = RoadConstants.ROAD_SNAP_THRESHOLD;
    /** 默认方向点积下限，与 {@code DEFAULT_BRAID_MIN_DIRECTION_DOT} 一致。 */
    public static final double MIN_DOT = RoadConstants.DEFAULT_BRAID_MIN_DIRECTION_DOT;

    private static final int INDEX_CELL = 16;

    private RoadBraidDetector() {
    }

    /**
     * 一条并排重叠的判定结果。
     *
     * @param braided       是否认定并排重叠（调用方据此决定是否改道）
     * @param primaryFrom   前一条路上重叠段的起始站下标（禁止走廊就取这一段）
     * @param primaryTo     前一条路上重叠段的结束站下标（含）
     * @param secondaryFrom 后一条路上重叠段的起始站下标
     * @param secondaryTo   重叠段的结束站下标（含）
     * @param stations      重叠段站点数
     * @param samples       实际参与方向投票的采样数（0 表示没取到方向）
     * @param parallelVotes 其中点积达标的采样数
     * @param worstDot      采样中的最小点积（诊断用，不参与判定）
     * @param medianDistance 重叠段站距的中位数（诊断用）
     * @param detail        不成立时的原因短标签，成立时为 {@code "braid"}
     */
    public record Report(boolean braided,
                         int primaryFrom,
                         int primaryTo,
                         int secondaryFrom,
                         int secondaryTo,
                         int stations,
                         int samples,
                         int parallelVotes,
                         double worstDot,
                         int medianDistance,
                         String detail) {
        static Report none(String detail) {
            return new Report(false, -1, -1, -1, -1, 0, 0, 0, 1.0D, -1, detail);
        }

        public boolean coversLastStation(int secondaryStationCount) {
            return braided && secondaryTo >= secondaryStationCount - 1;
        }
    }

    /** 用当前配置的 {@code braidMinDirectionDot} 与 {@code ROAD_SNAP_THRESHOLD} 判定。 */
    public static Report compare(RoadData primary, RoadData secondary) {
        PathfindingCostConfig cfg = ConfigService.routeSettings().pathfindingCost();
        return compare(primary, secondary, cfg.braidMinDirectionDot(), MAX_DISTANCE);
    }

    /** 以定稿站高为准，旧存档和规划路径缺少站高时取原中心高度。 */
    public static Report compare(RoadData primary, RoadData secondary, double minDot, int maxDistance) {
        if (primary == null || secondary == null) return Report.none("missing");
        return compareStations(primary.roadSegmentList(), secondary.roadSegmentList(), minDot, maxDistance,
                primary.targetY(), secondary.targetY());
    }

    /** 规划期尚无纵断面时，以路径点本身的高度参与判定。 */
    public static Report comparePaths(List<BlockPos> primaryPath, List<BlockPos> secondaryPath) {
        return compareStations(toStations(primaryPath), toStations(secondaryPath),
                ConfigService.routeSettings().pathfindingCost().braidMinDirectionDot(), MAX_DISTANCE);
    }

    /** 路径点序列 → 只带 middlePos 的站点序列（positions 填单点，判定不读它）。 */
    static List<RoadSegmentPlacement> toStations(List<BlockPos> path) {
        if (path == null) return null;
        List<RoadSegmentPlacement> out = new ArrayList<>(path.size());
        for (BlockPos point : path) {
            out.add(point == null ? null : new RoadSegmentPlacement(point, List.of(point)));
        }
        return out;
    }

    /** 判定主体：入参是两个站点序列，{@code RoadData} 版本与路径版本共用这一份。 */
    public static Report compareStations(List<RoadSegmentPlacement> pri, List<RoadSegmentPlacement> sec,
                                         double minDot, int maxDistance) {
        return compareStations(pri, sec, minDot, maxDistance, List.of(), List.of());
    }

    private static Report compareStations(List<RoadSegmentPlacement> pri, List<RoadSegmentPlacement> sec,
                                          double minDot, int maxDistance, List<Integer> primaryY,
                                          List<Integer> secondaryY) {
        if (pri == null || sec == null) return Report.none("missing");
        if (pri.size() < MIN_RUN || sec.size() < MIN_RUN) return Report.none("too-short");

        // 两路净空已完全分离时，无需为消除地图上的投影重叠而改道。
        int clearance = EndpointConnectOps.layerSeparation();
        var index = new StationIndex(pri, primaryY);
        if (index.isEmpty()) return Report.none("no-usable-primary-stations");

        int reach = Math.max(1, maxDistance);
        int[] targets = new int[sec.size()];
        Arrays.fill(targets, -1);
        for (int i = 0; i < sec.size(); i++) {
            BlockPos pos = middlePos(sec, i);
            if (pos == null) continue;
            int y = i < secondaryY.size() ? secondaryY.get(i) : pos.getY();
            targets[i] = index.nearest(pos.getX(), y, pos.getZ(), reach, clearance);
        }

        Report best = Report.none("no-overlap-run");
        for (int[] run : extractRuns(targets, sec.size())) {
            Report candidate = inspectRun(pri, sec, targets, run[0], run[1], minDot, reach);
            if (candidate.braided() && (!best.braided() || candidate.stations() > best.stations())) {
                best = candidate;
            } else if (!best.braided() && candidate.stations() > best.stations()) {
                best = candidate;
            }
        }
        return best;
    }

    /** 取出一段连续 {@code targets >= 0} 且长度达标的窗口。 */
    static List<int[]> extractRuns(int[] targets, int size) {
        List<int[]> runs = new ArrayList<>();
        int start = -1;
        for (int i = 0; i < size; i++) {
            boolean inside = targets[i] >= 0;
            if (inside) {
                if (start < 0) start = i;
            } else if (start >= 0) {
                if (i - start >= MIN_RUN) runs.add(new int[]{start, i - 1});
                start = -1;
            }
        }
        if (start >= 0 && size - start >= MIN_RUN) runs.add(new int[]{start, size - 1});
        return runs;
    }

    private static Report inspectRun(List<RoadSegmentPlacement> pri,
                                     List<RoadSegmentPlacement> sec,
                                     int[] targets,
                                     int from,
                                     int to,
                                     double minDot,
                                     int maxDistance) {
        int count = to - from + 1;
        if (count < MIN_RUN) return Report.none("run-too-short");
        int[] distances = new int[count];
        int primaryFrom = Integer.MAX_VALUE;
        int primaryTo = Integer.MIN_VALUE;
        int stride = Math.max(1, count / HEADING_SAMPLES);
        int samples = 0;
        int parallelVotes = 0;
        double worstDot = 1.0D;
        for (int si = from; si <= to; si++) {
            BlockPos a = middlePos(sec, si);
            int pi = targets[si];
            BlockPos b = middlePos(pri, pi);
            if (pi >= 0) {
                primaryFrom = Math.min(primaryFrom, pi);
                primaryTo = Math.max(primaryTo, pi);
            }
            if (a == null || b == null) {
                distances[si - from] = maxDistance;
            } else {
                distances[si - from] = Math.max(Math.abs(a.getX() - b.getX()), Math.abs(a.getZ() - b.getZ()));
            }
            if ((si - from) % stride != 0) continue;
            double[] secondaryDirection = direction(sec, si);
            double[] primaryDirection = direction(pri, pi);
            if (secondaryDirection == null || primaryDirection == null) continue;
            samples++;
            double dot = Math.abs(secondaryDirection[0] * primaryDirection[0]
                    + secondaryDirection[1] * primaryDirection[1]);
            worstDot = Math.min(worstDot, dot);
            if (dot >= minDot) parallelVotes++;
        }
        if (primaryFrom > primaryTo) {
            primaryFrom = -1;
            primaryTo = -1;
        }
        int medianDistance = median(distances);
        // 方向取不到（几乎没有）时按站距成立——站距本身就是更强的证据。
        boolean braided = samples == 0 || parallelVotes * 2 >= samples;
        return new Report(braided, primaryFrom, primaryTo, from, to, count, samples, parallelVotes,
                worstDot, medianDistance, braided ? "braid" : "not-parallel");
    }

    private static int median(int[] values) {
        if (values.length == 0) return -1;
        int[] copy = values.clone();
        Arrays.sort(copy);
        return copy[copy.length / 2];
    }

    private static BlockPos middlePos(List<RoadSegmentPlacement> stations, int index) {
        if (stations == null || index < 0 || index >= stations.size()) return null;
        RoadSegmentPlacement station = stations.get(index);
        return station == null ? null : station.middlePos();
    }

    /**
     * 局部走向：与 {@code RoadSnapService.segmentDirection} 同口径（前后各 2 站的连线），
     * 这样同一个路段在两侧算出来的方向可比。
     */
    static double[] direction(List<RoadSegmentPlacement> stations, int index) {
        if (stations == null || stations.isEmpty()) return null;
        int previous = Math.max(0, index - 2);
        int next = Math.min(stations.size() - 1, index + 2);
        if (previous == next) return null;
        BlockPos a = middlePos(stations, previous);
        BlockPos b = middlePos(stations, next);
        if (a == null || b == null) return null;
        double dx = b.getX() - a.getX();
        double dz = b.getZ() - a.getZ();
        double length = Math.hypot(dx, dz);
        if (length < 1.0D) return null;
        return new double[]{dx / length, dz / length};
    }

    /** 水平分桶只用于缩小候选范围，同列的多层站全部保留。 */
    private static final class StationIndex {
        private final Map<Long, List<Integer>> buckets = new HashMap<>();
        private final List<RoadSegmentPlacement> stations;
        private final List<Integer> heights;

        private StationIndex(List<RoadSegmentPlacement> stations, List<Integer> heights) {
            this.stations = stations;
            this.heights = heights;
            for (int i = 0; i < stations.size(); i++) {
                BlockPos pos = middlePos(stations, i);
                if (pos == null) continue;
                buckets.computeIfAbsent(key(pos.getX() >> 4, pos.getZ() >> 4),
                        ignored -> new ArrayList<>(4)).add(i);
            }
        }

        boolean isEmpty() {
            return buckets.isEmpty();
        }

        /** 先排除异层站，再比水平距离，避免正上方的路挡住稍远的同层站。 */
        int nearest(int x, int y, int z, int reach, int clearance) {
            int cx = x >> 4;
            int cz = z >> 4;
            int bestIndex = -1;
            int bestDistance = reach + 1;
            int radius = Math.ceilDiv(reach, INDEX_CELL);
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    List<Integer> bucket = buckets.get(key(cx + dx, cz + dz));
                    if (bucket == null) continue;
                    for (int index : bucket) {
                        BlockPos pos = middlePos(stations, index);
                        int stationY = index < heights.size() ? heights.get(index) : pos.getY();
                        if (Math.abs((long) stationY - y) >= clearance) continue;
                        int distance = Math.max(Math.abs(pos.getX() - x), Math.abs(pos.getZ() - z));
                        if (distance < bestDistance) {
                            bestDistance = distance;
                            bestIndex = index;
                        }
                    }
                }
            }
            return bestDistance <= reach ? bestIndex : -1;
        }

        private static long key(int cx, int cz) {
            return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
        }
    }
}
