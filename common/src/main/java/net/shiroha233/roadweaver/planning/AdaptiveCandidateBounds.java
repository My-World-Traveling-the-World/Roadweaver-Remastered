/* 文件职责：按核心尺度计算候选范围余量和面积限制，提供走线越界的纯几何判定。 */
package net.shiroha233.roadweaver.planning;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 候选矩形按核心对角线的四分之一取外围余量，限制在512至4096格。
 * 面积超过既有预算时收窄外围余量，核心区域和最小外围仍完整保留。
 * 本类只计算范围和越界程度，规划会话据此按四倍扩域并重试缺稿或越界路线。
 * 已完成且未越界的路线沿用原草稿，跨路吸引和交叉协商会受参与路线集合影响，
 * 所以分轮结果与一次全范围规划可能不同。
 */
public final class AdaptiveCandidateBounds {

    /** 核心对角线对应的外围余量比例，属于当前范围策略的工程取值。 */
    public static final double MARGIN_RATIO = 0.25;

    /** 外围余量最低保留512格，供核心边缘道路寻找邻接结构。 */
    public static final int MARGIN_FLOOR = 512;

    /** 外围余量最多4096格，限制大核心额外引入的枚举范围。 */
    public static final int MARGIN_CAP = 4096;

    /** 候选区面积预算，单位为方块列数，超出时只收窄外围余量。 */
    public static final long MAX_CANDIDATE_AREA_BLOCKS = 8192L * 8192L;

    /** 一档扩张的倍数：余量 × 该值（例如 724 → 2048 被 {@code capMargin} 截住）。 */
    public static final int EXPANSION_FACTOR = 4;

    private AdaptiveCandidateBounds() {}

    /** 轴对齐矩形（含边界）。纯 int，可在没有 Minecraft 运行时的测试里直接用。 */
    public record Rect(int minX, int minZ, int maxX, int maxZ) {
        public static Rect of(int[] bounds) {
            int minX = Math.min(bounds[0], bounds[2]);
            int minZ = Math.min(bounds[1], bounds[3]);
            int maxX = Math.max(bounds[0], bounds[2]);
            int maxZ = Math.max(bounds[1], bounds[3]);
            return new Rect(minX, minZ, maxX, maxZ);
        }

        public int[] toArray() {
            return new int[]{minX, minZ, maxX, maxZ};
        }

        public boolean contains(int x, int z) {
            return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
        }

        /** X 方向格数（含两端）。用 long 以免 {@code maxX - minX + 1} 在极端值上溢出。 */
        public long widthBlocks() {
            return (long) maxX - minX + 1L;
        }

        /** Z 方向格数（含两端）。 */
        public long depthBlocks() {
            return (long) maxZ - minZ + 1L;
        }

        /** {@code this} 是否完全包含 {@code other}。 */
        public boolean containsAll(Rect other) {
            return other != null
                    && other.minX >= minX && other.maxX <= maxX
                    && other.minZ >= minZ && other.maxZ <= maxZ;
        }

        public long area() {
            return (long) (maxX - minX + 1) * (maxZ - minZ + 1);
        }

        public boolean sameAs(Rect other) {
            return other != null
                    && other.minX == minX && other.maxX == maxX
                    && other.minZ == minZ && other.maxZ == maxZ;
        }

        @Override
        public String toString() {
            return "[" + minX + "," + minZ + " -> " + maxX + "," + maxZ + "]";
        }
    }

    /**
     * 一条已规划路的走线包围盒（只 XZ）。用来回答"这条路有没有越出当前枚举余量"。
     */
    public record PathBounds(int minX, int minZ, int maxX, int maxZ) {
        /**
         * 按X/Z数组的公共长度构造，任一数组为空时返回{@code null}。
         * 只做一遍扫描，O(n)。
         */
        public static PathBounds of(int[] xs, int[] zs) {
            if (xs == null || zs == null || xs.length == 0 || zs.length == 0) return null;
            int n = Math.min(xs.length, zs.length);
            int minX = xs[0], maxX = xs[0], minZ = zs[0], maxZ = zs[0];
            for (int i = 1; i < n; i++) {
                int x = xs[i];
                int z = zs[i];
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (z < minZ) minZ = z;
                if (z > maxZ) maxZ = z;
            }
            return new PathBounds(minX, minZ, maxX, maxZ);
        }

