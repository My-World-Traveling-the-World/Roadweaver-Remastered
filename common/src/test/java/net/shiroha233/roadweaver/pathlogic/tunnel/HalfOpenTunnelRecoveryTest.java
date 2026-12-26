package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 从正式靠山候选接入隐水断面，核对闭洞候选与整路验收之间的边界。 */
final class HalfOpenTunnelRecoveryTest {
    @Test
    void aShelfProducedByThePlannerClosesOnlyItsWetStations() {
        var road = shelf();
        var water = hiddenWater(road);
        assertTrue(water.getY() < cliffGround(water), "地下水不能靠表面高度图排除");
        var context = context(water, Blocks.WATER.defaultBlockState());
        assertFalse(RoadConstructionVolumePlanner.visit(road, context, volume -> true));
        var checks = new AtomicInteger();
        var recovered = HalfOpenTunnelRecovery.recover(road, context, candidate -> {
            checks.incrementAndGet();
            return RoadConstructionVolumePlanner.visit(candidate, context, volume -> true);
        });
        assertNotSame(road, recovered);
        assertEquals(1, checks.get(), "闭洞只提出一份候选，完整验收必须实际执行");
        assertTrue(RoadDataValidator.validateForPublication(recovered).valid());
        assertTrue(RoadConstructionVolumePlanner.visit(recovered, context, volume -> true));
        assertEquals(road.targetY(), recovered.targetY());
        assertEquals(road.spans(), recovered.spans());
        int changed = 0, unchanged = 0;
        for (int i = 0; i < road.roadSegmentList().size(); i++) {
            var before = road.roadSegmentList().get(i);
            var after = recovered.roadSegmentList().get(i);
            assertEquals(before.middlePos(), after.middlePos());
            assertEquals(before.positions(), after.positions());
            assertEquals(before.steepGrade(), after.steepGrade());
            if (before.openTunnelSide() != after.openTunnelSide()) {
                changed++;
                assertEquals(0, after.openTunnelSide());
            } else if (before.openTunnelSide() != 0) {
                unchanged++;
            }
        }
        assertTrue(changed > 0);
        assertTrue(unchanged > 0, "附近干燥挂壁站继续保留敞开侧");
        assertEquals(1, road.roadSegmentList().get(30).openTunnelSide(), "不修改已冻结原稿");
    }

    @Test
    void aWetTunnelAtAnOrdinaryAnchorClosesWithoutChangingItsGrade() {
        var original = shelf();
        var center = original.roadSegmentList().get(30).middlePos();
        var spans = new java.util.ArrayList<>(original.spans());
        spans.add(new RoadSpan(center, center, SpanType.JUNCTION_ANCHOR));
        var road = new RoadData(original.width(), original.roadType(), original.materials(), original.slabMaterials(),
                original.roadSegmentList(), spans, original.targetY(), original.ownerA2dKey(), original.ownerB2dKey());
        var context = context(hiddenWater(road), Blocks.WATER.defaultBlockState());
        assertFalse(RoadConstructionVolumePlanner.visit(road, context, volume -> true));
        var closed = HalfOpenTunnelRecovery.recover(road, context,
                candidate -> RoadConstructionVolumePlanner.visit(candidate, context, volume -> true));
        assertNotSame(road, closed);
        assertEquals(0, closed.roadSegmentList().get(30).openTunnelSide());
        assertEquals(road.targetY(), closed.targetY());
        assertEquals(road.spans(), closed.spans());
    }

    @Test
    void aDryShelfOrOldGlassDoesNotCreateARecoveryCandidate() {
        var road = shelf();
        for (var state : List.of(Blocks.STONE.defaultBlockState(), Blocks.BLUE_STAINED_GLASS.defaultBlockState())) {
            assertSame(road, HalfOpenTunnelRecovery.recover(road, context(hiddenWater(road), state), candidate -> {
                fail("只有真实水体才触发闭洞候选");
                return true;
            }));
        }
    }

    @Test
    void disablingBuildingAvoidanceDoesNotDisableWetSectionRecovery() {
        var configuration = ConfigService.get().structurePrediction();
        boolean previous = configuration.structureAvoidanceEnabled();
        configuration.setStructureAvoidanceEnabled(false);
        try {
            var road = shelf();
            var context = context(hiddenWater(road), Blocks.WATER.defaultBlockState());
            assertTrue(FinalRoadStructureValidator.validate(null, road, null, null).safe(),
                    "关闭建筑避让后，防进水恢复不能依赖该入口返回拒因");
            assertFalse(RoadConstructionVolumePlanner.visit(road, context, volume -> true));
            var recovered = HalfOpenTunnelRecovery.recover(road, context, candidate ->
                    RoadConstructionVolumePlanner.visit(candidate, context, volume -> true)
                            && FinalRoadStructureValidator.validate(null, candidate, null, null).safe());
            assertNotSame(road, recovered);
            assertEquals(0, recovered.roadSegmentList().get(30).openTunnelSide());
            assertTrue(RoadConstructionVolumePlanner.visit(recovered, context, volume -> true));
        } finally {
            configuration.setStructureAvoidanceEnabled(previous);
        }
    }

