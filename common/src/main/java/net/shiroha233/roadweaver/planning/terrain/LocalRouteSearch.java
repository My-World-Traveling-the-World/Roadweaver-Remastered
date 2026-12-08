/* 文件职责：局部窗口内的 A* 重路由 —— 只在窗口里找新走线，不管判据与预算。 */
package net.shiroha233.roadweaver.planning.terrain;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.EdgeObstacle;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.Node;
import net.shiroha233.roadweaver.planning.terrain.AccurateGradeRepairPlanner.StateKey;

import static net.shiroha233.roadweaver.planning.terrain.Bounds.horizontalDistanceSquared;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PathfindingCostConfig;
import net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.generation.progress.InitialGenerationProgressTracker;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

// 仍留在 AccurateGradeRepairPlanner 里的常量、代价函数与工具（包内可见）。

import static net.shiroha233.roadweaver.planning.terrain.Bounds.key;

/**
 * 局部窗口 A* 重路由。
 *
 * <h2>它做什么</h2>
 * <p>判出「这一段有问题」之后，不能整条路重算 —— 只在这一小段窗口里重新找一条
 * 更好的走线，再把窗口拼回去。窗口之外的站点一个都不动。</p>
 *
 * <h2>为什么有 8 个 {@code findLocalRoute} 重载</h2>
 * <p>它们不是随手堆的：每一个多一层约束（是否允许隧道、是否禁行湿列、
 * 预算是多少、是否走陆路闸门）。<b>重载链是逐层加约束的</b>，
 * 最终都落到同一个 {@code searchLocalRoute} —— 改的时候要顺着链看，
 * 只改最内层会漏掉外层传进来的约束。</p>
 *
 * <h2>★ 与判定层的分工</h2>
 * <p>「这条新走线能不能接受」<b>不在这里</b> —— 那是 {@code isAccepted} /
 * {@code isLakeRepairAccepted} / {@code isRiverRepairAccepted} 的事。
 * 本类只负责「找一条几何上可行的路」，接受与否由调用方判。
 * 这条分工是刻意的：判据散落在外面才能各自加单测。</p>
 *
 */
final class LocalRouteSearch {
    private static final double VERTICAL_COST = 8.0D;
    private static final double GRADE_COST = 90.0D;
    static List<BlockPos> findLocalRoute(List<BlockPos> original,
                                                  AccurateHeightSampler sampler,
                                                  PathfindingCostConfig config) {
        return findLocalRoute(original, sampler, config, AccurateGradeRepairPlanner.SEARCH_MARGIN_BLOCKS, EdgeObstacle.NONE,
                Math.max(1, config.effectivePathGridStep()), false, 0, null, Integer.MIN_VALUE);
    }

    static List<BlockPos> findLocalRoute(List<BlockPos> original,
                                                  AccurateHeightSampler sampler,
                                                  PathfindingCostConfig config,
                                                  int searchMarginBlocks) {
        return findLocalRoute(original, sampler, config, searchMarginBlocks, EdgeObstacle.NONE,
                Math.max(1, config.effectivePathGridStep()), false, 0, null, Integer.MIN_VALUE);
    }

    static List<BlockPos> findLocalRoute(List<BlockPos> original,
                                                  AccurateHeightSampler sampler,
                                                  PathfindingCostConfig config,
                                                  int searchMarginBlocks,
                                                  EdgeObstacle obstacle) {
        return findLocalRoute(original, sampler, config, searchMarginBlocks, obstacle,
                Math.max(1, config.effectivePathGridStep()), false, 0, null, Integer.MIN_VALUE);
    }

    static List<BlockPos> findLocalRoute(List<BlockPos> original,
                                                  AccurateHeightSampler sampler,
                                                  PathfindingCostConfig config,
                                                  int searchMarginBlocks,
                                                  EdgeObstacle obstacle,
                                                  int step) {
        return findLocalRoute(original, sampler, config, searchMarginBlocks, obstacle, step, false, 0,
                null, Integer.MIN_VALUE);
    }

    static List<BlockPos> findLocalRoute(List<BlockPos> original,
                                                  AccurateHeightSampler sampler,
                                                  PathfindingCostConfig config,
                                                  int searchMarginBlocks,
                                                  EdgeObstacle obstacle,
                                                  int step,
                                                  boolean allowTunnel,
                                                  int structureClearance) {
        return findLocalRoute(original, sampler, config, searchMarginBlocks, obstacle, step,
                allowTunnel, structureClearance, null, Integer.MIN_VALUE);
    }

    static List<BlockPos> findLocalRoute(List<BlockPos> original,
                                                  AccurateHeightSampler sampler,
                                                  PathfindingCostConfig config,
                                                  int searchMarginBlocks,
                                                  EdgeObstacle obstacle,
                                                  int step,
                                                  boolean allowTunnel,
                                                  int structureClearance,
                                                  BoundingBox conflictBox) {
        return findLocalRoute(original, sampler, config, searchMarginBlocks, obstacle, step,
                allowTunnel, structureClearance, conflictBox, Integer.MIN_VALUE);
    }

    static List<BlockPos> findLocalRoute(List<BlockPos> original,
                                                  AccurateHeightSampler sampler,
                                                  PathfindingCostConfig config,
                                                  int searchMarginBlocks,
                                                  EdgeObstacle obstacle,
                                                  int step,
                                                  boolean allowTunnel,
                                                  int structureClearance,
                                                  BoundingBox conflictBox,
                                                  int tunnelFloorY) {
        return findLocalRoute(original, sampler, config, searchMarginBlocks, obstacle, step,
                allowTunnel, structureClearance, conflictBox, tunnelFloorY, null);
    }

    /** 局部三维搜索限定冲突圆窗，防止修一个断口扩大到整个世界。 */
    static List<BlockPos> findLocalRoute(List<BlockPos> original,
                                                  AccurateHeightSampler sampler,
                                                  PathfindingCostConfig config,
                                                  int searchMarginBlocks,
                                                  EdgeObstacle obstacle,
                                                  int step,
                                                  boolean allowTunnel,
                                                  int structureClearance,
                                                  BoundingBox conflictBox,
                                                  int tunnelFloorY,
                                                  BlockPos conflictCenter) {
        return findLocalRoute(original, sampler, config, searchMarginBlocks, obstacle, step,
                allowTunnel, structureClearance, conflictBox, tunnelFloorY, conflictCenter, false);
    }

