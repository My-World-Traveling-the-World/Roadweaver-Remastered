/* 文件职责：在高端山腰布置有限折返，按已采地形和弯道净空给出连续缓坡提案。 */
package net.shiroha233.roadweaver.planning.terrain;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.core.ProfileCandidateScope;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 为坡长严重不足的锁高端点提供候选。正式求坡仍按原始地形、结构锁和实际跨度决定能否使用。 */
public final class PinnedMountainDetour {
    public record Candidate(List<BlockPos> path, int first, int last, boolean elevated) {
        public Candidate(List<BlockPos> path, int first, int last) {
            this(path, first, last, false);
        }
        public List<BlockPos> changed() { return path.subList(first, last + 1); }
    }

    /** 同一轮候选共用精采缓存、路幅、挖填和桥面净空快照。 */
    public record Terrain(int radius, int width, Function<Collection<BlockPos>, Map<Long, AccurateHeightSample>> sample,
                          ToIntFunction<AccurateHeightSample> height, SurfaceGradeLimits limits, int bridgeDeckClearance) {
        /** 独立调用在准备地形时捕获净空，后续候选和精采缓存包装继续沿用该值。 */
        public Terrain(int radius, int width, Function<Collection<BlockPos>, Map<Long, AccurateHeightSample>> sample,
                ToIntFunction<AccurateHeightSample> height, SurfaceGradeLimits limits) {
            this(radius, width, sample, height, limits, ConfigService.routeSettings().bridgeDeckClearance());
        }
    }

    private final Terrain terrain;
    private final List<BlockPos> uphill;
    private final boolean reverse;
    private final int run, goal, radius, width;
    private final long missing;
    private final Axis axis;

    private PinnedMountainDetour(List<BlockPos> path, ProfileConflict conflict, Terrain terrain) {
        var samples = new MountainTerrainSamples(terrain.sample());
        this.terrain = new Terrain(terrain.radius(), terrain.width(), samples::sample, terrain.height(), terrain.limits(),
                terrain.bridgeDeckClearance());
        radius = terrain.radius();
        width = terrain.width();
        run = GradeCap.riseStations(GradeCap.current());
        goal = conflict.requiredMinY();
        missing = missingRun(conflict);
        reverse = conflict.station() == 0;
        uphill = reverse ? path.reversed() : path;
        axis = Axis.towards(uphill.getLast(), path.get(conflict.limitingStation()));
    }

    static long missingRun(ProfileConflict conflict) {
        return ((long) conflict.requiredMinY() - conflict.reachableMaxY()) * GradeCap.riseStations(GradeCap.current());
    }

    /** 先走紧凑折返。山体支撑不足、村界或实体阻挡时仍可在另一侧接回原路。 */
    public static boolean search(List<BlockPos> path, ProfileConflict conflict, Terrain terrain,
                                 Predicate<Candidate> accept) {
        if (!ProfileCandidateScope.hasRecoveryTime()) return false;
        var planner = new PinnedMountainDetour(path, conflict, terrain);
        if (planner.missing <= terrain.radius() || terrain.radius() <= 2 * planner.run
                || planner.axis.sign() == 0) return false;
        int limiter = planner.reverse ? path.size() - 1 - conflict.limitingStation() : conflict.limitingStation();
        if (planner.search(limiter, accept)) return true;
        // 山尖向四面陡降，等高线折返也可能无处支撑。仅在两端锁高的短窗口内试干谷桥。
        return limiter == 0 && planner.viaduct(accept);
    }

    private boolean viaduct(Predicate<Candidate> accept) {
        var settings = ConfigService.routeSettings();
        if (!settings.bridgeEnabled() || settings.bridgeUseBuoysInstead()) return false;
        return MountainViaduct.search(uphill.getLast().atY(goal), uphill.getFirst(), run, terrain, line -> {
            if (!fits(line) || !MountainApproachProfile.dryApproach(line, terrain)) return false;
            var path = reverse ? line : line.reversed();
            return accept.test(new Candidate(path, 0, path.size() - 1, true));
        });
    }

