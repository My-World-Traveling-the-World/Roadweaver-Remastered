/* 文件职责：为最终道路路径选择可复用的精采地形高度或批量精采后端高度。 */
package net.shiroha233.roadweaver.pathfinding.sampling;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.pathlogic.grade.SlopeContinuityEnforcer;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.pathlogic.grade.RoadGradePlanner;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathfinding.ShortCrossingGeometry;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;

/**
 * 最终道路路径精确高度解析器。
 */
public final class AccuratePathHeightResolver {
    /**
     * 0.8.318：删除 D 阶段的 {@code ResolveMemo} 记忆（已证从未命中）。
     *
     * <p>它要求"同一线程 + 同一采样器 + 同一 terrain + 请求列表完全相同"才复用，
     * 但同一条路的第二次调用传的是 construction centers 子集且 {@code terrain=null}，
     * 列表与 terrain 都对不上，真机一次都没命中；收益 0、代价是每次 O(n) 列表比较。
     * 地形高度是世界不变量，删除记忆不改变任何取值。</p>
     */
    private AccuratePathHeightResolver() {}

    public static List<BlockPos> resolve(List<BlockPos> path,
                                         PathTerrainField terrain,
                                         AccurateHeightSampler sampler) {
        return resolve(path, terrain, sampler, false);
    }

    /** 走廊中心还未加密时必须按真实距离限坡；不能把采样精度误当最终站距。 */
    public static List<BlockPos> resolve(List<BlockPos> path, PathTerrainField terrain,
            AccurateHeightSampler sampler, boolean sparsePath) {
        return resolve(path, terrain, sampler, sparsePath, null, null);
    }

