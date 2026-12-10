/* 文件职责：桥面掩码与拉直 —— 判断哪一段要走桥、并把桥面拉直。 */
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
 * 桥面掩码与拉直。
 *
 * <h2>掩码是什么</h2>
 * <p>{@code detectBridgeMask} 逐站打标记：这一站属于桥（要架空）、还是普通路。
 * 后续所有施工都读这张表。</p>
 *
 * <h2>★ 桥面为什么要拉直</h2>
 * <p>桥面上如果保留后处理造出来的抖动，桥看起来就是「扭的」——
 * 而且桥墩位置会跟着抖，施工量翻倍。所以桥段单独做一次拉直
 * （{@code straightenBridgeRuns}），**与普通路段的平滑策略不同**。</p>
 *
 * <h2>★ 与「长桥正弦弯」的关系</h2>
 * <p>弦长 ≥ 96 格的长桥**故意**保留 ±5 格正弦弯（用户已定案保留，见
 * {@code BridgeSegment} 的 {@code BRIDGE_CURVE_MAX_OFFSET_BLOCKS}）。
 * 所以这里的「拉直」只处理短桥与桥头接缝，**不能把长桥的弯也拉掉**。
 * 改动这段前必须先确认它在不在长桥分支上。</p>
 *
 */
public final class BridgeMaskTool {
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
            // 干峡谷高架也参与桥段掩码，计划高度明显高于地面时沿用干洼地判据，供拉直与分组使用。

            // 辅助桥掩码缺少地表样本时沿用道路提示高度，正式施工地面仍由后续精采确认。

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
