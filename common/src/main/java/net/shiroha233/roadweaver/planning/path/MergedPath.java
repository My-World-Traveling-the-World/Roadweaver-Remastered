/* 文件职责：共用主干和局部精修按来源站号拼接路径，保持站序与桥隧模式一致。 */
package net.shiroha233.roadweaver.planning.path;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.PlannedRoute;
import net.shiroha233.roadweaver.core.model.PlannedRoute.Mode;

/** 折返时同一坐标可能有多种施工方式，只有相邻重复站能合并。 */
public final class MergedPath {
    private final List<BlockPos> points;
    private final List<Mode> modes;

    MergedPath(List<BlockPos> primary, List<BlockPos> secondary) {
        points = new ArrayList<>(secondary.size());
        modes = primary instanceof PlannedRoute || secondary instanceof PlannedRoute
                ? new ArrayList<>(secondary.size()) : null;
    }

    /** 用精修段替换闭区间 [start, end]。局部备选只覆盖窗口，只有整路替换才沿用它们。 */
    public static List<BlockPos> splice(List<BlockPos> original, int start, int end, List<BlockPos> replacement) {
        if (start == 0 && end == original.size() - 1) return replacement;

        var merged = new MergedPath(replacement, original);
        // 原前缀逐站保留，接缝从精修段的首站开始去重。
        merged.points.addAll(original.subList(0, start));
        if (merged.modes != null) {
            for (int i = 0; i < start; i++) merged.modes.add(modeAt(original, i));
        }
        for (int i = 0; i < replacement.size(); i++) {
            BlockPos point = replacement.get(i);
            if (point == null) continue;
            Mode mode = modeAt(replacement, i);
            if (i == 0 && point.equals(original.get(start))) {
                mode = preferStructure(modeAt(original, start), mode);
            } else if (i == replacement.size() - 1 && point.equals(original.get(end))) {
                mode = preferStructure(modeAt(original, end), mode);
            }
            merged.append(point, mode, false);
        }
        // 若新段末站与原后缀首站重叠，原后缀上的结构仍须接通。
        for (int i = end + 1; i < original.size(); i++) {
            BlockPos point = original.get(i);
            if (point != null) merged.append(point, modeAt(original, i), i == end + 1);
        }
        return merged.finish(original, 0);
    }

    private static Mode modeAt(List<BlockPos> source, int index) {
        return source instanceof PlannedRoute route ? route.modeAt(index) : Mode.ROAD;
    }

    private static Mode preferStructure(Mode original, Mode replacement) {
        return original == Mode.ROAD ? replacement : original;
    }

    void appendRange(List<BlockPos> source, int start, int end) {
        for (int i = start; i < end; i++) append(source.get(i), modeAt(source, i), false);
    }

    /** 主干与次路之间新插入的站尚未分类，先按普通路交给精采。 */
    void connectTo(List<BlockPos> source, int index, int pathStep) {
        BlockPos from = points.getLast(), to = source.get(index);
        int step = Math.max(1, pathStep);
        int increments = (horizontalChebyshevDistance(from, to) + step - 1) / step;
        for (int i = 1; i < increments; i++) {
            double fraction = (double) i / increments;
            append(new BlockPos(
                    (int) Math.round(from.getX() + (to.getX() - from.getX()) * fraction),
                    (int) Math.round(from.getY() + (to.getY() - from.getY()) * fraction),
                    (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * fraction)), Mode.ROAD, false);
        }
        appendRange(source, index, index + 1);
    }

    private void append(BlockPos point, Mode mode, boolean preferIncoming) {
        if (!points.isEmpty() && points.getLast().equals(point)) {
            if (modes != null && mode != Mode.ROAD && (preferIncoming || modes.getLast() == Mode.ROAD)) {
                modes.set(modes.size() - 1, mode);
            }
            return;
        }
        points.add(point);
        if (modes != null) modes.add(mode);
    }

    List<BlockPos> finish(List<BlockPos> original, int minStations) {
        if (points.size() < minStations) return null;
        if (modes == null) return List.copyOf(points);
        return new PlannedRoute(points, modes).withAlternatives(PlannedRoute.alternativesOf(original));
    }

    static int horizontalChebyshevDistance(BlockPos first, BlockPos second) {
        if (first == null || second == null) return Integer.MAX_VALUE;
        return Math.max(Math.abs(first.getX() - second.getX()), Math.abs(first.getZ() - second.getZ()));
    }
}
