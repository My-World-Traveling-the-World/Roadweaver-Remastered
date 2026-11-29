/* 文件职责：真实纵断面拒绝后，复核同端点的地表候选。 */
package net.shiroha233.roadweaver.pathlogic.core;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntBiFunction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.pathlogic.bridge.CulvertPlanner;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;

/** 在道路落盘前复算替代线；冲突见证对应的是当次站序，不能只把两个索引交给别的路线。 */
final class RoadProfileRecovery {
    record Profile(List<RoadSegmentPlacement> segments, List<RoadSpan> spans, List<Integer> heights) {}

    @FunctionalInterface
    interface Search {
        void tryAround(List<BlockPos> line, int station, ProfileConflict conflict, Predicate<List<BlockPos>> test);
    }

    private RoadProfileRecovery() {}

    static Profile solve(List<RoadSegmentPlacement> segments, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles, Search search) {
        return solve(segments, width, profiles, (line, accept) -> {}, search);
    }

    @FunctionalInterface
    interface LandingSearch {
        void tryCandidates(List<RoadSegmentPlacement> line,
                           java.util.function.Predicate<List<RoadSegmentPlacement>> accept);
    }

    static Profile solve(List<RoadSegmentPlacement> segments, int width,
            Function<List<RoadSegmentPlacement>, Profile> profiles,
            LandingSearch landing, Search search) {
        try {
            return profiles.apply(segments);
        } catch (ProfileConflict.Rejected failure) {
            var conflict = failure.conflict();
            // 只有锁高冲突时才补采村口；换入口后重新判跨度及纵断面，不能搬用原路线的高度。
            if (conflict.reason() == ProfileConflict.Reason.LOCKED_HEIGHT) {
                var result = new AtomicReference<Profile>();
                landing.tryCandidates(segments, candidate -> {
                    try {
                        result.set(profiles.apply(candidate));
                        return true;
                    } catch (ProfileConflict.Rejected refused) {
                        Road.LOGGER.debug("【替代旱岸入口未通过纵断面】 原因={}", refused.conflict());
                        return false;
                    }
                });
                if (result.get() != null) return result.get();
            }
            var line = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
            int station = repairStation(conflict, line.size());
            if (station < 0) throw failure;
            Road.LOGGER.info("【纵断面冲突进入地表绕行】 拒绝站={} 限制站={} 修复中心={} 所需高度={} 可达高度={} 类型={}",
                    line.get(conflict.station()), line.get(conflict.limitingStation()), line.get(station),
                    conflict.requiredMinY(), conflict.reachableMaxY(), conflict.reason());
            var accepted = new AtomicReference<Profile>();
            search.tryAround(line, station, conflict, candidate -> {
                // 两端接入位置固定；沿用正式栅格化规则，让坡度 DP 按实际施工站距重新求解。
                if (!sameColumn(line.getFirst(), candidate.getFirst()) || !sameColumn(line.getLast(), candidate.getLast())) return false;
                var rebuilt = PathMetricsOps.rasterizeLocalRepair(candidate, width);
                if (rebuilt.isEmpty() || sameGeometry(segments, rebuilt)) return false;
                try {
                    accepted.set(profiles.apply(rebuilt));
                    return true;
                } catch (ProfileConflict.Rejected nextConflict) {
                    Road.LOGGER.info("【地表绕行仍未通过纵断面】 原因={}", nextConflict.conflict());
                    return false;
                }
            });
            if (accepted.get() != null) return accepted.get();
            // 留下能在原粗线路上重定位的坐标，下一轮只精采确知失败的局部。
            throw new ProfileConflict.Rejected(conflict.atRepairCenter(line.get(station)));
        }
    }

    /** 河岸延伸重新求解；干谷只分类最终路面，不能再钉回原始陡岸。 */
    static Profile finish(Profile initial,
            Function<List<RoadSpan>, List<RoadSpan>> extendRiverBanks,
            Function<List<RoadSpan>, Profile> solve,
            Function<Profile, List<RoadSpan>> classifyDry) {
        var current = initial;
        for (int pass = 0; pass < 3; pass++) {
            var extended = extendRiverBanks.apply(current.spans());
            if (extended.equals(current.spans())) break;
            current = solve.apply(extended);
        }
        // 干谷来自最终路面与最低占地的差值；重新求桥弦会覆盖已经合法的缓坡。
        return new Profile(current.segments(), classifyDry.apply(current), current.heights());
    }

    static int repairStation(ProfileConflict conflict, int size) {
        int station = conflict.station(), limiter = conflict.limitingStation();
        if (station < 0 || station >= size || limiter < 0 || limiter >= size) return -1;
        // 固定入口本身不可搬；优先绕过限制它的低洼点。挖方卡在独立山体时改绕该山体。
        return switch (conflict.reason()) {
            case LOCKED_HEIGHT -> limiter > 0 && limiter < size - 1 ? limiter : (station + limiter) / 2;
            case CUT_BUDGET, SLOPE_WINDOW -> station;
            case COVER, NO_FEASIBLE_PROFILE -> -1;
        };
    }

    private static boolean sameGeometry(List<RoadSegmentPlacement> a, List<RoadSegmentPlacement> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!sameColumn(a.get(i).middlePos(), b.get(i).middlePos())) return false;
        }
        return true;
    }

    private static boolean sameColumn(BlockPos a, BlockPos b) {
        return a.getX() == b.getX() && a.getZ() == b.getZ();
    }
}

