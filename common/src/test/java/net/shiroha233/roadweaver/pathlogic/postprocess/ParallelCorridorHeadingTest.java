package net.shiroha233.roadweaver.pathlogic.postprocess;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;

import java.util.ArrayList;
import java.util.List;

/** 覆盖弯曲走廊多点航向判断。 */
public final class ParallelCorridorHeadingTest {
    private ParallelCorridorHeadingTest() {}

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        // 构造216站、站距6格的弯道，朝向从正X逐步转至60度。

        // 伴随道路沿局部法线偏移6格，全段保持在合并距离内。

        RoadData primary = bendingCorridor(216, 0.0D, 11L, 12L);
        RoadData tracking = bendingCorridor(216, 6.0D, 13L, 14L);

        // 直走廊作为对照，确认测试几何本身能够通过合并入口。

        RoadData straightPrimary = straightLine(216, 0.0D, 41L, 42L);
        RoadData straightTracking = straightLine(216, 6.0D, 43L, 44L);
        RoadData straightMerged =
                JunctionConnector.connectSecondaryToPrimary(straightPrimary, straightTracking);
        System.out.printf("control: straight merged=%s reused=%d%n",
                straightMerged == null ? "null" : "ok",
                straightMerged == null ? 0 : JunctionTrimOps.networkReuseStationCount(straightMerged));

        RoadData merged = JunctionConnector.connectSecondaryToPrimary(primary, tracking);
        require(merged != null, "a road tracking the same bending corridor was dropped entirely");
        require(hasReuse(merged),
                "a bending shared corridor produced no NETWORK_REUSE span");
        require(JunctionTrimOps.networkReuseStationCount(merged) >= 100,
                "a bending shared corridor reused only "
                        + JunctionTrimOps.networkReuseStationCount(merged)
                        + " stations instead of the shared stretch");

        // 不同走向或距离过远的道路保持独立。
        // 垂直穿过走廊的道路只有孤立交点，方向不满足共用条件。

        RoadData crossing = crossingRoad(216, 60, 21L, 22L);
        RoadData crossed = JunctionConnector.connectSecondaryToPrimary(primary, crossing);
        require(crossed == null || JunctionTrimOps.networkReuseStationCount(crossed) < 100,
                "a perpendicular crossing was merged as a shared corridor ("
                        + (crossed == null ? 0 : JunctionTrimOps.networkReuseStationCount(crossed))
                        + " stations)");

        // 在弯曲走廊上再次验证远距离平行道路，防止放宽离群站预算后误合并。

        RoadData distant = bendingCorridor(216, 24.0D, 31L, 32L);
        RoadData distantMerged = JunctionConnector.connectSecondaryToPrimary(primary, distant);
        require(distantMerged == null || JunctionTrimOps.networkReuseStationCount(distantMerged) < 100,
                "a corridor 24 blocks away was merged as shared ("
                        + (distantMerged == null ? 0
                        : JunctionTrimOps.networkReuseStationCount(distantMerged)) + " stations)");

        System.out.printf("parallel corridor heading test: stations=%d  reusedStations=%d  "
                        + "crossingReused=%d  distantReused=%d%n",
                216, JunctionTrimOps.networkReuseStationCount(merged),
                crossed == null ? 0 : JunctionTrimOps.networkReuseStationCount(crossed),
                distantMerged == null ? 0 : JunctionTrimOps.networkReuseStationCount(distantMerged));
        System.out.println("parallel corridor heading test OK");
    }

    /** 在指定Z偏移处生成固定站数的直路。 */
    private static RoadData straightLine(int count, double zOffset, long ownerA, long ownerB) {
        List<RoadSegmentPlacement> segments = new ArrayList<>();
        List<Integer> heights = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            BlockPos center = new BlockPos(i * 2, 64, (int) Math.round(zOffset));
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
            heights.add(64);
        }
        return new RoadData(5, 0, List.of(), List.of(), segments, List.of(),
                heights, ownerA, ownerB);
    }

    /** 构造具有稳定弯曲方向的并排候选。 */
    private static RoadData bendingCorridor(int count, double zOffset, long ownerA, long ownerB) {
        List<RoadSegmentPlacement> segments = new ArrayList<>();
        List<Integer> heights = new ArrayList<>();
        double x = 0.0D;
        double z = 0.0D;
        double turn = Math.toRadians(0.3D);
        for (int i = 0; i < count; i++) {
            // 沿局部法线偏移，使两条弯道始终保持指定距离。

            double heading = turn * i;
            double offsetX = -Math.sin(heading) * zOffset;
            double offsetZ = Math.cos(heading) * zOffset;
            BlockPos center = new BlockPos((int) Math.round(x + offsetX), 64,
                    (int) Math.round(z + offsetZ));
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
            heights.add(64);
            x += 2.0D * Math.cos(heading);
            z += 2.0D * Math.sin(heading);
        }
        return new RoadData(5, 0, List.of(), List.of(), segments, List.of(),
                heights, ownerA, ownerB);
    }

    /** 在指定站点垂直穿过弯曲走廊的道路。 */
    private static RoadData crossingRoad(int count, int at, long ownerA, long ownerB) {
        List<RoadSegmentPlacement> segments = new ArrayList<>();
        List<Integer> heights = new ArrayList<>();
        // 先找到弯道交点，再沿局部垂线构造道路。
        double x = 0.0D;
        double z = 0.0D;
        double turn = Math.toRadians(0.3D);
        for (int i = 0; i < at; i++) {
            x += 6.0D * Math.cos(turn * i);
            z += 6.0D * Math.sin(turn * i);
        }
        double heading = turn * at;
        double px = -Math.sin(heading);
        double pz = Math.cos(heading);
        double half = (count / 2.0D) * 2.0D;
        for (int i = 0; i < count; i++) {
            double t = -half + i * 2.0D;
            BlockPos center = new BlockPos((int) Math.round(x + px * t), 64,
                    (int) Math.round(z + pz * t));
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
            heights.add(64);
        }
        return new RoadData(5, 0, List.of(), List.of(), segments, List.of(),
                heights, ownerA, ownerB);
    }

    private static boolean hasReuse(RoadData road) {
        if (road == null || road.spans() == null) return false;
        for (RoadSpan span : road.spans()) {
            if (span != null && span.type() == SpanType.NETWORK_REUSE) return true;
        }
        return false;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
