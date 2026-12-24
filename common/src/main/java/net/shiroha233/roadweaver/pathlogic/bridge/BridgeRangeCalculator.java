/* 文件职责：桥梁范围计算器。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.constants.RoadConstants;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.RoadSpanStationIndex;
import net.shiroha233.roadweaver.core.model.SpanType;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;

/**
 * 桥梁范围计算器
 */
public final class BridgeRangeCalculator {
    private BridgeRangeCalculator() {}

    public static record RangeResult(boolean[] isBridge, List<int[]> mergedRanges, boolean[] skipSegments) {}

    private static double dist2d(BlockPos a, BlockPos b) {
        long dx = (long) b.getX() - a.getX();
        long dz = (long) b.getZ() - a.getZ();
        return Math.sqrt((double) dx * dx + (double) dz * dz);
    }

    private static int estimateRangeLengthBlocks(List<BlockPos> middlePositions, int a, int b) {
        if (middlePositions == null || middlePositions.isEmpty()) return 0;
        int n = middlePositions.size();
        int from = Math.max(0, Math.min(n - 1, a));
        int to = Math.max(0, Math.min(n - 1, b));
        if (from > to) {
            int t = from;
            from = to;
            to = t;
        }
        double sum = 0.0;
        for (int i = from; i < to; i++) {
            sum += dist2d(middlePositions.get(i), middlePositions.get(i + 1));
        }
        return (int) Math.round(sum);
    }

    public static RangeResult compute(List<BlockPos> middlePositions, List<RoadSpan> spans) {
        ModConfig cfg = ConfigService.routeSettings();
        return compute(middlePositions, spans, cfg);
    }

    public static RangeResult compute(List<BlockPos> middlePositions,
                                      List<RoadSpan> spans,
                                      ModConfig cfg) {
        return compute(Settings.from(cfg), middlePositions, spans);
    }

    /** 缓存键和计算共享同一份配置快照，避免压成会碰撞的标量或热改后读到另一套配置。 */
    public record Settings(boolean enabled, int maxLengthBlocks, int mergeGap) {
        public static Settings from(ModConfig cfg) {
            if (cfg == null || !cfg.bridgeEnabled()) return new Settings(false, 0, 0);
            return new Settings(true, cfg.bridgeUseBuoysInstead() ? 0 : Math.max(0, cfg.bridgeMaxLengthBlocks()),
                    Math.max(0, cfg.bridgeMergeGap()));
        }
    }

    public static RangeResult compute(Settings settings, List<BlockPos> middlePositions, List<RoadSpan> spans) {
        int n = middlePositions.size();
        boolean[] isBridge = new boolean[n];
        boolean[] skipSegments = new boolean[n];
        List<int[]> bridgeRanges = new ArrayList<>();
        BitSet protectedGaps = new BitSet(n);

        if (!settings.enabled()) {
            return new RangeResult(isBridge, List.of(), skipSegments);
        }

        int maxLenBlocks = settings.maxLengthBlocks();

        if (spans != null && !spans.isEmpty()) {
            // 与施工掩码共用分层索引。重新定高后桥端仍在原列，按最近层找回实际甲板。
            var indexMap = RoadSpanStationIndex.constructionMatch(middlePositions);
            for (RoadSpan sp : spans) {
                if (sp.type() != SpanType.BRIDGE && sp.type() != SpanType.PROTECTED_GAP) continue;
                Integer si = indexMap.find(sp.start());
                Integer ei = indexMap.find(sp.end());
                if (si == null || ei == null) continue;
                int a = Math.max(0, Math.min(si, ei));
                int b = Math.min(n - 1, Math.max(si, ei));
                if (sp.type() == SpanType.PROTECTED_GAP) protectedGaps.set(a, b + 1);
                else bridgeRanges.add(new int[]{a, b});
            }
        }

        // 保护站先切断真实桥跨，后续可选合并和限长均以实际会施工的区间为准。
        bridgeRanges = splitAtProtectedGaps(bridgeRanges, protectedGaps);
        if (!bridgeRanges.isEmpty()) {
            bridgeRanges.sort(Comparator.comparingInt(o -> o[0]));
            // 先确定不可拆的连续实跨，再考虑短滩合并，避免后来重叠的跨度把已合桥扩成超长。
            List<int[]> continuousRanges = new ArrayList<>();
            for (int[] range : bridgeRanges) {
                if (continuousRanges.isEmpty()
                        || range[0] > continuousRanges.getLast()[1] + 1) continuousRanges.add(range);
                else continuousRanges.getLast()[1] = Math.max(continuousRanges.getLast()[1], range[1]);
            }
            bridgeRanges = continuousRanges;

            List<int[]> merged = new ArrayList<>();
            int[] cur = bridgeRanges.get(0);
            int mergeGap = settings.mergeGap();
            for (int idx = 1; idx < bridgeRanges.size(); idx++) {
                int[] nxt = bridgeRanges.get(idx);
                // 跨短滩的合并属于可选几何，不能使两座合规桥变成超长拒建。
                int gapStation = protectedGaps.nextSetBit(cur[1] + 1);
                boolean protectedBetween = gapStation >= 0 && gapStation < nxt[0];
                boolean withinLimit = maxLenBlocks <= 0 || estimateRangeLengthBlocks(
                        middlePositions, cur[0], Math.max(cur[1], nxt[1])) <= maxLenBlocks;
                if (!protectedBetween && withinLimit
                        && nxt[0] - cur[1] - 1 <= mergeGap
                        && endpointDistance(middlePositions, cur[1], nxt[0]) <= mergeGap) {
                    cur[1] = Math.max(cur[1], nxt[1]);
                } else {
                    merged.add(cur);
                    cur = nxt;
                }
            }
            merged.add(cur);
            List<int[]> filteredByMaxLen = new ArrayList<>();
            for (int[] r : merged) {
                if (maxLenBlocks <= 0) {
                    filteredByMaxLen.add(r);
                    continue;
                }
                int approxLen = estimateRangeLengthBlocks(middlePositions, r[0], r[1]);
                if (approxLen > maxLenBlocks) {
                    int s = Math.max(0, r[0]);
                    int e = Math.min(n - 1, r[1]);
                    for (int k = s; k <= e; k++) {
                        skipSegments[k] = true;
                    }
                } else {
                    filteredByMaxLen.add(r);
                }
            }
            bridgeRanges = filteredByMaxLen;
        }

        for (int[] r : bridgeRanges) {
            for (int k = r[0]; k <= r[1]; k++) {
                isBridge[k] = true;
            }
        }

        return new RangeResult(isBridge, bridgeRanges, skipSegments);
    }

