/* 文件职责：在村庄边界比较干岸及低位入口，并以整路纵断面验收筛选接入引道。 */
package net.shiroha233.roadweaver.pathlogic.core;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.ToIntBiFunction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;

/** 在落水的村庄边界附近找旱岸，只替换能接回原路的端部。 */
final class VillageDryApproach {
    private static final int RADIUS = 24;
    private static final int LANDING_REACH = 2;
    // 换侧只替换有限的端部，避免村庄另一面的旱口把整条路线拖入重新规划。
    private static final int MAX_ALTERNATE_LEAD = 192;
    private static final int ALTERNATE_SAMPLE_STEP = 4;
    // 旱岸较远时仍只用少量候选跑完整纵断面。
    private static final int PROFILE_TRIES = 4;

    private VillageDryApproach() {}

    static List<RoadSegmentPlacement> tryEnd(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height) {
        return tryEnd(road, fromStart, width, village, water, height, candidate -> true);
    }

    static List<RoadSegmentPlacement> tryEnd(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height,
            Predicate<List<RoadSegmentPlacement>> accept) {
        return tryWetEnd(road, fromStart, width, village, water, height, false, accept);
    }

    static List<RoadSegmentPlacement> tryWetEnd(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height,
            boolean deckConflict, Predicate<List<RoadSegmentPlacement>> accept) {
        if (village == null || road.size() < 9) return road;
        var entrance = fromStart ? road.getFirst() : road.getLast();
        var end = entrance.middlePos();
        // 桥面下界读取全宽。一侧路肩碰水时，中心仍可能位于干地。
        if (!deckConflict && !wet(water, end) && entrance.positions().stream().noneMatch(p -> wet(water, p))) return road;
        var original = entranceFace(village, end);
        if (original == null) return road;

        int join = Math.min(road.size() / 3, RADIUS);
        int index = fromStart ? join : road.size() - 1 - join;
        var anchor = road.get(index).middlePos();
        var nearby = trySameFace(road, fromStart, width, village, original, end, index, water, height, accept,
                1, RADIUS);
        if (nearby != road) return nearby;
        var alternate = tryAlternateFaces(road, fromStart, width, village, original, anchor, water, height, accept);
        if (alternate != road) return alternate;
        // 两轮近口都失败后再沿原面搜远岸。逐列检查能找到恰好够放全路幅的窄口。
        var farther = trySameFace(road, fromStart, width, village, original, end, index, water, height, accept,
                RADIUS + 1, MAX_ALTERNATE_LEAD);
        if (farther != road) return farther;
        // 换口会替换一截原路。仍接不上时补一条干岸引道，让原来的湿端成为可抬升的跨越站。
        return tryRaisedApproach(road, fromStart, width, village, water, height, accept);
    }

