package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionFootprint;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelConstructionVolumes;
import net.shiroha233.roadweaver.pathlogic.tunnel.TunnelBuildSettings;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 用正式终验验证条件封水体积，潜在施工索引本身不能证明这些格必定落块。 */
final class FinalTunnelConstructionVolumesTest {
    private static final BlockPos WATER = new BlockPos(9, 65, 4);
    private static final BlockPos SEAL = new BlockPos(9, 65, 3);

    @Test
    void mandatoryTunnelHitStopsOnlyThatStationBeforeFetchingWetShellColumns() {
        var centers = java.util.stream.IntStream.rangeClosed(0, 8).mapToObj(z -> new BlockPos(9, 64, z)).toList();
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var tunnel = new RoadSpan(centers.get(4), centers.get(4), SpanType.TUNNEL);
        var road = new RoadData(1, 0, List.of(), List.of(), stations, List.of(tunnel),
                java.util.Collections.nCopies(stations.size(), 64), 309_601, 309_602);
        var snapshot = FootprintStructureFixture.snapshot(WATER);
        var noRead = context(position -> { throw new AssertionError("已命中必建净空，不应再读取观景水体"); }, true);
        var hit = FinalRoadStructureValidator.validate(snapshot, road, noRead);
        assertEquals(4, hit.collision().segmentIndex());
        var retained = FinalRoadStructureValidator.retainConstructionGaps(snapshot, road, noRead);
        assertNotNull(retained);
        assertEquals(List.of(tunnel, new RoadSpan(centers.get(4), centers.get(4),
                SpanType.PROTECTED_GAP, "building-protection")), retained.spans());
        assertEquals(road.targetY(), retained.targetY());
        assertTrue(FinalRoadStructureValidator.validate(snapshot, retained, noRead).safe());
    }

    @Test
    void highSolidOverTunnelJunctionDoesNotRequireConditionalWaterReads() {
        var noRead = context(position -> { throw new AssertionError("只有落块扫描触及此高度"); }, true);
        var highBuilding = FootprintStructureFixture.snapshot(new BlockPos(9, 134, 4));
        assertTrue(FinalRoadStructureValidator.validate(
                highBuilding, road(SpanType.TUNNEL_JUNCTION, 0, null), noRead).safe());
    }

    @Test
    void sealedBodySkipsThePortalFallingRangeBeforeReadingConditionalBlocks() {
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var context = context(position -> {
            reads.incrementAndGet();
            return Blocks.STONE.defaultBlockState();
        }, true);
        var road = road(SpanType.TUNNEL, 0, null);
        var highBuilding = FootprintStructureFixture.snapshot(new BlockPos(13, 134, 4));
        assertTrue(FinalRoadStructureValidator.validate(highBuilding, road, context).safe());
        assertEquals(0, reads.get(), "密封洞身上方七十格的建筑不应触发洞口落块范围的条件扫描");
    }

    @Test
    void prunedEnvelopeAgreesWithFullVolumesAcrossRolesAndWetShells() {
        for (var type : List.of(SpanType.TUNNEL, SpanType.TUNNEL_JUNCTION)) {
            var road = road(type, 0, null);
            for (int terrain : new int[]{74, 128}) {
                for (boolean wet : new boolean[]{false, true}) {
                    var config = new ModConfig();
                    var context = new RoadConstructionVolumePlanner.Context(config,
                            (x, z) -> terrain, (x, z) -> terrain, (x, z) -> false,
                            null, null, null, position -> wet && position.equals(WATER)
                                    ? Blocks.WATER.defaultBlockState() : Blocks.STONE.defaultBlockState());
                    var complete = collect(road, context);
                    for (int x : new int[]{6, 9, 13, 16}) {
                        for (int y : new int[]{62, 64, 65, 69, 70, 72, 73, 80, 134}) {
                            var block = new BlockPos(x, y, 4);
                            var snapshot = FootprintStructureFixture.snapshot(block);
                            var checks = new FinalRoadStructureValidator.VolumeRechecks(snapshot, context);
                            boolean expected = complete.stream().allMatch(volume -> checks.find(volume) == null);
                            assertEquals(expected,
                                    FinalRoadStructureValidator.validate(snapshot, road, context).safe(),
                                    () -> "完整体积与快剪分歧 " + type + " terrain=" + terrain
                                            + " wet=" + wet + " block=" + block);
                        }
                    }
                }
            }
        }
    }

