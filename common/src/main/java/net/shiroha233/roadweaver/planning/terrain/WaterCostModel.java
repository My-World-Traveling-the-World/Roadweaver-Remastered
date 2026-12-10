/* 文件职责：过水代价与临河距离场 —— 只算「过这片水要付多少」。 */
package net.shiroha233.roadweaver.planning.terrain;

import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.config.ConfigService;
import java.util.Map;

/**
 * 计算涵洞、窄水和宽水累计代价，以及到最近湿列的网格距离场。
 * <p>涵洞阈值按连续湿站数计，窄水阈值按连续湿站乘网格步长换算为格数。
 * 陆路绕行上限同时保留直连倍数与原走廊长度，允许修复本来已绕远的局部走线。
 */
final class WaterCostModel {
    /** 一轮局部搜索的水域计价快照，展开循环只读这些值。 */
    record LocalCosts(double base, double perStation, double culvertPerStation,
            int culvertMaxStations, int culvertMaxDepth, int narrowMaxWidth, double narrowPerStation,
            double riverPenalty, int riverRadius) {
        double crossingIncrement(int run, int depth, int step) {
            double total = waterCrossingCost(run, depth, base, perStation, culvertPerStation,
                    culvertMaxStations, culvertMaxDepth, narrowMaxWidth, narrowPerStation, step);
            double previous = run > 1 ? waterCrossingCost(run - 1, depth, base, perStation,
                    culvertPerStation, culvertMaxStations, culvertMaxDepth, narrowMaxWidth, narrowPerStation, step) : 0.0D;
            return Math.max(0.0D, total - previous);
        }

        double proximityCost(int distance) {
            return riverProximityCost(distance, riverPenalty, riverRadius);
        }
    }

    static LocalCosts captureLocalCosts() {
        var config = ConfigService.get();
        var plan = config.planning();
        var appearance = config.roadAppearance();
        boolean waterGate = plan.landDetourFactor() > 0.0D;
        return new LocalCosts(
                Math.max(0.0D, Math.min(100_000.0D, waterGate ? plan.wideWaterBase() : plan.baseWaterPenalty())),
                Math.max(0.0D, Math.min(100_000.0D, waterGate ? plan.wideWaterPerStation() : plan.perStationWaterPenalty())),
                Math.max(0.0D, Math.min(100.0D, plan.culvertCostPerStation())),
                appearance.culvertEnabled() ? Math.max(0, Math.min(16, appearance.culvertMaxStations())) : 0,
                Math.max(1, Math.min(4, appearance.culvertMaxWaterDepth())),
                waterGate ? Math.max(0, Math.min(256, plan.narrowWaterMaxWidth())) : 0,
                Math.max(0.0D, Math.min(100_000.0D, plan.narrowWaterPerStation())),
                Math.max(0.0D, Math.min(100_000.0D, plan.riverProximityPenalty())),
                Math.max(0, Math.min(32, plan.riverProximityRadius())));
    }

    static boolean isWetColumn(AccurateHeightSample sample) {
        // 一格浅水不进入禁水闸门和分档水价，实际跨水类型仍由后续规划确定。
        return sample != null
                && sample.worldSurfaceWg() - sample.oceanFloorWg() > 1;
    }

    /** 单格步长的累计水价入口，供相同单位的调用方使用。 */
    static double waterCrossingCost(int run, int depth, double base, double per,
                                           double culvertPer, int culvertMaxStations,
                                           int culvertMaxWaterDepth,
                                           int narrowMaxWidth, double narrowPer) {
        // 步长为一时，连续湿站数与跨水格数相同。
        return waterCrossingCost(run, depth, base, per, culvertPer, culvertMaxStations,
                culvertMaxWaterDepth, narrowMaxWidth, narrowPer, 1);
    }

    /**
     * 按连续湿站选择涵洞、窄水或宽水档。窄水宽度换算为格数，累计费用仍按站数计。
     * 涵洞限制还包含水深；窄水上限非正数时直接使用宽水价。
     */
    static double waterCrossingCost(int run, int depth, double base, double per,
                                           double culvertPer, int culvertMaxStations,
                                           int culvertMaxWaterDepth,
                                           int narrowMaxWidth, double narrowPer, int step) {
        if (run <= 0) return 0.0D;
        if (culvertMaxStations > 0 && run <= culvertMaxStations && depth <= culvertMaxWaterDepth) {
            return run * culvertPer;
        }
        int runBlocks = run * Math.max(1, step);
        if (narrowMaxWidth > 0 && runBlocks <= narrowMaxWidth) {
            return run * narrowPer;
        }
        return base + per * run;
    }

    /** 陆路长度上限取直连倍数和原走廊容差的较松值，单位为格。 */
    static double landDetourCap(double direct, double originalLength, double factor) {
        return Math.max(Math.max(direct, 8.0D) * factor, originalLength * 1.05D);
    }