    /** 由生成入口收集耗时，采样层不反向依赖调度或日志。 */
    public static List<BlockPos> resolve(List<BlockPos> path, PathTerrainField terrain,
            AccurateHeightSampler sampler, boolean sparsePath, LongConsumer columnTiming, LongConsumer gradeTiming) {
        if (path == null || path.isEmpty()) {
            return path;
        }

        long columnsStarted = columnTiming == null ? 0L : System.nanoTime();
        List<BlockPos> missing = new ArrayList<>();
        for (BlockPos position : path) {
            if (!hasAccurateTerrainSample(terrain, position)) {
                missing.add(position);
            }
        }
        // D 阶段：按 chunk 批量取样，而不是逐点请求。
        Map<Long, AccurateHeightSample> sampled = missing.isEmpty()
                ? Map.of()
                : sampler.sampleByChunk(missing);

        // Preserve a sustained lower profile emitted by the coarse terrain
        // mode precheck. A single lowered point is never trusted; at least
        // three consecutive tunnel-hint stations are required. This prevents
        // an exact terrain refresh from lifting a planned mountain tunnel back
        // onto the surface while still discarding accidental one-point drops.
        int[] exactHeights = new int[path.size()];
        boolean[] tunnelHints = new boolean[path.size()];
        boolean[] wet = new boolean[path.size()];
        int[] waterFloor = new int[path.size()];
        for (int i = 0; i < path.size(); i++) {
            BlockPos position = path.get(i);
            AccurateHeightSample sample = sampled.get(AccurateHeightSample.key(position.getX(), position.getZ()));
            exactHeights[i] = hasAccurateTerrainSample(terrain, position)
                    ? terrain.height(position.getX(), position.getZ())
                    : sample != null ? sampler.surfaceHeight(sample)
                    : sampler.surfaceHeight(position.getX(), position.getZ());
            wet[i] = sample != null ? sample.worldSurfaceWg() > sample.oceanFloorWg()
                    : terrain != null && terrain.contains(position.getX(), position.getZ())
                        && terrain.isColumnWater(position.getX(), position.getZ());
            waterFloor[i] = sample == null ? exactHeights[i] + 1 : sample.worldSurfaceWg() + 1;
        }
        if (columnTiming != null) columnTiming.accept(System.nanoTime() - columnsStarted);
        int runStart = -1;
        var draft = path instanceof PlannedRoute annotated ? annotated : null;
        var planning = ConfigService.get().planning();
        int minimumCover = Math.max(planning.mountainOverburdenBlocks(),
                ConfigService.get().tunnelClearHeight() + 2);
        for (int i = 0; i <= path.size(); i++) {
            boolean hint = i < path.size() && !wet[i]
                    && exactHeights[i] - path.get(i).getY() >= 7;
            if (hint && runStart < 0) runStart = i;
            if ((!hint || i == path.size()) && runStart >= 0) {
                if (i - runStart >= 3) {
                    for (int j = runStart; j < i; j++) tunnelHints[j] = true;
                }
                runStart = -1;
            }
        }

        // 陡壁在规划期就规划好：把"逐列贴地表"换成"合法坡度剖面"，
        // 否则粗采样阶段算好的坡度约束会被精确高度刷新丢掉，陡壁只能靠
        // 局部修复兜底（修不动就反复触发）。
        //
        // 期望高度不只是地表：已判定隧道的站用洞身弦高度作期望，求解器就会在洞口
        // 把地表段与洞身弦用合法坡度连起来（洞口坡道），不再留下 1 站跳 11~12 格的台阶。
        // 跨越提供下界。接坡要跨过岸线连续求解，否则水边可能接到低处洞身。
        boolean[] crossing = wet.clone();
        int[] targetY = exactHeights.clone();
        if (draft != null && ConfigService.get().roadAppearance().landTunnelEnabled()) {
            applyPlannedDryTerrain(draft, exactHeights, wet, targetY, tunnelHints,
                minimumCover, planning.surfaceFillMaxBlocks());
        }
        for (int i = 0; i < path.size(); i++) {
            if (tunnelHints[i]) {
                targetY[i] = Math.min(path.get(i).getY(), exactHeights[i]);
            }
        }
        applyCrossings(path, exactHeights, waterFloor, wet, tunnelHints, targetY, crossing,
                planning.dryDepressionBridgeDepth(), planning.shortCrossingMaxWidthBlocks());
        // 精采阶段也会求一次坡面，单列计时以免把算法时间误归给地形查询。
        long gradeStarted = gradeTiming == null ? 0L : System.nanoTime();
        int[] gradeProfile = RoadGradePlanner.planContinuousCrossingProfile(
                targetY, crossing, slopeStep(), slopeLimitEnabled(), tunnelHints,
                sparsePath ? SlopeContinuityEnforcer.stationSpacing(path)
                        : SlopeContinuityEnforcer.configuredStationSpacing(path), sparsePath);
        if (gradeTiming != null) gradeTiming.accept(System.nanoTime() - gradeStarted);

        List<BlockPos> resolved = new ArrayList<>(path.size());
        for (int i = 0; i < path.size(); i++) {
            BlockPos position = path.get(i);
            resolved.add(position.atY(gradeProfile[i]));
        }
        return resolved;
    }

    static void applyPlannedDryTerrain(PlannedRoute path, int[] ground, boolean[] wet, int[] target,
            boolean[] tunnel, int minimumCover, int maxFill) {
        for (int i = 0; i < path.size(); i++) {
            // 粗稿的洞身以精采确认覆土，粗网格中单个洞身站也可能覆盖足够长的一段洞。
            if (path.modeAt(i) == PlannedRoute.Mode.TUNNEL) {
                tunnel[i] = i > 0 && i + 1 < path.size() && !wet[i]
                        && ground[i] - path.get(i).getY() >= minimumCover;
            }
        }
        for (int first = 1; first + 1 < path.size();) {
            if (!isRaisedDryRoad(path, ground, wet, first, maxFill)) {
                first++;
                continue;
            }
            int end = first + 1;
            while (end + 1 < path.size() && isRaisedDryRoad(path, ground, wet, end, maxFill)) end++;
            // 干地填方要服务于相邻洞口接坡。普通路的粗高程上偏仍交给精确地形纠正。
            if (tunnel[first - 1] || tunnel[end]) {
                for (int i = first; i < end; i++) target[i] = path.get(i).getY();
            }
            first = end;
        }
    }

