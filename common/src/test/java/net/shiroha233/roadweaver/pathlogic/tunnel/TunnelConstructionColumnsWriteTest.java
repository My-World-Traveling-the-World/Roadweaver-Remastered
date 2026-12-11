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
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.material.Fluids;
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
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner;
import net.shiroha233.roadweaver.pathlogic.construction.WorldConstructionStationAccess;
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
    void conditionalVolumesUseTheFrozenPlanAfterGlobalAndSourceConfigChanges() {
        var road = road(false, 0);
        var section = TunnelConstructionFootprint.of(road).section(4, false);
        var config = ConfigService.get().snapshot();
        config.roadAppearance().setTunnelClearHeight(2);
        var plan = new TunnelPlan(section.interior(), section.walls(), null, false,
                road, false, false, true, false, false, false, null, TunnelBuildSettings.from(config));
        var expected = new ArrayList<BlockPos>();
        var actual = new ArrayList<BlockPos>();
        TunnelConstructionVolumes.BlockLookup blocks = position -> Blocks.STONE.defaultBlockState();
        assertTrue(TunnelConstructionVolumes.visit(plan, blocks, position -> { expected.add(position); return true; }));
        var appearance = ConfigService.get().roadAppearance();
        int previous = appearance.tunnelClearHeight();
        try {
            config.roadAppearance().setTunnelClearHeight(9);
            appearance.setTunnelClearHeight(8);
            assertTrue(TunnelConstructionVolumes.visit(plan, blocks, position -> { actual.add(position); return true; }));
            assertFalse(actual.isEmpty(), "观景壳须实际产生施工体积");
            assertEquals(expected, actual, "计划冻结后，配置变化不能改写体积或枚举顺序");
            assertEquals(69, actual.stream().mapToInt(BlockPos::getY).max().orElseThrow());
        } finally {
            appearance.setTunnelClearHeight(previous);
            RoadTunnelBuilder.clearAll();
        }
    }

    @Test
    void explicitLegacyRoofAndDrySealContinueToOverrideTheSnapshot() {
        var column = new BlockPos(100, 64, 100);
        var section = new PlannedSection(List.of(column), List.of(column), List.of(), List.of(column), null);
        var config = new ModConfig();
        config.roadAppearance().setTunnelClearHeight(9);
        config.roadAppearance().setTunnelDrySeal(false);
        var water = column.north().above();
        TunnelConstructionVolumes.BlockLookup blocks = position ->
                (position.equals(water) ? Blocks.WATER : Blocks.STONE).defaultBlockState();
        var positions = new ArrayList<BlockPos>();
        assertTrue(TunnelConstructionVolumes.visit(null, section, false, false, false, false, true,
                blocks, position -> { positions.add(position); return true; }, 2, config));
        assertEquals(List.of(water), positions, "旧入口显式封水开关与顶板优先于快照值");
        positions.clear();
        assertTrue(TunnelConstructionVolumes.visit(null, section, false, false, false, false, false,
                blocks, position -> { positions.add(position); return true; }, 2, config));
        assertTrue(positions.isEmpty());
    }

    @Test
    void changingGlobalClearanceAfterPlanningKeepsThePlannedRoofAndLantern() {
        var appearance = ConfigService.get().roadAppearance();
        int previous = appearance.tunnelClearHeight();
        try {
            for (int plannedHeight : List.of(2, 4)) {
                appearance.setTunnelClearHeight(plannedHeight);
                var road = road(false, 0);
                var section = TunnelConstructionFootprint.of(road).section(4, false);
                var plan = new TunnelPlan(section.interior(), section.walls(), section.lantern(), true,
                        road, false, false, false, false, false);
                appearance.setTunnelClearHeight(plannedHeight == 2 ? 4 : 2);
                var site = new Site();
                RoadTunnelBuilder.apply(site.world(), plan);

                assertTrue(site.block(section.lantern().above(plannedHeight)).is(Blocks.LANTERN),
                        "灯位必须使用预检时的净空高度");
                assertEquals(64 + plannedHeight + 1,
                        site.writes.stream().mapToInt(BlockPos::getY).max().orElseThrow(),
                        "洞身和顶板必须遵守本次计划的高度");
            }
        } finally {
            appearance.setTunnelClearHeight(previous);
            RoadTunnelBuilder.clearAll();
        }
    }

    @Test
    void productionAdapterUsesItsSuppliedSettingsForPreflightAndConstruction() {
        var appearance = ConfigService.get().roadAppearance();
        int previous = appearance.tunnelClearHeight();
        try {
            var config = ConfigService.get().snapshot();
            config.roadAppearance().setTunnelClearHeight(2);
            var site = new Site();
            var access = new WorldConstructionStationAccess(site.world(), null, TunnelBuildSettings.from(config));
            appearance.setTunnelClearHeight(4);
            var road = road(false, 0);
            var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
            var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
            access.tunnel(road, road.roadSegmentList().get(4), 4, centers, profile, true, plan -> {
                assertTrue(plan.active(), "预检应产出可施工的洞内路口");
                access.apply(plan, null);
            }, null);
            assertEquals(67, site.writes.stream().mapToInt(BlockPos::getY).max().orElseThrow(),
                    "生产适配器必须把当前施工片段的净空传给预检和落块");
        } finally {
            appearance.setTunnelClearHeight(previous);
            RoadTunnelBuilder.clearAll();
        }
    }

    @Test
    void changingGlobalClearanceKeepsThePlannedScenicArchHeight() {
        var appearance = ConfigService.get().roadAppearance();
        int previous = appearance.tunnelClearHeight();
        try {
            appearance.setTunnelClearHeight(2);
            var road = road(false, 0);
            var section = TunnelConstructionFootprint.of(road).section(4, false);
            var plan = new TunnelPlan(section.interior(), section.walls(), null, false,
                    road, false, false, true, false, false);
            appearance.setTunnelClearHeight(6);
            var site = new Site();
            RoadTunnelBuilder.apply(site.world(), plan);
            assertEquals(69, site.writes.stream().mapToInt(BlockPos::getY).max().orElseThrow(),
                    "观景拱壳应沿用计划的起拱高度");
        } finally {
            appearance.setTunnelClearHeight(previous);
            RoadTunnelBuilder.clearAll();
        }
    }

    @Test
    void changingGlobalDrySealKeepsThePlannedWaterBoundaryPolicy() {
        var appearance = ConfigService.get().roadAppearance();
        boolean previous = appearance.tunnelDrySeal();
        // 离线引导未加载数据包，补齐真实封水入口使用的水标签，并在结束后恢复。
        var fluidTags = BuiltInRegistries.FLUID.getTags().collect(java.util.stream.Collectors.toMap(
                pair -> pair.getFirst(), pair -> pair.getSecond().stream().toList()));
        fluidTags.putIfAbsent(FluidTags.WATER, List.of());
        var waterTags = new HashMap<>(fluidTags);
        waterTags.put(FluidTags.WATER, List.of(BuiltInRegistries.FLUID.wrapAsHolder(Fluids.WATER),
                BuiltInRegistries.FLUID.wrapAsHolder(Fluids.FLOWING_WATER)));
        try {
            BuiltInRegistries.FLUID.bindTags(waterTags);
            for (boolean plannedSeal : List.of(false, true)) {
                appearance.setTunnelDrySeal(plannedSeal);
                var column = new BlockPos(100, 64, 100);
                var plan = new TunnelPlan(List.of(column), List.of(), null, false,
                        road(false, 0), false, false, false, false, false);
                appearance.setTunnelDrySeal(!plannedSeal);
                var site = new Site();
                var water = column.north().above();
                site.blocks.put(water, Blocks.WATER.defaultBlockState());
                assertTrue(site.block(water).getFluidState().is(FluidTags.WATER),
                        "封水夹具必须提供真实含水状态");
                RoadTunnelBuilder.apply(site.world(), plan);
                assertEquals(plannedSeal, site.block(water).is(Blocks.STONE_BRICKS),
                        "相邻水源的封护必须使用计划冻结的封水开关");
                if (!plannedSeal) assertTrue(site.block(water).is(Blocks.WATER));
            }
        } finally {
            appearance.setTunnelDrySeal(previous);
            BuiltInRegistries.FLUID.resetTags();
            BuiltInRegistries.FLUID.bindTags(fluidTags);
            RoadTunnelBuilder.clearAll();
        }
    }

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
