/* 文件职责：按方向边代价在八邻格传播到达时间，复用成本缓存和最小堆。 */
package net.shiroha233.roadweaver.metric;

import java.util.Arrays;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 地形代价场求解器，保留原快速行进入口以兼容现有调用。
 *
 * <p>同一源点的到达时间可供多个目标读取。实例复用堆和地形成本缓存，
 * 调用方必须串行使用同一实例。</p>
 *
 * <p>传播和回溯使用同一方向边代价。八方向的几何偏差由后续弹性带平滑。</p>
 *
 * <h2>离散格式</h2>
 * <p>每条八邻边以两端局部方向代价的均值乘实际边长作为权重，最小堆按累计代价冻结节点。
 * 斜向边保留地形梯度交叉项，硬禁格、禁行边与对角穿角在扩展时阻断。</p>
 *
 * <h2>复杂度</h2>
 * <p>{@code O(n log n)}，{@code n} 是网格点数。堆按 T 递增弹出（Dijkstra 结构）。</p>
 *
 * @see FinslerMetric
 * @see ArrivalTimeField
 */
public final class FastMarchingSolver {

    private static final Logger LOGGER = LoggerFactory.getLogger("roadweaver");
    private static final boolean TRACE = "on".equalsIgnoreCase(System.getProperty("roadweaver.fmmTimings"));

    /** 不可达。 */
    static final double UNREACHABLE = Double.POSITIVE_INFINITY;

    private final FinslerMetric metric;
    // 同一求解器的多源传播是串行的，和慢度数组一样复用存储，避免每个入队项新建对象。
    private final Frontier queue = new Frontier();

    // 三项方向代价系数使用密集数组时降低分页阈值，避免大网格承担过高的固定载荷。
    static final int PAGED_THRESHOLD = 1 << 21;
    private final int pagedThreshold;
    private GridLayout cachedGrid;
    private FmmCostCache cachedCosts;

    public FastMarchingSolver(FinslerMetric metric) {
        this(metric, PAGED_THRESHOLD);
    }

    /** 采样适配器与传播共用规模分界，避免稠密预计算把按需瓦片立即扫满。 */
    public static boolean usesPagedStorage(GridLayout grid) {
        return grid.arrayLength() >= PAGED_THRESHOLD;
    }

    /** 包内入口让离线对拍能在小夹具强制两种存储；生产不增加配置或改变搜索域。 */
    FastMarchingSolver(FinslerMetric metric, int pagedThreshold) {
        if (metric == null) throw new IllegalArgumentException("metric 不能为 null");
        if (pagedThreshold < 0) throw new IllegalArgumentException("negative paging threshold");
        this.metric = metric;
        this.pagedThreshold = pagedThreshold;
    }

    /**
     * 从源点求解到达时间场（跑到队列耗尽）。
     *
     * @param sourceX 源点 x（方块坐标）
     * @param sourceZ 源点 z（方块坐标）
     * @return 到达时间场（不可变快照）
     */
    public ArrivalTimeField solve(int sourceX, int sourceZ) {
        return solveInternal(sourceX, sourceZ, null);
    }

    /**
     * 只求解到「目标格被冻结」为止。
     *
     * <h2>为什么结果与全场求解逐位相同</h2>
     * <p>FMM 按 T 递增弹出并冻结，被冻结的格子其 T 即为最终值。目标格被弹出的那一刻，
     * 所有 {@code t[u] < t_target} 的格都已冻结：{@code t[u]} 是「历次入队键的最小值」，
     * 若它小于 {@code t_target}，对应的队列条目必然先于目标被弹出 ⇒ u 已冻结。</p>
     *
     * <p>而回溯（{@link ArrivalTimeField#pathTo}）只走 {@code nt < bestTime ≤ t_target}
     * 的邻居（严格递减），所以它<b>只会访问已冻结的格</b>，绝不会读到未冻结格的
     * 临时（偏高）值。⇒ 回溯出的路径与全场求解完全相同。</p>
     *
     * <p><b>注意</b>：返回的场里未被冻结的格子保留的是临时值（偏高的上界），
     * 因此只能用于「读目标点 + 回溯」，不要拿 {@link ArrivalTimeField#at} 去读别的点。</p>
     */
    public ArrivalTimeField solve(int sourceX, int sourceZ, int targetX, int targetZ) {
        GridLayout grid = layout(metric.terrain());
        FmmTargets targets = new FmmTargets(grid.arrayLength(), 1);
        targets.add(grid.snapX(targetX) + grid.snapZ(targetZ) * grid.columns());
        return solveInternal(sourceX, sourceZ, targets);
    }

