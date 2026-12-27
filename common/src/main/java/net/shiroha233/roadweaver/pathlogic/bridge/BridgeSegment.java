/* 文件职责：桥梁段数据结构。 */
package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.world.phys.Vec3;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.util.Line;
import net.shiroha233.roadweaver.core.constants.RoadConstants;

import java.util.*;
import java.util.function.Consumer;

/**
 * 桥梁段数据结构
 */
public class BridgeSegment {
    private static final int LANDING_TREAD_STATIONS = 8;
    private static final int CURVED_LANDING_TREAD_STATIONS = 16;
    // 每站只存定稿曲线引用，构造结束后施工线程只读，认领和拒建状态归各区块。
    private final Line[] linesByStation;
    private final int[] deckHeights;
    private final Map<Line, Boolean> drySpans = new java.util.concurrent.ConcurrentHashMap<>();
    private final boolean[] landing;
    private final Map<Integer, List<LandingPavement>> landingPavement = new LinkedHashMap<>();

    public record LandingPavement(BlockPos deck, boolean halfStep) {}

    public BridgeSegment(boolean[] isBridge, List<RoadSegmentPlacement> segments) {
        this(isBridge, segments, null);
    }

    public BridgeSegment(boolean[] isBridge, List<RoadSegmentPlacement> segments, int[] targetY) {
        this(isBridge, segments, targetY, null);
    }

    public BridgeSegment(boolean[] isBridge, List<RoadSegmentPlacement> segments, int[] targetY,
            java.util.function.Predicate<BlockPos> approachVolume) {
        linesByStation = new Line[segments.size()];
        deckHeights = targetY != null && targetY.length == segments.size() ? targetY : null;
        landing = new boolean[segments.size()];
        List<List<BlockPos>> footprints = null;
        List<BlockPos> centers = null;
        var nearby = new ArrayList<Line>();
        int previousEnd = -1;
        for (int i = 0; i < segments.size();) {
            if (!isBridge[i]) { i++; continue; }
            int first = i;
            while (i < segments.size() && isBridge[i]) i++;
            int last = i - 1;
            var line = spanLine(center(segments, targetY, first), center(segments, targetY, last));
            // 两段桥台之间只隔一段短引道时共享木色。稀疏站还需核实两桥头的真实距离。
            if (previousEnd >= 0 && (first - previousEnd - 1 > LANDING_TREAD_STATIONS
                    || center(segments, targetY, previousEnd).distanceTo(line.pointAt(0)) > 12)) {
                matchNearbyStyles(nearby);
                nearby.clear();
            }
            nearby.add(line);
            previousEnd = last;
            if (approachVolume != null) line.setApproachVolume(approachVolume);
            if (footprints == null) {
                footprints = segments.stream().map(RoadSegmentPlacement::positions).toList();
                centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
            }
            // 短桥也会起拱或接坡，模板不能用两端弦高替代逐站定稿。
            line.connectRoadDeck(footprints, centers, deckHeights, first, last);
            // 连续桥段共享同一条曲线，查询不再遍历所有桥段或装箱站号。
            Arrays.fill(linesByStation, first, last + 1, line);
            landing[first] = true;
            landing[last] = true;
            if (deckHeights != null && last > first) {
                if (Arrays.stream(targetY, first, last + 1).anyMatch(height -> height != targetY[first])) {
                    addGradedPavement(segments, targetY, line, first, last);
                }
                // 只改桥口发生的一格落差。桥体仍保留模板与原曲线，不替楼梯或大高差猜坡。
                addLandingPavement(segments, targetY, line, first, 1, last);
                if (last > first + 2) addLandingPavement(segments, targetY, line, last, -1, first);
                addApproachPavement(segments, targetY, line, first, -1);
                addApproachPavement(segments, targetY, line, last, 1);
                for (int station = first; station <= last; station++) {
                    for (var pavement : gradePavements(station)) {
                        line.reserveRoadWalkway(pavement.halfStep() ? pavement.deck() : pavement.deck().above());
                    }
                }
            }
        }
        matchNearbyStyles(nearby);
    }

    private static void matchNearbyStyles(List<Line> lines) {
        if (lines.size() < 2) return;
        var anchor = Collections.max(lines, Comparator.comparingDouble(Line::getTotalLength)
                .thenComparingInt(Line::bridgeTemplateSeed));
        for (var line : lines) line.matchBridgeStyle(anchor);
    }

    private void addApproachPavement(List<RoadSegmentPlacement> segments, int[] heights, Line line,
            int bridgeStation, int direction) {
        for (int offset = 1; offset <= 2; offset++) {
            int station = bridgeStation + offset * direction;
            if (station < 0 || station >= segments.size() || segments.get(station).steepGrade()) continue;
            var center = segments.get(station).middlePos();
            // 模板外伸会重铺桥口前的普通半砖。只恢复属于桥端已有路幅的相邻中心列。
            if (!containsColumn(line, segments.get(bridgeStation).positions(), center)) continue;
            int height = heights[station];
            boolean half = heights[Math.max(0, station - 1)] == height + 1
                    || heights[Math.min(heights.length - 1, station + 1)] == height + 1;
            // 由已落实的桥端负责收尾，不把普通站伪装成新的桥站。
            addTread(bridgeStation, center, height, half);
        }
    }