    /**
     * 0.9.050（D-10）：走廊附近有没有"湿列"。
     *
     * <p>只有为真时陆路闸门那一趟 A* 才有意义 —— 无水时它的结果与放开水面完全等价
     * （这是 0.9.011 自己写在注释里的论断）。逐站采样走 {@code sampler} 缓存，
     * 代价 O(站数)，远小于一整趟 A*（单次预算上限 20,000 ms）。</p>
     */
    static boolean corridorTouchesWater(List<BlockPos> original, AccurateHeightSampler sampler) {
        if (original == null || original.size() < 2 || sampler == null) return true;   // 判不了一律跑，宁慢勿错
        List<BlockPos> requests = new ArrayList<>(original.size());
        for (BlockPos pos : original) {
            if (pos != null) requests.add(pos);
        }
        if (requests.isEmpty()) return true;
        Map<Long, AccurateHeightSample> samples = sampler.samplePositions(requests);
        for (BlockPos pos : requests) {
            if (WaterCostModel.isWetColumn(samples.get(AccurateHeightSample.key(pos.getX(), pos.getZ())))) return true;
        }
        return false;
    }
static List<BlockPos> findLocalRoute(List<BlockPos> original,
                                                  AccurateHeightSampler sampler,
                                                  PathfindingCostConfig config,
                                                  int searchMarginBlocks,
                                                  EdgeObstacle obstacle,
                                                  int step,
                                                  boolean allowTunnel,
                                                  int structureClearance,
                                                  BoundingBox conflictBox,
                                                  int tunnelFloorY,
                                                  BlockPos conflictCenter,
                                                  boolean localStructureDetour) {
        return findLocalRoute(original, sampler, config, searchMarginBlocks, obstacle, step, allowTunnel,
                structureClearance, conflictBox, tunnelFloorY, conflictCenter, localStructureDetour, 0);
    }

    static List<BlockPos> findLocalRoute(List<BlockPos> original, AccurateHeightSampler sampler,
            PathfindingCostConfig config, int searchMarginBlocks, EdgeObstacle obstacle, int step,
            boolean allowTunnel, int structureClearance, BoundingBox conflictBox, int tunnelFloorY,
            BlockPos conflictCenter, boolean localStructureDetour, int roadWidth) {
        return findLocalRoute(original, sampler, config, searchMarginBlocks, obstacle, step, allowTunnel,
                structureClearance, conflictBox, tunnelFloorY, conflictCenter, localStructureDetour, roadWidth, null);
    }

    static List<BlockPos> findLocalRoute(List<BlockPos> original, AccurateHeightSampler sampler,
            PathfindingCostConfig config, int searchMarginBlocks, EdgeObstacle obstacle, int step,
            boolean allowTunnel, int structureClearance, BoundingBox conflictBox, int tunnelFloorY,
            BlockPos conflictCenter, boolean localStructureDetour, int roadWidth, Predicate<List<BlockPos>> accept) {
        return findLocalRoute(original, sampler, config, searchMarginBlocks, obstacle, step, allowTunnel,
                structureClearance, conflictBox, tunnelFloorY, conflictCenter, localStructureDetour, roadWidth, -1, accept);
    }

    static List<BlockPos> findLocalRoute(List<BlockPos> original, AccurateHeightSampler sampler,
            PathfindingCostConfig config, int searchMarginBlocks, EdgeObstacle obstacle, int step,
            boolean allowTunnel, int structureClearance, BoundingBox conflictBox, int tunnelFloorY,
            BlockPos conflictCenter, boolean localStructureDetour, int roadWidth, int profilePerTwo,
            Predicate<List<BlockPos>> accept) {
        // 0.9.011：陆路闸门。先只走陆路（湿列整列禁行）；只要绕行长度不超过直连距离的
        // landDetourFactor 倍，就直接采用它 —— 这就是「河边走没事，只有实在绕行太远才架桥」。
        // 没有水的时候这一趟的结果与放开水面完全相同，所以不产生额外的搜索代价。
        double gateFactor = 1.6D;
        try {
            gateFactor = Math.max(0.0D, Math.min(10.0D,
                    ConfigService.get().planning().landDetourFactor()));
        } catch (Throwable ignored) { }
        if (gateFactor > 0.0D && corridorTouchesWater(original, sampler)) {
            // 0.9.050（D-10）：只在走廊附近确实有水时才跑这一趟。
            // 上面那段注释自己写着「没有水的时候这一趟的结果与放开水面完全相同，所以不产生
            // 额外的搜索代价」—— 但代码里是无条件跑的，等于每个干窗口白跑一整趟 A*。
            // 真机证据：一局 24 次判定累计 pass1Ms = 116,822 ms，其中绝大多数窗口本来就无水。
            long gateStartedAt = System.nanoTime();
            AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(false);
            double direct = AccurateGradeRepairPlanner.horizontalDistance(original.get(0), original.get(original.size() - 1));
            double landCap = WaterCostModel.landDetourCap(direct, AccurateGradeRepairPlanner.routeLength(original), gateFactor);
            double landCapMetric = landCap + AccurateGradeRepairPlanner.routeClimb(original) * AccurateGradeRepairPlanner.VERTICAL_EQUIV_BLOCKS;
            Predicate<List<BlockPos>> landAccept = accept == null ? null
                    : route -> AccurateGradeRepairPlanner.routeLength(route) + AccurateGradeRepairPlanner.routeClimb(route) * AccurateGradeRepairPlanner.VERTICAL_EQUIV_BLOCKS <= landCapMetric
                            && accept.test(route);
            List<BlockPos> land = searchLocalRoute(original, sampler, config, searchMarginBlocks,
                    obstacle, step, allowTunnel, structureClearance, conflictBox, tunnelFloorY,
                    conflictCenter, localStructureDetour, true, roadWidth, profilePerTwo, landAccept);
            // 基准取两支的较松者，缺一不可：
            //  ① 相对直连距离 —— 「绕行」的直观含义，direct 给 8 格下限防退化窗口；
            //  ② 不比原走廊更长（×1.05 容差）—— findLocalRoute 是**局部修复**，原走廊本身
            //     可能就是之字形（长度约 3× 直连）。只看直连会把「完美的陆路修复」误判成
            //     「绕太远」，于是又放开水面、桥照样冒出来，这次改动就白做了。
            long gateNanos = System.nanoTime() - gateStartedAt;
            String verdict;
            double landLength = -1.0D;
            if (land == null) {
                if (Boolean.TRUE.equals(AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.get())) {
                    // 0.9.069（D-11a）：陆路是「没搜完」（预算耗尽），不是「真不通」。
                    // 放开水域会 fail-open 到架桥（慢机/预算小的时候尤其爱乱架桥）。
                    // 这里直接返回 null，让上层 keepCandidateOnNull 保留原走廊。
                    WaterCostModel.recordWaterGateDiag("budget-exhausted", -1.0D, direct, gateFactor, gateNanos);
                    return null;
                }
                verdict = "no-land-route";
            } else {
                landLength = AccurateGradeRepairPlanner.routeLength(land);
// 0.9.054（D-15）：把竖向爬升折算进比较，两边用**同一个系数** ——
                // 爬升相近时结果恒等于原来的纯水平比较，只有「陆路要爬的崖明显多于原走廊」
                // 才会被拒。这样既堵住「爬 25 格崖换 4 格水平」的漏洞，又不改常态行为。
                double landMetric = landLength + AccurateGradeRepairPlanner.routeClimb(land) * AccurateGradeRepairPlanner.VERTICAL_EQUIV_BLOCKS;
                if (landMetric <= landCapMetric) {
                    WaterCostModel.recordWaterGateDiag("land", landLength, direct, gateFactor, gateNanos);
                    return land;
                }
                verdict = "detour-too-long";
            }
            WaterCostModel.recordWaterGateDiag(verdict, landLength, direct, gateFactor, gateNanos);
        }
        return searchLocalRoute(original, sampler, config, searchMarginBlocks, obstacle, step,
                allowTunnel, structureClearance, conflictBox, tunnelFloorY, conflictCenter,
                localStructureDetour, false, roadWidth, profilePerTwo, accept);
    }