    @Test
    void separatedHeightBandsSkipColumnsButAHighFallingBlockStillProtectsTheTunnel() {
        var noRead = context(position -> { throw new AssertionError("三维包络不相交，无需读取原始列"); }, true);
        var road = road(SpanType.TUNNEL, 0, null);
        for (int y : new int[] {20, 250}) {
            assertTrue(FinalRoadStructureValidator.validate(
                    FootprintStructureFixture.snapshot(new BlockPos(13, y, 4)), road, noRead).safe());
        }
        // 天然岩盖会中止落块清理。只有清顶能实际到达的结构沙砾才进入保护范围。
        var gravel = new BlockPos(9, 85, 4);
        var snapshot = FootprintStructureFixture.snapshot(gravel, Blocks.GRAVEL.defaultBlockState());
        var stopped = context(Map.of(gravel, Blocks.GRAVEL.defaultBlockState()), false);
        assertTrue(FinalRoadStructureValidator.validate(snapshot,
                road(SpanType.TUNNEL_JUNCTION, 0, null), stopped).safe());
        var blocks = context(position -> position.equals(gravel) ? Blocks.GRAVEL.defaultBlockState()
                : Blocks.AIR.defaultBlockState(), false);
        assertFalse(FinalRoadStructureValidator.validate(
                snapshot, road(SpanType.TUNNEL_JUNCTION, 0, null), blocks).safe());
    }

    @Test
    void volumeUsesTheSuppliedClearanceSnapshotForRoofAndGlassCrown() {
        var road = road(SpanType.TUNNEL, 0, null);
        var snapshot = context(Map.of(WATER, Blocks.WATER.defaultBlockState()), true);
        snapshot.config().roadAppearance().setTunnelClearHeight(9);
        var volumes = collect(road, snapshot);
        assertTrue(contains(volumes, new BlockPos(13, 76, 4)));
        assertFalse(contains(volumes, new BlockPos(13, 77, 4)));
        // 随后以不同净空重新枚举同一道路，不能复用前一次的高洞壳。
        assertFalse(contains(collect(road, context(Map.of(WATER, Blocks.WATER.defaultBlockState()), true)),
                new BlockPos(13, 76, 4)));
    }

    @Test
    void scenicCrownLeavesLavaAboveTheStructuralRoofInPlace() {
        var road = road(SpanType.TUNNEL, 0, null);
        var crown = new BlockPos(13, 72, 4);
        var water = Blocks.WATER.defaultBlockState();
        assertTrue(contains(collect(road, context(Map.of(WATER, water), true)), crown));
        var mixed = context(Map.of(WATER, water, crown, Blocks.LAVA.defaultBlockState()), true);
        assertFalse(contains(collect(road, mixed), crown));
    }

    @Test
    void waterValidationIncludesTheSolidRoofAboveTheWalkingClearance() {
        var road = road(SpanType.TUNNEL, 0, null);
        assertFalse(FinalRoadWaterValidator.validate(road, 5,
                (x, z) -> FinalRoadWaterValidator.WaterColumn.wet(72, 69, "simulation")).safe());
        assertTrue(FinalRoadWaterValidator.validate(road, 5,
                (x, z) -> FinalRoadWaterValidator.WaterColumn.wet(76, 73, "simulation")).safe());
    }

    @Test
    void distantStructureNeedsNoOriginalColumnsButWetOpenSideStillFails() {
        var distant = FootprintStructureFixture.snapshot(WATER.offset(200, 0, 0));
        var dry = context(position -> { throw new AssertionError("远处建筑无需读取原始列"); }, true);
        assertTrue(FinalRoadStructureValidator.validate(distant, road(SpanType.TUNNEL, 0, null), dry).safe());
        var wet = context(Map.of(WATER, Blocks.WATER.defaultBlockState()), true);
        assertFalse(FinalRoadStructureValidator.validate(distant, road(SpanType.TUNNEL, 1, null), wet).safe());
    }

