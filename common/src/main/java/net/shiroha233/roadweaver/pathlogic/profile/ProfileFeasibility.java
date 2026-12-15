/* 文件职责：传播坡限与硬高程窗口，消除投影额外引入的峰谷后发布可行剖面。 */
package net.shiroha233.roadweaver.pathlogic.profile;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.constants.GradeCap;
import net.shiroha233.roadweaver.util.TaskFailures;

/** 将坡度约束视作带权邻接图，避免固定轮数夹逼停在仍有跳变的结果上。 */
public final class ProfileFeasibility {
    private ProfileFeasibility() {}

    /** 后置修坡先按真实站距接回长坡。固定桥头或短接缝无解时保留原来的逐站和隔站约束。 */
    public static Optional<int[]> projectRepair(List<BlockPos> centers, int[] preferred, int[] lower, int[] upper,
                                                 int step, int perTwo) {
        var window = ProfileGradeWindow.from(centers, null, null, GradeCap.current());
        var gentle = new ProfileSlopeLimits(preferred.length, step, perTwo, null, window);
        return gentle.project(preferred, lower, upper)
                .or(() -> project(preferred, lower, upper, step, perTwo));
    }

    /** 求不超过各站上界的最高合规包络；生产隔站限值不小于单站限值，只需两次线性扫描。 */
    public static int[] upperEnvelope(int[] upper, int step, int perTwo) {
        return upperEnvelope(upper, step, perTwo, null);
    }

    /** 局部整格段只放宽隔站边，相邻站的施工步高仍受原上限约束。 */
    public static int[] upperEnvelope(int[] upper, int step, int perTwo, boolean[] wholeStepPairs) {
        if (step < 0) throw new IllegalArgumentException("单站坡限不能为负");
        var result = upper.clone();
        // 与现有 DP 使用同一高差域：隔站限值为0代表平路，首对高度也不能绕过它。
        if (perTwo >= 0) step = Math.min(step, perTwo);
        for (int i = 1; i < result.length; i++) {
            result[i] = Math.min(result[i], plus(result[i - 1], step));
            if (i >= 2 && perTwo >= 0) {
                int limit = wholeStepPairs != null && wholeStepPairs[i - 2] ? 2 : perTwo;
                result[i] = Math.min(result[i], plus(result[i - 2], limit));
            }
        }
        for (int i = result.length - 2; i >= 0; i--) {
            result[i] = Math.min(result[i], plus(result[i + 1], step));
            if (i + 2 < result.length && perTwo >= 0) {
                int limit = wholeStepPairs != null && wholeStepPairs[i] ? 2 : perTwo;
                result[i] = Math.min(result[i], plus(result[i + 2], limit));
            }
        }
        return result;
    }

    /** 下界必须先向两侧传播；直接下压地形会误判本可由填方接坡的窗口无解。 */
    public static Optional<int[]> project(int[] terrain, int[] lower, int[] upper, int step, int perTwo) {
        return project(terrain, lower, upper, step, perTwo, null);
    }

    public static Optional<int[]> project(int[] terrain, int[] lower, int[] upper, int step, int perTwo,
                                          boolean[] wholeStepPairs) {
        return project(terrain, lower, upper, values -> upperEnvelope(values, step, perTwo, wholeStepPairs));
    }

    /** 相邻链与长坡图共用上下界投影，传播方式由本次坡限提供。 */
    static Optional<int[]> project(int[] terrain, int[] lower, int[] upper,
                                   UnaryOperator<int[]> envelope) {
        TaskFailures.throwIfInterrupted();
        if (terrain.length != lower.length || terrain.length != upper.length) {
            throw new IllegalArgumentException("站数必须一致");
        }
        int[] floor = negate(envelope.apply(negate(lower)));
        var preferred = new int[terrain.length];
        for (int i = 0; i < preferred.length; i++) {
            if (floor[i] > upper[i]) return Optional.empty();
            preferred[i] = Math.max(floor[i], Math.min(upper[i], terrain[i]));
        }
        var profile = envelope.apply(preferred);
        for (int i = 0; i < profile.length; i++) {
            if (profile[i] < lower[i] || profile[i] > upper[i]) return Optional.empty();
        }
        profile = removeAddedRelief(terrain, profile, floor, upper, envelope);
        TaskFailures.throwIfInterrupted();
        return Optional.of(profile);
    }

