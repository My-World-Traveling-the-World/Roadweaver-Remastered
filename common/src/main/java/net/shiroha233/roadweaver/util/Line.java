/* 文件职责：线段几何计算，提供最近点投影和 Frenet 标架。 */
package net.shiroha233.roadweaver.util;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 线段几何计算，提供最近点投影和 Frenet 标架
 */
public class Line {

    private final Vec3 start;
    private final Vec3 end;
    private final double horizontalBend;
    private final Map<List<BlockPos>, List<BlockPos>> roadDeckJoins = new IdentityHashMap<>();
    private final Set<BlockPos> roadWalkway = new HashSet<>();
    private java.util.function.Predicate<BlockPos> approachVolume = pos -> false;
    private Long2IntOpenHashMap roadDeckHeights;
    private volatile DeckCoverage coverage;
    private volatile double measuredLength = -1.0D;
    private int bridgeTemplateSeed;

    public Line(Vec3 start, Vec3 end) {
        this(start, end, 0.0D);
    }

    private Line(Vec3 start, Vec3 end, double horizontalBend) {
        this.start = start;
        this.end = end;
        this.horizontalBend = horizontalBend;
        // 沿用单跨原有选材，交换桥头方向也得到同一结果。
        long hash = Math.round(Math.min(start.x, end.x)) * 3129871L
                ^ Math.round(Math.min(start.z, end.z)) * 116129781L
                ^ Math.round(Math.max(start.x, end.x)) * 42319L
                ^ Math.round(Math.max(start.z, end.z)) * 97L;
        bridgeTemplateSeed = (int) (hash ^ (hash >>> 32));
    }

    public int bridgeTemplateSeed() {
        return bridgeTemplateSeed;
    }

    /** 仅在整路桥段装配期间统一相邻跨选材，桥面和落脚仍由本跨确定。 */
    public void matchBridgeStyle(Line anchor) {
        bridgeTemplateSeed = anchor.bridgeTemplateSeed;
    }

    public static Line withHorizontalBend(Vec3 start, Vec3 end, double offset) {
        return new Line(start, end, offset);
    }

    public boolean isCurved() {
        return Math.abs(horizontalBend) > 1.0E-6D && horizontalLength() > 1.0E-6D;
    }

    private double horizontalLength() {
        return Math.sqrt((end.x - start.x) * (end.x - start.x)
                + (end.z - start.z) * (end.z - start.z));
    }

    private Vec3 chordPoint(double t) {
        return start.lerp(end, Math.max(0.0D, Math.min(1.0D, t)));
    }

    /** 桥中心线侧偏在两端归零，保留长桥正弦而不移动桥头。 */
    public Vec3 pointAt(double t) {
        t = Math.max(0.0D, Math.min(1.0D, t));
        Vec3 point = chordPoint(t);
        if (!isCurved()) return point;
        double dx = end.x - start.x;
        double dz = end.z - start.z;
        double length = Math.sqrt(dx * dx + dz * dz);
        double nx = -dz / length;
        double nz = dx / length;
        double offset = horizontalBend * Math.sin(Math.PI * t);
        return new Vec3(point.x + nx * offset, point.y, point.z + nz * offset);
    }

    /** 将弦线占地列映射到曲桥中心线，保护与写入须消费同一几何。 */
    public BlockPos mapRoadPosition(BlockPos original) {
        if (original == null || !isCurved()) return original;
        double dx = end.x - start.x;
        double dz = end.z - start.z;
        double lenSq = dx * dx + dz * dz;
        if (lenSq <= 1.0E-6D) return original;
        double px = original.getX() + 0.5D - start.x;
        double pz = original.getZ() + 0.5D - start.z;
        double t = Math.max(0.0D, Math.min(1.0D, (px * dx + pz * dz) / lenSq));
        Vec3 chord = chordPoint(t);
        Vec3 curved = pointAt(t);
        double lateralX = (original.getX() + 0.5D) - chord.x;
        double lateralZ = (original.getZ() + 0.5D) - chord.z;
        return new BlockPos((int) Math.floor(curved.x + lateralX), original.getY(),
                (int) Math.floor(curved.z + lateralZ));
    }