    private static List<RoadSegmentPlacement> tryRaisedApproach(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height,
            Predicate<List<RoadSegmentPlacement>> accept) {
        int endpoint = fromStart ? 0 : road.size() - 1;
        var wetMouth = road.get(endpoint).middlePos();
        var next = road.get(fromStart ? 1 : endpoint - 1).middlePos();
        int forwardX = next.getX() - wetMouth.getX();
        int forwardZ = next.getZ() - wetMouth.getZ();
        var originalColumns = new LongOpenHashSet(road.size());
        for (var station : road) originalColumns.add(columnKey(station.middlePos()));
        int checked = 0;
        for (int distance = 1; distance <= RADIUS; distance++) {
            for (int dx = -distance; dx <= distance; dx++) {
                int dz = distance - Math.abs(dx);
                for (int sign = -1; sign <= (dz == 0 ? -1 : 1); sign += 2) {
                    int signedZ = dz * sign;
                    // 干岸应在湿口的侧面或后方，避免把引道折回正在施工的桥面。
                    if (dx * forwardX + signedZ * forwardZ > 0) continue;
                    var bank = wetMouth.offset(dx, 0, signedZ);
                    int villageX = Math.clamp(bank.getX(), village.minX(), village.maxX());
                    int villageZ = Math.clamp(bank.getZ(), village.minZ(), village.maxZ());
                    int bankGap = Math.abs(bank.getX() - villageX) + Math.abs(bank.getZ() - villageZ);
                    if (bankGap == 0 || bankGap > width + LANDING_REACH
                            || !dry(water.at(bank.getX(), bank.getZ()))) continue;
                    bank = bank.atY(height.applyAsInt(bank.getX(), bank.getZ()));
                    if (!dryFlatLink(bank, villageX, villageZ, water, height, true)
                            && !dryFlatLink(bank, villageX, villageZ, water, height, false)) continue;
                    // 短引道逐格给纵断面分配坡长，不能因站距为两格丢掉近岸可用的接坡距离。
                    var lead = clipBankLead(PathMetricsOps.rasterizeLocalRepair(List.of(bank, wetMouth), width, 1),
                            village, water);
                    if (lead.isEmpty()) continue;
                    var added = lead.subList(0, lead.size() - 1);
                    if (added.stream().anyMatch(station ->
                            originalColumns.contains(columnKey(station.middlePos())))) continue;
                    // 新端锚在实际旱地，湿端保留在路上。跨度提取与纵断面按新站序计算桥面和坡道。
                    var candidate = splice(road, fromStart, endpoint, lead);
                    if (accept.test(candidate)) return candidate;
                    if (++checked >= PROFILE_TRIES) return road;
                }
            }
        }
        return road;
    }

    private static boolean dryFlatLink(BlockPos bank, int villageX, int villageZ, CulvertPlanner.Probe water,
            ToIntBiFunction<Integer, Integer> height, boolean xFirst) {
        // 用四邻的实际同高旱地确认岸口连到村界。接村这几列保持原样，不能借村内填方消除落差。
        int x = bank.getX();
        int z = bank.getZ();
        while (x != villageX || z != villageZ) {
            if (x != villageX && (xFirst || z == villageZ)) x += Integer.signum(villageX - x);
            else z += Integer.signum(villageZ - z);
            if (!dry(water.at(x, z)) || height.applyAsInt(x, z) != bank.getY()) return false;
        }
        return true;
    }

    private static List<RoadSegmentPlacement> trySameFace(List<RoadSegmentPlacement> road, boolean fromStart,
            int width, BoundingBox village, Face face, BlockPos end, int index, CulvertPlanner.Probe water,
            ToIntBiFunction<Integer, Integer> height, Predicate<List<RoadSegmentPlacement>> accept,
            int nearOffset, int farOffset) {
        var anchor = road.get(index).middlePos();
        if (!face.outside(anchor)) return road;
        int checked = 0;
        for (int offset = nearOffset; offset <= farOffset; offset++) {
            for (int sign = -1; sign <= 1; sign += 2) {
                int side = face.along(end) + offset * sign;
                if (!face.containsAlong(village, side)) continue;
                var bank = face.position(side, 0);
                if (Math.abs(bank.getX() - anchor.getX()) + Math.abs(bank.getZ() - anchor.getZ())
                        > MAX_ALTERNATE_LEAD) continue;
                var candidate = candidate(road, fromStart, width, village, face, side, index, water, height);
                if (candidate == null) continue;
                if (accept.test(candidate)) return candidate;
                if (++checked >= PROFILE_TRIES) return road;
            }
        }
        return road;
    }