    private boolean search(int limiter, Predicate<Candidate> accept) {
        int usable = radius - 2 * run;
        int pairs = (int) Math.clamp(Math.ceil((double) missing / (2 * usable)), 1, 3);
        var original = new MountainCrossing.Approach(uphill, uphill.size());
        if (axis.forward(uphill.get(limiter)) < radius) {
            for (int side : axis.sides()) {
                if (attempt(original, switchback(limiter, pairs, side), accept)) return true;
            }
        }
        if (missing <= 6L * usable) {
            if (attempt(original, compact(pairs), accept)) return true;
            for (int side : axis.sides()) {
                if (attempt(original, outside(2 * pairs + 2, side), accept)) return true;
            }
        }
        var crossings = MountainCrossing.approaches(uphill, limiter, terrain);
        // 平行路腿之间留出双侧洞壁和隔离带，弯心前后各留一个缓坡窗口。
        int pitch = Math.max(width + 5, 2 * (run - 1));
        int maxLegs = 2 * (3 * radius / (4 * pitch));
        if (maxLegs < 2) return false;
        int legs = (int) Math.clamp(2 * Math.ceil((double) missing / (2 * usable)), 2, maxLegs);
        for (int side : axis.sides()) {
            if (tryApproaches(longFold(legs, pitch, side), crossings, accept)) return true;
        }
        if (!crossings.isEmpty()) {
            for (int side : axis.sides()) {
                if (tryApproaches(turnAtEntrance(legs, side), crossings, accept)) return true;
            }
        }
        // 低谷远在山腰窗口外时，原来的等长折返可能把最后一条路腿压在陡坎上。
        // 先前的走法都失败后才尝试圆内长短不一的折返，沿用同一批地形和整路验收。
        if (legs >= 4 && axis.forward(uphill.get(limiter)) >= radius) {
            for (int side : axis.sides()) {
                if (attempt(original, hillsideFold(limiter, legs, pitch, side), accept)) return true;
            }
        }
        return false;
    }

    private boolean tryApproaches(Fold fold, List<MountainCrossing.Approach> approaches, Predicate<Candidate> accept) {
        if (fold == null) return false;
        for (var approach : approaches) if (attempt(approach, fold, accept)) return true;
        return attempt(new MountainCrossing.Approach(uphill, uphill.size()), fold, accept);
    }

    /** 控制点从山脚一侧的接缝排列到高端。桥头变动只会改变接缝之前的站数。 */
    private record Fold(int join, List<BlockPos> controls) {}

    /** 两端正对陡壁时用两侧山腰分摊坡长。各路腿沿等高线横穿，回头弯之间留出两侧洞壁。 */
    private Fold switchback(int start, int turns, int side) {
        var low = uphill.get(start);
        int distance = axis.forward(low);
        int pitch = Math.max(width + 5, run);
        int reach = radius - Math.max(width, run);
        if (distance < turns * pitch || Math.abs(axis.lateral(low)) >= reach) return null;
        var controls = new ArrayList<BlockPos>();
        controls.add(axis.end());
        int lateral = side * reach;
        for (int turn = 0; turn < turns; turn++) {
            controls.add(axis.point(turn * pitch, lateral));
            controls.add(axis.point((turn + 1) * pitch, lateral));
            lateral = -lateral;
        }
        if (distance > turns * pitch) controls.add(axis.point(turns * pitch, axis.lateral(low)));
        controls.add(low);
        return fits(controls) ? new Fold(start, controls.reversed()) : null;
    }

    private boolean attempt(MountainCrossing.Approach approach, Fold fold, Predicate<Candidate> accept) {
        if (!ProfileCandidateScope.hasRecoveryTime()) return false;
        if (fold == null) {
            traceAttempt("fold_unavailable", -1, -1);
            return false;
        }
        TaskFailures.throwIfInterrupted();
        int start = fold.join() + approach.line().size() - uphill.size();
        if (start < 0 || !approach.line().get(start).equals(uphill.get(fold.join()))) {
            traceAttempt("join_mismatch", fold.join(), start);
            return false;
        }
        var line = new ArrayList<>(approach.line().subList(0, start));
        line.addAll(PathPostProcessor.densifyStationGaps(fold.controls(), 1));
        var proposal = MountainApproachProfile.solve(line, start, run, goal, terrain);
        if (proposal == null) {
            traceAttempt("profile_unavailable", fold.join(), start);
            return false;
        }
        int first = Math.min(approach.first(), start), last = proposal.size() - 1;
        var candidate = reverse ? new Candidate(proposal.reversed(), 0, last - first)
                : new Candidate(proposal, first, last);
        boolean accepted = accept.test(candidate);
        traceAttempt(accepted ? "accepted" : "full_route_rejected", fold.join(), start);
        return accepted;
    }

    private int join(int distance) {
        int start = uphill.size() - 1;
        while (start > 0 && axis.forward(uphill.get(start)) < distance) start--;
        return start;
    }

    /** 近端有横向空间时沿用短折返，在最后一个弯后正对端点。 */
    private Fold compact(int pairs) {
        int halfPitch = radius / (2 * pairs + 3);
        if (halfPitch < width + 2) return null;
        int start = join((2 * pairs + 1) * halfPitch);
        var join = uphill.get(start);
        int lateral = axis.lateral(join);
        if (Math.abs(lateral) >= radius || axis.forward(join) > radius) return null;
        int side = axis.side() == 0 ? (lateral < 0 ? -1 : 1) : axis.side();
        var controls = new ArrayList<BlockPos>();
        controls.add(join);
        for (int leg = 0; leg < 2 * pairs; leg++) {
            int forward = (2 * pairs - 1 - 2 * leg) * halfPitch;
            controls.add(axis.point(forward, lateral));
            lateral = leg == 2 * pairs - 1 ? 0 : side * (leg % 2 == 0 ? radius : 2 * run);
            controls.add(axis.point(forward, lateral));
        }
        controls.add(axis.end());
        return fits(controls) ? new Fold(start, controls) : null;
    }

