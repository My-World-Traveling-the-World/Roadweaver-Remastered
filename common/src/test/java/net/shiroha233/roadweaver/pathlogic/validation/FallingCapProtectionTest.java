package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.pathlogic.tunnel.HalfOpenTunnelRecovery;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 用同一列实际方块验证规划与施工的落块停止位置。 */
final class FallingCapProtectionTest {
    private static final RoadData ROAD = road();
    private static final BlockPos GRAVEL = new BlockPos(10, 73, 0);
    private static final BlockPos ROCK_CAP = new BlockPos(10, 68, 0);

    @Test
    void naturalRockStopsTheScanBeforeProtectedGravel() {
        var snapshot = FootprintStructureFixture.snapshot(GRAVEL, Blocks.GRAVEL.defaultBlockState());
        var rock = context(Map.of(ROCK_CAP, Blocks.STONE.defaultBlockState(),
                GRAVEL, Blocks.GRAVEL.defaultBlockState()));
        assertTrue(FinalRoadStructureValidator.validate(snapshot, ROAD, rock).safe(),
                "未挖除的天然岩盖托住沙砾，终验不应制造缺口或触发局修");
        assertNull(FinalRoadStructureValidator.retainLocalizedSurfaceGaps(snapshot, ROAD, rock));

        var open = context(Map.of(GRAVEL, Blocks.GRAVEL.defaultBlockState()));
        assertFalse(FinalRoadStructureValidator.validate(snapshot, ROAD, open).safe(),
                "移除岩盖后仍须保护会随清顶移除的结构沙砾");
        assertFalse(FinalRoadStructureValidator.validate(snapshot, ROAD, context(Map.of())).safe(),
                "尚未落地的模板沙砾不能因噪声列为空而失去保护");
        var gapped = FinalRoadStructureValidator.retainLocalizedSurfaceGaps(snapshot, ROAD, open);
        assertNotNull(gapped, "可隔离的落块冲突只影响当前普通站");
        assertTrue(gapped.spans().stream().anyMatch(span -> span.type() == SpanType.PROTECTED_GAP));
        assertTrue(FinalRoadStructureValidator.validate(snapshot, gapped, open).safe());
    }

    @Test
    void plantsAndSnowAboveTheClearanceDoNotRejectTheRoad() {
        for (var decoration : List.of(Blocks.DANDELION.defaultBlockState(), Blocks.SNOW.defaultBlockState())) {
            var snapshot = FootprintStructureFixture.snapshot(GRAVEL, decoration);
            assertTrue(FinalRoadStructureValidator.validate(snapshot, ROAD,
                    context(Map.of(GRAVEL, decoration))).safe(), decoration.toString());
            assertTrue(FinalRoadStructureValidator.validate(snapshot, ROAD,
                    new RoadConstructionVolumePlanner.Context(null, (x, z) -> 64,
                            (x, z) -> false, null)).safe(),
                    "仅有模板证据时也不能把可清植物或薄雪当成落块建筑");
        }
    }