/** 在落水的村庄边界附近找旱岸，只替换能接回原路的端部。 */
final class VillageDryApproach {
    private static final int RADIUS = 24;
    private static final int LANDING_REACH = 2;
    // 换侧只替换有限的端部，避免村庄另一面的旱口把整条路线拖入重新规划。
    private static final int MAX_ALTERNATE_LEAD = 192;
    private static final int ALTERNATE_SAMPLE_STEP = 4;

    private VillageDryApproach() {}

    static List<RoadSegmentPlacement> tryEnd(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height) {
        return tryEnd(road, fromStart, width, village, water, height, candidate -> true);
    }

    static List<RoadSegmentPlacement> tryEnd(List<RoadSegmentPlacement> road, boolean fromStart, int width,
            BoundingBox village, CulvertPlanner.Probe water, ToIntBiFunction<Integer, Integer> height,
            java.util.function.Predicate<List<RoadSegmentPlacement>> accept) {
        if (village == null || road.size() < 9) return road;
        BlockPos end = (fromStart ? road.getFirst() : road.getLast()).middlePos();
        if (!water.at(end.getX(), end.getZ()).water()) return road;
        int x = end.getX(), z = end.getZ();
        // 只沿已经选中的这一侧找岸，不穿进村庄或凭空跳到包围盒另一边。
        boolean byX = x < village.minX() || x > village.maxX();
        if (!byX && z >= village.minZ() && z <= village.maxZ()) return road;
        int edge = byX ? (x < village.minX() ? village.minX() - 1 : village.maxX() + 1)
                : (z < village.minZ() ? village.minZ() - 1 : village.maxZ() + 1);
        if (Math.abs((byX ? x : z) - edge) > LANDING_REACH) return road;

        var original = new Face(byX, edge, byX ? x < village.minX() : z < village.minZ());
        int join = Math.min(road.size() / 3, RADIUS);
        int index = fromStart ? join : road.size() - 1 - join;
        var anchor = road.get(index).middlePos();
        int checked = 0;
        for (int offset = 1; offset <= RADIUS; offset++) {
            for (int sign = -1; sign <= 1 && checked < 4; sign += 2) {
                int side = original.along(end) + offset * sign;
                if (!original.containsAlong(village, side)) continue;
                var candidate = candidate(road, fromStart, width, village, original, side, index, water, height);
                if (candidate == null) continue;
                if (accept.test(candidate)) return candidate;
                checked++;
            }
            if (checked >= 4) break;
        }
        return tryAlternateFaces(road, fromStart, width, village, original, anchor, water, height, accept);
    }

    private static List<RoadSegmentPlacement> tryAlternateFaces(List<RoadSegmentPlacement> road, boolean fromStart,
            int width, BoundingBox village, Face original, BlockPos originalAnchor, CulvertPlanner.Probe water,
            ToIntBiFunction<Integer, Integer> height, java.util.function.Predicate<List<RoadSegmentPlacement>> accept) {
        var faces = List.of(new Face(true, village.minX() - 1, true),
                new Face(true, village.maxX() + 1, false), new Face(false, village.minZ() - 1, true),
                new Face(false, village.maxZ() + 1, false));
        int checked = 0;
        for (var face : faces) {
            if (face.equals(original)) continue;
            int join = Math.min(road.size() / 3, MAX_ALTERNATE_LEAD);
            int index = -1;
            // 接回原路的站也要位于新入口的外侧半平面，直连途中才能避开村庄包围盒。
            for (int offset = Math.min(join, RADIUS); offset <= join; offset++) {
                int i = fromStart ? offset : road.size() - 1 - offset;
                var point = road.get(i).middlePos();
                if (face.outside(point) && dry(water.at(point.getX(), point.getZ()))) { index = i; break; }
            }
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
                    if (++checked >= 4) return road;
                }
            }
        }
        return road;
    }

    private static List<RoadSegmentPlacement> candidate(List<RoadSegmentPlacement> road, boolean fromStart,
            int width, BoundingBox village, Face face, int side, int index, CulvertPlanner.Probe water,
            ToIntBiFunction<Integer, Integer> height) {
        var anchor = road.get(index).middlePos();
        if (!face.outside(anchor)) return null;
        var column = face.position(side, 0);
        if (!dry(water.at(column.getX(), column.getZ()))) return null;
        var bank = column.atY(height.applyAsInt(column.getX(), column.getZ()));
        var lead = PathMetricsOps.rasterizeLocalRepair(List.of(bank, anchor), width).stream()
                .map(station -> new RoadSegmentPlacement(station.middlePos(), station.positions().stream()
                        .filter(p -> !withinVillage(village, p)).toList())).toList();
        if (lead.size() < 2 || lead.getFirst().positions().stream().anyMatch(p -> !dry(water.at(p.getX(), p.getZ())))) {
            return null;
        }
        // 村界裁切仍用包围盒。检查实际栅格占地，避免转角时路缘切进村里。
        if (lead.stream().anyMatch(s -> s.positions().isEmpty() || withinVillage(village, s.middlePos()))) return null;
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

    private static boolean dry(CulvertPlanner.Water water) {
        return water.available() && !water.water();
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
}