    /**
     * 求解到「给定的全部目标格都冻结」为止。
     *
     * <p>给测地距离矩阵用：它只需要矩阵节点位置上的最终 T，不需要把整张场铺完。
     * 若某个目标不可达，它会一直留在未冻结状态，于是队列自然跑空、该目标保持 ∞ ——
     * 与全场求解的结论一致。</p>
     *
     * @param targetsX 目标 x 坐标数组
     * @param targetsZ 目标 z 坐标数组（与 x 等长）
     */
    public ArrivalTimeField solveReachingAll(int sourceX, int sourceZ,
                                             int[] targetsX, int[] targetsZ) {
        if (targetsX == null || targetsZ == null || targetsX.length != targetsZ.length) {
            throw new IllegalArgumentException("目标坐标数组不能为 null 且长度必须相等");
        }
        GridLayout grid = layout(metric.terrain());
        FmmTargets targets = new FmmTargets(grid.arrayLength(), targetsX.length);
        for (int i = 0; i < targetsX.length; i++) {
            targets.add(grid.snapX(targetsX[i]) + grid.snapZ(targetsZ[i]) * grid.columns());
        }
        return solveInternal(sourceX, sourceZ, targets);
    }

    /** 从多个可接入的粗格传播，只到首个合法出口。调用方已按实际短边核验两侧的接点。 */
    public ArrivalTimeField solveBetweenConnectors(int[][] sources, int[][] destinations) {
        if (sources.length == 0 || destinations.length == 0) {
            throw new IllegalArgumentException("端点至少需要一个已验证的接点");
        }
        GridLayout grid = layout(metric.terrain());
        FmmTargets targets = new FmmTargets(grid.arrayLength(), destinations.length);
        for (int[] point : destinations) targets.add(grid.snapX(point[0]) + grid.snapZ(point[1]) * grid.columns());
        return solveInternal(sources[0][0], sources[0][1], targets, sources, true);
    }

    private FmmCostCache costs(GridLayout grid, boolean paged) {
        // 多源串行求解共享同一份不可变度量，页内代价只准备一次；布局也参与复用判据。
        if (!grid.equals(cachedGrid) || cachedCosts == null) {
            cachedCosts = new FmmCostCache(metric, grid, paged);
            cachedGrid = grid;
        }
        return cachedCosts;
    }

    private ArrivalTimeField solveInternal(int sourceX, int sourceZ,
                                           FmmTargets targets) {
        return solveInternal(sourceX, sourceZ, targets, null, false);
    }