    /** 长坡跳边会引入周期峰谷，别处被压平的起伏不能抵消局部反坡。 */
    private static int[] removeAddedRelief(int[] preferred, int[] profile, int[] floor, int[] upper,
                                         UnaryOperator<int[]> envelope) {
        if (Arrays.equals(profile, preferred)) return profile;
        long currentVariation = variation(profile);
        if (currentVariation == 0) return profile;
        long preferredVariation = variation(preferred);
        int[] roof = envelope.apply(upper);
        while (currentVariation > 0) {
            TaskFailures.throwIfInterrupted();
            // 全路起伏已达标时，只处理原先平坦或单调的局部，保留已有峰谷。
            int[] reference = currentVariation <= preferredVariation ? preferred : null;
            int[] cutSeeds = flattenPlateaus(profile, floor, false, reference);
            int[] cut = cutSeeds == profile ? profile : envelope.apply(cutSeeds);
            int[] fillSeeds = flattenPlateaus(profile, roof, true, reference);
            int[] fill = fillSeeds == profile ? profile : negate(envelope.apply(negate(fillSeeds)));
            long cutVariation = variation(cut), fillVariation = variation(fill);
            // 只接受严格降低的整数起伏，原硬界导致无法改善时立即停止。
            if (Math.min(cutVariation, fillVariation) >= currentVariation) break;
            boolean chooseCut = cutVariation < fillVariation || cutVariation == fillVariation
                    && preferenceDistance(cut, preferred) <= preferenceDistance(fill, preferred);
            profile = chooseCut ? cut : fill;
            currentVariation = Math.min(cutVariation, fillVariation);
        }
        return profile;
    }

    /** 仅把内部峰顶下切或谷底上填到邻侧高度，随后仍沿原约束图传播。 */
    private static int[] flattenPlateaus(int[] profile, int[] bound, boolean fillValleys, int[] reference) {
        int[] result = profile;
        for (int start = 0; start < profile.length;) {
            int end = start + 1;
            while (end < profile.length && profile[end] == profile[start]) end++;
            if (start > 0 && end < profile.length) {
                int target = fillValleys ? Math.min(profile[start - 1], profile[end])
                        : Math.max(profile[start - 1], profile[end]);
                boolean extremum = fillValleys ? target > profile[start] : target < profile[start];
                if (extremum && (reference == null || monotone(reference, start - 1, end))) {
                    for (int i = start; i < end; i++) {
                        int height = fillValleys ? Math.min(target, bound[i]) : Math.max(target, bound[i]);
                        if (height == profile[i]) continue;
                        if (result == profile) result = profile.clone();
                        result[i] = height;
                    }
                }
            }
            start = end;
        }
        // 可行上下包络也是约束图的不动点，限制种子在其间可保留原硬界与固定高程。
        return result;
    }

    private static boolean monotone(int[] heights, int start, int end) {
        int direction = Integer.compare(heights[end], heights[start]);
        for (int i = start + 1; i <= end; i++) {
            int step = Integer.compare(heights[i], heights[i - 1]);
            if (step != 0 && step != direction) return false;
        }
        return true;
    }

    static long variation(int[] profile) {
        long result = 0;
        for (int i = 1; i < profile.length; i++) result += Math.abs((long) profile[i] - profile[i - 1]);
        return result;
    }

    private static long preferenceDistance(int[] profile, int[] preferred) {
        long result = 0;
        for (int i = 0; i < profile.length; i++) result += Math.abs((long) profile[i] - preferred[i]);
        return result;
    }

    private static int[] negate(int[] values) {
        int[] result = new int[values.length];
        for (int i = 0; i < values.length; i++) result[i] = Math.negateExact(values[i]);
        return result;
    }

    /** 高度加坡限用饱和加法，避免极端输入整数溢出变成深坑。 */
    private static int plus(int value, int delta) {
        return (int) Math.min(Integer.MAX_VALUE, (long) value + delta);
    }
}
