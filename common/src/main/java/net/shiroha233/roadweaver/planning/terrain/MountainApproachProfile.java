/* 文件职责：按山路全幅精采、谷底和弯道共享铺面拟定折返接坡的站高。 */
package net.shiroha233.roadweaver.planning.terrain;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.util.TaskFailures;

final class MountainApproachProfile {
    private MountainApproachProfile() {}

    /** 只补干地临空段。缺列、水体、深切交回其他候选，桥下净空由施工断面复核。 */
    static boolean dryApproach(List<BlockPos> line, PinnedMountainDetour.Terrain terrain) {
        TaskFailures.throwIfInterrupted();
        var sections = PathPostProcessor.rasterizeStations(line, terrain.width());
        var samples = terrain.sample().apply(sections.stream().flatMap(s -> s.positions().stream()).toList());
        boolean elevated = false;
        for (var section : sections) {
            int deck = section.middlePos().getY();
            for (var column : section.positions()) {
                var sample = samples.get(AccurateHeightSample.key(column.getX(), column.getZ()));
                if (sample == null || sample.worldSurfaceWg() > sample.oceanFloorWg()) return false;
                int cut = terrain.height().applyAsInt(sample) - deck;
                if (cut > RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH) return false;
                if (-cut > RoadConstructionSafety.MAX_LOCAL_CENTER_GRADE_DEPTH) elevated = true;
            }
        }
        return elevated;
    }

    private record Bounds(int[] upper, int[] ground, int[] shoulder) {
        Bounds(int[] ground) {
            this(new int[ground.length], ground, new int[ground.length]);
        }

        void land(int station, int min, int max, int fill) {
            // 铺面插值可能比中心再高一格，给路肩填方留出这一格。
            upper[station] = Math.min(ground[station] + fill,
                    min + RoadConstructionSafety.crossSectionFillLimit(0, 0) - 1);
            shoulder[station] = max;
        }
    }

    /** 站序由低端通向高端。路面先下谷再上山时，两端分别从谷底接坡。 */
    static List<BlockPos> solve(List<BlockPos> line, int start, int run, int goal,
            PinnedMountainDetour.Terrain terrain) {
        int n = line.size(), half = terrain.width() / 2;
        int[] from = new int[n], to = new int[n];
        for (int i = 0; i < n; i++) {
            from[i] = Math.max(0, i - run);
            to[i] = Math.min(n - 1, i + run);
        }
        limitTurns(line, start, 2 * half, from, to);
        // 方窗为弯内共享铺面预留余量。接不上时按实际铺面复算，避免斜路外的陡坎压低可达高度。
        var options = approachBounds(line, start, terrain);
        for (int trial = 0; trial < options.size(); trial++) {
            var bounds = options.get(trial);
            boolean connected = connect(bounds, goal, from, to, terrain.limits().tunnelCoreOverburden());
            if (LocalSearchTrace.enabled()) {
                AccurateGradeRepairPlanner.LOGGER.info("【山腰接坡高度复核】 [ROAD-MOUNTAIN-PROFILE] result={} support={} stations={} join={} end={} requiredY={}/{} reachedY={}/{}",
                        connected ? "proposed" : "grade_shortfall", trial == 0 ? "window" : "pavement",
                        n, line.get(start), line.getLast(), bounds.ground[0], goal, bounds.upper[0], bounds.upper[n - 1]);
            }
            if (!connected) continue;
            var result = new ArrayList<BlockPos>(n);
            for (int i = 0; i < n; i++) result.add(line.get(i).atY(bounds.upper[i]));
            return List.copyOf(result);
        }
        return null;
    }