    private ArrivalTimeField solveInternal(int sourceX, int sourceZ,
                                           FmmTargets targets, int[][] connectorSources, boolean stopAtAnyTarget) {
        net.shiroha233.roadweaver.util.TaskFailures.throwIfInterrupted();
        TerrainField terrain = metric.terrain();
        int minX = terrain.minX();
        int minZ = terrain.minZ();
        // 网格尺寸用**采样点数**而不是方块跨度：步长 > 1 时两者不同。
        // 步长只影响网格间距（等距 1 格关系变成 step 格关系），
        // 对外仍然是逐格定义的地形。
        int w = terrain.columns();
        int d = terrain.rows();
        int step = terrain.step();
        // 外部场也必须先过布局检查，不能先调用世界查询或分配缓存再发现溢出。
        int size = layout(terrain).arrayLength();
        if (!terrain.contains(sourceX, sourceZ)) {
            // 区域外源点返回全不可达场，由单路调用方沿现有失败流程处理。
            LOGGER.warn("RoadWeaver FMM: 源点 ({},{}) 不在采样区域内 [{},{}]~[{},{}]，返回不可达场",
                    sourceX, sourceZ, minX, minZ, minX + (w - 1) * step, minZ + (d - 1) * step);
            return ArrivalTimeField.unreachable(minX, minZ, w, d, step, metric);
        }
        if (!metric.isPassable(sourceX, sourceZ)) {
            // 2026-11-14 修复：源点落在硬障碍格时**不抛异常**。
            // 结构与目标点完全对称：目标点不可通行时 FMM 正常输出不可达时间场，
            // BandRouteSolver 返回 unreachable()，RawPathSearch 走降级重搜；
            // 源点也必须走同一条路 —— 否则一个村庄边缘的端点会瘫痪整片区域的规划。
            LOGGER.warn("RoadWeaver FMM: 源点 ({},{}) 是硬不可通行格，返回不可达场（上层将走降级重搜）",
                    sourceX, sourceZ);
            return ArrivalTimeField.unreachable(minX, minZ, w, d, step, metric);
        }

        long began = TRACE ? System.nanoTime() : 0;
        boolean paged = size >= pagedThreshold;
        FmmCostCache costs = costs(layout(terrain), paged);
        long prepared = TRACE ? System.nanoTime() : 0;

        // 2026-11-14 修复：源点下标原来用向下取整 `(x - minX) / step`，
        // 与障碍场/地形场的 Math.round（就近吸附）口径冲突 —— step=8 时错位最多 7 格，
        // 源点被注入到与它实际位置差一个路宽的格子里。统一为就近吸附 + clamp 兜底。
        GridLayout grid = layout(terrain);
        int sourceIx = grid.snapX(sourceX);
        int sourceIz = grid.snapZ(sourceZ);
        int sourceIndex = sourceIx + sourceIz * w;
        // 真实端点合法不代表吸附格合法；硬禁格不能作为传播起点。
        if (!costs.passable(sourceIndex)) {
            LOGGER.warn("RoadWeaver FMM: 源点 ({},{}) 吸附到硬不可通行格，返回不可达场", sourceX, sourceZ);
            return ArrivalTimeField.unreachable(minX, minZ, w, d, step, metric);
        }

        FmmWorkspace workspace = new FmmWorkspace(size, paged);
        FmmValues t = workspace.values;
        queue.clear();
        int seedCount = 0;
        if (connectorSources == null) {
            t.set(sourceIndex, 0.0);
            queue.offer(0.0, sourceIndex);
            seedCount++;
        } else {
            // 各接点都是可回到真实入口的粗格，回溯到任一零值即可接回入口。
            for (int[] source : connectorSources) {
                int index = grid.snapX(source[0]) + grid.snapZ(source[1]) * w;
                if (t.get(index) == 0.0 || !costs.passable(index)) continue;
                t.set(index, 0.0);
                queue.offer(0.0, index);
                seedCount++;
            }
        }

        int stopCount = targets == null ? 0 : targets.count();
        int remainingStops = stopCount;
        int frozenCount = 0, offers = seedCount, peak = seedCount;

        int iterations = 0;
        while (!queue.isEmpty()) {
            if ((iterations++ & 1023) == 0) net.shiroha233.roadweaver.util.ComputeService.checkpoint();
            int index = queue.poll();
            if (workspace.frozen(index)) continue;          // 过期条目
            workspace.freeze(index);
            if (TRACE) frozenCount++;

            // 目标早停：目标格冻结即为最终值，且回溯只会访问更小的 T（都已冻结）。
            if (targets != null && targets.contains(index)) {
                if (--remainingStops <= 0 || stopAtAnyTarget) break;
            }

            int ix = index % w;
            int iz = index / w;

            for (int dir = 0; dir < DX.length; dir++) {
                int nix = ix + DX[dir];
                int niz = iz + DZ[dir];
                if (nix < 0 || nix >= w || niz < 0 || niz >= d) continue;
                int nIndex = nix + niz * w;
                if (workspace.frozen(nIndex)) continue;

                // 硬不可通行的格子**不进队列**，而不是给一个很大的代价 ——
                // 只有这样「不可达」才是真的不可达，拓扑层才能判断
                // 「这个端点根本连不上」而不是看到一个天文数字假装连通。
                //
                // ★ 2026-11-13 修复：这里曾写成 `isPassable(minX + nix, minZ + niz)`，
                // 漏乘了 step —— 网格下标被当成方块坐标，step=8 时硬障碍检查
                // 落在离目标 8 倍近的错误位置，等价于硬约束大面积失明。
                // 同口径缓存通行性；大网格只查询实际遇到的格，不扫描搜索域外的页。
                if (!costs.passable(nIndex) || costs.edgeBlocked(index, nIndex)) continue;
                if (DX[dir] != 0 && DZ[dir] != 0
                        && (!costs.passable(nix + iz * w) || !costs.passable(ix + niz * w))) continue;

                double candidate = t.get(index) + costs.edgeCost(index, nIndex);
                if (candidate < t.get(nIndex)) {
                    t.set(nIndex, candidate);
                    queue.offer(candidate, nIndex);
                    if (TRACE) {
                        offers++;
                        peak = Math.max(peak, queue.size);
                    }
                }
            }
        }

        if (TRACE) {
            // 求解耗时在写日志之前截取；多目标和单目标要分组看，不能把工作量变化当提速。
            long totalMicros = (System.nanoTime() - began) / 1000;
            LOGGER.info("【FMM传播网格、队列峰值与阶段耗时】 " + "[FMM-TIMING] source={}:{} grid={}x{} step={} stops={} remaining={} "
                            + "frozen={} offers={} queuePeak={} prepareUs={} totalUs={}",
                    sourceX, sourceZ, w, d, step, targets == null ? "all" : stopCount, remainingStops,
                    frozenCount, offers, peak, (prepared - began) / 1000, totalMicros);
        }
        return ArrivalTimeField.snapshot(t, minX, minZ, w, d, step, metric, costs);
    }