    @Test
    void dryTunnelKeepsPotentialGlassOutOfItsActualValidationVolume() {
        var road = road(SpanType.TUNNEL, 0, null);
        var potential = new ArrayList<BlockPos>();
        TunnelConstructionFootprint.of(road).visitColumns(potential::add);
        assertTrue(potential.contains(new BlockPos(16, 64, 4)));
        var dry = collect(road, context(Map.of(), true));
        assertFalse(contains(dry, new BlockPos(16, 65, 4)));
        assertFalse(contains(dry, new BlockPos(13, 72, 4)));
    }

    @Test
    void wetGlassUsesItsRealArcHeightAndRequiredCrownEntersStructureValidation() {
        var road = road(SpanType.TUNNEL, 0, null);
        var context = context(Map.of(WATER, Blocks.WATER.defaultBlockState()), true);
        var volumes = collect(road, context);
        assertTrue(contains(volumes, new BlockPos(16, 69, 4)));
        assertFalse(contains(volumes, new BlockPos(16, 70, 4)), "外侧弧脚不能按顶冠高度虚构保护体积");
        var crown = new BlockPos(13, 72, 4);
        assertTrue(contains(volumes, crown));
        var snapshot = FootprintStructureFixture.snapshot(crown);
        assertFalse(FinalRoadStructureValidator.validate(snapshot, road, context).safe());
        assertTrue(FinalRoadStructureValidator.validate(snapshot, road, context(Map.of(), true)).safe());
    }

    @Test
    void tunnelJunctionVolumeCoversRoofLayerAndFallingCap() {
        var road = road(SpanType.TUNNEL_JUNCTION, 0, null);
        var context = context(Map.of(), false);
        var volumes = collect(road, context);
        int roofY = 64 + TunnelBuildSettings.from(context.config()).roofOffset();
        // 洞内路口必须把顶板层和其上方落块纳入体积，否则规划放行、施工会在顶板拒建。
        assertTrue(volumes.stream().anyMatch(volume -> volume.kind() == RoadConstructionVolumePlanner.Kind.TUNNEL_JUNCTION
                && volume.z() == 4 && volume.maxY() >= roofY && volume.minY() <= roofY));
    }

