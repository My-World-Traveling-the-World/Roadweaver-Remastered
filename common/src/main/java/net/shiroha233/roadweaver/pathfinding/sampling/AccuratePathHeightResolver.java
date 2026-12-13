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

/** 先补齐精采列，再用实测两岸与洞身提示连续求坡。 */
public final class AccuratePathHeightResolver {
    private AccuratePathHeightResolver() {}

    public static List<BlockPos> resolve(List<BlockPos> path,
                                         PathTerrainField terrain,
                                         AccurateHeightSampler sampler) {
        return resolve(path, terrain, sampler, false);
    }

    /** 稀疏路径按真实站距求坡，密集路径按配置选择弧长或等距。 */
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
        var columns = sampleColumns(path, terrain, sampler);
        if (columnTiming != null) columnTiming.accept(System.nanoTime() - columnsStarted);

        var config = ConfigService.routeSettings();
        var planning = config.planning();
        boolean[] tunnelHints = columns.tunnelHints();
        boolean[] crossing = columns.wet().clone();
        int[] targetY = columns.ground().clone();
        if (path instanceof PlannedRoute draft && config.roadAppearance().landTunnelEnabled()) {
            int minimumCover = Math.max(planning.mountainOverburdenBlocks(), config.tunnelClearHeight() + 2);
            applyPlannedDryTerrain(draft, columns.ground(), columns.wet(), targetY, tunnelHints,
                    minimumCover, planning.surfaceFillMaxBlocks());
        }
        for (int i = 0; i < path.size(); i++) {
            if (tunnelHints[i]) targetY[i] = Math.min(path.get(i).getY(), columns.ground()[i]);
        }
        columns.applyCrossings(tunnelHints, targetY, crossing,
                planning.dryDepressionBridgeDepth(), planning.shortCrossingMaxWidthBlocks());

        // 洞身给出低位期望，跨越给出水面下界。两岸和洞口连续求坡，避免精采贴地造成陡台阶。
        long gradeStarted = gradeTiming == null ? 0L : System.nanoTime();
        int[] gradeProfile = RoadGradePlanner.planContinuousCrossingProfile(
                targetY, crossing, config.maxSlopeStepPerTwoSegments(), config.slopeLimitEnabled(), tunnelHints,
                sparsePath ? SlopeContinuityEnforcer.stationSpacing(path)
                        : SlopeContinuityEnforcer.configuredStationSpacing(path), sparsePath);
        if (gradeTiming != null) gradeTiming.accept(System.nanoTime() - gradeStarted);

        List<BlockPos> resolved = new ArrayList<>(path.size());
        for (int i = 0; i < path.size(); i++) {
            resolved.add(path.get(i).atY(gradeProfile[i]));
        }
        return resolved;
    }

    /** 已有精采的站直接读地形场，其余列按区块批量补齐。 */
    private static PathColumns sampleColumns(List<BlockPos> path, PathTerrainField terrain,
                                             AccurateHeightSampler sampler) {
        List<BlockPos> missing = new ArrayList<>();
        for (BlockPos position : path) {
            if (!hasAccurateTerrainSample(terrain, position)) {
                missing.add(position);
            }
        }
        Map<Long, AccurateHeightSample> sampled = missing.isEmpty()
                ? Map.of()
                : sampler.sampleByChunk(missing);

        int[] exactHeights = new int[path.size()];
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
        return new PathColumns(path, exactHeights, waterFloor, wet);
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

    /** 同一站序的精采列只读，跨越和洞身在独立目标剖面上写入。 */
    record PathColumns(List<BlockPos> path, int[] ground, int[] waterFloor, boolean[] wet) {
        /** 先按连续三站下沉至少七格提取洞身提示，粗稿显式标注的隧道另按实测覆土复核。 */
        private boolean[] tunnelHints() {
            boolean[] hints = new boolean[path.size()];
            int start = 0;
            for (int i = 0; i <= path.size(); i++) {
                if (i < path.size() && !wet[i] && ground[i] - path.get(i).getY() >= 7) continue;
                if (i - start >= 3) java.util.Arrays.fill(hints, start, i, true);
                start = i + 1;
            }
            return hints;
        }

        void applyCrossings(boolean[] tunnel, int[] target, boolean[] crossing, int dryDrop, int maxShortWidth) {
            boolean[] occupied = wet.clone();
            for (int i = 0; i < path.size(); i++) occupied[i] |= tunnel[i];
            for (var notch : ShortCrossingGeometry.dryNotches(path, ground, dryDrop, occupied, maxShortWidth)) {
                for (int i = notch.left() + 1; i < notch.right(); i++) {
                    // 旱沟两岸需由精采重新证实，粗剖面的抬升不能把山尖误判为跨越。
                    target[i] = bankHeight(notch.left(), notch.right(), i);
                    crossing[i] = true;
                }
            }
            for (int i = 0; i < wet.length; i++) {
                if (!wet[i]) continue;
                int first = i;
                int floor = waterFloor[i];
                while (i + 1 < wet.length && wet[i + 1]) floor = Math.max(floor, waterFloor[++i]);
                applyWetSpan(target, first, i, floor);
            }
        }

        /** 水域缺岸时只保留实测下界，交给村口恢复处理。完整湿段以整段最高水位接岸。 */
        private void applyWetSpan(int[] target, int first, int last, int floor) {
            if (first == 0 || last + 1 == wet.length) {
                for (int i = first; i <= last; i++) target[i] = Math.max(floor, ground[i]);
                return;
            }
            int cap = Math.max(ground[first - 1], ground[last + 1]);
            for (int i = first; i <= last; i++) {
                int bank = bankHeight(first - 1, last + 1, i);
                // 水文变化可新增跨越，标注为普通路或隧道的原高程不能当成桥面。
                boolean bridgeSeed = !(path instanceof PlannedRoute draft)
                        || switch (draft.modeAt(i)) {
                            case CULVERT, SHORT_CROSSING, BRIDGE -> true;
                            default -> false;
                        };
                if (bridgeSeed) bank = Math.max(bank, Math.min(cap, path.get(i).getY()));
                target[i] = Math.max(floor, bank);
            }
        }

        private int bankHeight(int left, int right, int at) {
            BlockPos a = path.get(left), b = path.get(right), p = path.get(at);
            double dx = (double) b.getX() - a.getX(), dz = (double) b.getZ() - a.getZ();
            double length = dx * dx + dz * dz;
            double t = length == 0 ? 0.5 : Math.clamp(
                    ((p.getX() - a.getX()) * dx + (p.getZ() - a.getZ()) * dz) / length, 0.0, 1.0);
            return (int) Math.round(ground[left] + t * (ground[right] - ground[left]));
        }
    }

    private static boolean hasAccurateTerrainSample(PathTerrainField terrain, BlockPos position) {
        return terrain != null && terrain.hasAccurateSample(position.getX(), position.getZ());
    }
}