    private void addGradedPavement(List<RoadSegmentPlacement> segments, int[] heights, Line line, int first, int last) {
        int[] feet = new int[last - first + 1];
        for (int station = first; station <= last; station++) {
            int height = heights[station];
            boolean half = heights[Math.max(0, station - 1)] == height + 1
                    || heights[Math.min(heights.length - 1, station + 1)] == height + 1;
            feet[station - first] = 2 * height + (half ? 1 : 0);
            addTread(station, line.mapRoadPosition(segments.get(station).middlePos()), height, half);
        }
        for (int station = first + 1; station <= last; station++) {
            var previous = line.mapRoadPosition(segments.get(station - 1).middlePos());
            var current = line.mapRoadPosition(segments.get(station).middlePos());
            int dx = current.getX() - previous.getX(), dz = current.getZ() - previous.getZ();
            int distance = Math.abs(dx) + Math.abs(dz);
            var cursor = previous;
            // 曲线取整还可能把一次斜移拉成三步。逐列插入现有路幅内的落脚，不增加道路宽度。
            for (int step = 1; step < distance; step++) {
                var turns = new ArrayList<BlockPos>(2);
                if (cursor.getX() != current.getX()) turns.add(cursor.offset(Integer.signum(dx), 0, 0));
                if (cursor.getZ() != current.getZ()) turns.add(cursor.offset(0, 0, Integer.signum(dz)));
                BlockPos chosen = null;
                for (var turn : turns) {
                    int owner = containsColumn(line, segments.get(station - 1).positions(), turn) ? station - 1
                            : containsColumn(line, segments.get(station).positions(), turn) ? station : -1;
                    if (owner < 0) continue;
                    int before = feet[station - first - 1], after = feet[station - first];
                    int foot = before + Math.round((float) (after - before) * step / distance);
                    addTread(owner, turn, Math.floorDiv(foot, 2), (foot & 1) != 0);
                    chosen = turn;
                    break;
                }
                if (chosen == null) break;
                cursor = chosen;
            }
        }
    }