    @Test
    void roadWaterValidatorUsesOneShallowDeckClearanceWithoutLoadedChunkProbe() {
        var centers = List.of(new BlockPos(0, 63, 0), new BlockPos(1, 63, 0),
                new BlockPos(2, 63, 0), new BlockPos(3, 63, 0), new BlockPos(4, 63, 0));
        var placements = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), placements, List.of(),
                java.util.Collections.nCopies(centers.size(), 63), 1L, 2L);
        var columns = (FinalRoadWaterValidator.ColumnSource) (x, z) -> x == 2
                ? FinalRoadWaterValidator.WaterColumn.wet(63, 50, "terrain_heightmap")
                : FinalRoadWaterValidator.WaterColumn.dry();
        var result = FinalRoadWaterValidator.validate(road, 3, columns);
        assertFalse(result.safe());
        assertTrue(result.reason().contains("water") || result.reason().contains("clearance"), result.reason());
    }

    @Test
    void wetSealerIncludesOnlyTheActualNeighborWaterCell() {
        var road = road(SpanType.TUNNEL, 0, null);
        var wet = context(Map.of(SEAL, Blocks.WATER.defaultBlockState()), true);
        var volumes = collect(road, wet);
        assertTrue(contains(volumes, SEAL));
        assertFalse(contains(volumes, SEAL.above()), "不能把单格水扩张为整高水墙");
        assertFalse(contains(collect(road, context(Map.of(), true)), SEAL));
        assertFalse(contains(collect(road, context(Map.of(SEAL, Blocks.WATER.defaultBlockState()), false)), SEAL));
        assertFalse(FinalRoadStructureValidator.validate(FootprintStructureFixture.snapshot(SEAL), road, wet).safe());
    }

    @Test
    void portalsJunctionsAndHalfOpenSectionsKeepTheirDryOpenSides() {
        for (var type : List.of(SpanType.TUNNEL, SpanType.TUNNEL_JUNCTION)) {
            var road = road(type, type == SpanType.TUNNEL ? 1 : 0, null);
            assertFalse(contains(collect(road, context(Map.of(SEAL, Blocks.WATER.defaultBlockState()), true)), SEAL));
        }
        var mouth = new BlockPos(9, 65, -1);
        var tunnel = road(SpanType.TUNNEL, 0, null);
        var water = Map.of(mouth, Blocks.WATER.defaultBlockState());
        assertTrue(contains(collect(tunnel, context(water, true)), mouth), "深埋端点仍要封水");
        var shallow = new RoadConstructionVolumePlanner.Context(new ModConfig(), (x, z) -> 74, (x, z) -> 74,
                (x, z) -> false, null, null, null, pos -> water.getOrDefault(pos, Blocks.STONE.defaultBlockState()));
        assertFalse(contains(collect(tunnel, shallow), mouth));
    }

    @Test
    void wetPortalAndJunctionStillHaveScenicGlass() {
        for (var type : List.of(SpanType.TUNNEL, SpanType.TUNNEL_JUNCTION)) {
            var water = new BlockPos(9, 65, 0);
            var volumes = collect(road(type, 0, null), context(Map.of(water, Blocks.WATER.defaultBlockState()), true));
            assertTrue(contains(volumes, new BlockPos(16, 69, 0)));
        }
    }

    @Test
    void halfOpenRejectsWaterButDoesNotReclassifyAnOldDryGlassBlock() {
        var road = road(SpanType.TUNNEL, 1, null);
        assertFalse(RoadConstructionVolumePlanner.visit(road,
                context(Map.of(WATER, Blocks.WATER.defaultBlockState()), true), volume -> true));
        var glass = new BlockPos(9, 70, 4);
        assertFalse(contains(collect(road, context(Map.of(glass, Blocks.BLUE_STAINED_GLASS.defaultBlockState()), true)),
                new BlockPos(2, 65, 4)), "开放侧旧玻璃不能把挂壁重新封成观景管");
    }

    @Test
    void drainedGlassKeepsItsScenicRoleAndWetExpandedFloorIsValidated() {
        var road = road(SpanType.TUNNEL, 0, null);
        var glass = new BlockPos(9, 70, 4);
        var floor = new BlockPos(6, 63, 4);
        var context = context(Map.of(glass, Blocks.BLUE_STAINED_GLASS.defaultBlockState(),
                floor, Blocks.WATER.defaultBlockState()), true);
        assertTrue(contains(collect(road, context), new BlockPos(16, 69, 4)));
        assertTrue(contains(collect(road, context), floor));
    }

    @Test
    void optionalDecorativeGlassMayYieldWhileRequiredWallIsStillValidated() {
        var road = road(SpanType.TUNNEL, 0, null);
        var source = new HashMap<BlockPos, BlockState>();
        source.put(WATER, Blocks.WATER.defaultBlockState());
        var optional = new BlockPos(16, 65, 4);
        var required = new BlockPos(13, 72, 4);
        var blocks = new TunnelConstructionVolumes.BlockLookup() {
            @Override public BlockState get(BlockPos position) { return source.getOrDefault(position, Blocks.STONE.defaultBlockState()); }
            @Override public boolean optionalBlocked(RoadData candidate, BlockPos position) {
                assertSame(road, candidate);
                return position.equals(optional) || position.equals(required);
            }
        };
        var volumes = collect(road, context(blocks, true));
        assertFalse(contains(volumes, optional));
        assertTrue(contains(volumes, required));
    }

    @Test
    void explicitGapAndReuseExcludeBothConditionalVolumesAndExtraSampleColumns() {
        for (var skip : List.of(SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE)) {
            var road = road(SpanType.TUNNEL, 0, skip);
            var samples = RoadConstructionVolumePlanner.terrainSamplePositions(road);
            assertFalse(samples.stream().anyMatch(position -> position.getX() == 16));
            var context = context(position -> { throw new AssertionError("跳过的站不得查条件方块"); }, true);
            assertTrue(collect(road, context).isEmpty());
        }
    }

    @Test
    void wholeRoadPrefetchKeepsPerStationShellAndSealingColumnOrder() {
        for (var type : List.of(SpanType.TUNNEL, SpanType.TUNNEL_JUNCTION)) {
            var road = road(type, 0, null);
            var footprint = TunnelConstructionFootprint.of(road);
            var expected = new java.util.LinkedHashMap<Long, BlockPos>();
            for (int station = 0; station < road.roadSegmentList().size(); station++) {
                for (var p : road.roadSegmentList().get(station).positions()) {
                    expected.putIfAbsent(key(p.getX(), p.getZ()), p);
                }
                footprint.visitStationColumns(station, false,
                        p -> expected.putIfAbsent(key(p.getX(), p.getZ()), p));
            }
            assertTrue(expected.size() > 15, "洞壳和封水列必须超出三站的路面");
            assertEquals(List.copyOf(expected.values()), RoadConstructionVolumePlanner.terrainSamplePositions(road));
        }
    }

    @Test
    void prefetchIncludesEveryReadColumnForTheConditionalVolumeWalk() {
        var road = road(SpanType.TUNNEL, 0, null);
        var samples = RoadConstructionVolumePlanner.terrainSamplePositions(road).stream()
                .map(position -> key(position.getX(), position.getZ())).collect(java.util.stream.Collectors.toSet());
        var context = context(position -> {
            assertTrue(samples.contains(key(position.getX(), position.getZ())), "条件体积读取列必须提前进入走廊补采 " + position);
            return position.equals(WATER) ? Blocks.WATER.defaultBlockState() : Blocks.STONE.defaultBlockState();
        }, true);
        assertFalse(collect(road, context).isEmpty());
    }

    private static long key(int x, int z) { return ((long) x << 32) | (z & 0xffffffffL); }

    private static RoadConstructionVolumePlanner.Context context(Map<BlockPos, BlockState> blocks, boolean drySeal) {
        return context(position -> blocks.getOrDefault(position, Blocks.STONE.defaultBlockState()), drySeal);
    }

    private static RoadConstructionVolumePlanner.Context context(TunnelConstructionVolumes.BlockLookup blocks, boolean drySeal) {
        var config = new ModConfig();
        config.roadAppearance().setTunnelDrySeal(drySeal);
        return new RoadConstructionVolumePlanner.Context(config, (x, z) -> 128, (x, z) -> 128,
                (x, z) -> false, null, null, null, blocks);
    }

    private static List<RoadConstructionVolumePlanner.ColumnVolume> collect(RoadData road, RoadConstructionVolumePlanner.Context context) {
        var result = new ArrayList<RoadConstructionVolumePlanner.ColumnVolume>();
        assertTrue(RoadConstructionVolumePlanner.visit(road, context, volume -> { result.add(volume); return true; }));
        return result;
    }

    private static boolean contains(List<RoadConstructionVolumePlanner.ColumnVolume> volumes, BlockPos position) {
        return volumes.stream().anyMatch(volume -> volume.x() == position.getX() && volume.z() == position.getZ()
                && volume.minY() <= position.getY() && volume.maxY() >= position.getY());
    }

    private static RoadData road(SpanType type, int openSide, SpanType skip) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int z : new int[]{0, 4, 8}) {
            var center = new BlockPos(9, 64, z);
            var positions = new ArrayList<BlockPos>();
            for (int x = -2; x <= 2; x++) positions.add(center.offset(x, 0, 0));
            stations.add(new RoadSegmentPlacement(center, positions, false, openSide));
        }
        var spans = new ArrayList<RoadSpan>();
        spans.add(new RoadSpan(stations.getFirst().middlePos(), stations.getLast().middlePos(), type));
        if (skip != null) spans.add(new RoadSpan(stations.getFirst().middlePos(), stations.getLast().middlePos(), skip));
        return new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations, spans, List.of(64, 64, 64), 309_601, 309_602);
    }
}
