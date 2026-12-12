/* 文件职责：利用二站高差约束的前缀/后缀最小值，线性完成一层纵断面转移。 */
package net.shiroha233.roadweaver.pathlogic.profile;

/** |d+pd|≤L且pd∈[-L,L]，每个允许区间必贴左端或右端，无需枚举每对高差。 */
final class ProfilePairTransitions {
    private ProfilePairTransitions() {}

    static void advance(ProfileDpSolver.Problem p, int station, int minH, int width,
                        double[] prev, double[] cur, ProfileParentRow parent) {
        int limit = p.maxStepPerTwo(), count = 2 * limit + 1;
        if (station == 1) {
            // 首对高度还没有前一高差，读取首站高差为零的占位状态。
            for (int k = 0; k < width; k++) {
                int y = minH + k;
                if (!ProfileDpSolver.allowed(p, station, y)) continue;
                double cost = ProfileDpSolver.costAt(p, station, y);
                for (int di = 0; di < count; di++) {
                    int delta = di - limit, previous = k - delta;
                    if (Math.abs(delta) > p.maxStep() || previous < 0 || previous >= width) continue;
                    int source = previous * count + limit;
                    if (!(prev[source] < Double.POSITIVE_INFINITY)) continue;
                    cur[k * count + di] = prev[source] + cost;
                    parent.put(k * count + di, limit);
                }
            }
            return;
        }
        Layer layer = new Layer(p, station, minH, width, cur, parent);
        for (int previous = 0; previous < width; previous++) {
            int base = previous * count;
            double best = Double.POSITIVE_INFINITY;
            int arg = -1;
            for (int pd = 0; pd < count; pd++) {
                double value = prev[base + pd];
                // 前缀按下标升序扫描，等成本时保留最小的前驱高差下标。
                if (value < best) { best = value; arg = pd; }
                if (pd >= limit) {
                    int delta = count - 1 - pd;
                    layer.store(previous, delta, arg, best);
                }
            }
            best = Double.POSITIVE_INFINITY;
            arg = -1;
            for (int pd = count - 1; pd >= 1; pd--) {
                double value = prev[base + pd];
                // 后缀反向扫描，等成本时更新到更小下标，正无穷与非数值不能形成可达父节点。
                if (value < best || value == best && value < Double.POSITIVE_INFINITY) {
                    best = value; arg = pd;
                }
                if (pd <= limit)
                    layer.store(previous, -pd, arg, best);
            }
        }
    }

    /** 当前站转移共享的问题、坐标范围、代价输出及回溯行。 */
    private record Layer(ProfileDpSolver.Problem problem, int station, int minHeight, int width,
                         double[] costs, ProfileParentRow parent) {
        private void store(int previous, int delta, int parentDelta, double best) {
            int height = previous + delta;
            if (parentDelta < 0 || Math.abs(delta) > problem.maxStep() || height < 0 || height >= width
                    || !ProfileDpSolver.allowed(problem, station, minHeight + height)) return;
            int limit = problem.maxStepPerTwo();
            int destination = height * (2 * limit + 1) + limit + delta;
            costs[destination] = best + ProfileDpSolver.costAt(problem, station, minHeight + height);
            parent.put(destination, parentDelta);
        }
    }
}