    private static List<RoadSegmentPlacement> tryAlternateFaces(List<RoadSegmentPlacement> road, boolean fromStart,
            int width, BoundingBox village, Face original, BlockPos originalAnchor, CulvertPlanner.Probe water,
            ToIntBiFunction<Integer, Integer> height, Predicate<List<RoadSegmentPlacement>> accept) {
        int checked = 0;
        for (var face : faces(village)) {
            if (face.equals(original)) continue;
            int index = joinOnFace(road, fromStart, face, water);
            if (index < 0) continue;
            var anchor = road.get(index).middlePos();
            int projection = Math.clamp(face.along(anchor), face.min(village), face.max(village));
            for (int offset = 0; offset <= MAX_ALTERNATE_LEAD; offset += ALTERNATE_SAMPLE_STEP) {
                for (int sign = -1; sign <= (offset == 0 ? -1 : 1); sign += 2) {
                    int side = projection + offset * sign;
                    if (!face.containsAlong(village, side)) continue;
                    var bank = face.position(side, 0);
                    if (Math.abs(bank.getX() - anchor.getX()) + Math.abs(bank.getZ() - anchor.getZ()) > MAX_ALTERNATE_LEAD
                            || Math.abs(bank.getX() - originalAnchor.getX()) + Math.abs(bank.getZ() - originalAnchor.getZ())
                                > MAX_ALTERNATE_LEAD * 2) continue;
                    var candidate = candidate(road, fromStart, width, village, face, side, index, water, height);
                    if (candidate == null) continue;
                    if (accept.test(candidate)) return candidate;
                    if (++checked >= PROFILE_TRIES) return road;
                }
            }
        }
        return road;
    }

    static List<RoadSegmentPlacement> tryLowerEnd(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height,
            int lockedY, Predicate<List<RoadSegmentPlacement>> accept) {
        if (village == null || road.size() < 9) return road;
        var end = (fromStart ? road.getFirst() : road.getLast()).middlePos();
        if (entranceFace(village, end) == null) return road;
        var options = new ArrayList<LowerMouth>();
        for (var face : faces(village)) {
            int index = joinOnFace(road, fromStart, face, water);
            if (index < 0) continue;
            var anchor = road.get(index).middlePos();
            int projection = Math.clamp(face.along(anchor), face.min(village), face.max(village));
            for (int offset = 0; offset <= MAX_ALTERNATE_LEAD; offset += ALTERNATE_SAMPLE_STEP) {
                for (int sign = -1; sign <= (offset == 0 ? -1 : 1); sign += 2) {
                    int side = projection + offset * sign;
                    if (!face.containsAlong(village, side)) continue;
                    var point = face.position(side, 0);
                    int distance = Math.abs(point.getX() - anchor.getX()) + Math.abs(point.getZ() - anchor.getZ());
                    if (distance > MAX_ALTERNATE_LEAD || !dry(water.at(point.getX(), point.getZ()))) continue;
                    int groundY = height.applyAsInt(point.getX(), point.getZ());
                    if (groundY < lockedY) options.add(new LowerMouth(face, side, index, groundY, distance));
                }
            }
        }
        // 先比较实际旱地高度。控制全路线复算次数，同时留一个低口在邻面的机会。
        options.sort(Comparator.comparingInt(LowerMouth::height).thenComparingInt(LowerMouth::distance));
        var tried = new ArrayList<LowerMouth>(PROFILE_TRIES);
        for (var option : options) {
            if (tried.stream().anyMatch(m -> m.face().equals(option.face()) && Math.abs(m.side() - option.side()) < 8)) continue;
            var candidate = candidate(road, fromStart, width, village, option.face(), option.side(), option.join(), water, height);
            if (candidate == null) continue;
            if (accept.test(candidate)) return candidate;
            tried.add(option);
            if (tried.size() == PROFILE_TRIES) break;
        }
        return road;
    }

    private static Face entranceFace(BoundingBox village, BlockPos end) {
        // 候选从村庄包围盒贴面引出，接回原路时不能穿过村内建筑。
        return faces(village).stream().filter(face -> face.outside(end)
                && Math.abs((face.byX() ? end.getX() : end.getZ()) - face.edge()) <= LANDING_REACH)
                .findFirst().orElse(null);
    }

    private static List<Face> faces(BoundingBox village) {
        return List.of(new Face(true, village.minX() - 1, true),
                new Face(true, village.maxX() + 1, false), new Face(false, village.minZ() - 1, true),
                new Face(false, village.maxZ() + 1, false));
    }