    /** 村口后方没有转弯余地时，所有回头弯都留在山脚一侧，末段沿村界接入。 */
    private Fold outside(int legs, int side) {
        int pitch = (radius - run - 1) / legs;
        if (pitch < width + 4) return null;
        int setback = pitch / 2;
        int start = join(radius);
        var controls = new ArrayList<BlockPos>();
        controls.add(uphill.get(start));
        int lateral = axis.lateral(uphill.get(start));
        int inner = pitch - 2;
        int reach = radius / 2 - inner;
        for (int i = 0; i < legs - 1; i++) {
            int forward = (legs - i) * pitch + setback;
            controls.add(axis.point(forward, lateral));
            // 靠近端点的一侧逐步收窄，另一侧把坡长留给村外的最后一段直路。
            int extent = reach;
            if (i == 0) extent = radius * 3 / 4;
            else if (i == legs - 4) extent -= setback;
            else if (i == legs - 2) extent = inner;
            lateral = (i % 2 == 0 ? side : -side) * extent;
            controls.add(axis.point(forward, lateral));
        }
        // 最后一个回头弯先退离村界，避开沿村界离开的既有道路，再斜接到村口直段。
        int outer = pitch + 2 * setback;
        controls.add(axis.point(pitch + setback, lateral));
        controls.add(axis.point(pitch + setback, -side * radius / 2));
        controls.add(axis.point(outer, -side * (radius / 2 + 2 * run)));
        controls.add(axis.point(outer, -side * radius * 7 / 8));
        controls.add(axis.point(inner, -side * radius * 7 / 8));
        controls.add(axis.point(inner, -side * radius * 2 / 3));
        controls.add(axis.point(0, -side * radius / 4));
        controls.add(axis.end());
        return fits(controls) ? new Fold(start, controls) : null;
    }

    /** 单侧山壁足够深时尽量向山内借坡长，反侧只跨出一个坡窗。 */
    private Fold longFold(int legs, int pitch, int side) {
        var controls = new ArrayList<BlockPos>();
        controls.add(axis.end());
        return foldBack(controls, legs, pitch, 0, side * (radius + 1), -side * run, false);
    }

    /** 沿圆窗的弦铺设平行路腿。高端留两条路腿的纵深，第一回头弯留在同侧山腰。 */
    private Fold hillsideFold(int limiter, int legs, int pitch, int side) {
        int entrance = -2 * pitch;
        int middle = entrance + legs * pitch / 2;
        int lateral = -side * (radius / 4);
        int last = entrance + legs * pitch;
        int link = join(last);
        var landing = uphill.get(link);
        var center = axis.point(middle, lateral);
        if (link <= limiter || axis.forward(landing) != last
                || Bounds.horizontalDistanceSquared(landing.getX(), landing.getZ(), center.getX(), center.getZ())
                > (long) radius * radius) {
            if (LocalSearchTrace.enabled()) {
                AccurateGradeRepairPlanner.LOGGER.info("【山腰折返几何复核】 [ROAD-MOUNTAIN-PROFILE] result=outside_window join={} limiter={} forward={} expected={} radius={}",
                        landing, limiter, axis.forward(landing), last, radius);
            }
            return null;
        }

        var bends = new ArrayList<BlockPos>();
        bends.add(axis.point(entrance, 0));
        for (int i = 0; i < legs; i++) {
            int forward = entrance + i * pitch;
            // 弯道两端必须同时在圆里，取离圆心较远一端的半弦长。
            int offset = Math.max(Math.abs(forward - middle), Math.abs(forward + pitch - middle));
            int reach = (int) Math.sqrt((long) radius * radius - (long) offset * offset);
            int turn = i == 1 ? side * pitch : lateral + (i % 2 == 0 ? side : -side) * reach;
            bends.add(axis.point(forward, turn));
            bends.add(axis.point(forward + pitch, turn));
        }
        if (!bends.getLast().equals(landing)) bends.add(landing);
        // 山脚附近的旧折返常会争用同一列。接回限制站，远距离时只重排相邻走廊。
        int start = Math.max(limiter, ProfileSurfaceRepair.circleContextBoundary(uphill, link, landing, 3 * radius, -1));
        if (start < link) bends.add(uphill.get(start));

        var controls = new ArrayList<BlockPos>();
        controls.add(axis.end());
        // 在一个路宽内向选中的山侧偏一列再接回，给端点正前方的低地留出绕行机会。
        if (width >= 3) {
            controls.add(axis.point(-width / 2, side));
            controls.add(axis.point(-width, 0));
        }
        for (int i = 0; i + 1 < bends.size(); i++) {
            var corner = bends.get(i);
            var previous = i == 0 ? controls.getLast() : bends.get(i - 1);
            trimBend(controls, corner, previous);
            trimBend(controls, corner, bends.get(i + 1));
        }
        controls.add(bends.getLast());
        return new Fold(start, controls.reversed());
    }