    private void addLandingPavement(List<RoadSegmentPlacement> segments, int[] profile, Line line,
                                    int first, int direction, int otherEnd) {
        int second = first + direction;
        if (Math.abs((long) profile[first] - profile[second]) != 1) return;
        BlockPos a = line.mapRoadPosition(segments.get(first).middlePos());
        BlockPos b = line.mapRoadPosition(segments.get(second).middlePos());
        // 两个中心须是落块后仍四邻接的列，斜邻和空一格的桥口需要单独的逐格过渡。
        if (Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ()) != 1) return;
        // 存档的栅格列可带粗采样 Y，归属只比较 X/Z，施工高度取最后定稿。
        if (!containsColumn(line, segments.get(first).positions(), a)
                || !containsColumn(line, segments.get(second).positions(), b)) return;
        boolean firstLow = profile[first] < profile[second];
        addTread(first, a, profile[first], firstLow);
        addTread(second, b, profile[second], !firstLow);
        // 长弯桥的模板桥台有空列落在八站之外。沿已有同高中心列接到桥身。
        int treadStations = line.isCurved() ? CURVED_LANDING_TREAD_STATIONS : LANDING_TREAD_STATIONS;
        for (int offset = 2; offset < treadStations; offset++) {
            int station = first + direction * offset;
            if (station == otherEnd || (station - otherEnd) * direction > 0 || profile[station] != profile[second]) break;
            BlockPos next = line.mapRoadPosition(segments.get(station).middlePos());
            if (Math.abs(next.getX() - b.getX()) + Math.abs(next.getZ() - b.getZ()) != 1
                    || !containsColumn(line, segments.get(station).positions(), next)) break;
            addTread(station, next, profile[station], false);
            b = next;
        }
    }

    private void addTread(int station, BlockPos column, int height, boolean halfStep) {
        var pavement = new LandingPavement(column.atY(halfStep ? height : height - 1), halfStep);
        // 短跨度两边的平台可能重合。交接半砖优先于另一端的平台补板。
        var pavements = landingPavement.computeIfAbsent(station, ignored -> new ArrayList<>());
        for (int i = 0; i < pavements.size(); i++) {
            if (!pavements.get(i).deck().atY(0).equals(column.atY(0))) continue;
            if (halfStep) pavements.set(i, pavement);
            return;
        }
        pavements.add(pavement);
    }

    private static boolean containsColumn(Line line, List<BlockPos> columns, BlockPos center) {
        for (BlockPos column : line.mapRoadPositions(columns)) {
            if (column.getX() == center.getX() && column.getZ() == center.getZ()) return true;
        }
        return false;
    }

    public LandingPavement landingPavement(int station) {
        var pavements = landingPavement.get(station);
        return pavements == null ? null : pavements.getFirst();
    }

    public List<LandingPavement> gradePavements(int station) {
        return List.copyOf(landingPavement.getOrDefault(station, List.of()));
    }

    public boolean hasLandingPavement() {
        return !landingPavement.isEmpty();
    }

    Map<Integer, List<LandingPavement>> landingPavements() {
        return landingPavement;
    }

    /** 手绘回填使用当前桥范围，补入弯后甲板与可能落玻璃的邻块。 */
    public static void visitPlannedConstructionColumns(RoadData road, Consumer<BlockPos> visitor) {
        visitConstructionColumns(road, visitor, false);
    }

    /** 区块索引比实时配置活得久，预留每种合并间隔可能生成的甲板和侧墙。 */
    public static void visitIndexedConstructionColumns(RoadData road, Consumer<BlockPos> visitor) {
        visitConstructionColumns(road, visitor, true);
    }

    private static void visitConstructionColumns(RoadData road, Consumer<BlockPos> visitor, boolean forIndex) {
        if (road.spans().stream().noneMatch(span -> span.type() == SpanType.BRIDGE)) return;
        var segments = road.roadSegmentList();
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var ranges = forIndex ? BridgeRangeCalculator.indexRanges(centers, road.spans())
                : BridgeRangeCalculator.compute(centers, road.spans()).mergedRanges();
        var footprints = segments.stream().map(RoadSegmentPlacement::positions).toList();
        int[] heights = road.targetY().size() == segments.size()
                ? road.targetY().stream().mapToInt(Integer::intValue).toArray() : null;
        for (int[] range : ranges) {
            var line = spanLine(centers.get(range[0]).getCenter(), centers.get(range[1]).getCenter());
            boolean curved = line.isCurved();
            if (curved) line.connectRoadDeck(footprints, centers, heights, range[0], range[1]);
            for (int i = range[0]; i <= range[1]; i++) {
                var original = segments.get(i).positions();
                var columns = curved ? line.mapRoadPositions(original) : original;
                if (curved) columns.forEach(visitor);
                BlockPos prev = centers.get(Math.max(0, i - 2)), next = centers.get(Math.min(centers.size() - 1, i + 2));
                // 施工索引要在水体尚未生成时发布。水平轮廓入索引，具体是否落玻璃由施工判定。
                ScenicBridgeShell.sideColumns(columns, curved ? line.mapRoadPosition(prev) : prev,
                        curved ? line.mapRoadPosition(next) : next, column -> {
                            visitor.accept(column);
                            return true;
                        });
            }
        }
    }

    private static Line spanLine(Vec3 start, Vec3 end) {
        double dx = end.x - start.x, dz = end.z - start.z;
        double length = Math.sqrt(dx * dx + dz * dz);
        double offset = 0.0D;
        if (length >= RoadConstants.BRIDGE_CURVE_MIN_LENGTH_BLOCKS) {
            long hash = Double.doubleToLongBits(start.x) * 31L
                    + Double.doubleToLongBits(start.z) * 17L
                    + Double.doubleToLongBits(end.x) * 13L
                    + Double.doubleToLongBits(end.z);
            offset = (hash & 1L) == 0L ? RoadConstants.BRIDGE_CURVE_MAX_OFFSET_BLOCKS
                    : -RoadConstants.BRIDGE_CURVE_MAX_OFFSET_BLOCKS;
        }
        return Line.withHorizontalBend(start, end, offset);
    }

    /**
     * 通过索引获取桥梁曲线
     * 
     * @param index 路段索引
     * @return 对应的桥梁曲线，如果不存在则返回 null
     */
    public Line getLine(int index) {
        return index >= 0 && index < linesByStation.length ? linesByStation[index] : null;
    }

    public boolean isLanding(int index) {
        return index >= 0 && index < landing.length && landing[index];
    }

    /** 仅在模板已通过整幅几何检查时复核一次原始水体。任何一站需要水廊，整跨都用程序桥。 */
    public boolean drySpan(int station, List<RoadSegmentPlacement> segments, BridgeConstructionWater water) {
        if (water == null || deckHeights == null || getLine(station) == null) return true;
        return drySpans.computeIfAbsent(getLine(station), line -> {
            int first = station;
            while (first > 0 && linesByStation[first - 1] == line) first--;
            for (int i = first; i < linesByStation.length && linesByStation[i] == line; i++) {
                if (submerged(segments.get(i), line, deckHeights[i], water)) return false;
            }
            return true;
        });
    }

    /** 用弯后完整甲板判水，让保护终验和各施工区块共享横断面。 */
    public static boolean submerged(RoadSegmentPlacement station, Line line, int deckY, BridgeConstructionWater water) {
        boolean curved = line != null && line.isCurved();
        for (BlockPos column : curved ? line.mapRoadPositions(station.positions()) : station.positions()) {
            if (water.covers(column, deckY - 1)) return true;
        }
        return false;
    }

    /** 保留旧中心点与短目标数组的逐站替换语义，不能把方块中心Y偏移混进持久目标Y。 */
    private static Vec3 center(List<RoadSegmentPlacement> segments, int[] targetY, int i) {
        Vec3 point = segments.get(i).middlePos().getCenter();
        return targetY != null && i < targetY.length ? new Vec3(point.x, targetY[i], point.z) : point;
    }

}
