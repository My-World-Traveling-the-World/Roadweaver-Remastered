package net.shiroha233.roadweaver.pathlogic.tunnel;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 逐次采集真实施工写口，防止正式体积枚举自身漏列时索引回归仍假绿。 */
final class TunnelConstructionColumnsWriteTest {
    private static final Holder<Biome> BIOME = Holder.direct(new Biome.BiomeBuilder()
            .hasPrecipitation(true).temperature(0.5F).downfall(0.5F)
            .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0)
                    .waterFogColor(0).skyColor(0).build())
            .generationSettings(BiomeGenerationSettings.EMPTY).mobSpawnSettings(MobSpawnSettings.EMPTY).build());

    @Test
    void bodyPortalJunctionAndHalfOpenWritersStayInsideSharedStationColumns() {
        for (boolean diagonal : List.of(false, true)) {
            for (int role = 0; role < 4; role++) {
                var road = road(diagonal, role == 3 ? 1 : 0);
                var section = TunnelConstructionFootprint.of(road).section(4, false);
                var plan = new TunnelPlan(section.interior(), section.walls(), section.lantern(), true,
                        road, role == 1, role == 2, false, false, false, role == 3);
                var site = new Site();
                RoadTunnelBuilder.apply(site.world(), plan);
                assertCovered(section, site.writes);
            }
        }
    }

    @Test
    void actualScenicGlassWritesReachTheOuterThreeColumns() {
        for (boolean diagonal : List.of(false, true)) {
            var road = road(diagonal, 0);
            var section = TunnelConstructionFootprint.of(road).section(4, false);
            var plan = new TunnelPlan(section.interior(), section.walls(), null, false,
                    road, false, false, true, false, false);
            var site = new Site();
            ScenicDomeBuilder.placeScenicDome(site.world(), plan, TunnelBoreFootprint.of(road),
                    road.roadSegmentList().getFirst().middlePos(), 16);
            assertCovered(section, site.writes);
            var originalColumns = sameColumns(section.shell());
            assertTrue(site.writes.stream().anyMatch(position -> !originalColumns.contains(columnKey(position))),
                    "必须真实写出原断面之外的玻璃，不能空转通过");
            if (!diagonal) assertTrue(site.writes.contains(new BlockPos(16, 64, 8)), "最外三列独占邻块也实际写入");
        }
    }

    @Test
    void actualWetSealerWritesIncludeLongitudinalNeighborsOutsideTheSectionShell() {
        var road = road(false, 0);
        var section = TunnelConstructionFootprint.of(road).section(0, false);
        var plan = new TunnelPlan(section.interior(), section.walls(), null, false,
                road, false, false, false, false, false);
        var site = new Site();
        for (var interior : section.interior()) {
            for (var direction : net.minecraft.core.Direction.Plane.HORIZONTAL)
                site.blocks.put(interior.above().relative(direction), Blocks.WATER.defaultBlockState());
        }
        for (var interior : section.interior()) site.blocks.put(interior.above(), Blocks.AIR.defaultBlockState());
        var counts = TunnelBoreSealer.seal(plan, 1, site);
        assertTrue(counts[1] > 0);
        assertCovered(section, site.writes);
        assertTrue(site.writes.stream().anyMatch(position -> position.getZ() == 3),
                "封水必须真实写到本站 shell 之外的纵向邻列");
    }

    @Test
    void actualScenicWriterIsCoveredByConditionalThreeDimensionalValidation() {
        for (boolean diagonal : List.of(false, true)) {
            var road = road(diagonal, 0);
            var section = TunnelConstructionFootprint.of(road).section(4, false);
            var site = new Site();
            site.blocks.put(section.interior().getFirst().above(), Blocks.WATER.defaultBlockState());
            var context = new RoadConstructionVolumePlanner.Context(new ModConfig(), (x, z) -> 128,
                    (x, z) -> 128, (x, z) -> false, null, null, null, site::block);
            var volumes = new ArrayList<RoadConstructionVolumePlanner.ColumnVolume>();
            assertTrue(RoadConstructionVolumePlanner.visit(road, context, volume -> { volumes.add(volume); return true; }));
            var plan = new TunnelPlan(section.interior(), section.walls(), null, false,
                    road, false, false, true, false, false);
            ScenicDomeBuilder.placeScenicDome(site.world(), plan, TunnelBoreFootprint.of(road),
                    road.roadSegmentList().getFirst().middlePos(), 16);
            assertFalse(site.writes.isEmpty());
            for (var position : site.writes) assertTrue(volumes.stream().anyMatch(volume ->
                    volume.x() == position.getX() && volume.z() == position.getZ()
                            && volume.minY() <= position.getY() && volume.maxY() >= position.getY()),
                    "实际观景写入漏出正式三维终验 " + position);
        }
    }

    @Test
    void actualWetSealerIsCoveredByConditionalThreeDimensionalValidation() {
        var source = road(false, 0);
        var stations = List.of(source.roadSegmentList().get(0), source.roadSegmentList().get(4), source.roadSegmentList().get(8));
        var road = new RoadData(source.width(), source.roadType(), source.materials(), source.slabMaterials(), stations,
                List.of(new RoadSpan(stations.getFirst().middlePos(), stations.getLast().middlePos(), SpanType.TUNNEL)),
                List.of(64, 64, 64), source.ownerA2dKey(), source.ownerB2dKey());
        var section = TunnelConstructionFootprint.of(road).section(1, false);
        var site = new Site();
        var interior = stations.get(1).middlePos().above();
        var water = interior.north();
        site.blocks.put(interior, Blocks.AIR.defaultBlockState());
        site.blocks.put(water, Blocks.WATER.defaultBlockState());
        var context = new RoadConstructionVolumePlanner.Context(new ModConfig(), (x, z) -> 128,
                (x, z) -> 128, (x, z) -> false, null, null, null, site::block);
        var volumes = new ArrayList<RoadConstructionVolumePlanner.ColumnVolume>();
        assertTrue(RoadConstructionVolumePlanner.visit(road, context, volume -> { volumes.add(volume); return true; }));
        var plan = new TunnelPlan(section.interior(), section.walls(), null, false,
                road, false, false, false, false, false);
        assertArrayEquals(new int[]{0, 1}, TunnelBoreSealer.seal(plan, 1, site));
        assertEquals(List.of(water), site.writes);
        assertTrue(volumes.stream().anyMatch(volume -> volume.x() == water.getX() && volume.z() == water.getZ()
                && volume.minY() == water.getY() && volume.maxY() == water.getY()));
    }

    private static void assertCovered(PlannedSection section, List<BlockPos> writes) {
        assertFalse(writes.isEmpty(), "夹具必须实际产生施工写入");
        var indexed = sameColumns(TunnelConstructionFootprint.constructionColumns(section));
        for (var position : writes) assertTrue(indexed.contains(columnKey(position)), "实际写入列漏出共享施工占地 " + position);
    }

    private static Set<Long> sameColumns(List<BlockPos> positions) {
        var result = new HashSet<Long>();
        for (var position : positions) result.add(columnKey(position));
        return result;
    }

    private static long columnKey(BlockPos position) {
        return ((long) position.getX() << 32) | (position.getZ() & 0xffffffffL);
    }

    private static RoadData road(boolean diagonal, int openSide) {
        var centers = new ArrayList<BlockPos>();
        for (int along = 4; along <= 12; along++) centers.add(new BlockPos(diagonal ? along : 9, 64, along));
        var stations = PathPostProcessor.rasterizeStations(centers, 5).stream()
                .map(station -> new RoadSegmentPlacement(station.middlePos(), station.positions(), false, openSide)).toList();
        var span = new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL);
        return new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations, List.of(span),
                centers.stream().map(BlockPos::getY).toList(), 309_511, 309_512);
    }

    private static final class Site implements TunnelBoreSealer.Port {
        final Map<BlockPos, BlockState> blocks = new HashMap<>();
        final List<BlockPos> writes = new ArrayList<>();

        @Override public BlockState block(BlockPos position) {
            return blocks.getOrDefault(position, (position.getY() < 128 ? Blocks.STONE : Blocks.AIR).defaultBlockState());
        }
        @Override public int terrain(BlockPos column) { return 128; }
        @Override public boolean protectedVolume(BlockPos position, BlockState state, int terrain) { return false; }
        @Override public boolean wallOwned(BlockPos position) { return false; }
        @Override public boolean water(BlockState state) { return state.is(Blocks.WATER); }
        @Override public void write(BlockPos position, BlockState state) {
            var saved = position.immutable();
            writes.add(saved);
            blocks.put(saved, state);
        }

        WorldGenLevel world() {
            return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                    new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getLevel" -> null;
                        case "getBiome" -> BIOME;
                        case "getMinBuildHeight" -> -64;
                        case "getMaxBuildHeight" -> 320;
                        case "getSeaLevel" -> 63;
                        case "getHeight" -> 128;
                        case "getBlockState" -> block((BlockPos) args[0]);
                        case "hasChunk" -> true;
                        case "getFluidState" -> block((BlockPos) args[0]).getFluidState();
                        case "setBlock" -> {
                            write((BlockPos) args[0], (BlockState) args[1]);
                            yield true;
                        }
                        default -> throw new AssertionError("未声明的世界访问 " + method.getName());
                    });
        }
    }
}