    /** 0.9.011：单趟 A* 本体。{@code wetBlocked=true} 时湿列整列禁行，供陆路闸门使用。 */
    static List<BlockPos> searchLocalRoute(List<BlockPos> original,
                                                  AccurateHeightSampler sampler,
                                                  PathfindingCostConfig config,
                                                  int searchMarginBlocks,
                                                  EdgeObstacle obstacle,
                                                  int step,
                                                  boolean allowTunnel,
                                                  int structureClearance,
                                                  BoundingBox conflictBox,
                                                  int tunnelFloorY,
                                                  BlockPos conflictCenter,
                                                  boolean localStructureDetour,
                                                  boolean wetBlocked,
                                                  int roadWidth) {
        return searchLocalRoute(original, sampler, config, searchMarginBlocks, obstacle, step, allowTunnel,
                structureClearance, conflictBox, tunnelFloorY, conflictCenter, localStructureDetour, wetBlocked, roadWidth, null);
    }

    static List<BlockPos> searchLocalRoute(List<BlockPos> original, AccurateHeightSampler sampler,
            PathfindingCostConfig config, int searchMarginBlocks, EdgeObstacle obstacle, int step,
            boolean allowTunnel, int structureClearance, BoundingBox conflictBox, int tunnelFloorY,
            BlockPos conflictCenter, boolean localStructureDetour, boolean wetBlocked, int roadWidth,
            Predicate<List<BlockPos>> accept) {
        return searchLocalRoute(original, sampler, config, searchMarginBlocks, obstacle, step, allowTunnel,
                structureClearance, conflictBox, tunnelFloorY, conflictCenter, localStructureDetour, wetBlocked,
                roadWidth, -1, accept);
    }

