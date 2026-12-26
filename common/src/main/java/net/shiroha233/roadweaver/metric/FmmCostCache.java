/* 文件职责：复用与源点无关的 FMM 代价；小网格整场缓存，大网格惰性准备。 */
package net.shiroha233.roadweaver.metric;

/** 缓存每格方向二次型，密集与分页模式使用相同的八邻边权。 */
final class FmmCostCache {
    private final FinslerMetric metric;
    private final GridLayout grid;
    private final double[] cachedCostXX;
    private final double[] cachedCostZZ;
    private final double[] cachedCostXZ;
    private final GridFlags cachedPassable;
    private final byte[] cachedEdgeBlocks;
    private final FmmPages<Page> pages;

    FmmCostCache(FinslerMetric metric, GridLayout grid, boolean paged) {
        this.metric = metric;
        this.grid = grid;
        int size = grid.arrayLength(), w = grid.columns(), d = grid.rows();
        if (paged) {
            cachedCostXX = cachedCostZZ = cachedCostXZ = null;
            cachedPassable = null;
            cachedEdgeBlocks = null;
            pages = new FmmPages<>(size);
            return;
        }
        pages = null;
        double[] costXX = new double[size];
        double[] costZZ = new double[size];
        double[] costXZ = new double[size];
        // 通行与冻结都是一位状态，不必为每格各占一个字节。
        GridFlags passable = new GridFlags(size);
        for (int iz = 0; iz < d; iz++) {
            for (int ix = 0; ix < w; ix++) {
                int index = ix + iz * w;
                int bx = grid.minX() + ix * grid.step();
                int bz = grid.minZ() + iz * grid.step();
                if (metric.isPassable(bx, bz)) passable.set(index);
                // 硬禁格从不入队，无需再读坡度、障碍势或代价优惠。
                if (passable.get(index)) metric.writeDirectionalCosts(bx, bz, index, costXX, costZZ, costXZ);
            }
        }
        cachedCostXX = costXX;
        cachedCostZZ = costZZ;
        cachedCostXZ = costXZ;
        cachedPassable = passable;
        cachedEdgeBlocks = metric.hasEdgeBlock()
                ? precomputeBlockedEdges(grid.minX(), grid.minZ(), w, d, grid.step(), passable) : null;
    }

    private byte[] precomputeBlockedEdges(int minX, int minZ, int w, int d, int step, GridFlags passable) {
        byte[] edges = new byte[w * d];
        for (int iz = 0; iz < d; iz++) {
            for (int ix = 0; ix < w; ix++) {
                int i = ix + iz * w;
                if (!passable.get(i)) continue;
                int x = minX + ix * step, z = minZ + iz * step;
                // 只读每条无向边一次；推进和逆向取邻居使用同一份结果。
                if (ix + 1 < w && passable.get(i + 1) && blocksEdge(x, z, x + step, z)) {
                    edges[i] |= 1;
                    edges[i + 1] |= 2;
                }
                if (iz + 1 < d && passable.get(i + w) && blocksEdge(x, z, x, z + step)) {
                    edges[i] |= 4;
                    edges[i + w] |= 8;
                }
                if (iz + 1 < d) {
                    if (ix + 1 < w && passable.get(i + w + 1)
                            && blocksEdge(x, z, x + step, z + step)) edges[i] |= 16;
                    if (ix > 0 && passable.get(i + w - 1)
                            && blocksEdge(x, z, x - step, z + step)) edges[i] |= 32;
                }
            }
        }
        return edges;
    }

    boolean passable(int index) {
        if (pages == null) return cachedPassable.get(index);
        Page page = page(index);
        int offset = index & FmmPages.PAGE_MASK;
        if ((page.state[offset] & 1) == 0) {
            int x = grid.minX() + (index % grid.columns()) * grid.step();
            int z = grid.minZ() + (index / grid.columns()) * grid.step();
            // 查询成功后才发布“已知”，异常不能被缓存成正常禁行结果。
            page.state[offset] |= (byte) (metric.isPassable(x, z) ? 3 : 1);
        }
        return (page.state[offset] & 2) != 0;
    }

    void prepare(int index) {
        if (pages == null) return;
        Page page = page(index);
        int offset = index & FmmPages.PAGE_MASK;
        if ((page.state[offset] & 64) != 0) return;
        int x = grid.minX() + (index % grid.columns()) * grid.step();
        int z = grid.minZ() + (index / grid.columns()) * grid.step();
        metric.writeDirectionalCosts(x, z, offset, page.costXX, page.costZZ, page.costXZ);
        page.state[offset] |= 64;
    }

    double edgeCost(int from, int to) {
        prepare(from);
        prepare(to);
        int width = grid.columns();
        double dx = (double) ((to % width) - (from % width));
        double dz = (double) ((to / width) - (from / width));
        double length = Math.hypot(dx, dz) * grid.step();
        double inverseLength = 1.0 / Math.hypot(dx, dz);
        double ux = dx * inverseLength;
        double uz = dz * inverseLength;
        double cost = length * (directionalCost(from, ux, uz) + directionalCost(to, ux, uz)) * 0.5;
        if (!metric.hasCrossingCost()) return cost;
        int step = grid.step();
        return cost + metric.crossingPenalty(grid.minX() + from % width * step,
                grid.minZ() + from / width * step, grid.minX() + to % width * step,
                grid.minZ() + to / width * step, length);
    }