        public static PathBounds of(List<int[]> points) {
            if (points == null || points.isEmpty()) return null;
            int[] xs = new int[points.size()];
            int[] zs = new int[points.size()];
            for (int i = 0; i < points.size(); i++) {
                int[] p = points.get(i);
                xs[i] = p == null ? 0 : p[0];
                zs[i] = p == null ? 0 : p[1];
            }
            return of(xs, zs);
        }

        /** 四条边都在 {@code bounds} 内（含边界）。 */
        public boolean within(Rect bounds) {
            return bounds != null && overshoot(bounds) == 0;
        }

        /** 越出 {@code bounds} 的最大格数；完全在内时返回 0（不是负数）。 */
        public int overshoot(Rect bounds) {
            if (bounds == null) return 0;
            int out = 0;
            if (minX < bounds.minX()) out = Math.max(out, bounds.minX() - minX);
            if (minZ < bounds.minZ()) out = Math.max(out, bounds.minZ() - minZ);
            if (maxX > bounds.maxX()) out = Math.max(out, maxX - bounds.maxX());
            if (maxZ > bounds.maxZ()) out = Math.max(out, maxZ - bounds.maxZ());
            return out;
        }
    }

    /**
     * 0.9.060：一次余量解析 + 面积守卫判定的完整结果（纯值，可直接单测/直接打日志）。
     *
     * <p>字段口径（也是 {@code [PLAN-BOUNDS-GUARD]} 一行的口径）：</p>
     * <ul>
     *   <li>{@code requestedMargin} = {@link #marginFor} 的结果，<b>还没被 guard 收窄</b>；</li>
     *   <li>{@code candidateWidth/Depth} = 按 {@code requestedMargin} 算出来的候选边长
     *       （也就是"如果不守卫会有多大"）；</li>
     *   <li>{@code tripped} = 上面这个候选面积是否超过 {@link #MAX_CANDIDATE_AREA_BLOCKS}；</li>
     *   <li>{@code finalMargin} = 实际使用的余量（tripped 时被收窄，但不低于
     *       {@link #MARGIN_FLOOR}，且永不为负 ⇒ 候选矩形恒包含 core）。</li>
     * </ul>
     */
    public record CandidateGuard(long coreWidth,
                                 long coreDepth,
                                 double coreDiagonal,
                                 int requestedMargin,
                                 long candidateWidth,
                                 long candidateDepth,
                                 long areaCap,
                                 boolean tripped,
                                 int finalMargin) {

        /** 最终候选边长（按 {@code finalMargin}）。 */
        public long finalWidth() {
            return coreWidth + 2L * finalMargin;
        }

        /** 最终候选边长（按 {@code finalMargin}）。 */
        public long finalDepth() {
            return coreDepth + 2L * finalMargin;
        }

        /** 最终候选面积（可能仍超 cap —— 当 core 自身就超 cap 时，红线优先）。 */
        public long finalArea() {
            return candidateArea(coreWidth, coreDepth, finalMargin);
        }

        /** core 自身面积是否已超 cap：此时 guard 无论如何都不可能把候选压进 cap（红线优先）。 */
        public boolean coreAloneExceedsCap() {
            return candidateArea(coreWidth, coreDepth, 0) > areaCap;
        }

        /** 一行 {@code [PLAN-BOUNDS-GUARD]}（tripped 时由调用方按 warn 打出）。 */
        public String describe() {
            return String.format(Locale.ROOT,
                    "[PLAN-BOUNDS-GUARD] coreW=%d coreD=%d coreDiag=%.2f margin=%d "
                            + "candidateW=%d candidateD=%d areaCap=%d tripped=%b finalMargin=%d",
                    coreWidth, coreDepth, coreDiagonal, requestedMargin,
                    candidateWidth, candidateDepth, areaCap, tripped, finalMargin);
        }

        /** {@code [PLAN-ADAPTIVE]} 行里的五个相对字段（顺序即约定）。 */
        public String diagnostics() {
            return String.format(Locale.ROOT,
                    "coreDiag=%.2f marginRatio=%.2f margin=%d guardTripped=%b finalMargin=%d",
                    coreDiagonal, MARGIN_RATIO, requestedMargin, tripped, finalMargin);
        }
    }