    private static GridLayout layout(TerrainField terrain) {
        return new GridLayout(terrain.minX(), terrain.minZ(), terrain.columns(), terrain.rows(), terrain.step());
    }

    private static final int[] DX = {1, -1, 0, 0, 1, 1, -1, -1};
    private static final int[] DZ = {0, 0, 1, -1, 1, -1, 1, -1};

    // 两个原始数组保存 (到达时间, 格下标)，沿用旧堆的过期条目与相同权重的出队顺序。
    static final class Frontier {
        private double[] times = new double[16];
        private int[] indices = new int[16];
        private int size;

        void clear() { size = 0; }
        boolean isEmpty() { return size == 0; }

        void offer(double time, int index) {
            int hole = size;
            if (hole == times.length) {
                int capacity = hole + (hole >> 1);
                times = Arrays.copyOf(times, capacity);
                indices = Arrays.copyOf(indices, capacity);
            }
            size++;
            while (hole > 0) {
                int parent = (hole - 1) >>> 1;
                // 同权不上浮，与原来 PriorityQueue 的可比较项口径相同。
                if (Double.compare(time, times[parent]) >= 0) break;
                move(parent, hole);
                hole = parent;
            }
            times[hole] = time;
            indices[hole] = index;
        }

        int poll() {
            int result = indices[0];
            int last = --size;
            if (last == 0) return result;
            double time = times[last];
            int index = indices[last];
            int hole = 0;
            while (hole < (size >>> 1)) {
                int child = (hole << 1) + 1;
                int right = child + 1;
                // 同权时保留左子，末元素同权则不再下沉；早停时哪一格被冻结取决于此。
                if (right < size && Double.compare(times[right], times[child]) < 0) child = right;
                if (Double.compare(time, times[child]) <= 0) break;
                move(child, hole);
                hole = child;
            }
            times[hole] = time;
            indices[hole] = index;
            return result;
        }

        private void move(int from, int to) {
            times[to] = times[from];
            indices[to] = indices[from];
        }
    }
}
