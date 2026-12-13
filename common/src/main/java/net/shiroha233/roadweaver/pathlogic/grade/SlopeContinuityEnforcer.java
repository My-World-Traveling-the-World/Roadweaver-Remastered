/* 文件职责：按站距限制纵向坡差，保留固定站并平缓连续路段。 */

package net.shiroha233.roadweaver.pathlogic.grade;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;

/** 按配置、锁高和物理跨度约束收敛纵向坡度。 */
public final class SlopeContinuityEnforcer {
    public static int[] enforceContinuousSlope(int[] source,
                                               boolean[] protectedMask,
                                               int maxStepPerTwoSegments) {
        if (source == null || source.length == 0) return new int[0];
        int[] result = source.clone();
        int step2 = Math.max(0, Math.min(8, maxStepPerTwoSegments));
        if (step2 == 0) return result;

        int index = 0;
        while (index < result.length) {
            while (index < result.length && RoadGradePlanner.isBridge(protectedMask, index)) index++;
            int start = index;
            while (index < result.length && !RoadGradePlanner.isBridge(protectedMask, index)) index++;
            int end = index - 1;
            if (start <= end) constrainRun(result, start, end, step2);
        }
        return result;
    }

    /** 以优先下切方式限制连续坡差，保留显式锁高与跨度约束。 */
    public static int[] enforceContinuousSlopePreferCut(int[] source,
                                                        boolean[] protectedMask,
                                                        int maxStepPerTwoSegments) {
        return enforceContinuousSlopePreferCut(source, protectedMask, maxStepPerTwoSegments, null);
    }

    public static int[] enforceContinuousSlopePreferCut(int[] source,
                                                        boolean[] protectedMask,
                                                        int maxStepPerTwoSegments,
                                                        boolean[] pinnedMask) {
        return enforceContinuousSlopePreferCut(source, protectedMask, maxStepPerTwoSegments, pinnedMask, null);
    }

    /** 只降高侧并按可选水平站距约束坡差，不能在斜向与轴向采用不同物理坡度。
    *
    * @param stationSpacing 相邻站真实水平距离（索引 i 是 i-1→i 的距离；{@code null} = 按站号计）。
    *                       斜向一步是 {@code sqrt(2)} 格，按站号限坡会让同一段路在斜向更陡；
    *                       传真实距离后「每两站允许的高差」按实际走过的长度换算，方向不再影响坡度。
    *                       只会放宽长边、绝不收紧短边，因此 {@code null} 与旧行为逐位相同。
    */
    public static int[] enforceContinuousSlopePreferCut(int[] source,
                                                        boolean[] protectedMask,
                                                        int maxStepPerTwoSegments,
                                                        boolean[] pinnedMask,
                                                        double[] stationSpacing) {
        if (source == null || source.length == 0) return new int[0];
        int[] result = source.clone();
        int step2 = Math.max(0, Math.min(8, maxStepPerTwoSegments));
        if (step2 == 0) return result;

        int index = 0;
        while (index < result.length) {
            while (index < result.length && RoadGradePlanner.isBridge(protectedMask, index)) index++;
            int start = index;
            while (index < result.length && !RoadGradePlanner.isBridge(protectedMask, index)) index++;
            int end = index - 1;
            if (start <= end) lowerRunToSlope(result, start, end, step2, pinnedMask, stationSpacing);
        }
        return result;
    }

    public static void lowerRunToSlope(int[] profile, int start, int end, int step2) {
        lowerRunToSlope(profile, start, end, step2, null, null);
    }

    /** 在指定站段内按两站坡限向下收敛。 */
    public static void lowerRunToSlope(int[] profile, int start, int end, int step2,
                                        boolean[] pinnedMask) {
        lowerRunToSlope(profile, start, end, step2, pinnedMask, null);
    }