    /** {@code coreBounds} 的 XZ 对角线长度（{@code hypot(width, depth)}）。 */
    public static double coreDiagonal(int[] coreBounds) {
        Rect core = Rect.of(coreBounds);
        return Math.hypot((double) core.widthBlocks(), (double) core.depthBlocks());
    }

    /**
     * 0.9.060：按核心区尺度算出的余量 ——
     * {@code clamp(round(coreDiagonal × MARGIN_RATIO), MARGIN_FLOOR, MARGIN_CAP)}。
     *
     * <p>纯函数、常量全在本类，与 {@link #initial} / {@link #boundsWithMargin} 同一风格：
     * 给定 {@code coreBounds} 就能算，不需要世界、不需要配置。</p>
     */
    public static int marginFor(int[] coreBounds) {
        return clampMargin(Math.round(coreDiagonal(coreBounds) * MARGIN_RATIO));
    }

    /** 用 {@link #marginFor} 作为请求余量，跑一次面积守卫。 */
    public static CandidateGuard guard(int[] coreBounds) {
        return guard(coreBounds, marginFor(coreBounds));
    }

    /**
     * 0.9.060：面积守卫。{@code requestedMargin} 通常来自 {@link #marginFor}。
     *
     * <p>入参先夹到 {@code [MARGIN_FLOOR, MARGIN_CAP]}（与 {@link #marginFor} 同域，防止
     * 调用方传进 0 或超上限）。返回值保证：{@code finalMargin} 恒在
     * {@code [MARGIN_FLOOR, requested]} 内、{@code finalMargin <= requested}（守卫只收窄）、
     * <b>永不裁 core</b>。</p>
     */
    public static CandidateGuard guard(int[] coreBounds, int requestedMargin) {
        Rect core = Rect.of(coreBounds);
        long coreW = core.widthBlocks();
        long coreD = core.depthBlocks();
        int requested = clampMargin((long) requestedMargin);
        long candidateW = coreW + 2L * requested;
        long candidateD = coreD + 2L * requested;
        long area = candidateArea(coreW, coreD, requested);
        boolean tripped = area > MAX_CANDIDATE_AREA_BLOCKS;
        int finalMargin = tripped ? marginToFitCap(coreW, coreD, requested) : requested;
        return new CandidateGuard(coreW, coreD, coreDiagonal(coreBounds), requested,
                candidateW, candidateD, MAX_CANDIDATE_AREA_BLOCKS, tripped, finalMargin);
    }

    /** {@code coreBounds}（任意顺序的 {@code [minX,minZ,maxX,maxZ]}）四边各外扩 {@code margin}。 */
    public static Rect boundsWithMargin(int[] coreBounds, int margin) {
        Rect core = Rect.of(coreBounds);
        int m = Math.max(0, margin);
        return new Rect(
                satSub(core.minX(), m), satSub(core.minZ(), m),
                satAdd(core.maxX(), m), satAdd(core.maxZ(), m));
    }

    /**
     * 初始枚举范围 = {@code coreBounds} 外扩<b>经 guard 收窄后的相对余量</b>
     * （{@link #guard} 的 {@code finalMargin}）。恒包含 {@code coreBounds}。
     */
    public static Rect initial(int[] coreBounds) {
        return boundsWithMargin(coreBounds, guard(coreBounds).finalMargin());
    }