    public List<BlockPos> mapRoadPositions(List<BlockPos> positions) {
        if (positions == null || positions.isEmpty() || !isCurved()) return positions;
        List<BlockPos> mapped = new ArrayList<>(positions.size());
        for (BlockPos position : positions) mapped.add(mapRoadPosition(position));
        mapped.addAll(roadDeckJoins(positions));
        return mapped;
    }

    public List<BlockPos> roadDeckJoins(List<BlockPos> positions) {
        return roadDeckJoins.getOrDefault(positions, List.of());
    }

    /** 桥梁发布曲线前补齐取整拉开的同高相邻列。每个补列只有一个施工站作者。 */
    public void connectRoadDeck(List<List<BlockPos>> stations, List<BlockPos> centers,
                                int[] heights, int first, int last) {
        var original = new HashSet<BlockPos>();
        var mapped = new HashSet<BlockPos>();
        for (int i = first; i <= last; i++) {
            int height = heights == null ? 0 : heights[i];
            for (BlockPos column : stations.get(i)) {
                if (column == null) continue;
                BlockPos at = column.atY(height);
                original.add(at);
                mapped.add(mapRoadPosition(at));
            }
        }
        for (int i = first; i <= last; i++) {
            int height = heights == null ? 0 : heights[i];
            var columns = stations.get(i);
            var added = new ArrayList<BlockPos>();
            for (BlockPos column : columns) {
                if (column == null) continue;
                BlockPos at = column.atY(height);
                // 接缝两侧的定稿站高可以差一格。只找同高邻列会在斜向坡桥上漏掉整条补板。
                for (int rise = -1; rise <= 1; rise++) {
                    var east = at.east().above(rise);
                    var south = at.south().above(rise);
                    if (original.contains(east)) joinDeckPair(at, east, true, mapped, added);
                    if (original.contains(south)) joinDeckPair(at, south, false, mapped, added);
                }
            }
            if (!added.isEmpty()) roadDeckJoins.put(columns, List.copyOf(added));
        }
        if (heights == null) return;
        // 同一曲线列可能被相邻站投影两次。按固定站序归属，避免区块回填顺序改变模板标高。
        roadDeckHeights = new Long2IntOpenHashMap(mapped.size());
        for (int i = first; i <= last; i++) {
            for (BlockPos column : mapRoadPositions(stations.get(i))) {
                if (column != null) {
                    roadDeckHeights.putIfAbsent(BlockPos.asLong(column.getX(), 0, column.getZ()), heights[i]);
                }
            }
        }
        for (int i = first; i <= last; i++) {
            BlockPos center = mapRoadPosition(centers.get(i).atY(heights[i]));
            if (mapped.contains(center)) roadWalkway.add(center);
            if (i == first || heights[i] != heights[i - 1]) continue;
            BlockPos previous = mapRoadPosition(centers.get(i - 1).atY(heights[i]));
            int dx = center.getX() - previous.getX(), dz = center.getZ() - previous.getZ();
            // 两站之间的错格只保留中心通行需要的列，边缘补板仍可安装护栏。
            if (Math.abs(dx) + Math.abs(dz) == 2) {
                BlockPos firstTurn = previous.offset(Integer.signum(dx), 0, 0);
                BlockPos secondTurn = previous.offset(0, 0, Integer.signum(dz));
                if (mapped.contains(firstTurn)) roadWalkway.add(firstTurn);
                if (mapped.contains(secondTurn)) roadWalkway.add(secondTurn);
            }
        }
    }

    public int roadDeckHeight(int x, int z, int fallback) {
        return roadDeckHeights == null ? fallback : roadDeckHeights.getOrDefault(BlockPos.asLong(x, 0, z), fallback);
    }

    public boolean hasRoadDeck() {
        return roadDeckHeights != null;
    }

    private record DeckCoverage(Object template, boolean complete) {}

    /** 每跨按模板实例核对一次全部定稿列。资源重载后的新模板不能继承旧体素的判定。 */
    public boolean coversRoadDeck(Object template, Predicate<BlockPos> supports) {
        if (!hasRoadDeck()) return roadDeckJoins.isEmpty();
        if (horizontalLength() < 1.0E-6D) return false;
        var known = coverage;
        if (known != null && known.template() == template) return known.complete();
        synchronized (this) {
            known = coverage;
            if (known != null && known.template() == template) return known.complete();
            boolean complete = !roadDeckHeights.isEmpty();
            var iterator = roadDeckHeights.long2IntEntrySet().fastIterator();
            while (complete && iterator.hasNext()) {
                var entry = iterator.next();
                complete = supports.test(BlockPos.of(entry.getLongKey()).atY(entry.getIntValue()));
            }
            coverage = new DeckCoverage(template, complete);
            return complete;
        }
    }

