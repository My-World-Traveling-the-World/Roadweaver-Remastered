/* 文件职责：在高端山腰布置有限折返，按已采地形和弯道净空给出连续缓坡提案。 */
package net.shiroha233.roadweaver.planning.terrain;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 只为远距离锁高缺口提供候选。正式求坡仍按原始地形、结构锁和实际跨度决定能否使用。 */
public final class PinnedMountainDetour {
    public record Candidate(List<BlockPos> path, int first, int last) {
        List<BlockPos> changed() { return path.subList(first, last + 1); }
    }

    private PinnedMountainDetour() {}

    /** 从山脚向高端统一展开。折返占用半径内的横向空间，行程随缺少的坡长增长。 */
    public static Candidate propose(List<BlockPos> path, ProfileConflict conflict, int radius, int width,
            Function<Collection<BlockPos>, Map<Long, AccurateHeightSample>> sample,
            ToIntFunction<AccurateHeightSample> height, SurfaceGradeLimits limits) {
        boolean reverse = conflict.station() == 0;
        var uphill = reverse ? path.reversed() : path;
        var end = uphill.getLast();
        var low = path.get(conflict.limitingStation());
        int dx = low.getX() - end.getX(), dz = low.getZ() - end.getZ();
        boolean alongX = Math.abs(dx) >= Math.abs(dz);
        int axis = Integer.signum(alongX ? dx : dz);
        int side = Integer.signum(alongX ? dz : dx);
        int run = GradeCap.riseStations(GradeCap.current());
        long missing = ((long) conflict.requiredMinY() - conflict.reachableMaxY()) * run;
        if (missing <= radius || radius <= 2 * run || axis == 0) return null;
        int pairs = (int) Math.clamp(Math.ceil((double) missing / (2 * (radius - 2 * run))), 1, 3);
        // 相邻路腿之间留出完整洞壳与转弯平台，接入端再多留一个间距。
        int halfPitch = radius / (2 * pairs + 3);
        if (halfPitch < width + 2) return null;
        int start = uphill.size() - 1;
        int setback = (2 * pairs + 1) * halfPitch;
        while (start > 0 && axis * offset(uphill.get(start), end, alongX) < setback) start--;
        if (start == 0) return null;
        var join = uphill.get(start);
        int entry = offset(join, end, !alongX);
        if (side == 0) side = entry < 0 ? -1 : 1;
        if (Math.abs(entry) >= radius || Math.abs(offset(join, end, alongX)) > radius) return null;
        var controls = new ArrayList<BlockPos>();
        controls.add(join);
        int lateral = entry;
        for (int leg = 0; leg < 2 * pairs; leg++) {
            int forward = (2 * pairs - 1 - 2 * leg) * halfPitch * axis;
            controls.add(point(end, alongX, forward, lateral));
            lateral = leg == 2 * pairs - 1 ? 0 : side * (leg % 2 == 0 ? radius : 2 * run);
            controls.add(point(end, alongX, forward, lateral));
        }
        controls.add(end);
        var line = new ArrayList<>(uphill.subList(0, start));
        line.addAll(PathPostProcessor.densifyStationGaps(controls, 1));
        var samples = sample.apply(footprint(line, width / 2));
        var proposal = climb(line, start, width, run, conflict.requiredMinY(), samples, height, limits);
        if (proposal == null) return null;
        int last = proposal.size() - 1;
        return reverse ? new Candidate(proposal.reversed(), 0, last - start) : new Candidate(proposal, start, last);
    }

    /** 弯道两侧都可能成为内侧路肩，同一列只向精采缓存请求一次。 */
    private static Collection<BlockPos> footprint(List<BlockPos> line, int half) {
        var columns = new Long2ObjectOpenHashMap<BlockPos>();
        for (var p : line) {
            TaskFailures.throwIfInterrupted();
            for (int x = p.getX() - half; x <= p.getX() + half; x++) {
                for (int z = p.getZ() - half; z <= p.getZ() + half; z++) {
                    long key = AccurateHeightSample.key(x, z);
                    if (!columns.containsKey(key)) columns.put(key, new BlockPos(x, 0, z));
                }
            }
        }
        return columns.values();
    }

    private static int offset(BlockPos p, BlockPos end, boolean x) {
        return x ? p.getX() - end.getX() : p.getZ() - end.getZ();
    }

    private static BlockPos point(BlockPos end, boolean alongX, int forward, int lateral) {
        return alongX ? end.offset(forward, 0, lateral) : end.offset(lateral, 0, forward);
    }

    /** 先从高端向下消除反坡，再向上限制爬升。弯内侧共享铺面，整段弯心只升一格。 */
    private static List<BlockPos> climb(List<BlockPos> line, int start, int width, int run, int goal,
            Map<Long, AccurateHeightSample> samples, ToIntFunction<AccurateHeightSample> height, SurfaceGradeLimits limits) {
        int n = line.size();
        int[] upper = new int[n];
        int[] ground = new int[n];
        int[] shoulder = new int[n];
        int half = width / 2;
        int cover = limits.tunnelCoreOverburden();
        for (int i = 0; i < n; i++) {
            if ((i & 63) == 0) TaskFailures.throwIfInterrupted();
            var center = line.get(i);
            int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
            for (int x = -half; x <= half; x++) {
                for (int z = -half; z <= half; z++) {
                    var column = samples.get(AccurateHeightSample.key(center.getX() + x, center.getZ() + z));
                    if (column == null || column.worldSurfaceWg() > column.oceanFloorWg()) return null;
                    int y = height.applyAsInt(column);
                    if (x == 0 && z == 0) ground[i] = y;
                    min = Math.min(min, y);
                    max = Math.max(max, y);
                }
            }
            // 给铺面插值预留一格，最终仍按施工列逐一复核。
            upper[i] = Math.min(ground[i] + limits.mountainFill(), min + 4);
            shoulder[i] = max;
        }
        upper[0] = ground[0];
        upper[n - 1] = goal;
        int[] from = new int[n];
        for (int i = 1; i < n; i++) from[i] = Math.max(0, i - run);
        int bend = 2 * half;
        for (int i = start; i < n - 1; i++) {
            var a = line.get(i - 1);
            var b = line.get(i);
            var c = line.get(i + 1);
            if ((a.getX() - b.getX()) * (c.getX() - b.getX()) + (a.getZ() - b.getZ()) * (c.getZ() - b.getZ()) != 0) continue;
            for (int j = i; j <= Math.min(i + bend, n - 1); j++) from[j] = Math.min(from[j], Math.max(0, i - bend));
        }
        for (int i = n - 2; i > 0; i--) from[i] = Math.min(from[i], from[i + 1]);
        // 深切路肩需要把洞顶压进山体。只在新增洞身改变支撑上界时再传播一次。
        boolean changed;
        do {
            TaskFailures.throwIfInterrupted();
            changed = false;
            for (int i = n - 2; i >= 0; i--) upper[i] = Math.min(upper[i], upper[i + 1]);
            for (int i = 1; i < n; i++) {
                upper[i] = Math.min(upper[i], upper[from[i]] + 1);
                if (shoulder[i] - upper[i] > RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH
                        && upper[i] > ground[i] - cover) {
                    upper[i] = ground[i] - cover;
                    changed = true;
                }
            }
        } while (changed);
        if (upper[n - 1] != goal || upper[0] != ground[0]) return null;
        var result = new ArrayList<BlockPos>(n);
        for (int i = 0; i < n; i++) result.add(line.get(i).atY(upper[i]));
        return List.copyOf(result);
    }
}