    /** 方窗和铺面共用中心地形与水位，分别保存会被接坡求解修改的高程上界。 */
    private static List<Bounds> approachBounds(List<BlockPos> line, int start, PinnedMountainDetour.Terrain terrain) {
        int n = line.size(), half = terrain.width() / 2;
        var samples = terrain.sample().apply(footprint(line, half));
        var stations = PathPostProcessor.rasterizeStations(line, terrain.width());
        var columns = new LongOpenHashSet();
        int clearance = Math.max(1, terrain.bridgeDeckClearance());
        int fill = terrain.limits().mountainFill();
        int[] ground = new int[n];
        var window = new Bounds(ground);
        var pavement = new Bounds(ground);
        for (int i = 0; i < n; i++) {
            if ((i & 63) == 0) TaskFailures.throwIfInterrupted();
            var center = line.get(i);
            columns.clear();
            for (var pos : stations.get(i).positions()) columns.add(AccurateHeightSample.key(pos.getX(), pos.getZ()));
            int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE, water = Integer.MIN_VALUE;
            int pavedMin = Integer.MAX_VALUE, pavedMax = Integer.MIN_VALUE;
            for (int x = -half; x <= half; x++) {
                for (int z = -half; z <= half; z++) {
                    long key = AccurateHeightSample.key(center.getX() + x, center.getZ() + z);
                    boolean paved = columns.contains(key);
                    var column = samples.get(key);
                    if (column == null) {
                        // 改线站只要求真实铺面有样本，方窗外角不作为整条候选的拒绝条件。
                        if (paved || x == 0 && z == 0) return blockedColumn("missing_sample", i, center, x, z);
                        continue;
                    }
                    if (column.worldSurfaceWg() > column.oceanFloorWg()) {
                        if (!paved) continue;
                        if (i >= start) return blockedColumn("water", i, center, x, z);
                        water = Math.max(water, column.worldSurfaceWg());
                    }
                    int y = terrain.height().applyAsInt(column);
                    if (x == 0 && z == 0) ground[i] = y;
                    min = Math.min(min, y);
                    max = Math.max(max, y);
                    if (paved || x == 0 && z == 0) {
                        pavedMin = Math.min(pavedMin, y);
                        pavedMax = Math.max(pavedMax, y);
                    }
                }
            }
            // 水面只为既有跨越提供甲板参考。正式桥位、岸高和净空仍由跨度重算决定。
            if (water != Integer.MIN_VALUE) {
                ground[i] = water + clearance;
                window.upper[i] = window.shoulder[i] = ground[i];
                pavement.upper[i] = pavement.shoulder[i] = ground[i];
            } else {
                window.land(i, min, max, fill);
                pavement.land(i, pavedMin, pavedMax, fill);
            }
        }
        return List.of(window, pavement);
    }

    private static List<Bounds> blockedColumn(String reason, int station, BlockPos center, int dx, int dz) {
        if (LocalSearchTrace.enabled()) {
            AccurateGradeRepairPlanner.LOGGER.info("【山腰改线列复核】 [ROAD-MOUNTAIN-PROFILE] result={} station={} column={},{}",
                    reason, station, center.getX() + dx, center.getZ() + dz);
        }
        return List.of();
    }

    private static boolean connect(Bounds bounds, int goal, int[] from, int[] to, int cover) {
        int[] upper = bounds.upper, ground = bounds.ground;
        int n = upper.length;
        upper[0] = ground[0];
        upper[n - 1] = goal;
        boolean changed;
        do {
            TaskFailures.throwIfInterrupted();
            slopeFromValley(upper, from, to);
            changed = false;
            // 路肩深切需要把洞顶压进山体。每站最多新增一次覆土上界。
            for (int i = 1; i < n - 1; i++) {
                int roof = ground[i] - cover;
                if (bounds.shoulder[i] - upper[i] > RoadConstructionSafety.MAX_OPEN_CROSS_SECTION_CUT_DEPTH
                        && upper[i] > roof) {
                    upper[i] = roof;
                    changed = true;
                }
            }
        } while (changed);
        return upper[n - 1] == goal && upper[0] == ground[0];
    }

    /** 两侧先消除反坡，再从最低支撑站向外推算每个窗口能接到的最高站。 */
    private static void slopeFromValley(int[] upper, int[] from, int[] to) {
        int valley = 0;
        for (int i = 1; i < upper.length; i++) if (upper[i] < upper[valley]) valley = i;
        for (int i = 1; i < valley; i++) upper[i] = Math.min(upper[i], upper[i - 1]);
        for (int i = upper.length - 2; i > valley; i--) upper[i] = Math.min(upper[i], upper[i + 1]);
        for (int i = valley - 1; i >= 0; i--) upper[i] = Math.min(upper[i], upper[Math.min(valley, to[i])] + 1);
        for (int i = valley + 1; i < upper.length; i++) upper[i] = Math.min(upper[i], upper[Math.max(valley, from[i])] + 1);
    }

    /** 直角弯内侧共享铺面，新线前后两段合计只允许升一格。 */
    private static void limitTurns(List<BlockPos> line, int start, int bend, int[] from, int[] to) {
        for (int i = Math.max(1, start); i < line.size() - 1; i++) {
            var a = line.get(i - 1);
            var b = line.get(i);
            var c = line.get(i + 1);
            if ((a.getX() - b.getX()) * (c.getX() - b.getX()) + (a.getZ() - b.getZ()) * (c.getZ() - b.getZ()) != 0) continue;
            int left = Math.max(0, i - bend), right = Math.min(line.size() - 1, i + bend);
            for (int j = left; j <= right; j++) {
                from[j] = Math.min(from[j], left);
                to[j] = Math.max(to[j], right);
            }
        }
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
}