    static List<BlockPos> searchLocalRoute(List<BlockPos> original, AccurateHeightSampler sampler,
            PathfindingCostConfig config, int searchMarginBlocks, EdgeObstacle obstacle, int step,
            boolean allowTunnel, int structureClearance, BoundingBox conflictBox, int tunnelFloorY,
            BlockPos conflictCenter, boolean localStructureDetour, boolean wetBlocked, int roadWidth,
            int profilePerTwo, Predicate<List<BlockPos>> accept) {
        step = Math.max(1, step);
        SearchBudgetPolicy.LAST_LOCAL_SEARCH_DIAG.remove();
        BlockPos start = original.get(0);
        BlockPos goal = original.get(original.size() - 1);
        boolean pinnedEndpoints = roadWidth > 0;
        int radius = Math.max(step, searchMarginBlocks);
        Bounds bounds = conflictCenter == null
                ? Bounds.around(original, radius, step, conflictBox)
                : Bounds.aroundConflict(conflictCenter, radius, step, start, goal, conflictBox);
        Collection<BlockPos> requests = conflictCenter == null
                ? bounds.positions(step)
                : bounds.positionsWithinRadius(step, conflictCenter, radius);
        if (conflictCenter != null || pinnedEndpoints) {
            // 网格吸附后的入口和出口仍须提供有效样本，即使它们略超出圆域，也属于原局部走廊。

            Map<Long, BlockPos> requestMap = new LinkedHashMap<>();
            for (BlockPos request : requests) {
                requestMap.put(key(request.getX(), request.getZ()), request);
            }
            if (bounds.contains(start.getX(), start.getZ())) {
                requestMap.put(key(start.getX(), start.getZ()), start);
            }
            if (bounds.contains(goal.getX(), goal.getZ())) {
                requestMap.put(key(goal.getX(), goal.getZ()), goal);
            }
            requests = requestMap.values();
        }
        if (requests.isEmpty()) return null;
        int expandedStateLimit = SearchBudgetPolicy.expandedStateLimit(requests.size(), allowTunnel, step, localStructureDetour);
        long searchStartedAt = System.nanoTime();
        // 0.9.001：状态数预算之外再加一条墙钟预算。只靠 expandedStateLimit 时，
        // 跨 90 格深谷这种窗口每次都把 90 000 展开跑满、空转 95 秒以上再返回无解
        // （真机 road_grade_search 卡顿主因，三波重试各跑一次）。两者谁先到谁生效。
        long searchDeadlineNanos = searchStartedAt + SearchBudgetPolicy.repairWindowBudgetNanos();
        if (wetBlocked) {
            // 0.9.014：陆路闸门这一趟只负责回答「陆路到底通不通」，不该跑满全预算。
            // 真机实测（低挡位一局）：24 次判定累计 pass1Ms=116,822，其中 12 次
            // verdict=no-land-route 全部把预算跑满才失败（最慢单次 20 s）；而那一局的
            // 最终道路几何与不设闸门时逐字节一致（两局 slice 计数器都是
            // bridge=348 tunnel=45）⇒ 这 117 秒是纯亏。
            // 砍到 1/4：失败的判定 4 倍快地放手；成功的那些 landLen 只有 100~300 格，
            // 本来就用不到预算的零头，路径结果不变。
            // 0.9.051（D-11）：原来这里各套了一个下限 Math.max(2_000, …) / Math.max(50_000_000L, …)，
            // 但它们**永远不可能生效**：
            //   · expandedStateLimit 的下限是 repairWindowStateLimit() 里的 20_000 ⇒ /4 = 5_000 > 2_000；
            //   · repairWindowBudgetNanos() 的下限是 1_000 ms = 1e9 ns ⇒ /4 = 2.5e8 ns > 5e7 ns。
            // 删掉两个死下限，真实有效下限写在这里：**5 000 个展开状态 / 250 ms**。
            expandedStateLimit = expandedStateLimit / 4;
            searchDeadlineNanos = searchStartedAt + SearchBudgetPolicy.repairWindowBudgetNanos() / 4L;
        }
        if (roadWidth > 0) AccurateGradeRepairPlanner.LOGGER.info("【完整路幅局部搜索实际预算】 [ROAD-LOCAL-BUDGET] configuredStates={} effectiveStates={} budgetMs={} step={} tunnel={} building={} landGate={} sampledColumns={}",
                SearchBudgetPolicy.repairWindowStateLimit(), expandedStateLimit, (searchDeadlineNanos - searchStartedAt) / 1_000_000L,
                step, allowTunnel, localStructureDetour, wetBlocked, requests.size());
        // 0.9.009 / 0.9.011：临河与过水代价参数（每搜索读一次配置，不在展开循环里读）
        double waterBase = 200.0D;
        double waterPerStation = 150.0D;
        double riverPenalty = 8.0D;
        int riverRadius = 5;
        double culvertPerStation = 2.0D;
        int narrowWaterMax = 20;
        double narrowWaterPer = 20.0D;
        double wideBase = 600.0D;
        double widePer = 80.0D;
        boolean waterGate = true;
        try {
            var plan = ConfigService.get().planning();
// 0.9.051（D-18）：这两个键（baseWaterPenalty / perStationWaterPenalty）在
            // **闸门开启（默认）时完全不参与计价** —— 它们只在 :1515 的 !waterGate 分支里
            // 被赋回 wideBase/widePer。也就是说配置界面里改它们，默认态下没有任何效果。
            waterBase = Math.max(0.0D, Math.min(100_000.0D, plan.baseWaterPenalty()));
            waterPerStation = Math.max(0.0D, Math.min(100_000.0D, plan.perStationWaterPenalty()));
            riverPenalty = Math.max(0.0D, Math.min(100_000.0D, plan.riverProximityPenalty()));
            riverRadius = Math.max(0, Math.min(32, plan.riverProximityRadius()));
            culvertPerStation = Math.max(0.0D, Math.min(100.0D, plan.culvertCostPerStation()));
            narrowWaterMax = Math.max(0, Math.min(256, plan.narrowWaterMaxWidth()));
            narrowWaterPer = Math.max(0.0D, Math.min(100_000.0D, plan.narrowWaterPerStation()));
            wideBase = Math.max(0.0D, Math.min(100_000.0D, plan.wideWaterBase()));
            widePer = Math.max(0.0D, Math.min(100_000.0D, plan.wideWaterPerStation()));
            waterGate = plan.landDetourFactor() > 0.0D;
        } catch (Throwable ignored) { }
        // 闸门关闭 ⇒ 完整回到 0.9.010 口径：宽水用 base/per，窄水档不启用。
        if (!waterGate) {
            wideBase = waterBase;
            widePer = waterPerStation;
            narrowWaterMax = 0;
        }
        int culvertMaxStations = 6;
        int culvertMaxWaterDepth = 2;
        try {
            var look = ConfigService.get().roadAppearance();
culvertMaxStations = Math.max(0, Math.min(16, look.culvertMaxStations()));
            // 0.9.052（D-13）：culvertEnabled=false 时**施工端不建涵洞**（Road.java:353 才读它），
            // 但寻路这一侧从来没读过这个开关 —— 于是 ≤6 站浅水仍按涵洞价（2/站）定价，
            // A* 认为"直接过很便宜"就选穿越，施工阶段却铺普通路面、或被 FinalRoadWaterValidator 打回。
            // 把档位宽度置 0 即彻底关掉涵洞档，价格自然落到窄水/宽水，选线与施工口径重新一致。
            if (!look.culvertEnabled()) {
                culvertMaxStations = 0;
            }
            culvertMaxWaterDepth = Math.max(1, Math.min(4, look.culvertMaxWaterDepth()));
        } catch (Throwable ignored) { }
        // R7（0.9.003，0.9.059 收紧）：长度上界可证明剪枝。
        // 旧界 max(原走廊长+200, 原走廊长×3.0) 比真机那条 3.63 倍绕行还松，等于没剪；
        // 现在换成 max(直连×1.6, 原走廊长×1.05)（见 lengthCapFor 的等价性/剪枝安全性说明）。
        // 任何经过某节点的解，其**返回路径长度**下界为 g_len + hypot(到目标) - 两端网格吸附偏差，
        // 一旦该下界已超过上界，这个解必然被拒 ⇒ 剪掉不改变"≤ cap 的解"的结果集。
        double chord = SearchBudgetPolicy.chordLength(original);
        double originalLength = AccurateGradeRepairPlanner.routeLength(original);
        // 0.9.062（①）：factor / cap 要等窗口网格采完之后才能定 —— steep 判据要用那张网格的高度。
        double lengthBound;
        // 两端偏差各 <= step*sqrt(2)，取 4*step (> 2.83*step) 做安全余量。
        double lengthSlack = 4.0D * step;
        boolean lengthBoundPrune = SearchBudgetPolicy.lengthBoundPruneEnabled();
        int prunedByLength = 0;
        Map<Long, AccurateHeightSample> samples = sampler.samplePositions(requests);
        Map<Long, Integer> heights = new HashMap<>(samples.size() * 2);
        for (BlockPos request : requests) {
            AccurateHeightSample sample = samples.get(AccurateHeightSample.key(request.getX(), request.getZ()));
            if (sample != null) {
                heights.put(key(request.getX(), request.getZ()), sampler.surfaceHeight(sample));
            }
        }
        // 0.9.062（①）：策略感知的长度界。判据只读上面这张**已经采过**的窗口网格（heights map），
        // 不发起任何新的地形查询；弦被圆心窗口截断时采不到足够的点 ⇒ steep=false ⇒ 仍是 1.6。
        boolean steepChord = SearchBudgetPolicy.steepLengthCapEnabled()
                && SearchBudgetPolicy.chordIsSteep(SearchBudgetPolicy.chordProfile(heights, start, goal, bounds.minX(), bounds.minZ(), step),
                SearchBudgetPolicy.chordSampleSpacing(start, goal, step));
        double lengthFactor = SearchBudgetPolicy.detourFactorFor(steepChord);
        lengthBound = SearchBudgetPolicy.lengthCapFor(chord, originalLength, steepChord);
        // 0.9.009：窗口内一次性建「到最近湿列」的距离场（两遍 chamfer，O(窗口面积)），
        // 之后每次邻居展开只做一次数组读 —— 不做逐邻居查河，expanded 不会因此上涨。
        int[] riverDistanceField = riverPenalty > 0.0D && riverRadius > 0
                ? WaterCostModel.buildRiverDistanceField(bounds, step, samples) : null;
        int riverDistanceGridW = riverDistanceField == null ? 0
                : (bounds.maxX() - bounds.minX()) / step + 1;

        int startX = pinnedEndpoints ? start.getX() : AccurateGradeRepairPlanner.nearestGrid(start.getX(), bounds.minX(), step);
        int startZ = pinnedEndpoints ? start.getZ() : AccurateGradeRepairPlanner.nearestGrid(start.getZ(), bounds.minZ(), step);
        int goalX = pinnedEndpoints ? goal.getX() : AccurateGradeRepairPlanner.nearestGrid(goal.getX(), bounds.minX(), step);
        int goalZ = pinnedEndpoints ? goal.getZ() : AccurateGradeRepairPlanner.nearestGrid(goal.getZ(), bounds.minZ(), step);
        int startGridX = Math.floorDiv(startX, step) * step;
        int startGridZ = Math.floorDiv(startZ, step) * step;
        boolean offGridStart = pinnedEndpoints && (startX != startGridX || startZ != startGridZ);
        boolean offGridGoal = pinnedEndpoints && (Math.floorMod(goalX, step) != 0 || Math.floorMod(goalZ, step) != 0);
        Integer startY = heights.get(key(startX, startZ));
        Integer goalY = heights.get(key(goalX, goalZ));
        if (startY == null || goalY == null) return null;
        // 完整路幅冲突可能发生在深洞内，修复必须接回已定稿路面，不能重新吸到山顶。
        if (pinnedEndpoints) {
            AccurateGradeRepairPlanner.LOGGER.info("【局部候选固定定稿接坡】 [ROAD-LOCAL-ENDPOINTS] start={} goal={} sampledY={}/{} floor={} step={} tunnel={} pinnedXZ=true",
                    start, goal, startY, goalY, tunnelFloorY, step, allowTunnel);
            startY = start.getY();
            goalY = goal.getY();
        }
        if (profilePerTwo >= 0) {
            double previousCap = lengthBound;
            lengthBound = SearchBudgetPolicy.profileLengthBudget(lengthBound, originalLength, Math.abs((double) goalY - startY), step, profilePerTwo);
            AccurateGradeRepairPlanner.LOGGER.info("【局部候选按实际爬升预留路程】 [ROAD-LOCAL-GRADE] perTwo={} stationStep=1 verticalStep=1 rise={} lengthCap={} previousCap={}",
                    profilePerTwo, Math.abs((double) goalY - startY), lengthBound, previousCap);
        }

        // 纵断面局部搜索沿用现有配置的启发权重，优先把有限展开投向能接回定高终点的层。
        // 未带正式纵坡约束的旧调用仍使用原来的 A* 权重 1，避免改变其它修复口径。
        double searchHeuristicWeight = profilePerTwo >= 0 && Double.isFinite(config.heuristicWeight())
                ? Math.max(0.0D, config.heuristicWeight()) : 1.0D;
        if (roadWidth > 0) AccurateGradeRepairPlanner.LOGGER.info("【局部候选启发权重】 [ROAD-LOCAL-HEURISTIC] profilePerTwo={} weight={}",
                profilePerTwo, searchHeuristicWeight);

        Node first = new Node(startX, startY, startZ, -1, 0.0D, 0.0D, 0,
                allowTunnel && roadWidth > 0 ? pinnedTunnelHeuristic(
                        AccurateGradeRepairPlanner.heuristic(startX, startZ, goalX, goalZ), startY, goalY, step, profilePerTwo)
                        * searchHeuristicWeight
                        : AccurateGradeRepairPlanner.heuristic(startX, startZ, goalX, goalZ) * searchHeuristicWeight, null);
        var frontiers = new LocalCandidateFrontiers(first, goalX, goalZ, profilePerTwo >= 0 && accept != null,
                expandedStateLimit, searchDeadlineNanos);
        int expanded = 0;
        int footprintPruned = 0;
        int footprintDeferred = 0;
        int[] foldTriggers = new int[1];
        int gradePruned = 0;
        var rejectedPaths = accept == null ? null : new ArrayList<List<BlockPos>>(3);
        while (expanded < expandedStateLimit && System.nanoTime() < searchDeadlineNanos
                && frontiers.prepare(expanded, System.nanoTime())) {
            Node current = frontiers.poll();
            if (!frontiers.current(current)) continue;
            if (current.x() == goalX && current.z() == goalZ && (!pinnedEndpoints || current.y() == goalY)) {
                List<BlockPos> route = AccurateGradeRepairPlanner.reconstruct(current);
                route.set(0, start);
                route.set(route.size() - 1, goal);
                if (accept != null) {
                    if (rejectedPaths.contains(route)) continue;
                    boolean accepted = accept.test(route);
                    AccurateGradeRepairPlanner.LOGGER.info("【局部候选完整规划验收】 [ROAD-LOCAL-CANDIDATE] candidate={} objective={} tunnel={} width={} stations={} length={} engineeringCost={} expanded={} accepted={}",
                            rejectedPaths.size() + 1, frontiers.objective(), allowTunnel, roadWidth, route.size(),
                            AccurateGradeRepairPlanner.routeLength(route), current.cost(), expanded, accepted);
                    if (!accepted) {
                        rejectedPaths.add(List.copyOf(route));
                        // 正式候选仍共三次验收；首条拒绝后在原额度内预留一次不同目标父链。
                        if (rejectedPaths.size() < 3) {
                            frontiers.rejected(expanded, System.nanoTime());
                            continue;
                        }
                        frontiers.finish("candidate_limit", expanded);
                        AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(true);
                        SearchBudgetPolicy.recordLocalSearchDiag(expanded, expandedStateLimit, allowTunnel, localStructureDetour,
                                searchStartedAt, false, true, prunedByLength, "candidate_limit");
                        if (roadWidth > 0) AccurateGradeRepairPlanner.LOGGER.info("【局部选线完整路幅预筛】 [ROAD-LOCAL-FOOTPRINT] width={} rejected={} gradeRejected={} perTwo={} expanded={} triggered={} deferred={} hintExcess={} result=candidate_limit",
                                roadWidth, footprintPruned, gradePruned, profilePerTwo, expanded, foldTriggers[0], footprintDeferred, roadWidth / 2.0D);
                        return null;
                    }
                }
                AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(false);
                frontiers.finish("found", expanded);
                SearchBudgetPolicy.recordLocalSearchDiag(expanded, expandedStateLimit, allowTunnel,
                        localStructureDetour, searchStartedAt, true, false, prunedByLength);
                // 0.9.059（③）：长度上界诊断（cap 与这条路的实际长度、弦长同框）。
                // 0.9.062（①）：steep/factor 是这一趟真正用的那两个数。
                SearchBudgetPolicy.recordLengthCapDiag(lengthBound, lengthFactor, steepChord, chord, originalLength,
                        AccurateGradeRepairPlanner.routeLength(route), prunedByLength, expanded, true);
                if (roadWidth > 0) AccurateGradeRepairPlanner.LOGGER.info("【局部选线完整路幅预筛】 [ROAD-LOCAL-FOOTPRINT] width={} rejected={} gradeRejected={} perTwo={} expanded={} triggered={} deferred={} hintExcess={} result=found",
                        roadWidth, footprintPruned, gradePruned, profilePerTwo, expanded, foldTriggers[0], footprintDeferred, roadWidth / 2.0D);
                return route;
            }
            expanded++;
            frontiers.expanded();
            if ((expanded & 2047) == 0) {
                // 0.9.001：原循环体内完全没有中断检查 —— 建路 worker 被取消后这条 A*
                // 仍会跑满 90 000 次展开（真机 95 秒）。语义与同文件
                // prepareLocalStructureCircle 的处理一致：立刻转成 CancellationException。
                if (Thread.currentThread().isInterrupted()) {
                    SearchBudgetPolicy.recordLocalSearchDiag(expanded, expandedStateLimit, allowTunnel,
                            localStructureDetour, searchStartedAt, false, false, prunedByLength);
                    throw new java.util.concurrent.CancellationException(
                            "interrupted during local grade repair search");
                }
                InitialGenerationProgressTracker.advanceCurrentRoadTask(
                        240 + (int) Math.min(280L, expanded * 280L / expandedStateLimit),
                        "road_grade_search");
            }
            Node parent = current.parent();
            // 定稿接点可位于网格之间。入口连到所在格四角，出口补实际短边，不能事后改写端点。
            boolean entryLink = offGridStart && parent == null;
            int neighbors = entryLink ? 4 : AccurateGradeRepairPlanner.DIRECTIONS.length;
            boolean exitLink = (offGridGoal || entryLink)
                    && Math.max(Math.abs(current.x() - goalX), Math.abs(current.z() - goalZ)) <= step;
            for (int direction = 0; direction < neighbors + (exitLink ? 1 : 0); direction++) {
                int nextX = direction == neighbors ? goalX : entryLink
                        ? startGridX + (direction & 1) * step : current.x() + AccurateGradeRepairPlanner.DIRECTIONS[direction][0] * step;
                int nextZ = direction == neighbors ? goalZ : entryLink
                        ? startGridZ + (direction / 2) * step : current.z() + AccurateGradeRepairPlanner.DIRECTIONS[direction][1] * step;
                if (nextX == current.x() && nextZ == current.z()) continue;
                // 同一条边折回不能靠改变 Y 爬升。施工无法为折返点确定断面，搜相邻新列继续爬坡。
                if (parent != null && nextX == parent.x() && nextZ == parent.z()) continue;
                if (!bounds.contains(nextX, nextZ)) continue;
                if (conflictCenter != null
                        && horizontalDistanceSquared(nextX, nextZ, conflictCenter.getX(), conflictCenter.getZ())
                        > (long) radius * radius) continue;
                Integer terrainY = heights.get(key(nextX, nextZ));
                if (terrainY == null) continue;
                // 0.9.011：陆路闸门那一趟把湿列整列禁行。端点例外 —— 它们本来就在岸上，
                // 而且后面会被强制吸附到 startY / goalY。
                if (wetBlocked
                        && !(nextX == goalX && nextZ == goalZ)
                        && !(nextX == startX && nextZ == startZ)
                        && WaterCostModel.isWetColumn(samples.get(AccurateHeightSample.key(nextX, nextZ)))) {
                    continue;
                }
                int[] candidateYs;
                // 固定接坡可能高于本列地表；先取定稿高程，再由下面的坡度与占地检查验收。
                if (nextX == goalX && nextZ == goalZ) candidateYs = new int[]{goalY};
                else if (nextX == startX && nextZ == startZ) candidateYs = new int[]{startY};
                else candidateYs = allowTunnel
                            ? SearchBudgetPolicy.reachableTunnelHeights(terrainY, profilePerTwo >= 0 ? 1 : step, tunnelFloorY, current.y(),
                                    (int) Math.floor(Math.hypot(nextX - current.x(), nextZ - current.z())))
                            : new int[]{terrainY};
                for (int nextY : candidateYs) {
                double horizontal = Math.hypot(nextX - current.x(), nextZ - current.z());
                int rise = Math.abs(nextY - current.y());
                if (rise > Math.floor(horizontal)) continue;
                // 搜索网格只决定一次走多远；正式新窗口逐格落站，不能按两格一站多要求一倍坡长。
                int stationParts = Math.max(1, Math.max(Math.abs(nextX - current.x()), Math.abs(nextZ - current.z())));
                if (profilePerTwo >= 0 && !profileGradeAllowed(current, nextY, stationParts, profilePerTwo)) {
                    gradePruned++;
                    continue;
                }
                // R7：长度上界剪枝放在最贵的 edgeIntersectsProtected / obstacle.blocked 之前，
                // 只用一个已算好的启发值做比较。能到这里说明垂直与网格都已通过。
                double remaining = AccurateGradeRepairPlanner.heuristic(nextX, nextZ, goalX, goalZ);
                double nextLength = current.length() + horizontal;
                if (lengthBoundPrune && nextLength + remaining - lengthSlack > lengthBound) {
                    prunedByLength++;
                    continue;
                }
                // 未指定正式单位坡限的旧入口保留原廉价预筛，避免改变其预算与候选行为。
                if (roadWidth > 0 && profilePerTwo < 0 && legacyFoldConflicts(current, nextX, nextY, nextZ, roadWidth, allowTunnel)) {
                    footprintPruned++;
                    continue;
                }
                var foldClash = roadWidth > 0 && profilePerTwo >= 0 ? findFoldClash(current, nextX, nextY, nextZ,
                        roadWidth, allowTunnel, heights, samples, foldTriggers) : null;
                double foldPenalty = 0.0D;
                if (foldClash != null) {
                    if (foldClash.deferred()) {
                        footprintDeferred++;
                        // 未确认的洞壳只能影响比选代价，完整干燥覆土尚未采齐时不能宣告无路。
                        foldPenalty = 90.0D * horizontal;
                    } else footprintPruned++;
                    if (foldClash.deferred() ? footprintDeferred <= 3 : footprintPruned <= 3) {
                        AccurateGradeRepairPlanner.LOGGER.info("【局部近折返施工列判据】 [ROAD-LOCAL-FOOTPRINT] reason=stable_shared_column action={} source={} mode={} stations={}/{} column={} separation={} tailDeferred=6",
                                foldClash.deferred() ? "deferred" : "hard", foldClash.deferred() ? foldClash.deferredReason()
                                        : foldClash.tunnel() ? "sampled_full_shell" : "surface_columns",
                                foldClash.tunnel() ? "tunnel_proposal" : "surface", foldClash.earlier(), foldClash.later(),
                                foldClash.column(), foldClash.separation());
                    }
                    if (!foldClash.deferred()) continue;
                }
                BlockPos currentPos = new BlockPos(current.x(), current.y(), current.z());
                BlockPos nextPos = new BlockPos(nextX, nextY, nextZ);
                if (ConflictDetector.edgeIntersectsProtected(currentPos, nextPos,
                        Math.max(0, structureClearance))
                        || obstacle.blocked(currentPos, nextPos)) continue;

                double grade = rise / Math.max(1.0D, horizontal);
                AccurateHeightSample nextSample = samples.get(AccurateHeightSample.key(nextX, nextZ));
                boolean wet = WaterCostModel.isWetColumn(nextSample);
                // (b) 过河代价按「连续水站数」递增，替换原来的固定 1200：3 步 650 / 50 步 7700。
                int nextWetRun = wet ? current.wetRun() + 1 : 0;
                // 过河总价 T(run)：run <= culvertMaxStations 且水深 <= culvertMaxWaterDepth 时
                // = run × culvertCostPerStation（3 站 6、6 站 12）；否则 = base + per × run
                // （7 站 1250、10 站 1700、50 站 7700）。A* 是增量代价，所以按 T 的「边际」收费：
                // 第 k 个湿步收 T(k) - T(k-1) ⇒ 跨过涵洞上限那一步会一次性补上断崖差额。
                int wetDepth = wet
                        ? Math.max(0, nextSample.worldSurfaceWg() - nextSample.oceanFloorWg())
                        : 0;
                double waterPenalty = 0.0D;
                if (wet) {
                    double total = WaterCostModel.waterCrossingCost(nextWetRun, wetDepth, wideBase, widePer,
                            culvertPerStation, culvertMaxStations, culvertMaxWaterDepth,
                            narrowWaterMax, narrowWaterPer, step);
                    double previous = nextWetRun > 1
                            ? WaterCostModel.waterCrossingCost(nextWetRun - 1, wetDepth, wideBase, widePer,
                                    culvertPerStation, culvertMaxStations, culvertMaxWaterDepth,
                                    narrowWaterMax, narrowWaterPer, step)
                            : 0.0D;
                    waterPenalty = Math.max(0.0D, total - previous);
                }
                // (a) 临河距离惩罚：距最近湿列越近越贵，在水里加满；O(1) 查距离场。
                double riverCost = WaterCostModel.riverProximityCost(
                        WaterCostModel.riverDistanceBlocks(riverDistanceField, riverDistanceGridW, bounds, step,
                                nextX, nextZ),
                        riverPenalty, riverRadius);
                double turnPenalty = current.direction() < 0 || current.direction() == direction ? 0.0D : 4.0D;
                double tunnelPenalty = Math.max(0, terrainY - nextY) * 2.5D;
                double nextCost = current.cost() + horizontal + rise * VERTICAL_COST + tunnelPenalty
                        + grade * grade * GRADE_COST + waterPenalty + riverCost + turnPenalty
                        + foldPenalty + obstacle.penalty(currentPos, nextPos, current.length());
                int incomingRise = profilePerTwo < 0 ? 0 : nextY - current.y()
                        - Math.round((float) (nextY - current.y()) * (stationParts - 1) / stationParts);
                StateKey state = new StateKey(nextX, nextY, nextZ, direction, incomingRise);
                if (!frontiers.improves(state, nextCost, nextLength)) continue;
                double remainingHeuristic = allowTunnel && roadWidth > 0
                        ? pinnedTunnelHeuristic(remaining, nextY, goalY, step, profilePerTwo) : remaining;
                Node next = new Node(nextX, nextY, nextZ, direction, nextCost, nextLength,
                        nextWetRun, nextCost + remainingHeuristic * searchHeuristicWeight, current, incomingRise);
                frontiers.offer(next);
                }
            }
        }
        // 状态键没有完整父链；队列耗尽只说明本次搜索未交付，不代表所有折返走法都已排除。
        // 状态或墙钟额度中断仍返回 null 交回上层换方案，诊断必须保留本次停止原因。
        // 队列尚有状态即为额度中断，状态上限与墙钟上限都不能被陆路闸门当作确实无路。
        boolean budgetExhausted = frontiers.hasWork();
        frontiers.finish(budgetExhausted ? "budget_exhausted" : "queue_empty", expanded);
        AccurateGradeRepairPlanner.LAST_SEARCH_BUDGET_EXHAUSTED.set(budgetExhausted);
        SearchBudgetPolicy.recordLocalSearchDiag(expanded, expandedStateLimit, allowTunnel,
                localStructureDetour, searchStartedAt, false, budgetExhausted, prunedByLength);
        SearchBudgetPolicy.recordLengthCapDiag(lengthBound, lengthFactor, steepChord, chord, originalLength, -1.0D,
                prunedByLength, expanded, false);
        if (roadWidth > 0) AccurateGradeRepairPlanner.LOGGER.info("【局部选线完整路幅预筛】 [ROAD-LOCAL-FOOTPRINT] width={} rejected={} gradeRejected={} perTwo={} expanded={} triggered={} deferred={} hintExcess={} result=no_path",
                roadWidth, footprintPruned, gradePruned, profilePerTwo, expanded, foldTriggers[0], footprintDeferred, roadWidth / 2.0D);
        return null;
    }