    /** 下一档余量：× {@link #EXPANSION_FACTOR}，但不超过 {@code capMargin}。已到顶则原样返回。 */
    public static int nextMargin(int margin, int capMargin) {
        int cap = Math.max(MARGIN_FLOOR, capMargin);
        long grown = (long) Math.max(0, margin) * EXPANSION_FACTOR;
        int next = (int) Math.min(Integer.MAX_VALUE, Math.max(margin, grown));
        return Math.min(cap, next);
    }

    /**
     * 这一档里有多少条路的走线越出了 {@code bounds}。0 表示不需要扩张。
     *
     * <p>null / 空列表按 0 处理（没有路就没有越界，除调用方另有要求）。</p>
     */
    public static int roadsOutside(Rect bounds, List<PathBounds> roads) {
        if (bounds == null || roads == null || roads.isEmpty()) return 0;
        int count = 0;
        for (PathBounds road : roads) {
            if (road != null && !road.within(bounds)) count++;
        }
        return count;
    }

    /** 越界路里最大的越界格数；没有越界（或没有路）返回 0。诊断行用它写 {@code overshoot=}。 */
    public static int maxOvershoot(Rect bounds, List<PathBounds> roads) {
        if (bounds == null || roads == null || roads.isEmpty()) return 0;
        int max = 0;
        for (PathBounds road : roads) {
            if (road != null) max = Math.max(max, road.overshoot(bounds));
        }
        return max;
    }

    /** 只留下越界的那几条（保持原顺序），供调用方 {@code rewind} 用。 */
    public static List<PathBounds> outside(Rect bounds, List<PathBounds> roads) {
        List<PathBounds> out = new ArrayList<>();
        if (bounds == null || roads == null) return out;
        for (PathBounds road : roads) {
            if (road != null && !road.within(bounds)) out.add(road);
        }
        return out;
    }

    /**
     * 能落进 {@link #MAX_CANDIDATE_AREA_BLOCKS} 的最大整数余量（再与 {@code requested} 取小）。
     *
     * <p>解 {@code (coreW + 2m)(coreD + 2m) = areaCap} 的那个非负根，再向下退到整数安全；
     * 根为负/无解（core 自身面积就超 cap）时返回 0 —— 由调用方抬到
     * {@link #MARGIN_FLOOR}（红线：宁可超 cap 也不裁 core）。</p>
     */
    private static int marginToFitCap(long coreW, long coreD, int requested) {
        double b = 2.0 * ((double) coreW + (double) coreD);
        double c = (double) coreW * (double) coreD - (double) MAX_CANDIDATE_AREA_BLOCKS;
        double discriminant = b * b - 16.0 * c;
        int fit = 0;
        if (discriminant > 0 && coreW > 0 && coreD > 0) {
            double root = (-b + Math.sqrt(discriminant)) / 8.0;
            if (root > 0) fit = (int) Math.min(Integer.MAX_VALUE, Math.floor(root));
        }
        while (fit > 0 && candidateArea(coreW, coreD, fit) > MAX_CANDIDATE_AREA_BLOCKS) {
            fit--;
        }
        fit = Math.min(fit, requested);
        return Math.max(MARGIN_FLOOR, fit);
    }

    /** 候选面积（long 饱和，防溢出）。 */
    private static long candidateArea(long coreW, long coreD, long margin) {
        long w = coreW + 2L * margin;
        long d = coreD + 2L * margin;
        if (w <= 0 || d <= 0) return 0;
        if (w > Long.MAX_VALUE / d) return Long.MAX_VALUE;
        return w * d;
    }

    private static int clampMargin(long margin) {
        if (margin < MARGIN_FLOOR) return MARGIN_FLOOR;
        if (margin > MARGIN_CAP) return MARGIN_CAP;
        return (int) margin;
    }

    private static int satAdd(int value, int delta) {
        long r = (long) value + delta;
        return r > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) r;
    }

    private static int satSub(int value, int delta) {
        long r = (long) value - delta;
        return r < Integer.MIN_VALUE ? Integer.MIN_VALUE : (int) r;
    }
}