    public boolean isRoadWalkway(BlockPos surface) {
        return roadWalkway.contains(surface);
    }

    public void setApproachVolume(java.util.function.Predicate<BlockPos> volume) {
        approachVolume = volume;
    }

    public boolean isApproachVolume(BlockPos pos) {
        return approachVolume.test(pos);
    }

    /** 半格脚面与斜向转角都要避开模板栏杆，甲板高度仍由定稿接坡表负责。 */
    public void reserveRoadWalkway(BlockPos surface) {
        roadWalkway.add(surface);
        roadWalkway.add(surface.above());
    }

    private void joinDeckPair(BlockPos a, BlockPos b, boolean alongX,
            java.util.Set<BlockPos> mapped, List<BlockPos> added) {
        BlockPos from = mapRoadPosition(a), to = mapRoadPosition(b);
        int dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
        if (Math.abs(dx) + Math.abs(dz) <= 1) return;
        // 先沿原相邻边，再补侧向台阶。原桥面已有的体素继续由原站铺设。
        int x = from.getX(), z = from.getZ();
        while (x != to.getX() || z != to.getZ()) {
            if (x != to.getX() && (alongX || z == to.getZ())) x += Integer.signum(dx);
            else z += Integer.signum(dz);
            var join = new BlockPos(x, from.getY(), z);
            if (mapped.add(join)) added.add(join);
        }
    }

    public record ParameterRange(double first, double last) {}

    /** 正弦偏移垂直于水平弦。矩形在弦上的投影能限定曲线上可能落入矩形的参数。 */
    public ParameterRange horizontalParameterRange(double minX, double minZ, double maxX, double maxZ) {
        double dx = end.x - start.x, dz = end.z - start.z;
        double chordSquared = dx * dx + dz * dz;
        if (chordSquared == 0.0D) return new ParameterRange(0.0D, 1.0D);
        double lowX = dx < 0.0D ? maxX : minX;
        double highX = dx < 0.0D ? minX : maxX;
        double lowZ = dz < 0.0D ? maxZ : minZ;
        double highZ = dz < 0.0D ? minZ : maxZ;
        double low = ((lowX - start.x) * dx + (lowZ - start.z) * dz) / chordSquared;
        double high = ((highX - start.x) * dx + (highZ - start.z) * dz) / chordSquared;
        return new ParameterRange(Math.clamp(low, 0.0D, 1.0D), Math.clamp(high, 0.0D, 1.0D));
    }

    public static class Frame {
        public Vec3 closestPoint;
        public Vec3 tangent;
        public double globalT;
        public Vec3 tangent0;
        public Vec3 normal0;
        public Vec3 binormal0;

        @Override
        public String toString() {
            return String.format("Closet: %s\nTangent: %s\nGlobal t: %.4f", closestPoint, tangent, globalT);
        }
    }

    public Frame getFrame(Vec3 testPoint) {
        if (isCurved()) return getCurvedFrame(testPoint);
        Vec3 direction = end.subtract(start);

        if (direction.length() == 0) {
            Frame res = new Frame();
            res.closestPoint = start;
            res.tangent = new Vec3(0, 0, 0);
            res.globalT = 0;
            res.tangent0 = new Vec3(0, 0, 0);
            res.normal0 = new Vec3(0, 1, 0);
            res.binormal0 = new Vec3(0, 0, 0);
            return res;
        }

        Vec3 tangent = direction.normalize();
        Vec3 lineToTest = testPoint.subtract(start);
        double t = lineToTest.dot(tangent);

        Vec3 closestPoint;
        if (t <= 0) {
            closestPoint = start;
        } else if (t >= direction.length()) {
            closestPoint = end;
        } else {
            closestPoint = start.add(tangent.scale(t));
        }

        Frame res = new Frame();
        res.closestPoint = closestPoint;
        res.tangent = tangent;
        res.globalT = t / direction.length();
        res.tangent0 = new Vec3(res.tangent.x, 0, res.tangent.z).normalize();
        res.normal0 = new Vec3(0, 1, 0);
        res.binormal0 = res.tangent0.cross(res.normal0).normalize();

        return res;
    }