    private static void traceAttempt(String result, int join, int start) {
        if (LocalSearchTrace.enabled()) {
            AccurateGradeRepairPlanner.LOGGER.info("【山腰折返候选结果】 [ROAD-MOUNTAIN-PROFILE] result={} join={} start={}",
                    result, join, start);
        }
    }

    /** 转角两边各退半个路宽。短边最多退一半，避免相邻弯心互换先后。 */
    private void trimBend(List<BlockPos> controls, BlockPos corner, BlockPos toward) {
        int dx = toward.getX() - corner.getX(), dz = toward.getZ() - corner.getZ();
        int distance = Math.max(Math.abs(dx), Math.abs(dz));
        if (distance == 0) return;
        double fraction = Math.min(0.5D, (double) ((width + 1) / 2) / distance);
        var point = corner.offset((int) Math.round(dx * fraction), 0, (int) Math.round(dz * fraction));
        if (!controls.getLast().equals(point)) controls.add(point);
    }

    /** 村口正对陡坎时先在村外引出一段平缓的回头弯，再进入山腰。 */
    private Fold turnAtEntrance(int legs, int side) {
        int pitch = Math.max(width + 4, radius / 8 - 1);
        int approach = radius / 4;
        int turn = pitch - 2;
        var controls = new ArrayList<BlockPos>();
        controls.add(axis.end());
        controls.add(axis.point(0, -side * run));
        controls.add(axis.point(-approach, -side * run));
        controls.add(axis.point(-approach, -side * 3 * run));
        controls.add(axis.point(turn, -side * 3 * run));
        int count = Math.max(2, legs - 2);
        return foldBack(controls, count, pitch, turn, side * (radius - radius / 8), -side * 6 * run, true);
    }

    private Fold foldBack(List<BlockPos> controls, int legs, int pitch, int turn, int far, int near,
                          boolean straighten) {
        for (int i = 0; i < legs; i++) {
            int lateral = i % 2 == 0 ? far : near;
            controls.add(axis.point(turn + i * pitch, lateral));
            controls.add(axis.point(turn + (i + 1) * pitch, lateral));
        }
        int start = join(turn + legs * pitch);
        var link = uphill.get(start);
        if (axis.forward(link) != turn + legs * pitch) return null;
        if (axis.lateral(link) != near) controls.add(link);
        if (!fits(controls)) return null;
        if (straighten) {
            // 改桥后的山脚旧线可能仍在折回，比较一条直接接入下方原线的引道。
            start = Math.max(1, start - 2 * (radius - pitch));
            controls.add(uphill.get(start));
        }
        return new Fold(start, controls.reversed());
    }

    private boolean fits(List<BlockPos> controls) {
        var box = Bounds.around(controls, 0, 1);
        int x = box.minX() + (box.maxX() - box.minX()) / 2;
        int z = box.minZ() + (box.maxZ() - box.minZ()) / 2;
        return controls.stream().allMatch(p -> Bounds.horizontalDistanceSquared(p.getX(), p.getZ(), x, z)
                <= (long) radius * radius);
    }

    /** 沿主坡轴计正向距离，左右两个侧向均有机会成为山体内侧。 */
    private record Axis(BlockPos end, boolean alongX, int sign, int side) {
        static Axis towards(BlockPos end, BlockPos low) {
            int dx = low.getX() - end.getX(), dz = low.getZ() - end.getZ();
            boolean x = Math.abs(dx) >= Math.abs(dz);
            return new Axis(end, x, Integer.signum(x ? dx : dz), Integer.signum(x ? dz : dx));
        }

        int[] sides() { return side > 0 ? new int[]{-1, 1} : new int[]{1, -1}; }
        int forward(BlockPos p) { return sign * (alongX ? p.getX() - end.getX() : p.getZ() - end.getZ()); }
        int lateral(BlockPos p) { return alongX ? p.getZ() - end.getZ() : p.getX() - end.getX(); }
        BlockPos point(int forward, int lateral) {
            return alongX ? end.offset(sign * forward, 0, lateral) : end.offset(lateral, 0, sign * forward);
        }
    }
}