    public static void lowerRunToSlope(int[] profile, int start, int end, int step2,
                                        boolean[] pinnedMask, double[] stationSpacing) {
        int adjacentStep = Math.max(1, (step2 + 1) / 2);
        for (int pass = 0; pass < 2; pass++) {
            for (int i = start + 1; i <= end; i++) {
                if (RoadGradePlanner.isPinned(pinnedMask, i)) continue;
                profile[i] = Math.min(profile[i],
                        profile[i - 1] + adjacentStepAt(adjacentStep, stationSpacing, i));
                if (i >= start + 2) {
                    profile[i] = Math.min(profile[i],
                            profile[i - 2] + twoStepAt(step2, stationSpacing, i));
                }
            }
            for (int i = end - 1; i >= start; i--) {
                if (RoadGradePlanner.isPinned(pinnedMask, i)) continue;
                profile[i] = Math.min(profile[i],
                        profile[i + 1] + adjacentStepAt(adjacentStep, stationSpacing, i + 1));
                if (i <= end - 2) {
                    profile[i] = Math.min(profile[i],
                            profile[i + 2] + twoStepAt(step2, stationSpacing, i + 2));
                }
            }
        }
    }

    /** 有站距时按真实水平距离放宽允许升高；无站距时保留原逐站常量步长。 */
    public static int adjacentStepAt(int adjacentStep, double[] spacing, int index) {
        if (spacing == null || index <= 0 || index >= spacing.length) return adjacentStep;
        double length = spacing[index];
        if (!(length > 0.0D) || Double.isNaN(length)) return adjacentStep;
        return Math.max(adjacentStep, (int) Math.round(adjacentStep * length));
    }

    /** 跨两站的坡差预算按两段真实水平里程计算，避免斜向口径变化。 */
    public static int twoStepAt(int step2, double[] spacing, int index) {
        if (spacing == null || index < 2 || index >= spacing.length) return step2;
        double first = spacing[index];
        double second = spacing[index - 1];
        if (!(first > 0.0D) || !(second > 0.0D)) return step2;
        double average = Math.max(1.0D, Math.min(first, second)) * 0.5D
                + Math.max(1.0D, Math.max(first, second)) * 0.5D;
        return Math.max(step2, (int) Math.round(step2 * average));
    }

    /** 弧长模型关闭时不创建站距；开启时第i项为i-1到i的水平距离，高度不计入坡度分母。 */
    public static double[] configuredStationSpacing(java.util.List<BlockPos> positions) {
        try {
            if (!ConfigService.routeSettings().slopeByArcLength()) return null;
        } catch (Throwable ignored) {
            return null;
        }
        return stationSpacing(positions);
    }

    /** 创建名义站距数组，首项固定一格以保留边界约定。 */
    public static double[] stationSpacing(java.util.List<BlockPos> positions) {
        if (positions == null || positions.isEmpty()) return null;
        int count = positions.size();
        double[] spacing = new double[count];
        spacing[0] = 1.0D;
        for (int i = 1; i < count; i++) {
            BlockPos previous = positions.get(i - 1);
            BlockPos current = positions.get(i);
            double dx = current.getX() - previous.getX();
            double dz = current.getZ() - previous.getZ();
            double horizontal = Math.sqrt(dx * dx + dz * dz);
            spacing[i] = horizontal > 0.0D ? horizontal : 1.0D;
        }
        return spacing;
    }

    public static void constrainRun(int[] profile, int start, int end, int step2) {
        int halfLow = Math.max(0, step2 / 2);
        int halfHigh = Math.max(0, (step2 + 1) / 2);
        for (int pass = 0; pass < 2; pass++) {
            for (int i = start + 1; i <= end; i++) {
                int adjacentStep = i == start + 1 ? halfLow : halfHigh;
                profile[i] = RoadGradePlanner.clamp(profile[i], profile[i - 1] - adjacentStep,
                        profile[i - 1] + adjacentStep);
                if (i >= start + 2) {
                    profile[i] = RoadGradePlanner.clamp(profile[i], profile[i - 2] - step2,
                            profile[i - 2] + step2);
                }
            }
            for (int i = end - 1; i >= start; i--) {
                int adjacentStep = i == end - 1 ? halfLow : halfHigh;
                profile[i] = RoadGradePlanner.clamp(profile[i], profile[i + 1] - adjacentStep,
                        profile[i + 1] + adjacentStep);
                if (i <= end - 2) {
                    profile[i] = RoadGradePlanner.clamp(profile[i], profile[i + 2] - step2,
                            profile[i + 2] + step2);
                }
            }
        }
    }
}
