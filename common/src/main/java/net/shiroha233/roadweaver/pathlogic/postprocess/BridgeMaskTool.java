/* 文件职责：标记需要拉直的涉水或高架控制点，供样条和陆地松弛使用。 */
package net.shiroha233.roadweaver.pathlogic.postprocess;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.pathfinding.terrain.PathTerrainField;
import net.shiroha233.roadweaver.pathfinding.terrain.SurfaceWaterClassifier;
import java.util.*;
import static net.shiroha233.roadweaver.pathfinding.impl.PathfindingHelper.isWaterLike;

/**
 * 临时掩码与简化后的控制点一一对应。连续命中段按两侧控制点的水平弦线重排，保留各点高度。
 * 长桥弯曲由后续桥面几何生成。正式跨度在落站后按完整路幅重新提取，施工读取定稿跨度。
 */
public final class BridgeMaskTool {
    /** 桥位已被冻结。只在混合走廊补查松弛移动的陆地控制点，避免沿岸弯道切回水中。 */
    static boolean movesIntoWater(List<BlockPos> original, List<BlockPos> relaxed,
            PathTerrainField terrain, AccurateHeightSampler sampler) {
        var missing = new ArrayList<BlockPos>();
        for (int i = 1; i < relaxed.size() - 1; i++) {
            var point = relaxed.get(i);
            if (original.get(i).equals(point)) continue;
            int x = point.getX(), z = point.getZ();
            if (terrain != null && terrain.contains(x, z)
                    && (terrain.step() == 1 || terrain.hasAccurateSample(x, z))) {
                if (terrain.isColumnWater(x, z)) return true;
            } else {
                missing.add(point);
            }
        }
        if (missing.isEmpty()) return false;
        var samples = sampler.samplePositions(missing);
        for (var point : missing) {
            var sample = samples.get(AccurateHeightSample.key(point.getX(), point.getZ()));
            if (sample == null || sample.worldSurfaceWg() > sample.oceanFloorWg()) return true;
        }
        return false;
    }

    static boolean[] detectBridgeMask(List<BlockPos> nodes, ServerLevel level,
                                      TerrainSamplingCache cache, PathTerrainField terrain,
                                      int bridgeMinWaterDepth,
                                      AccurateHeightSampler sampler) {
        int n = nodes.size();
        boolean[] mask = new boolean[n];
        List<BlockPos> missing = new ArrayList<>();
        for (BlockPos node : nodes) {
            if (terrain == null || !terrain.hasAccurateSample(node.getX(), node.getZ())) {
                missing.add(node);
            }
        }
        Map<Long, AccurateHeightSample> samples = sampler.samplePositions(missing);
        int dryViaduct = 0;
        for (int i = 0; i < n; i++) {
            BlockPos p = nodes.get(i);
            // 干谷高架也参与拉直。缺少地表样本时沿用道路提示高度。
            int ground;
            try {
                AccurateHeightSample sampled = samples.get(AccurateHeightSample.key(p.getX(), p.getZ()));
                ground = terrain != null && terrain.hasAccurateSample(p.getX(), p.getZ())
                        ? terrain.height(p.getX(), p.getZ())
                        : sampled != null ? sampled.worldSurfaceWg() : sampler.worldSurfaceWg(p.getX(), p.getZ());
            } catch (RuntimeException missingHeight) {
                net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(missingHeight);
                if (PathPostProcessor.MISSING_HEIGHTS.getAndIncrement() < 8L) {
                    PathPostProcessor.LOGGER.warn("【高度后端拒绝该列，按既有规则视作平地并保留路线】 " + "Height backend refused column {},{}; treating the ground as level and "
                            + "keeping the route", p.getX(), p.getZ(), missingHeight);
                }
                ground = p.getY();
            }
            boolean overDryDepression = p.getY() - ground >= PathPostProcessor.DRY_VIADUCT_MIN_DROP;
            if (terrain != null && terrain.hasAccurateSample(p.getX(), p.getZ())) {
                mask[i] = terrain.isBridgeWater(p.getX(), p.getZ(), bridgeMinWaterDepth) || overDryDepression;
                if (overDryDepression) dryViaduct++;
                continue;
            }
            int sea = level.getSeaLevel();
            AccurateHeightSample sample = samples.get(AccurateHeightSample.key(p.getX(), p.getZ()));
            int oceanFloor = sample != null ? sample.oceanFloorWg() : sampler.oceanFloorWg(p.getX(), p.getZ());
            int surfaceY;
            if (sample != null) {
                surfaceY = sample.worldSurfaceWg();
            } else {
                try {
                    surfaceY = sampler.worldSurfaceWg(p.getX(), p.getZ());
                } catch (RuntimeException missingHeight) {
                    net.shiroha233.roadweaver.util.TaskFailures.rethrowIfCancelledOrFatal(missingHeight);
                    // 缺样不额外增加本列桥掩码，沿用当前道路高度继续处理。

                    surfaceY = p.getY();
                }
            }
            boolean waterBiome = isWaterLike(cache, p.getX(), p.getZ(), level);
            boolean waterColumn = SurfaceWaterClassifier.isWaterColumn(
                    surfaceY, oceanFloor, waterBiome, sea);
            int waterDepth = SurfaceWaterClassifier.waterDepth(
                    surfaceY, oceanFloor, waterBiome, sea, waterColumn);
            mask[i] = waterDepth >= Math.max(1, bridgeMinWaterDepth) || overDryDepression;
            if (overDryDepression) dryViaduct++;
        }
        if (dryViaduct > 0) {
            PathPostProcessor.LOGGER.info("【干地高架桥的离地高度判定】 " + "RoadWeaver DRY_VIADUCT stations={} minDrop={} of={}",
                    dryViaduct, PathPostProcessor.DRY_VIADUCT_MIN_DROP, n);
        }
        return mask;
    }

    static List<BlockPos> straightenBridgeRuns(List<BlockPos> nodes, boolean[] bridgeMask) {
        if (nodes == null || nodes.size() < 3 || bridgeMask == null || bridgeMask.length != nodes.size()) {
            return nodes;
        }
        int n = nodes.size();
        List<BlockPos> out = new ArrayList<>(nodes);
        int i = 0;
        while (i < n) {
            if (!bridgeMask[i]) { i++; continue; }
            int runStart = i;
            while (i < n && bridgeMask[i]) i++;
            int runEnd = i - 1;
            int entryIdx = Math.max(0, runStart - 1);
            int exitIdx = Math.min(n - 1, runEnd + 1);
            if (exitIdx <= entryIdx) continue;
            BlockPos a = nodes.get(entryIdx), b = nodes.get(exitIdx);
            int ax = a.getX(), az = a.getZ(), dx = b.getX() - ax, dz = b.getZ() - az;
            for (int k = runStart; k <= runEnd; k++) {
                double t = Math.max(0.0, Math.min(1.0, (k - entryIdx) / (double) (exitIdx - entryIdx)));
                out.set(k, new BlockPos((int) Math.round(ax + dx * t), out.get(k).getY(),
                        (int) Math.round(az + dz * t)));
            }
        }
        return out;
    }
}