    /** 陆路比选的判定计数，只用于观测。 */
    static final java.util.concurrent.atomic.AtomicLong WATER_GATE_SEEN =
            new java.util.concurrent.atomic.AtomicLong();
    static final java.util.concurrent.atomic.AtomicLong WATER_GATE_LAND =
            new java.util.concurrent.atomic.AtomicLong();
    static final java.util.concurrent.atomic.AtomicLong WATER_GATE_CROSS =
            new java.util.concurrent.atomic.AtomicLong();
    /** 前置禁水搜索累计耗时，包含未找到候选和额度耗尽的尝试。 */
    static final java.util.concurrent.atomic.AtomicLong WATER_GATE_PASS1_NANOS =
            new java.util.concurrent.atomic.AtomicLong();

    /** 前四十次及以后每两百次记录判定，耗时同时显示本次和累计值。 */
    static void recordWaterGateDiag(String verdict, double landLength, double direct,
                                            double factor, long gateNanos) {
        if ("land".equals(verdict)) {
            WATER_GATE_LAND.incrementAndGet();
        } else {
            WATER_GATE_CROSS.incrementAndGet();
        }
        long pass1Nanos = WATER_GATE_PASS1_NANOS.addAndGet(Math.max(0L, gateNanos));
        long seen = WATER_GATE_SEEN.incrementAndGet();
        if (seen <= 40 || seen % 200 == 0) {
            AccurateGradeRepairPlanner.LOGGER.info("【道路水域决策的陆路绕行成本对照】 " + "[ROAD-WATER-GATE] #{} verdict={} landLen={} direct={} factor={} "
                + "land={} cross={} pass1MsThisCall={} pass1MsTotal={}",
                    seen, verdict,
                    landLength < 0.0D ? "n/a" : String.format("%.1f", landLength),
                    String.format("%.1f", direct),
                    String.format("%.2f", factor),
                    WATER_GATE_LAND.get(), WATER_GATE_CROSS.get(),
                    Math.max(0L, gateNanos) / 1_000_000L, pass1Nanos / 1_000_000L);
        }
    }

    /** 湿列取满额临河代价，半径内随距离线性衰减，半径外为零。 */
    static double riverProximityCost(int distanceBlocks, double penalty, int radius) {
        if (penalty <= 0.0D || radius <= 0) return 0.0D;
        if (distanceBlocks <= 0) return penalty;
        if (distanceBlocks > radius) return 0.0D;
        return penalty * (radius - distanceBlocks) / (double) radius;
    }

    /**
     * 窗口到最近湿列的四邻域距离场，两遍传播，单位为网格步。
     * 湿列由已采样的水深大于一格判据确定，不发起额外世界查询。
     * 网格太大（> 2M 格）时返回 null ⇒ 退化为"无临河惩罚"，绝不为了这个惩罚把内存打爆。
     */
    static int[] buildRiverDistanceField(Bounds bounds, int step,
                                                 Map<Long, AccurateHeightSample> samples) {
        if (bounds == null || samples == null || samples.isEmpty()) return null;
        int gridW = (bounds.maxX() - bounds.minX()) / step + 1;
        int gridH = (bounds.maxZ() - bounds.minZ()) / step + 1;
        if (gridW <= 0 || gridH <= 0 || (long) gridW * gridH > 2_000_000L) return null;
        int inf = 1 << 20;
        int[] dist = new int[gridW * gridH];
        java.util.Arrays.fill(dist, inf);
        for (Map.Entry<Long, AccurateHeightSample> entry : samples.entrySet()) {
            if (!isWetColumn(entry.getValue())) continue;
            int x = (int) (entry.getKey() >> 32);
            int z = (int) (long) entry.getKey();
            int gx = Math.floorDiv(x - bounds.minX(), step);
            int gz = Math.floorDiv(z - bounds.minZ(), step);
            if (gx < 0 || gz < 0 || gx >= gridW || gz >= gridH) continue;
            dist[gx + gz * gridW] = 0;
        }
        for (int z = 0; z < gridH; z++) {
            for (int x = 0; x < gridW; x++) {
                int i = x + z * gridW;
                if (dist[i] == 0) continue;
                int best = dist[i];
                if (x > 0) best = Math.min(best, dist[i - 1] + 1);
                if (z > 0) best = Math.min(best, dist[i - gridW] + 1);
                dist[i] = best;
            }
        }
        for (int z = gridH - 1; z >= 0; z--) {
            for (int x = gridW - 1; x >= 0; x--) {
                int i = x + z * gridW;
                if (dist[i] == 0) continue;
                int best = dist[i];
                if (x + 1 < gridW) best = Math.min(best, dist[i + 1] + 1);
                if (z + 1 < gridH) best = Math.min(best, dist[i + gridW] + 1);
                dist[i] = best;
            }
        }
        return dist;
    }

    /** 距离场网格步换算为格数，越界、未建场或不可达时返回最大整数以免附加代价。 */
    static int riverDistanceBlocks(int[] field, int gridW, Bounds bounds, int step, int x, int z) {
        if (field == null || gridW <= 0) return Integer.MAX_VALUE;
        int gx = Math.floorDiv(x - bounds.minX(), step);
        int gz = Math.floorDiv(z - bounds.minZ(), step);
        if (gx < 0 || gz < 0 || gx >= gridW) return Integer.MAX_VALUE;
        int index = gx + gz * gridW;
        if (index < 0 || index >= field.length) return Integer.MAX_VALUE;
        int steps = field[index];
        return steps >= (1 << 20) ? Integer.MAX_VALUE : steps * step;
    }
}