    @Test
    void anUnplacedTemplateCannotCreateAnAirBreakInsideAFallingChain() {
        var lower = new BlockPos(10, 68, 0);
        var column = context(Map.of(lower, Blocks.GRAVEL.defaultBlockState()));
        assertFalse(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.unplacedEndpointFallingChain(), ROAD, column).safe(),
                "端点模板中的沙砾仍会衔接落块链，原始空气不能取消上方建筑保护");
        assertTrue(FinalRoadStructureValidator.validate(
                FootprintStructureFixture.snapshot(GRAVEL, Blocks.GRAVEL.defaultBlockState()), ROAD, column).safe(),
                "结构盒外已经确认的空气仍能按实际施工规则中止落块链");
    }

    @Test
    void theFirstInternalStationCanRetainALocalBuildingGap() {
        var blocked = ROAD.roadSegmentList().get(1).middlePos();
        var snapshot = FootprintStructureFixture.snapshot(blocked);
        assertFalse(FinalRoadStructureValidator.validate(snapshot, ROAD, context(Map.of())).safe());
        var gapped = FinalRoadStructureValidator.retainLocalizedSurfaceGaps(snapshot, ROAD, context(Map.of()));
        assertNotNull(gapped, "第一个内部站仍可隔离，不能因两站缓冲规则丢掉整路");
        assertEquals(blocked, gapped.spans().getFirst().start());
        assertEquals(blocked, gapped.spans().getFirst().end());
        assertTrue(FinalRoadStructureValidator.validate(snapshot, gapped, context(Map.of())).safe());
    }

    @Test
    void anEndpointVillageWallOnlyOmitsTheFirstInternalStation() {
        var centers = IntStream.rangeClosed(404, 424).mapToObj(z -> new BlockPos(1862, 170, z)).toList();
        var road = new RoadData(1, 0, List.of(), List.of(),
                centers.stream().map(center -> new RoadSegmentPlacement(center, List.of(center))).toList(),
                List.of(), centers.stream().map(BlockPos::getY).toList(), 1L, 2L);
        var snapshot = FootprintStructureFixture.fortEntrance();
        var terrain = new RoadConstructionVolumePlanner.Context(null, (x, z) -> 170, (x, z) -> false, null);
        var conflict = FinalRoadStructureValidator.validate(snapshot, road, terrain);
        assertFalse(conflict.safe());
        assertEquals(1, conflict.collision().segmentIndex());
        var gapped = FinalRoadStructureValidator.retainLocalizedSurfaceGaps(snapshot, road, terrain);
        assertNotNull(gapped, "村口实墙仍受保护，第一内部站应能单独停铺");
        assertEquals(centers.get(1), gapped.spans().getFirst().start());
        assertEquals(centers.get(1), gapped.spans().getFirst().end());
        assertTrue(FinalRoadStructureValidator.validate(snapshot, gapped, terrain).safe());
    }

    @Test
    void endpointAndLongBuildingGapsKeepTheUnblockedPavement() {
        var endpoint = FootprintStructureFixture.snapshot(ROAD.roadSegmentList().getFirst().middlePos());
        var endpointGap = FinalRoadStructureValidator.retainLocalizedSurfaceGaps(endpoint, ROAD, context(Map.of()));
        assertNotNull(endpointGap, "普通路入口停铺不能升级为整路拒收");
        assertTrue(FinalRoadStructureValidator.validate(endpoint, endpointGap, context(Map.of())).safe());
        var many = FootprintStructureFixture.buildings(
                ROAD.roadSegmentList().subList(2, 10).stream().map(RoadSegmentPlacement::middlePos).toList());
        var longerGap = FinalRoadStructureValidator.retainLocalizedSurfaceGaps(many, ROAD, context(Map.of()));
        assertNotNull(longerGap, "碰撞超过四分之一路长时，仍须保留剩下可施工的部分");
        assertTrue(FinalRoadStructureValidator.validate(many, longerGap, context(Map.of())).safe());
    }

    @Test
    void endpointVillageBuildingsCanLeaveAGapAtEitherEnd() {
        var snapshot = FootprintStructureFixture.fortEntrance();
        var terrain = new RoadConstructionVolumePlanner.Context(null, (x, z) -> 170, (x, z) -> false, null);
        var centers = IntStream.rangeClosed(405, 425).mapToObj(z -> new BlockPos(1862, 170, z)).toList();
        for (boolean reverse : List.of(false, true)) {
            var ordered = reverse ? centers.reversed() : centers;
            var road = new RoadData(1, 0, List.of(), List.of(),
                    ordered.stream().map(center -> new RoadSegmentPlacement(center, List.of(center))).toList(),
                    List.of(), ordered.stream().map(BlockPos::getY).toList(), 1L, 2L);
            var conflict = FinalRoadStructureValidator.validate(snapshot, road, terrain);
            assertFalse(conflict.safe(), "终验须先确认村庄墙脚的真实碰撞");
            assertEquals(reverse ? centers.size() - 1 : 0, conflict.collision().segmentIndex());
            var candidate = FinalRoadStructureValidator.retainLocalizedSurfaceGaps(snapshot, road, terrain);
            assertNotNull(candidate, "端点所属村庄的墙脚不能让整条普通路消失");
            assertTrue(FinalRoadStructureValidator.validate(snapshot, candidate, terrain).safe());
            var written = new java.util.HashSet<Integer>();
            assertTrue(RoadConstructionVolumePlanner.visit(candidate, terrain, volume -> {
                if (volume.kind() == RoadConstructionVolumePlanner.Kind.ROAD) written.add(volume.segmentIndex());
                return true;
            }));
            assertEquals(centers.size() - 1, written.size());
            assertFalse(written.contains(reverse ? centers.size() - 1 : 0), "碰撞站实际停铺");
        }
    }

    @Test
    void moreThanTwentyFourBlockedStationsStillKeepBothUnblockedEnds() {
        var centers = IntStream.rangeClosed(0, 100).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var road = new RoadData(1, 0, List.of(), List.of(),
                centers.stream().map(center -> new RoadSegmentPlacement(center, List.of(center))).toList(),
                List.of(), centers.stream().map(BlockPos::getY).toList(), 1L, 2L);
        var snapshot = FootprintStructureFixture.buildings(centers.subList(20, 61));
        var candidate = FinalRoadStructureValidator.retainLocalizedSurfaceGaps(snapshot, road, context(Map.of()));
        assertNotNull(candidate, "停铺按真实碰撞决定，24站数量门槛不能丢掉其余60站");
        assertEquals(centers.get(20), candidate.spans().getFirst().start());
        assertEquals(centers.get(60), candidate.spans().getFirst().end());
        assertTrue(FinalRoadStructureValidator.validate(snapshot, candidate, context(Map.of())).safe());
    }

    @Test
    void aFullyBlockedRouteHasNoPavementToRetain() {
        var centers = ROAD.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var snapshot = FootprintStructureFixture.buildings(centers);
        assertNull(FinalRoadStructureValidator.retainLocalizedSurfaceGaps(snapshot, ROAD, context(Map.of())));
    }

    @Test
    void fallingScanUsesTheSameRockStopAsThePavingClearer() {
        int height = new ModConfig().roadClearHeight();
        var geometry = AboveColumnClearer.inspectFallingCap(new BlockPos(10, 64, 0), height,
                320, 74, y -> y == ROCK_CAP.getY() ? Blocks.STONE.defaultBlockState()
                        : y == GRAVEL.getY() ? Blocks.GRAVEL.defaultBlockState() : Blocks.AIR.defaultBlockState());
        assertTrue(geometry.complete());
        assertTrue(geometry.removals().isEmpty());
    }

    @Test
    void closingAWetOpenSideStillProtectsTheBuildingOnTheNewWall() {
        var centers = IntStream.rangeClosed(0, 8).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var stations = centers.stream().map(center -> new RoadSegmentPlacement(center,
                List.of(center.north(), center, center.south()), false,
                center.getX() >= 2 && center.getX() <= 6 ? 1 : 0)).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), stations,
                List.of(new RoadSpan(centers.get(1), centers.get(7), SpanType.TUNNEL)),
                centers.stream().map(BlockPos::getY).toList(), 1L, 2L);
        int[] heights = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var open = PlannedSectionBuilder.plannedSection(stations.get(4), 4, centers, heights, 1);
        var closed = PlannedSectionBuilder.plannedSection(new RoadSegmentPlacement(
                centers.get(4), stations.get(4).positions()), 4, centers, heights, 1);
        var water = open.walls().getFirst().above();
        var building = closed.walls().stream().filter(column -> !open.walls().contains(column))
                .findFirst().orElseThrow().above();
        var context = new RoadConstructionVolumePlanner.Context(null, (x, z) -> 72, (x, z) -> 72,
                (x, z) -> false, null, null, null,
                position -> position.equals(water) ? Blocks.WATER.defaultBlockState() : Blocks.STONE.defaultBlockState());
        var snapshot = FootprintStructureFixture.snapshot(building);
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        assertSame(road, HalfOpenTunnelRecovery.recover(road, context, candidate -> {
            checks.incrementAndGet();
            return FinalRoadStructureValidator.validate(snapshot, candidate, context).safe();
        }), "闭洞也必须通过实际模板占地保护");
        assertEquals(1, checks.get());
    }

    private static RoadConstructionVolumePlanner.Context context(Map<BlockPos, BlockState> blocks) {
        return new RoadConstructionVolumePlanner.Context(null, (x, z) -> 64, (x, z) -> 64,
                (x, z) -> false, null, null, null,
                position -> blocks.getOrDefault(position, Blocks.AIR.defaultBlockState()));
    }

    private static RoadData road() {
        var centers = IntStream.rangeClosed(0, 20).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        return new RoadData(1, 0, List.of(), List.of(),
                centers.stream().map(center -> new RoadSegmentPlacement(center, List.of(center))).toList(),
                List.of(), centers.stream().map(BlockPos::getY).toList(), 1L, 2L);
    }
}