    static boolean profileGradeAllowed(Node current, int nextY, int parts, int perTwo) {
        int previous = current.y() - current.incomingRise();
        int last = current.y();
        boolean hasPrevious = current.parent() != null;
        // 与正式新窗口相同地逐格插值。相邻及隔站坡限按实际施工站检查，粗网格不能跳过平台。
        for (int part = 1; part <= parts; part++) {
            int y = current.y() + Math.round((float) (nextY - current.y()) * part / parts);
            if (Math.abs(y - last) > Math.max(1, (perTwo + 1) / 2)
                    || hasPrevious && Math.abs(y - previous) > perTwo) return false;
            previous = last;
            last = y;
            hasPrevious = true;
        }
        return true;
    }

    static double pinnedTunnelHeuristic(double horizontal, int y, int goalY, int step) {
        return pinnedTunnelHeuristic(horizontal, y, goalY, step, -1);
    }

    static double pinnedTunnelHeuristic(double horizontal, int y, int goalY, int step, int perTwo) {
        double rise = Math.abs((long) goalY - y);
        if (perTwo > 0) {
            // 至少要付出隔站坡限要求的行程，首末各留一个网格的短接余量，仍是代价下界。
            horizontal = Math.max(horizontal, 2.0D * rise / perTwo - 1.0D - 2.0D * step);
        }
        // 每步整格高差，dy²至少为|dy|，单步水平距²至多2*step²。
        // 把必付爬升及坡度代价的下界交给A*，避免深洞窗口只按XZ距离向无助于接坡的层扩散。
        double gradeFloor = GRADE_COST / (2.0D * step * step);
        return Math.max(horizontal, rise) + rise * (VERTICAL_COST + gradeFloor);
    }

