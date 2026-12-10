package net.shiroha233.roadweaver.planning.path;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;

import java.util.ArrayList;
import java.util.List;

/** 核对既有道路共用匹配的平面和高程边界。 */
public final class PlannedReuseMatchTest {
    /** 严格匹配使用的吸附距离。 */
    private static final int SNAP_REACH = 12;
    /** 测试规划走廊的站数。 */
    private static final int LENGTH = 120;

    private PlannedReuseMatchTest() {}

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        List<BlockPos> planned = corridor(LENGTH, 0, 64);

        // 吸附距离内的共用走廊。
        List<RoadSegmentPlacement> near = segments(corridor(LENGTH, 8, 64));
        boolean[] nearShared = PlannedPathCache.sharedStations(planned, near);
        if (runLength(nearShared) < LENGTH - 1) {
            StringBuilder head = new StringBuilder();
            for (int i = 0; i < Math.min(20, nearShared.length); i++) {
                head.append(nearShared[i] ? '1' : '0');
            }
            System.out.printf("diagnostic: plannedSize=%d segmentSize=%d maskHead=%s%n",
                    planned.size(), near.size(), head);
        }
        require(runLength(nearShared) >= LENGTH - 1,
                "a corridor 8 blocks away must match the whole planned path, matched run="
                        + runLength(nearShared));

        // 后处理偏移超出严格距离时的匹配。
        // 规划发生在几何后处理与村界裁切之前，最终走廊可能偏出严格吸附范围，需要验证较宽容差的恢复能力。

        List<RoadSegmentPlacement> displaced =
                segments(corridor(LENGTH, SNAP_REACH * 2, 64));
        boolean[] displacedShared = PlannedPathCache.sharedStations(planned, displaced);
        int displacedRun = runLength(displacedShared);
        require(displacedRun >= LENGTH - 1,
                "a corridor " + (SNAP_REACH * 2) + " blocks away (beyond the " + SNAP_REACH
                        + "-block snap reach) must still match through the wide fallback, matched run="
                        + displacedRun);

        // 无真实共用几何时不产生匹配。
        // 超出宽容差的远路没有共用铺面。
        List<RoadSegmentPlacement> far =
                segments(corridor(LENGTH, SNAP_REACH * 8, 64));
        boolean[] farShared = PlannedPathCache.sharedStations(planned, far);
        require(runLength(farShared) < 3,
                "a corridor " + (SNAP_REACH * 8) + " blocks away must not match, matched run="
                        + runLength(farShared));

        // 同XZ但低20格的道路属于另一层，不能跳过其独立铺面施工。

        List<RoadSegmentPlacement> underpass =
                segments(corridor(LENGTH, 0, 64 - 20));
        boolean[] underpassShared = PlannedPathCache.sharedStations(planned, underpass);
        require(runLength(underpassShared) < 3,
                "a grade-separated crossing 20 blocks lower must not match, matched run="
                        + runLength(underpassShared));

        var quantized = segments(corridor(LENGTH, 0, 68));
        require(runLength(PlannedPathCache.sharedStations(planned, quantized, 7)) >= LENGTH - 1,
                "粗采量化窗口内四格高差仍保留共用规划");
        require(runLength(PlannedPathCache.sharedStations(planned, underpass, 7)) < 3,
                "量化窗口不能把二十格高差的另一层当作同一路面");

        System.out.printf("planned reuse match: near=%d  displaced(%d blocks)=%d  far=%d  underpass=%d  (stations=%d)%n",
                runLength(nearShared), SNAP_REACH * 2, displacedRun,
                runLength(farShared), runLength(underpassShared), LENGTH);
        System.out.println("planned reuse match test OK");
    }

    /** 生成站距2格、指定站数的直走廊。 */
    private static List<BlockPos> corridor(int count, int zOffset, int y) {
        List<BlockPos> path = new ArrayList<>(count);
        for (int i = 0; i < count; i++) path.add(new BlockPos(i * 2, y, zOffset));
        return path;
    }

    private static List<RoadSegmentPlacement> segments(List<BlockPos> positions) {
        List<RoadSegmentPlacement> segments = new ArrayList<>(positions.size());
        for (BlockPos position : positions) {
            segments.add(new RoadSegmentPlacement(position, List.of(position)));
        }
        return segments;
    }

    private static int runLength(boolean[] mask) {
        int best = 0;
        int run = 0;
        for (boolean value : mask) {
            run = value ? run + 1 : 0;
            best = Math.max(best, run);
        }
        return best;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
