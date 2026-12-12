/* 文件职责：识别两侧有落脚点的短凹地，以及按全段深度选择涵洞或其他跨越。 */
package net.shiroha233.roadweaver.pathfinding;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeDeckProfile;

public final class ShortCrossingGeometry {
    private ShortCrossingGeometry() {}

    /** 一段连续水域共享最高水面、最深水列与河湖来源，遇到旱站后另起一段。 */
    static final class WetRun {
        private final int start;
        private int stations;
        private int waterY = Integer.MIN_VALUE;
        private int deepest;
        private boolean authoritative;
        private int footprint;
        private int fullWet;
        private int partlyWet;
        private int singleColumnWet;

        WetRun(int start) {
            this.start = start;
        }

        void add(PathSpanExtractor.BridgeWaterSample sample, int columns, int wetColumns) {
            stations++;
            waterY = Math.max(waterY, sample.waterSurfaceY());
            deepest = Math.max(deepest, sample.depth());
            authoritative |= sample.authoritative();
            // 湿列密度只用于诊断，任一侧列涉水都参与整段分类。
            if (columns <= 0) return;
            footprint = Math.max(footprint, columns);
            if (wetColumns >= columns) fullWet++;
            else {
                partlyWet++;
                if (wetColumns <= 1) singleColumnWet++;
            }
        }

        private SpanType wetType(int width, PathSpanExtractor.InputSettings settings) {
            // 粗步长时还要检查水平格距，避免把站数少的宽河当成涵洞。
            int limit = settings.culvertMaxStations();
            if (settings.culvertEnabled() && stations <= limit && width <= limit
                    && deepest <= settings.culvertMaxWaterDepth()) return SpanType.CULVERT;
            return width <= settings.shortCrossingMaxWidthBlocks() ? SpanType.ROAD_CROSSING : SpanType.BRIDGE;
        }

        /** 在求坡前定下桥涵类型。河湖提供方已确认的水道即使浅于桥深门槛也须跨越。 */
        void appendTo(List<RoadSpan> spans, List<BlockPos> centers, int[] ground, PathSpanExtractor.InputSettings settings) {
            int end = start + stations - 1;
            int width = PathSpanExtractor.crossingWidthBlocks(centers, start, end);
            var type = wetType(width, settings);
            if (type == SpanType.CULVERT) {
                // 单湿站用邻接站界定跨度，同岸的路面高度仍由坡度求解决定。
                int first = start == end ? Math.max(0, start - 1) : start;
                int last = first == end ? Math.min(centers.size() - 1, end + 1) : end;
                if (first < last) spans.add(new RoadSpan(centers.get(first), centers.get(last), type));
            } else if (type == SpanType.ROAD_CROSSING || authoritative || deepest >= settings.effectiveBridgeMinWaterDepth()) {
                int[] stable = BridgeDeckProfile.findStableBankRange(ground, start, end, waterY + 1);
                PathSpanExtractor.appendNormalizedWaterSpan(spans, centers, stable[0], stable[1], type);
            }
            PathSpanExtractor.LOGGER.info("【桥掩码湿列分布】 RoadWeaver [ROAD-BRIDGE-MASK] waterRange={}..{} stations={} footprintCols={} "
                            + "stationsFullWet={} stationsPartlyWet={} partlyWetSingleColumn={}",
                    start, end, stations, footprint, fullWet, partlyWet, singleColumnWet);
        }
    }

    public record Notch(int left, int right) {}

    /** 两侧都要有可落脚的岸，沿路站序测量；扫描跨度被短跨门槛封顶。 */
    public static List<Notch> dryNotches(List<BlockPos> centers, int[] ground,
            int drop, boolean[] occupied, int maxWidth) {
        List<Notch> result = new ArrayList<>();
        for (int left = 1; left + 3 < ground.length; left++) {
            if (occupied[left] || !stableBank(centers, ground, occupied, left, -1)
                    || ground[left] - ground[left + 1] < drop) continue;
            int highestInside = ground[left + 1];
            for (int right = left + 2; right + 1 < ground.length
                    && right <= left + maxWidth + 1; right++) {
                if (occupied[right - 1] || occupied[right]) break;
                int bank = Math.min(ground[left], ground[right]);
                if (bank - highestInside >= drop && ground[right] - ground[right - 1] >= drop) {
                    int width = PathSpanExtractor.crossingWidthBlocks(centers, left + 1, right - 1);
                    // 岸本身不计入沟宽，因此扫描还需向前看一站确认右岸。
                    if (width <= maxWidth && stableBank(centers, ground, occupied, right, 1)) {
                        // 宽度决定是否直接跨越；深度只影响下面空多少，不能让道路降回谷底。
                        result.add(new Notch(left, right));
                        left = right - 1;
                    }
                    break;
                }
                highestInside = Math.max(highestInside, ground[right]);
                if (ground[left] - highestInside < drop) break;
            }
        }
        return result;
    }

    private static boolean stableBank(List<BlockPos> centers, int[] ground, boolean[] occupied, int edge, int direction) {
        // 单列和两列的小尖峰都不能冒充岸：至少三格连续稳地；粗步长大时仍按实际水平格距检查。
        double run = 0;
        int previous = edge;
        for (int at = edge + direction; at >= 0 && at < ground.length; at += direction) {
            if (occupied[at]) return false;
            double step = PathSpanExtractor.horizontalDistance(centers.get(previous), centers.get(at));
            if (Math.abs(ground[previous] - ground[at]) > Math.max(1.0, step * 0.25)) return false;
            run += step;
            if (Math.abs(ground[edge] - ground[at]) > Math.max(1.0, run * 0.25)) return false;
            if (run >= 3) return true;
            previous = at;
        }
        return false;
    }
}