    static boolean foldConflicts(Node current, int nextX, int nextY, int nextZ, int width, boolean tunnel) {
        return findFoldClash(current, nextX, nextY, nextZ, width, tunnel, null, null, null) != null;
    }

    private static PathMetricsOps.LocalFoldClash findFoldClash(Node current, int nextX, int nextY, int nextZ,
            int width, boolean allowTunnel, Map<Long, Integer> heights, Map<Long, AccurateHeightSample> samples,
            int[] triggers) {
        if (!mayFoldNearStableSection(current, nextX, nextY, nextZ, width, allowTunnel)) return null;
        if (triggers != null) triggers[0]++;
        var path = AccurateGradeRepairPlanner.reconstruct(current);
        path.add(new BlockPos(nextX, nextY, nextZ));
        boolean[] tunnel = new boolean[path.size()];
        // 允许隧道时只构造壳几何提案；完整已采干壳覆土确认后才可硬筛，其余记风险。
        Arrays.fill(tunnel, allowTunnel);
        return PathMetricsOps.findStableLocalFold(path, width, tunnel, samples, heights);
    }

    private static boolean legacyFoldConflicts(Node current, int nextX, int nextY, int nextZ, int width, boolean tunnel) {
        int lowX = Math.min(current.x(), nextX), highX = Math.max(current.x(), nextX);
        int lowZ = Math.min(current.z(), nextZ), highZ = Math.max(current.z(), nextZ);
        int lowY = Math.min(current.y(), nextY), highY = Math.max(current.y(), nextY);
        double length = current.length() + Math.hypot(nextX - current.x(), nextZ - current.z());
        for (Node node = current.parent(); node != null; node = node.parent()) {
            Node before = node.parent() == null ? node : node.parent();
            if (Math.max(node.x(), before.x()) + width < lowX || Math.min(node.x(), before.x()) - width > highX
                    || Math.max(node.z(), before.z()) + width < lowZ || Math.min(node.z(), before.z()) - width > highZ) continue;
            int oldLow = Math.min(node.y(), before.y()), oldHigh = Math.max(node.y(), before.y());
            if (Math.max(highY, oldHigh) - Math.min(lowY, oldLow) < 2) continue;
            if (tunnel && Math.max(lowY, oldLow) - Math.min(highY, oldHigh) >= CoarseHeightAwarePlanner.foldClearance()) continue;
            double chord = Math.hypot(nextX - node.x(), nextZ - node.z());
            if (length - node.length() <= chord + width) continue;
            if (CoarseHeightAwarePlanner.withinRoadWidth(current.x(), current.z(), nextX, nextZ,
                    before.x(), before.z(), node.x(), node.z(), width)) return true;
        }
        return false;
    }