    /** 只拆分明确的保护站区间，普通桥头间隔仍使用既有合并规则。 */
    private static List<int[]> splitAtProtectedGaps(List<int[]> ranges, BitSet protectedGaps) {
        if (protectedGaps.isEmpty()) return ranges;
        List<int[]> result = new ArrayList<>();
        for (int[] range : ranges) {
            int from = protectedGaps.nextClearBit(range[0]);
            while (from <= range[1]) {
                int gap = protectedGaps.nextSetBit(from);
                int to = gap < 0 ? range[1] : Math.min(range[1], gap - 1);
                result.add(new int[]{from, to});
                from = protectedGaps.nextClearBit(to + 1);
            }
        }
        return result;
    }

    private static double endpointDistance(List<BlockPos> positions, int first, int second) {
        if (positions == null || positions.isEmpty()) return Double.MAX_VALUE;
        int a = Math.max(0, Math.min(positions.size() - 1, first));
        int b = Math.max(0, Math.min(positions.size() - 1, second));
        return dist2d(positions.get(a), positions.get(b));
    }

    /** 长度上限只淘汰整段。索引预留所有可合并的弦，避免运行中改间距后邻块找不到道路。 */
    static List<int[]> indexRanges(List<BlockPos> centers, List<RoadSpan> spans) {
        List<int[]> runs = compute(new Settings(true, 0, 0), centers, spans).mergedRanges();
        if (runs.size() < 2) return runs;
        int maxGap = RoadConstants.BRIDGE_MERGE_GAP_MAX;
        int[] joins = new int[runs.size() - 1];
        boolean[] changes = new boolean[maxGap + 1];
        for (int i = 0; i < joins.length; i++) {
            int end = runs.get(i)[1], start = runs.get(i + 1)[0];
            int gap = Math.max(start - end - 1, (int) Math.ceil(endpointDistance(centers, end, start)));
            joins[i] = gap;
            if (gap <= maxGap) changes[gap] = true;
        }
        List<int[]> ranges = new ArrayList<>(runs);
        for (int gap = 1; gap <= maxGap; gap++) {
            if (!changes[gap]) continue;
            for (int first = 0; first < runs.size();) {
                int last = first;
                boolean newChord = false;
                while (last < joins.length && joins[last] <= gap) {
                    newChord |= joins[last] == gap;
                    last++;
                }
                if (newChord) ranges.add(new int[]{runs.get(first)[0], runs.get(last)[1]});
                first = last + 1;
            }
        }
        return ranges;
    }
}