    private Frame getCurvedFrame(Vec3 testPoint) {
        double dx = end.x - start.x;
        double dy = end.y - start.y;
        double dz = end.z - start.z;
        double length = Math.hypot(dx, dz);
        double t = closestCurvedParameter(testPoint, dx, dy, dz, length);
        Vec3 point = pointAt(t);
        double tangentX = dx;
        double tangentZ = dz;
        if (length > 1.0E-6D) {
            tangentX += (-dz / length) * horizontalBend * Math.PI * Math.cos(Math.PI * t);
            tangentZ += (dx / length) * horizontalBend * Math.PI * Math.cos(Math.PI * t);
        }
        Vec3 tangent = new Vec3(tangentX, dy, tangentZ).normalize();
        Vec3 tangent0 = new Vec3(tangent.x, 0, tangent.z);
        if (tangent0.lengthSqr() < 1.0E-8D) tangent0 = new Vec3(1, 0, 0);
        tangent0 = tangent0.normalize();
        Frame res = new Frame();
        res.closestPoint = point;
        res.tangent = tangent;
        res.globalT = t;
        res.tangent0 = tangent0;
        res.normal0 = new Vec3(0, 1, 0);
        res.binormal0 = tangent0.cross(res.normal0).normalize();
        return res;
    }

    private double closestCurvedParameter(Vec3 query, double dx, double dy, double dz, double horizontal) {
        double x = query.x - start.x, y = query.y - start.y, z = query.z - start.z;
        double chordSq = dx * dx + dy * dy + dz * dz;
        double t0 = (x * dx + y * dy + z * dz) / chordSq;
        double lateral = (-x * dz + z * dx) / horizontal;
        double bend = horizontalBend;
        double frequency = Math.PI;
        // 正弦偏移与弦垂直。距离平方导数的一半为 chordSq*(t-t0) 加一个有界修正，
        // 以此把根夹在弦投影附近，长桥无需在整条跨度上反复采点。
        double correctionBound = Math.abs(bend) * frequency * (Math.abs(bend) + Math.abs(lateral));
        double margin = correctionBound / chordSq;
        double lo = Math.clamp(t0 - margin, 0.0D, 1.0D);
        double hi = Math.clamp(t0 + margin, 0.0D, 1.0D);
        boolean convex = chordSq > correctionBound * frequency;
        double speedBound = Math.sqrt(chordSq) + Math.abs(bend) * frequency;
        // 投影误差按方块而非 t 衡量，否则 1300 格桥用固定迭代会错开数格，被两格轴向门整列拒绝。
        while ((hi - lo) * speedBound > 1.0E-5D && Math.nextUp(lo) < hi) {
            if (convex) {
                double mid = lo + (hi - lo) * 0.5D;
                double phase = frequency * mid;
                double slope = chordSq * (mid - t0)
                        + bend * frequency * Math.cos(phase) * (bend * Math.sin(phase) - lateral);
                if (slope > 0.0D) hi = mid;
                else lo = mid;
            } else {
                // 离桥很远的查询未必满足凸性界，仍按实际三维距离在有界区间收敛。
                double a = lo + (hi - lo) / 3.0D;
                double b = hi - (hi - lo) / 3.0D;
                if (pointAt(a).distanceToSqr(query) <= pointAt(b).distanceToSqr(query)) hi = b;
                else lo = a;
            }
        }
        return lo + (hi - lo) * 0.5D;
    }

    public double getTotalLength() {
        // 同一桥跨的各站共享曲线，保留原来的积分结果，避免每站重新采 32 段。
        double length = measuredLength;
        if (length >= 0.0D) return length;
        if (isCurved()) {
            length = 0.0D;
            Vec3 previous = pointAt(0.0D);
            for (int i = 1; i <= 32; i++) {
                Vec3 current = pointAt(i / 32.0D);
                length += previous.distanceTo(current);
                previous = current;
            }
        } else {
            length = start.distanceTo(end);
        }
        measuredLength = length;
        return length;
    }
}