    private static boolean mayFoldNearStableSection(Node current, int nextX, int nextY, int nextZ,
            int width, boolean tunnel) {
        int lowX = Math.min(current.x(), nextX), highX = Math.max(current.x(), nextX);
        int lowZ = Math.min(current.z(), nextZ), highZ = Math.max(current.z(), nextZ);
        int lowY = Math.min(current.y(), nextY), highY = Math.max(current.y(), nextY);
        int tail = 0;
        for (Node node = current; node.parent() != null && tail < 6; node = node.parent()) {
            var before = node.parent();
            tail += Math.max(Math.abs(node.x() - before.x()), Math.abs(node.z() - before.z()));
            lowX = Math.min(lowX, before.x()); highX = Math.max(highX, before.x());
            lowZ = Math.min(lowZ, before.z()); highZ = Math.max(highZ, before.z());
            lowY = Math.min(lowY, before.y()); highY = Math.max(highY, before.y());
        }
        int reach = width + (tunnel ? 4 : 0) + 6;
        double length = current.length() + Math.hypot(nextX - current.x(), nextZ - current.z());
        boolean nearBend = false;
        for (Node node = current.parent(); node != null; node = node.parent()) {
            Node before = node.parent() == null ? node : node.parent();
            lowY = Math.min(lowY, before.y()); highY = Math.max(highY, before.y());
            if (nearBend && (long) highY - lowY >= 2) return true;
            if (Math.max(node.x(), before.x()) + reach < lowX || Math.min(node.x(), before.x()) - reach > highX
                    || Math.max(node.z(), before.z()) + reach < lowZ || Math.min(node.z(), before.z()) - reach > highZ) continue;
            double chord = Math.hypot(nextX - node.x(), nextZ - node.z());
            // 普通转弯不重复装配洞壳；近距回折才给提示，其余仍由完整候选终验收口。
            nearBend |= length - node.length() > chord + width / 2.0D;
            if (nearBend && (long) highY - lowY >= 2) return true;
        }
        return false;
    }
}