    private static int joinOnFace(List<RoadSegmentPlacement> road, boolean fromStart, Face face, CulvertPlanner.Probe water) {
        int join = Math.min(road.size() / 3, MAX_ALTERNATE_LEAD);
        // 原路接入站与新入口同在村界外侧半平面，直连的中心线才不会经过村庄。
        for (int offset = Math.min(join, RADIUS); offset <= join; offset++) {
            int index = fromStart ? offset : road.size() - 1 - offset;
            var point = road.get(index).middlePos();
            if (face.outside(point) && dry(water.at(point.getX(), point.getZ()))) return index;
        }
        return -1;
    }

    private static List<RoadSegmentPlacement> candidate(List<RoadSegmentPlacement> road, boolean fromStart,
            int width, BoundingBox village, Face face, int side, int index, CulvertPlanner.Probe water,
            ToIntBiFunction<Integer, Integer> height) {
        var anchor = road.get(index).middlePos();
        if (!face.outside(anchor)) return null;
        var column = face.position(side, 0);
        if (!dry(water.at(column.getX(), column.getZ()))) return null;
        var bank = column.atY(height.applyAsInt(column.getX(), column.getZ()));
        var lead = clipBankLead(PathMetricsOps.rasterizeLocalRepair(List.of(bank, anchor), width), village, water);
        return lead.isEmpty() ? null : splice(road, fromStart, index, lead);
    }

    private static List<RoadSegmentPlacement> clipBankLead(List<RoadSegmentPlacement> stations, BoundingBox village,
            CulvertPlanner.Probe water) {
        // 中心线进入村庄即判失败。只裁边缘重叠的列，保留已有的包围盒保护口径。
        var lead = stations.stream()
                .map(station -> new RoadSegmentPlacement(station.middlePos(), station.positions().stream()
                        .filter(p -> !withinVillage(village, p)).toList())).toList();
        if (lead.size() < 2 || lead.getFirst().positions().stream().anyMatch(p -> !dry(water.at(p.getX(), p.getZ())))) {
            return List.of();
        }
        // 村界裁切仍用包围盒。检查实际栅格占地，避免转角时路缘切进村里。
        if (lead.stream().anyMatch(s -> s.positions().isEmpty() || withinVillage(village, s.middlePos()))) return List.of();
        return lead;
    }

    private static List<RoadSegmentPlacement> splice(List<RoadSegmentPlacement> road, boolean fromStart, int index,
            List<RoadSegmentPlacement> lead) {
        var candidate = new ArrayList<RoadSegmentPlacement>(road.size() + lead.size());
        if (fromStart) {
            candidate.addAll(lead.subList(0, lead.size() - 1));
            candidate.addAll(road.subList(index, road.size()));
        } else {
            candidate.addAll(road.subList(0, index + 1));
            candidate.addAll(lead.subList(0, lead.size() - 1).reversed());
        }
        return List.copyOf(candidate);
    }

    private static long columnKey(BlockPos pos) {
        return pos.getX() & 0xffffffffL | (long) pos.getZ() << 32;
    }

    private static boolean dry(CulvertPlanner.Water water) {
        return water.available() && !water.water();
    }

    private static boolean wet(CulvertPlanner.Probe water, BlockPos point) {
        return water.at(point.getX(), point.getZ()).water();
    }

    private static boolean withinVillage(BoundingBox village, BlockPos point) {
        return point.getX() >= village.minX() && point.getX() <= village.maxX()
                && point.getZ() >= village.minZ() && point.getZ() <= village.maxZ();
    }

    private record Face(boolean byX, int edge, boolean low) {
        int along(BlockPos point) { return byX ? point.getZ() : point.getX(); }
        int min(BoundingBox village) { return byX ? village.minZ() : village.minX(); }
        int max(BoundingBox village) { return byX ? village.maxZ() : village.maxX(); }
        boolean containsAlong(BoundingBox village, int side) { return side >= min(village) && side <= max(village); }
        boolean outside(BlockPos point) {
            int axis = byX ? point.getX() : point.getZ();
            return low ? axis <= edge : axis >= edge;
        }
        BlockPos position(int side, int y) { return byX ? new BlockPos(edge, y, side) : new BlockPos(side, y, edge); }
    }

    private record LowerMouth(Face face, int side, int join, int height, int distance) {}
}