    private static boolean isRaisedDryRoad(PlannedRoute path, int[] ground, boolean[] wet, int station, int maxFill) {
        int raise = path.get(station).getY() - ground[station];
        return !wet[station] && path.modeAt(station) == PlannedRoute.Mode.ROAD && raise > 0 && raise <= maxFill;
    }

    static void applyCrossings(List<BlockPos> path, int[] ground, int[] waterFloor, boolean[] wet,
                               boolean[] tunnel, int[] target, boolean[] splits, int dryDrop, int maxShortWidth) {
        boolean[] occupied = wet.clone();
        for (int i = 0; i < path.size(); i++) occupied[i] |= tunnel[i];
        for (var notch : ShortCrossingGeometry.dryNotches(path, ground, dryDrop, occupied, maxShortWidth)) {
            for (int i = notch.left() + 1; i < notch.right(); i++) {
                // 旱沟两岸需由精采重新证实，粗剖面的抬升不能把山尖误判为跨越。
                target[i] = bankHeight(path, ground, notch.left(), notch.right(), i);
                splits[i] = true;
            }
        }
        for (int first = 0; first < wet.length; ) {
            if (!wet[first]) { first++; continue; }
            int last = first;
            int floor = waterFloor[first];
            while (last + 1 < wet.length && wet[last + 1]) floor = Math.max(floor, waterFloor[++last]);
            if (first > 0 && last + 1 < wet.length) {
                // 仍按准确水位和真实岸高重算。粗稿只提供两岸允许范围内的跨越高度。
                for (int i = first; i <= last; i++) {
                    int bank = bankHeight(path, ground, first - 1, last + 1, i);
                    int cap = Math.max(ground[first - 1], ground[last + 1]);
                    // 水文变了可以新增跨越，但普通路或隧道的原高程不能当成已选桥面。
                    boolean bridgeSeed = !(path instanceof PlannedRoute draft)
                            || switch (draft.modeAt(i)) {
                                case CULVERT, SHORT_CROSSING, BRIDGE -> true;
                                default -> false;
                            };
                    target[i] = Math.max(floor, bridgeSeed ? Math.max(bank, Math.min(cap, path.get(i).getY())) : bank);
                }
            } else {
                for (int i = first; i <= last; i++) target[i] = Math.max(floor, ground[i]);
            }
            // 缺一侧岸的湿端点交给村口恢复去选择，不用开阔水域推算虚构岸高。
            first = last + 1;
        }
    }

    private static int bankHeight(List<BlockPos> path, int[] ground, int left, int right, int at) {
        BlockPos a = path.get(left), b = path.get(right), p = path.get(at);
        double dx = (double) b.getX() - a.getX(), dz = (double) b.getZ() - a.getZ();
        double length = dx * dx + dz * dz;
        double t = length == 0 ? 0.5 : Math.clamp(
                ((p.getX() - a.getX()) * dx + (p.getZ() - a.getZ()) * dz) / length, 0.0, 1.0);
        return (int) Math.round(ground[left] + t * (ground[right] - ground[left]));
    }

    private static boolean slopeLimitEnabled() {
        try {
            return ConfigService.get().slopeLimitEnabled();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static int slopeStep() {
        try {
            return ConfigService.get().maxSlopeStepPerTwoSegments();
        } catch (Throwable ignored) {
            return 2;
        }
    }

    private static boolean hasAccurateTerrainSample(PathTerrainField terrain, BlockPos position) {
        return terrain != null && terrain.hasAccurateSample(position.getX(), position.getZ());
    }
}
