/* 文件职责：用实际铺面碰撞和玩家运动净空验证测试道路的半格可达性。 */
package net.shiroha233.roadweaver.gametest;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.shiroha233.roadweaver.core.model.RoadData;

public final class RoadWalkability {
    private RoadWalkability() {}
    private record Foot(BlockPos column, int top2, boolean steep) {}
    public record Result(boolean reached, int visited, BlockPos nearest, int top2) {}

    public static Result walk(ServerLevel level, List<RoadData> roads, BlockPos start, BlockPos end) {
        return walk(level, roads, start, end, false);
    }

    public static Result walk(ServerLevel level, List<RoadData> roads, BlockPos start, BlockPos end,
                              boolean allowMarkedFullSteps) {
        var allowed = new HashMap<BlockPos, List<Foot>>();
        for (var road : roads) for (int i = 0; i < road.roadSegmentList().size(); i++) {
            int planned = road.targetY().get(i);
            for (var column : road.roadSegmentList().get(i).positions()) {
                var key = column.atY(0);
                var floors = allowed.computeIfAbsent(key, ignored -> new ArrayList<>());
                for (int y = planned - 2; y <= planned + 1; y++) {
                    var floor = key.atY(y);
                    var state = level.getBlockState(floor);
                    if (!state.is(Blocks.STONE_BRICKS) && !state.is(BlockTags.SLABS)
                            && !state.is(BlockTags.PLANKS) && !state.is(Blocks.SEA_LANTERN)) continue;
                    int top2 = 2 * y + (int) Math.round(2 * state.getCollisionShape(level, floor).max(Direction.Axis.Y));
                    var foot = new Foot(key, top2, road.roadSegmentList().get(i).steepGrade());
                    if (level.noCollision(body(key, key, top2 / 2.0)) && !floors.contains(foot)) floors.add(foot);
                }
            }
        }
        var queue = new ArrayDeque<>(allowed.getOrDefault(start.atY(0), List.of()));
        var seen = new HashSet<>(queue);
        var nearest = new Foot(start.atY(0), 2 * start.getY(), false);
        while (!queue.isEmpty()) {
            var current = queue.removeFirst();
            if (current.column().distSqr(end.atY(0)) < nearest.column().distSqr(end.atY(0))) nearest = current;
            if (current.column().equals(end.atY(0))) return new Result(true, seen.size(), current.column(), current.top2());
            for (var side : Direction.Plane.HORIZONTAL) {
                var adjacent = current.column().relative(side);
                for (var next : allowed.getOrDefault(adjacent, List.of())) {
                    int limit = allowMarkedFullSteps && current.steep() && next.steep() ? 2 : 1;
                    if (Math.abs(next.top2() - current.top2()) > limit || seen.contains(next)
                            || !level.noCollision(body(current.column(), adjacent, Math.max(next.top2(), current.top2()) / 2.0))) continue;
                    seen.add(next);
                    queue.addLast(next);
                }
            }
        }
        return new Result(false, seen.size(), nearest.column(), nearest.top2());
    }

    private static AABB body(BlockPos from, BlockPos to, double y) {
        return new AABB(Math.min(from.getX(), to.getX()) + 0.2, y + 0.001, Math.min(from.getZ(), to.getZ()) + 0.2,
                Math.max(from.getX(), to.getX()) + 0.8, y + 1.8, Math.max(from.getZ(), to.getZ()) + 0.8);
    }
}