    private double directionalCost(int index, double ux, double uz) {
        if (pages == null) {
            return FinslerMetric.directionalCost(ux, uz, index, cachedCostXX, cachedCostZZ, cachedCostXZ);
        }
        int offset = index & FmmPages.PAGE_MASK;
        Page page = pages.get(index);
        return FinslerMetric.directionalCost(ux, uz, offset, page.costXX, page.costZZ, page.costXZ);
    }

    double costX(int index) {
        prepare(index);
        return directionalCost(index, 1.0, 0.0);
    }

    double costZ(int index) {
        prepare(index);
        return directionalCost(index, 0.0, 1.0);
    }

    boolean edgeBlocked(int from, int to) {
        if (!metric.hasEdgeBlock()) return false;
        int width = grid.columns();
        int dx = to % width - from % width;
        int dz = to / width - from / width;
        if (dz == 0 && dx == 1) return (blockedEdges(from) & 1) != 0;
        if (dz == 0 && dx == -1) return (blockedEdges(from) & 2) != 0;
        if (dx == 0 && dz == 1) return (blockedEdges(from) & 4) != 0;
        if (dx == 0 && dz == -1) return (blockedEdges(from) & 8) != 0;
        if (Math.abs(dx) == 1 && Math.abs(dz) == 1) {
            int owner = dz > 0 ? from : to;
            int ownerDx = dz > 0 ? dx : -dx;
            return diagonalEdgeBlocked(owner, ownerDx);
        }
        int x0 = grid.minX() + from % width * grid.step();
        int z0 = grid.minZ() + from / width * grid.step();
        int x1 = grid.minX() + to % width * grid.step();
        int z1 = grid.minZ() + to / width * grid.step();
        return blocksEdge(x0, z0, x1, z1);
    }

    private boolean diagonalEdgeBlocked(int owner, int dx) {
        int blockedBit = dx > 0 ? 16 : 32;
        if (pages == null) return (cachedEdgeBlocks[owner] & blockedBit) != 0;

        Page page = page(owner);
        int offset = owner & FmmPages.PAGE_MASK;
        int knownBit = dx > 0 ? 1 : 2;
        int cachedBlockBit = dx > 0 ? 4 : 8;
        byte state = page.diagonalEdges[offset];
        if ((state & knownBit) == 0) {
            int xIndex = owner % grid.columns();
            int zIndex = owner / grid.columns();
            int neighbor = owner + grid.columns() + dx;
            boolean blocked = zIndex + 1 < grid.rows() && xIndex + dx >= 0
                    && xIndex + dx < grid.columns() && passable(owner) && passable(neighbor)
                    && blocksEdge(grid.minX() + xIndex * grid.step(),
                            grid.minZ() + zIndex * grid.step(),
                            grid.minX() + (xIndex + dx) * grid.step(),
                            grid.minZ() + (zIndex + 1) * grid.step());
            page.diagonalEdges[offset] = (byte) (state | knownBit | (blocked ? cachedBlockBit : 0));
        }
        return (page.diagonalEdges[offset] & cachedBlockBit) != 0;
    }

    private boolean blocksEdge(int x0, int z0, int x1, int z1) {
        return x1 > x0 || (x1 == x0 && z1 > z0)
                ? metric.blocksEdge(x0, z0, x1, z1)
                : metric.blocksEdge(x1, z1, x0, z0);
    }

    int blockedEdges(int index) {
        if (!metric.hasEdgeBlock()) return 0;
        if (pages == null) return cachedEdgeBlocks[index];
        int w = grid.columns(), ix = index % w, iz = index / w;
        int mask = 0;
        if (ix + 1 < w && blockedForward(index, 1)) mask |= 1;
        if (ix > 0 && blockedForward(index - 1, 1)) mask |= 2;
        if (iz + 1 < grid.rows() && blockedForward(index, w)) mask |= 4;
        if (iz > 0 && blockedForward(index - w, w)) mask |= 8;
        return mask;
    }

    private boolean blockedForward(int owner, int delta) {
        Page page = page(owner);
        int offset = owner & FmmPages.PAGE_MASK;
        // 每条无向边仍由西/北端点按东/南顺序查询，与原整场预计算完全相同。
        // 用端点位置区分单列网格的“向南”，不能把 delta=1 一律当向东。
        boolean east = delta == 1 && grid.columns() > 1;
        int known = east ? 4 : 16, blocked = east ? 8 : 32;
        if ((page.state[offset] & known) == 0) {
            int x = grid.minX() + (owner % grid.columns()) * grid.step();
            int z = grid.minZ() + (owner / grid.columns()) * grid.step();
            boolean result = passable(owner) && passable(owner + delta)
                    && blocksEdge(x, z, east ? x + grid.step() : x,
                            east ? z : z + grid.step());
            page.state[offset] |= (byte) (known | (result ? blocked : 0));
        }
        return (page.state[offset] & blocked) != 0;
    }

    private Page page(int index) {
        Page page = pages.get(index);
        if (page == null) {
            page = new Page(pages.pageLength(index));
            pages.put(index, page);
        }
        return page;
    }

    private static final class Page {
        final double[] costXX, costZZ, costXZ;
        // 位域保存通行性、东西南北边状态及方向代价准备状态。
        final byte[] state;
        // 位域依次保存东南边已知/禁行、西南边已知/禁行。
        final byte[] diagonalEdges;

        Page(int length) {
            costXX = new double[length];
            costZZ = new double[length];
            costXZ = new double[length];
            state = new byte[length];
            diagonalEdges = new byte[length];
        }
    }
}