    @Test
    void aClosedWallStillRequiresFullProtectionValidation() {
        var road = shelf();
        var context = context(hiddenWater(road), Blocks.WATER.defaultBlockState());
        var open = section(road, 30);
        var station = road.roadSegmentList().get(30);
        var closed = new RoadSegmentPlacement(station.middlePos(), station.positions(), station.steepGrade());
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var full = PlannedSectionBuilder.plannedSection(closed, 30, centers, profile, 16);
        var protectedBlock = full.walls().stream().filter(column -> !open.walls().contains(column))
                .findFirst().orElseThrow().above();
        var checks = new AtomicInteger();
        assertSame(road, HalfOpenTunnelRecovery.recover(road, context, candidate -> {
            checks.incrementAndGet();
            return RoadConstructionVolumePlanner.visit(candidate, context, volume ->
                    volume.x() != protectedBlock.getX() || volume.z() != protectedBlock.getZ()
                            || volume.minY() > protectedBlock.getY() || volume.maxY() < protectedBlock.getY());
        }), "新闭合的墙体触及保护格时，保留原稿交给既有绕行或拒收");
        assertEquals(1, checks.get());
    }

    @Test
    void anEarthworkOrWaterRejectionKeepsTheOriginalRoad() {
        var road = shelf();
        var checks = new AtomicInteger();
        assertSame(road, HalfOpenTunnelRecovery.recover(road,
                context(hiddenWater(road), Blocks.WATER.defaultBlockState()), candidate -> {
                    checks.incrementAndGet();
                    return false;
                }));
        assertEquals(1, checks.get());
    }

    @Test
    void protectedGapsAndBorrowedStationsKeepTheirExistingOwner() {
        var original = shelf();
        var wet = hiddenWater(original);
        for (var kind : List.of(SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE)) {
            var center = original.roadSegmentList().get(30).middlePos();
            var spans = new java.util.ArrayList<>(original.spans());
            spans.add(new RoadSpan(center, center, kind));
            var road = new RoadData(original.width(), original.roadType(), original.materials(),
                    original.slabMaterials(), original.roadSegmentList(), spans, original.targetY(),
                    original.ownerA2dKey(), original.ownerB2dKey());
            assertSame(road, HalfOpenTunnelRecovery.recover(road, context(wet, Blocks.WATER.defaultBlockState()),
                    candidate -> { fail("停铺及借道站不在本道路恢复范围"); return true; }));
        }
    }

    private static RoadData shelf() {
        var centers = IntStream.range(0, 60).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var road = new RoadData(5, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(centers, 5),
                List.of(), Collections.nCopies(60, 64), 121L, 122L);
        var selected = DryRoadCutFinalizer.repairSideFill(road, 20, 40, 30, 4,
                columns -> HalfOpenTunnelRecoveryTest::cliffGround,
                candidate -> RoadDataValidator.validateFinalRoad(candidate).valid());
        assertNotSame(road, selected, "由正式靠山入口产生候选，不能直接手填半开标记");
        assertEquals(1, selected.roadSegmentList().get(30).openTunnelSide());
        return selected;
    }

    private static PlannedSection section(RoadData road, int station) {
        return PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(station), station,
                road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList(),
                road.targetY().stream().mapToInt(Integer::intValue).toArray(), 16);
    }

    private static BlockPos hiddenWater(RoadData road) {
        return section(road, 30).walls().stream().filter(column -> cliffGround(column) >= 66)
                .findFirst().orElseThrow().above();
    }

    private static RoadConstructionVolumePlanner.Context context(BlockPos location, BlockState state) {
        return new RoadConstructionVolumePlanner.Context(null,
                (x, z) -> cliffGround(new BlockPos(x, 0, z)),
                (x, z) -> cliffGround(new BlockPos(x, 0, z)),
                (x, z) -> false, null, null, null,
                position -> position.equals(location) ? state : Blocks.STONE.defaultBlockState());
    }

    private static int cliffGround(BlockPos column) {
        if (column.getX() < 20 || column.getX() > 40) return 64;
        return column.getZ() <= -3 ? 66 : column.getZ() < 0 ? 64 : 55;
    }
}
