/* 文件职责：真实挖填和铺装读写口验证分块边界、原始坡面许可与可恢复缺块。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntBinaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.decoration.system.SurfacePlacementUtil;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.grade.RoadConstructionSafety;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlan;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConstructionChunkSafetyTest {
    @Test
    void fullRoadWidthChecksEachLiveChunkOnceBeforeReadingDisk() {
        var columns = new ArrayList<Long>();
        for (int x = -16; x < 32; x++) {
            for (int z = -5; z < 0; z++) columns.add(AccurateHeightSample.key(x, z));
        }
        var queried = new ArrayList<Long>();
        var missing = SavedRoadChunks.missingChunks(columns, key -> {
            queried.add(key);
            return key == ChunkPos.asLong(0, -1);
        });
        assertEquals(List.of(ChunkPos.asLong(-1, -1), ChunkPos.asLong(0, -1), ChunkPos.asLong(1, -1)), queried);
        assertEquals(List.of(ChunkPos.asLong(-1, -1), ChunkPos.asLong(1, -1)), List.copyOf(missing));
    }

    private static final BlockPos CENTER = new BlockPos(15, 64, 4);
    private static final BlockPos SIDE = CENTER.east();
    private static final List<BlockPos> COLUMNS = List.of(CENTER, SIDE);
    private static final Holder<Biome> BIOME = Holder.direct(new Biome.BiomeBuilder()
            .hasPrecipitation(true).temperature(0.5F).downfall(0.5F)
            .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0)
                    .waterFogColor(0).skyColor(0).build())
            .generationSettings(BiomeGenerationSettings.EMPTY).mobSpawnSettings(MobSpawnSettings.EMPTY).build());

    @Test void originalCenterIsMemoizedOnlyWithinItsOwnSourceAndSignedColumn() {
        var calls = new AtomicInteger();
        IntBinaryOperator original = (x, z) -> 50 + calls.incrementAndGet();
        var first = OriginalConstructionTerrain.memoized(original);
        assertEquals(51, first.applyAsInt(-1, 2));
        assertEquals(51, first.applyAsInt(-1, 2));
        assertEquals(52, first.applyAsInt(2, -1));
        assertEquals(2, calls.get());
        assertEquals(53, OriginalConstructionTerrain.memoized(original).applyAsInt(-1, 2),
                "下一次施工重新依赖同存档原始来源，不能借全局临时缓存伪装重进恢复");
    }

    @Test void crossSectionReusesReadOnlyEvidenceAndStillDetectsLaterProtectedBlocks() {
        var site = new Site(70);
        assertTrue(prepare(site, (x, z) -> 70).ready());
        assertEquals(2, site.biomeReads, "同次横断面的两个四格群系列各读取一次圣域归属");
        assertEquals(8, site.heightReads.size(), "两个相邻路幅列共用八个真实观水列");
        assertTrue(site.heightReads.values().stream().allMatch(count -> count == 2),
                "每列两份高度图只读取一轮，不能为相邻路幅反复扫描");
        site.blocks.put(CENTER.above(2), Blocks.CHEST.defaultBlockState());
        int writes = site.writes.size();
        var next = prepare(site, (x, z) -> 70);
        assertFalse(next.ready(), "下一次施工必须看到新出现的功能实体");
        assertEquals("protected-cut-volume", next.reason());
        assertEquals(writes, site.writes.size(), "预检失败时不能先写其它列");
        assertTrue(site.state(CENTER.above(2)).is(Blocks.CHEST));
    }

    @Test void sixAndEightBlockSideFillsKeepTheirAllowanceInBothOrdersAndAfterSourceRecreation() {
        for (int depth : List.of(6, 8)) {
            for (boolean reverse : List.of(false, true)) {
                var site = new Site(64 - depth);
                var order = reverse ? List.of(new ChunkPos(1, 0), new ChunkPos(0, 0))
                        : List.of(new ChunkPos(0, 0), new ChunkPos(1, 0));
                for (int pass = 0; pass < 3; pass++) {
                    for (var chunk : order) {
                        site.current = chunk;
                        // 重建只读来源，证明许可来自原始列而非上次中心块保留的临时状态。
                        var original = OriginalConstructionTerrain.memoized((x, z) -> 64 - depth);
                        var result = prepare(site, original);
                        assertTrue(result.ready(), result::toString);
                    }
                }
                for (var column : COLUMNS) {
                    for (int y = 64 - depth; y < 64; y++) {
                        assertTrue(site.state(column.atY(y)).is(Blocks.DIRT),
                                "全部既有8格以内侧填须真实填实 " + column.atY(y));
                    }
                }
                assertFalse(site.writes.isEmpty());
            }
        }
    }

    @Test void onlyExtendedFillsReadOriginalTerrainAndOnlyOncePerStation() {
        for (int depth = -11; depth <= 9; depth++) {
            var site = new Site(64 - depth);
            site.current = new ChunkPos(0, 0);
            var reads = new AtomicInteger();
            var result = prepare(site, (x, z) -> {
                reads.incrementAndGet();
                assertEquals(CENTER.getX(), x);
                assertEquals(CENTER.getZ(), z);
                return site.ground;
            });
            assertEquals(depth >= 6 && depth <= 8 ? 1 : 0, reads.get(), "填方深度 " + depth);
            assertEquals(depth >= -10 && depth <= 8, result.ready(), "挖填边界 " + depth);
        }
    }

    @Test void originalFlatCenterCannotAuthorizeASixBlockSideFill() {
        var site = new Site(58);
        site.initialGround.put(columnKey(CENTER), 64);
        site.current = new ChunkPos(1, 0);
        var result = prepare(site, (x, z) -> 64);
        assertFalse(result.ready());
        assertEquals("fill-too-deep", result.reason());
        assertEquals(6, result.depth());
        assertTrue(site.writes.isEmpty());
    }

    @Test void validOriginalAllowanceCannotAuthorizeANewNineBlockCenterFill() {
        var site = new Site(55);
        site.current = new ChunkPos(1, 0);
        var result = prepare(site, (x, z) -> 58);
        assertFalse(result.ready());
        assertEquals("fill-too-deep-center", result.reason());
        assertTrue(site.writes.isEmpty());
    }

    @Test void originalNineBlockFillCannotWidenTheFiveBlockSideLimit() {
        var site = new Site(58);
        site.initialGround.put(columnKey(CENTER), 64);
        site.current = new ChunkPos(1, 0);
        var result = prepare(site, (x, z) -> 55);
        assertFalse(result.ready());
        assertEquals("fill-too-deep", result.reason());
        assertTrue(site.writes.isEmpty());
    }

    @Test void lateDryNotchCarriesTheDeckBetweenRealBanksInEitherChunkOrder() {
        for (boolean reverse : List.of(false, true)) {
            var road = dryRoute();
            var site = notch(13, 8);
            var order = reverse ? List.of(1, 0, 1) : List.of(0, 1, 0);
            for (int x : order) {
                site.current = new ChunkPos(x, 0);
                for (int station = 1; station <= 8; station++) {
                    assertTrue(paveDry(site, road, station, new ModConfig(), p -> false));
                }
            }
            for (int station = 1; station <= 8; station++) {
                for (var column : road.roadSegmentList().get(station).positions()) {
                    assertTrue(site.state(column.atY(63)).is(Blocks.STONE_BRICKS));
                    assertTrue(site.state(column.atY(62)).is(Blocks.STONE_BRICKS));
                    assertTrue(site.state(column.atY(61)).isAir(), "短跨下面须保留沟槽");
                }
            }
        }
    }

    @Test void sixBlockSidePocketCanBridgeWithoutRaisingItsOrdinaryFillLimit() {
        var site = new Site(64);
        var road = dryRoute();
        var side = road.roadSegmentList().get(3).middlePos().north();
        site.initialGround.put(columnKey(side), 58);
        assertTrue(paveDry(site, road, 3, new ModConfig(), p -> false));
        assertTrue(site.state(side.below()).is(Blocks.STONE_BRICKS));
        assertTrue(site.state(side.below(2)).is(Blocks.STONE_BRICKS));
        assertTrue(site.state(side.below(3)).isAir());
    }

    @Test void loosePavementGetsSolidSupportBeforeTheFirstGravelBlock() {
        var route = dryRoute();
        var road = new RoadData(3, 0, List.of(Blocks.GRAVEL.defaultBlockState()), List.of(),
                route.roadSegmentList(), List.of(), route.targetY(), 1, 2);
        var site = notch(13, 8);
        assertTrue(paveDry(site, road, 3, new ModConfig(), p -> false));
        var center = road.roadSegmentList().get(3).middlePos();
        assertTrue(site.state(center.below(2)).is(Blocks.STONE));
        assertTrue(site.state(center.below()).is(Blocks.GRAVEL));
        assertTrue(site.writes.indexOf(center.below(2)) < site.writes.indexOf(center.below()));
    }

    @Test void lateNotchRequiresLoadedBanksAndRejectsLongDeepOrProtectedCuts() {
        var road = dryRoute();
        var center = road.roadSegmentList().get(2).middlePos();
        var missing = notch(13, 8);
        missing.current = new ChunkPos(center);
        missing.missing = new ChunkPos(1, 0);
        assertThrows(RoadChunkPlan.Deferred.class, () -> paveDry(missing, road, 2, new ModConfig(), p -> false));
        assertTrue(missing.writes.isEmpty());
        for (String reason : List.of("wide", "deep", "end", "wet", "wall", "chest", "cut", "gap",
                "deep-neighbor", "wet-neighbor", "wet-support", "unsupported-deck")) {
            var site = notch(reason.equals("deep") ? 16 : 13, reason.equals("end") ? 11 : 8);
            var config = new ModConfig();
            var candidate = road;
            switch (reason) {
                case "wide" -> config.planning().setShortCrossingMaxWidthBlocks(7);
                case "wet" -> site.blocks.put(center.below(8), Blocks.WATER.defaultBlockState());
                case "wet-neighbor" -> site.blocks.put(center.east().below(8), Blocks.WATER.defaultBlockState());
                case "wet-support" -> {
                    site.initialGround.put(columnKey(center.north()), 64);
                    site.blocks.put(center.north().below(2), Blocks.WATER.defaultBlockState());
                }
                case "deep-neighbor" -> site.initialGround.put(columnKey(center.east()), 48);
                case "unsupported-deck" -> {
                    site.initialGround.put(columnKey(center.east()), 47);
                    site.blocks.put(center.east().below(), Blocks.STONE_BRICKS.defaultBlockState());
                    site.blocks.put(center.east().below(2), Blocks.STONE_BRICKS.defaultBlockState());
                }
                case "chest" -> site.blocks.put(center.north().below(2), Blocks.CHEST.defaultBlockState());
                case "cut" -> site.initialGround.put(columnKey(center.north()), 75);
                case "gap" -> candidate = new RoadData(3, 0, road.materials(), road.slabMaterials(),
                        road.roadSegmentList(), List.of(new RoadSpan(center.east(), center.east(),
                        SpanType.PROTECTED_GAP, "building")), road.targetY(), 1, 2);
            }
            assertFalse(paveDry(site, candidate, 2, config,
                    p -> reason.equals("wall") && p.getZ() == center.north().getZ()), reason);
            assertTrue(site.writes.isEmpty(), reason);
        }
    }

    @Test void drySideNotchKeepsTheCenterAndCutsTheOppositeSlopeAcrossChunkBoundary() {
        var stations = java.util.stream.IntStream.range(-228, -220).mapToObj(z -> {
            var point = new BlockPos(-426, 68, z);
            return new RoadSegmentPlacement(point, List.of(point.west(), point.north(), point,
                    point.east(), point.east(2), point.west(2)));
        }).toList();
        var road = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(),
                stations, List.of(), java.util.Collections.nCopies(stations.size(), 68), 1, 2);
        for (var order : List.of(List.of(-15, -14), List.of(-14, -15))) {
            var site = new Site(68);
            for (int z : List.of(-225, -224)) {
                site.initialGround.put(columnKey(new BlockPos(-428, 0, z)), 70);
                site.initialGround.put(columnKey(new BlockPos(-427, 0, z)), 69);
                site.initialGround.put(columnKey(new BlockPos(-426, 0, z)), z == -225 ? 66 : 68);
                site.initialGround.put(columnKey(new BlockPos(-425, 0, z)), z == -225 ? 61 : 66);
                site.initialGround.put(columnKey(new BlockPos(-424, 0, z)), 61);
            }
            for (int chunkZ : order) {
                site.current = new ChunkPos(-27, chunkZ);
                for (int station : List.of(3, 4)) {
                    var centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
                    var section = stations.get(station);
                    int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
                    var grade = SegmentPaver.planGrade(site.world(), section, station, centers, profile, false, false, site.current);
                    var request = new SegmentPaver.PaveRequest(road, section, station, centers, profile, grade,
                            0, road.materials(), road.slabMaterials(), RandomSource.create(309), new ModConfig(),
                            new HashMap<>(), false, false, site.current);
                    var work = new SegmentPavingWork(site.world(), request, p -> false, (x,z) -> 68);
                    assertTrue(work.pave(section, station, grade, false, false));
                }
            }
            for (int z : List.of(-225, -224)) {
                for (int x = -428; x <= -424; x++) {
                    assertTrue(site.state(new BlockPos(x, 67, z)).is(Blocks.STONE_BRICKS));
                    assertTrue(site.state(new BlockPos(x, 68, z)).isAir());
                }
                assertTrue(site.state(new BlockPos(-424, 66, z)).is(Blocks.STONE_BRICKS));
                assertTrue(site.state(new BlockPos(-424, 65, z)).isAir());
            }
        }
    }

    @Test void shallowEmbankmentCanCarryTwoDeeperShoulderColumns() {
        var center = new BlockPos(3968, 69, 2792);
        var station = new RoadSegmentPlacement(center, List.of(center.south(), center, center.south(2),
                center.north(2), center.north()));
        var next = new RoadSegmentPlacement(center.east(), List.of(center.east()));
        var route = new RoadData(5, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(),
                List.of(station, next), List.of(), List.of(69, 69), 1, 2);
        var site = new Site(64);
        site.initialGround.put(columnKey(center.south(2)), 65);
        site.initialGround.put(columnKey(center.north(2)), 63);
        site.initialGround.put(columnKey(center.north()), 63);
        site.current = new ChunkPos(center);
        var centers = List.of(center, center.east());
        var profile = new int[]{69, 69};
        var grade = SegmentPaver.planGrade(site.world(), station, 0, centers, profile, false, false, site.current);
        var request = new SegmentPaver.PaveRequest(route, station, 0, centers, profile, grade,
                0, route.materials(), route.slabMaterials(), RandomSource.create(309), new ModConfig(),
                new HashMap<>(), false, false, site.current);
        var work = new SegmentPavingWork(site.world(), request, p -> false, (x, z) -> 69);
        assertTrue(work.pave(station, 0, grade, false, false));
        for (var column : station.positions()) assertTrue(site.state(column.below()).is(Blocks.STONE_BRICKS));
        assertTrue(site.state(center.below(3)).is(Blocks.DIRT));
        assertTrue(site.state(center.north(2).below(2)).is(Blocks.STONE_BRICKS));
    }

    @Test void oneDryStationCanMeetACulvertOrJoinTwoCulvertsWithoutFillingTheChannel() {
        var route = dryRoute();
        var center = route.roadSegmentList().get(3).middlePos();
        var right = new RoadSpan(center.east(), center.east(3), SpanType.CULVERT);
        var left = new RoadSpan(center.west(2), center.west(), SpanType.CULVERT);
        var gap = new RoadSpan(center, center, SpanType.PROTECTED_GAP, "wall-biome");
        for (var spans : List.of(List.of(right), List.of(left, right), List.of(left, right, gap))) {
            var road = new RoadData(3, 0, route.materials(), route.slabMaterials(),
                    route.roadSegmentList(), spans, route.targetY(), 1, 2);
            var site = new Site(64);
            for (var pos : road.roadSegmentList().get(3).positions()) site.initialGround.put(columnKey(pos), 53);
            site.initialGround.put(columnKey(center.east()), 51);
            if (spans.contains(left)) site.initialGround.put(columnKey(center.west()), 51);
            assertEquals(!spans.contains(gap), paveDry(site, road, 3, new ModConfig(), p -> false));
            if (spans.contains(gap)) assertTrue(site.writes.isEmpty());
            else {
                assertTrue(site.state(center.below(2)).is(Blocks.STONE_BRICKS));
                assertTrue(site.state(center.below(3)).isAir());
            }
        }
    }

    private static RoadData dryRoute() {
        var stations = java.util.stream.IntStream.range(0, 12).mapToObj(i -> {
            var point = new BlockPos(11 + i, 64, 4);
            return new RoadSegmentPlacement(point, List.of(point.atY(0), point.north().atY(0), point.south().atY(0)));
        }).toList();
        return new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                List.of(), java.util.Collections.nCopies(stations.size(), 64), 1, 2);
    }

    private static Site notch(int depth, int width) {
        var site = new Site(64);
        for (int station = 1; station <= width; station++) {
            for (int z = 3; z <= 5; z++) {
                site.initialGround.put(columnKey(new BlockPos(11 + station, 64, z)), 64 - depth);
            }
        }
        return site;
    }

    private static boolean paveDry(Site site, RoadData road, int index, ModConfig config,
                                   java.util.function.Predicate<BlockPos> wall) {
        return paveDry(site, road, index, config, wall, new HashMap<>());
    }

    private static boolean paveDry(Site site, RoadData road, int index, ModConfig config,
                                   java.util.function.Predicate<BlockPos> wall, Map<Integer, String> refusals) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var station = road.roadSegmentList().get(index);
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var grade = SegmentPaver.planGrade(site.world(), station, index, centers, profile, false, false, site.current);
        return SegmentPaver.paveSegment(site.world(), new SegmentPaver.PaveRequest(road, station, index,
                centers, profile, grade, 0, road.materials(), road.slabMaterials(), RandomSource.create(309),
                config, refusals, false, false, site.current), wall);
    }

    @Test void newCliffAfterPlanningOpensOnlyTheDryBoreAndPreservesTheRoof() {
        var road = dryRoute();
        var config = new ModConfig();
        config.roadAppearance().setTunnelClearHeight(5);
        for (boolean shoulderOnly : List.of(false, true)) {
            var station = road.roadSegmentList().get(3);
            var center = station.middlePos();
            var site = new Site(shoulderOnly ? 64 : 92);
            site.current = new ChunkPos(center);
            site.initialGround.put(columnKey(center.north()), 92);
            for (int pass = 0; pass < 2; pass++) {
                assertTrue(paveDry(site, road, 3, config, p -> false));
                for (var column : station.positions()) {
                    assertTrue(site.state(column.atY(63)).is(Blocks.STONE_BRICKS));
                    for (int y = 64; y < 69; y++) assertTrue(site.state(column.atY(y)).isAir());
                }
                assertTrue(site.state(center.north().above(5)).is(Blocks.STONE));
                assertTrue(site.writes.stream().noneMatch(p -> p.getY() >= 69));
            }
        }
    }

    @Test void fieldBoreChecksTheWholeSectionBeforeWriting() {
        var road = dryRoute();
        var center = road.roadSegmentList().get(3).middlePos();
        for (String reason : List.of("disabled", "chest", "lava", "water", "wall", "sand")) {
            var config = new ModConfig();
            var site = new Site(92);
            site.current = new ChunkPos(center);
            var edge = center.south().above(config.tunnelClearHeight() - 1);
            switch (reason) {
                case "disabled" -> config.roadAppearance().setLandTunnelEnabled(false);
                case "chest" -> site.blocks.put(edge, Blocks.CHEST.defaultBlockState());
                case "lava" -> site.blocks.put(edge, Blocks.LAVA.defaultBlockState());
                case "water" -> site.blocks.put(edge, Blocks.WATER.defaultBlockState());
                case "sand" -> site.blocks.put(edge.above(), Blocks.SAND.defaultBlockState());
            }
            assertFalse(paveDry(site, road, 3, config, p -> reason.equals("wall") && p.getZ() == edge.getZ()), reason);
            assertTrue(site.writes.isEmpty(), reason);
        }
    }

    @Test void fieldBoreSupportsOverhangsAndLeavesTheShallowShoulderRoofIntact() {
        var road = dryRoute();
        var center = road.roadSegmentList().get(3).middlePos();
        var config = new ModConfig();
        config.roadAppearance().setRoadClearHeight(4);
        config.roadAppearance().setTunnelClearHeight(5);
        var site = new Site(92);
        site.current = new ChunkPos(center);
        site.initialGround.put(columnKey(center.north()), 74);
        site.blocks.put(center.north().above(5), Blocks.GRAVEL.defaultBlockState());
        site.blocks.put(center.below(), Blocks.VINE.defaultBlockState());
        site.blocks.put(center.below(2), Blocks.AIR.defaultBlockState());
        site.blocks.put(center.below(3), Blocks.AIR.defaultBlockState());
        site.blocks.put(center.south().below(2), Blocks.AIR.defaultBlockState());
        site.refuseWrite = center.below(3);
        assertFalse(paveDry(site, road, 3, config, p -> false), "不能在缺撑处落铺面");
        assertFalse(site.state(center.below()).is(Blocks.STONE_BRICKS));
        site.refuseWrite = null;
        for (int pass = 0; pass < 2; pass++) {
            assertTrue(paveDry(site, road, 3, config, p -> false));
            assertTrue(site.state(center.below()).is(Blocks.STONE_BRICKS));
            assertTrue(site.state(center.below(2)).is(Blocks.DIRT));
            assertTrue(site.state(center.below(3)).is(Blocks.DIRT));
            assertTrue(site.state(center.south().below(2)).is(Blocks.DIRT));
            assertTrue(site.state(center.above(4)).isAir());
            assertTrue(site.state(center.above(5)).is(Blocks.STONE));
            assertTrue(site.state(center.north().above(3)).isAir());
            assertTrue(site.state(center.north().above(4)).is(Blocks.STONE));
            assertTrue(site.state(center.north().above(5)).is(Blocks.GRAVEL));
        }
    }

    @Test void boreRefusalsNameTheActualObstructionBeforeAnyWrite() {
        var road = dryRoute();
        var center = road.roadSegmentList().get(3).middlePos();
        var config = new ModConfig();
        for (var reason : List.of("unsafe-field-bore:missing-support", "unsafe-field-bore:fluid-in-support",
                "unsafe-field-bore:falling-cap", "protected-column:great-wall", "protected-fill-volume")) {
            var site = new Site(92);
            site.current = new ChunkPos(center);
            var edge = center.south();
            for (int dy = 1; dy <= 9; dy++) site.blocks.put(edge.below(dy), Blocks.AIR.defaultBlockState());
            switch (reason) {
                case "unsafe-field-bore:fluid-in-support" -> site.blocks.put(edge.below(3), Blocks.LAVA.defaultBlockState());
                case "protected-fill-volume" -> site.blocks.put(edge.below(3), Blocks.CHEST.defaultBlockState());
                case "unsafe-field-bore:falling-cap" ->
                        site.blocks.put(edge.above(config.tunnelClearHeight()), Blocks.SAND.defaultBlockState());
            }
            var refusals = new HashMap<Integer, String>();
            assertFalse(paveDry(site, road, 3, config,
                    p -> reason.endsWith("great-wall") && p.equals(edge.below(3)), refusals));
            assertEquals(reason, refusals.get(3));
            assertTrue(site.writes.isEmpty());
        }
    }

    @Test void adjacentChunksOwnOnlyTheirPavedColumnsAndReadBackTheirWrites() {
        var center = new BlockPos(-1745, 70, 392);
        var next = center.west().south();
        var stations = List.of(new RoadSegmentPlacement(center, List.of(center, center.east(), center.south())),
                new RoadSegmentPlacement(next, List.of(next, center.east().south())));
        var road = new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                List.of(), List.of(70, 70), 1, 2);
        ChunkPos left = new ChunkPos(center), right = new ChunkPos(center.east());
        for (var order : List.of(List.of(left, right), List.of(right, left))) {
            var site = new Site(92);
            for (var chunk : order) {
                site.current = chunk;
                for (int i = 0; i < 2; i++) {
                    assertTrue(paveDry(site, road, i, new ModConfig(), p -> false));
                }
                if (chunk.equals(order.getFirst())) {
                    var pending = chunk.equals(left) ? center.east() : center;
                    assertTrue(site.state(pending.below()).is(Blocks.STONE));
                }
            }
            for (var pos : List.of(center.east(), center, center.south(), next)) {
                assertTrue(site.state(pos.below()).is(Blocks.STONE_BRICKS));
                assertTrue(site.state(pos).isAir() && site.state(pos.above()).isAir());
            }
            site.current = left;
            site.blocks.put(center, Blocks.STONE.defaultBlockState());
            site.refuseWrite = center;
            assertFalse(paveDry(site, road, 0, new ModConfig(), p -> false), "实际净空未清不得记为完工");
            site.refuseWrite = null;
            assertTrue(paveDry(site, road, 0, new ModConfig(), p -> false));
        }
    }

    @Test void fullCrossSectionCutOnlyChangesTheCurrentChunk() {
        var site = new Site(70);
        site.current = new ChunkPos(1, 0);
        assertTrue(prepare(site, (x, z) -> 70).ready());
        assertTrue(site.state(SIDE.above(3)).isAir());
        assertTrue(site.state(CENTER.above(3)).is(Blocks.STONE));
        site.current = new ChunkPos(0, 0);
        assertTrue(prepare(site, (x, z) -> 70).ready());
        assertTrue(site.state(CENTER.above(3)).isAir());
    }

    @Test void unavailableWaterObservationMustEscapeBeforeAnyFill() {
        var site = new Site(58);
        site.current = new ChunkPos(1, 0);
        site.waterReadDeferred = true;
        assertThrows(RoadChunkPlan.Deferred.class, () -> prepare(site, (x, z) -> 58));
        assertTrue(site.writes.isEmpty(), "缺列不能被观水兼容catch当作无水后继续施工");
    }

    @Test void dryBankHasSolidSupportInBothPavingOrdersAndOnRetry() {
        withWaterTags(() -> {
            for (var water : List.of(SIDE.east().atY(60), CENTER.atY(54))) {
                for (boolean reverse : List.of(false, true)) {
                    var site = new Site(60);
                    site.initialGround.put(columnKey(CENTER), 63);
                    site.blocks.put(water, Blocks.WATER.defaultBlockState());
                    assertTrue(RoadConstructionSafety.isWatercourse(site.world(), SIDE));
                    for (int x : reverse ? List.of(1, 0, 1) : List.of(0, 1, 0)) {
                        site.current = new ChunkPos(x, 0);
                        assertTrue(prepare(site, (cx, cz) -> 63).ready());
                        SurfacePlacementUtil.placeOnSurface(site.world(), COLUMNS.get(x),
                                List.of(Blocks.STONE_BRICKS.defaultBlockState()), 0, RandomSource.create(309),
                                new ModConfig(), null, 4, true, false);
                        if (x == 1) {
                            assertTrue(site.state(SIDE.below()).is(Blocks.STONE_BRICKS));
                            for (int y = 60; y < 63; y++) {
                                assertTrue(site.state(SIDE.atY(y)).is(Blocks.DIRT), "干岸路基缺失 " + SIDE.atY(y));
                            }
                        }
                    }
                    assertTrue(site.state(water).is(Blocks.WATER));
                }
            }
        });
    }

    @Test void bankFillStillChecksDepthAndCutKeepsWaterBelowTheRoadbed() {
        withWaterTags(() -> {
            var site = new Site(58);
            site.current = new ChunkPos(SIDE);
            site.initialGround.put(columnKey(CENTER), 64);
            site.blocks.put(SIDE.east().atY(58), Blocks.WATER.defaultBlockState());
            assertEquals("fill-too-deep", prepare(site, (x, z) -> 64).reason());
            assertTrue(site.writes.isEmpty());

            var channel = new Site(60);
            channel.initialGround.put(columnKey(SIDE), 66);
            channel.blocks.put(CENTER.atY(60), Blocks.WATER.defaultBlockState());
            for (var column : COLUMNS) {
                channel.current = new ChunkPos(column);
                assertTrue(prepare(channel, (x, z) -> 61).ready());
            }
            assertTrue(channel.state(CENTER.atY(60)).is(Blocks.WATER));
            assertTrue(channel.state(SIDE.below()).is(Blocks.STONE));
            assertTrue(channel.state(SIDE).isAir());
            assertTrue(channel.state(SIDE.above()).isAir(), "路面以上的旱岸不应留下悬岩");

            var high = new Site(64);
            high.initialGround.put(columnKey(SIDE), 66);
            high.blocks.put(CENTER, Blocks.WATER.defaultBlockState());
            high.current = new ChunkPos(SIDE);
            assertTrue(prepare(high, (x, z) -> 64).ready());
            assertTrue(high.writes.isEmpty(), "水面达到开挖底部时不能挖穿岸壁");
        });
    }

    /** 离线引导缺少数据包标签，按原版水源和流水绑定，退出时恢复其他用例的标签。 */
    private static void withWaterTags(Runnable test) {
        var original = BuiltInRegistries.FLUID.getTags().collect(java.util.stream.Collectors.toMap(
                pair -> pair.getFirst(), pair -> pair.getSecond().stream().toList()));
        original.putIfAbsent(FluidTags.WATER, List.of());
        var tags = new HashMap<>(original);
        tags.put(FluidTags.WATER, List.of(BuiltInRegistries.FLUID.wrapAsHolder(Fluids.WATER),
                BuiltInRegistries.FLUID.wrapAsHolder(Fluids.FLOWING_WATER)));
        try {
            BuiltInRegistries.FLUID.bindTags(tags);
            test.run();
        } finally {
            BuiltInRegistries.FLUID.resetTags();
            BuiltInRegistries.FLUID.bindTags(original);
        }
    }

    @Test void onlyFreshOpenCutPavingFlattensTheStoneAboveHeadroom() {
        var config = new ModConfig();
        config.roadAppearance().setBumpCutEnabled(true);
        config.roadAppearance().setBumpCutMaxBlocks(5);
        var materials = List.of(Blocks.STONE_BRICKS.defaultBlockState(), Blocks.COBBLESTONE.defaultBlockState());
        for (boolean tunnelBody : List.of(false, true)) {
            var clearance = new AboveColumnClearer.PavingClearance(config, null, 3, false, tunnelBody);
            for (boolean newlyPaved : List.of(false, true)) {
                var site = new Site(64);
                site.current = new ChunkPos(CENTER);
                site.blocks.put(CENTER.above(2), Blocks.STONE.defaultBlockState());
                site.blocks.put(CENTER.above(3), Blocks.STONE.defaultBlockState());
                site.blocks.put(CENTER.below(2), Blocks.GRASS_BLOCK.defaultBlockState());
                if (newlyPaved) {
                    var random = RandomSource.create(309);
                    var expected = RandomSource.create(309);
                    SurfacePlacementUtil.placeOnSurface(site.world(), CENTER, materials, random, clearance);
                    assertEquals(materials.get(expected.nextInt(materials.size())), site.state(CENTER.below()));
                    assertEquals(expected.nextLong(), random.nextLong(), "铺装只抽一次材料");
                    assertTrue(site.state(CENTER.below(2)).is(Blocks.DIRT));
                } else {
                    clearance.clear(site.world(), CENTER, false);
                    assertTrue(site.state(CENTER.below()).is(Blocks.STONE));
                    assertTrue(site.state(CENTER.below(2)).is(Blocks.GRASS_BLOCK));
                }
                assertTrue(site.state(CENTER.above(2)).isAir());
                assertEquals(newlyPaved && !tunnelBody, site.state(CENTER.above(3)).isAir());
            }
        }
    }

    @Test void actualPaverKeepsBothChunksPavementAndOnlyWritesItsAssignedColumns() {
        var site = new Site(64);
        var road = crossing();
        for (var chunk : List.of(new ChunkPos(1, 0), new ChunkPos(0, 0), new ChunkPos(1, 0))) {
            site.current = chunk;
            assertTrue(pave(site, road));
        }
        assertTrue(site.state(CENTER.below()).is(Blocks.STONE_BRICKS));
        assertTrue(site.state(SIDE.below()).is(Blocks.STONE_BRICKS));
        assertTrue(site.state(CENTER).isAir());
        assertTrue(site.state(SIDE).isAir());
    }

    @Test void missingNeighborDefersActualPaverAndCanRetryWithoutAnImplicitRead() {
        var site = new Site(64);
        var road = crossing();
        site.current = new ChunkPos(0, 0);
        site.missing = new ChunkPos(1, 0);
        assertThrows(RoadChunkPlan.Deferred.class, () -> pave(site, road));
        assertTrue(site.writes.isEmpty());
        site.missing = null;
        assertTrue(pave(site, road));
        assertTrue(site.state(CENTER.below()).is(Blocks.STONE_BRICKS));
        assertTrue(site.state(SIDE.below()).is(Blocks.STONE));
    }

    @Test void stationChecksOnlyDistinctChunksButRechecksAfterUnloadAndBeyondNineChunks() {
        var site = new Site(64);
        var world = site.world();
        var chunk = new ChunkPos(0, 0);
        var columns = List.of(new BlockPos(-1, 64, 8), new BlockPos(0, 64, 8), new BlockPos(1, 64, 8),
                new BlockPos(2, 64, 8), new BlockPos(3, 64, 8));
        ConstructionChunkBounds.requireColumns(world, chunk, columns, 0, true);
        assertEquals(2, site.chunkReads, "五格路幅及相邻观水列只涉及两个区块");
        site.missing = new ChunkPos(-1, 0);
        assertThrows(RoadChunkPlan.Deferred.class, () ->
                ConstructionChunkBounds.requireColumns(world, chunk, columns.subList(1, 5), 1, true),
                "只有相邻观水列缺块时，也要交回等待");
        site.missing = new ChunkPos(3, 0);
        assertThrows(RoadChunkPlan.Deferred.class, () -> ConstructionChunkBounds.requireColumns(world, chunk,
                List.of(new BlockPos(1, 64, 8), new BlockPos(48, 64, 8)), 2, false));
    }

    @Test void pavingScansWaterAndHazardsOnceWithoutLettingWaterMaskLava() {
        withWaterTags(() -> {
            var site = new Site(64);
            var probe = new RoadFluidClearance.StationProbe(site.world());
            var center = new BlockPos(8, 64, 8);
            assertNull(probe.scan(center, 4));
            assertNull(probe.water());
            assertEquals(22, site.fluidReads, "中心六格和四邻各四格各读一次");
            assertEquals(1, site.chunkReads, "同一站的流体预检复用当前区块");

            site.blocks.put(center.below(), Blocks.WATER.defaultBlockState());
            site.blocks.put(center.west().above(3), Blocks.LAVA.defaultBlockState());
            assertEquals(center.west().above(3), probe.scan(center, 4));
            assertEquals(center.below(), probe.water());
            assertEquals(center.below(), RoadFluidClearance.firstSurfaceWater(site.world(), center, 4));
            assertNull(probe.scan(center.south(3), 4));
            assertNull(probe.water(), "同一站不同列之间不能沿用前一列的水体");

            var wet = new Site(64);
            wet.current = new ChunkPos(CENTER);
            wet.blocks.put(CENTER.above(), Blocks.WATER.defaultBlockState());
            assertFalse(pave(wet, crossing()));
            assertTrue(wet.writes.isEmpty());
        });
    }

    @Test void protectedRoadbedGapStaysInItsAssignedChunkAndPreservesNeighborWork() {
        var site = new Site(64);
        var road = crossing();
        site.blocks.put(CENTER.below(), Blocks.CHEST.defaultBlockState());
        site.current = new ChunkPos(1, 0);
        assertTrue(pave(site, road));
        assertTrue(site.state(SIDE.below()).is(Blocks.STONE_BRICKS));
        site.current = new ChunkPos(0, 0);
        assertFalse(pave(site, road));
        assertTrue(site.state(CENTER.below()).is(Blocks.CHEST));
        assertTrue(site.state(CENTER).isAir());
        assertTrue(site.state(SIDE.below()).is(Blocks.STONE_BRICKS));
        assertFalse(pave(site, road), "重复施工仍须如实返回缺口");
    }

    private static RoadConstructionSafety.GradePreparation prepare(Site site, IntBinaryOperator original) {
        int[] terrain = COLUMNS.stream().mapToInt(site::height).toArray();
        return RoadConstructionSafety.prepareRoadGrade(site.world(), null, CENTER, COLUMNS,
                new int[]{64, 64}, terrain, site.current, original);
    }

    private static RoadData crossing() {
        var centers = java.util.stream.IntStream.range(0, 5).mapToObj(i -> CENTER.offset(0, 0, i - 2)).toList();
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.atY(0), p.east().atY(0)))).toList();
        return new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), stations,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.ROAD_CROSSING)),
                java.util.Collections.nCopies(5, 64), 1, 2);
    }

    private static boolean pave(Site site, RoadData road) {
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var station = road.roadSegmentList().get(2);
        return SegmentPaver.paveSegment(site.world(), new SegmentPaver.PaveRequest(road, station, 2,
                centers, new int[]{64, 64, 64, 64, 64}, new SegmentPaver.SegmentGrade(new int[]{64, 64}, new int[]{64, 64}, false, true, false), 0, road.materials(),
                road.slabMaterials(), RandomSource.create(309), new ModConfig(), new HashMap<>(), false, false, site.current));
    }

    private static long columnKey(BlockPos position) {
        return BlockPos.asLong(position.getX(), 0, position.getZ());
    }

    private static final class Site {
        final int ground;
        final Map<Long, Integer> initialGround = new HashMap<>();
        final Map<BlockPos, BlockState> blocks = new HashMap<>();
        final List<BlockPos> writes = new ArrayList<>();
        final Map<Long, Integer> heightReads = new HashMap<>();
        int biomeReads;
        int chunkReads;
        int fluidReads;
        ChunkPos current;
        ChunkPos missing;
        BlockPos refuseWrite;
        boolean waterReadDeferred;

        Site(int ground) { this.ground = ground; }

        BlockState state(BlockPos position) {
            return blocks.getOrDefault(position, (position.getY() < initialGround.getOrDefault(columnKey(position), ground)
                    ? Blocks.STONE : Blocks.AIR).defaultBlockState());
        }

        int height(BlockPos position) {
            for (int y = 96; y >= -64; y--) if (!state(position.atY(y)).isAir()) return y + 1;
            return -64;
        }

        private void requireReadable(BlockPos position) {
            if (missing != null && missing.equals(new ChunkPos(position))) {
                throw new AssertionError("读取缺块之前必须先交回等待 " + position);
            }
        }

        WorldGenLevel world() {
            return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                    new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getLevel" -> null;
                        case "getMinBuildHeight" -> -64;
                        case "getMaxBuildHeight" -> 320;
                        case "getSeaLevel" -> 63;
                        case "getBiome" -> {
                            biomeReads++;
                            yield BIOME;
                        }
                        case "hasChunk" -> {
                            chunkReads++;
                            yield missing == null || missing.x != (int) args[0] || missing.z != (int) args[1];
                        }
                        case "getHeight" -> {
                            if (waterReadDeferred) throw new RoadChunkPlan.Deferred();
                            var column = new BlockPos((int) args[1], 0, (int) args[2]);
                            requireReadable(column);
                            heightReads.merge(columnKey(column), 1, Integer::sum);
                            yield height(column);
                        }
                        case "getBlockState" -> {
                            var position = (BlockPos) args[0];
                            requireReadable(position);
                            yield state(position);
                        }
                        case "getFluidState" -> {
                            fluidReads++;
                            var position = (BlockPos) args[0];
                            requireReadable(position);
                            yield state(position).getFluidState();
                        }
                        case "setBlock" -> {
                            var position = ((BlockPos) args[0]).immutable();
                            assertTrue(ConstructionChunkBounds.contains(current, position),
                                    "实际施工写块越界 current=" + current + " position=" + position);
                            if (position.equals(refuseWrite)) yield false;
                            blocks.put(position, (BlockState) args[1]);
                            writes.add(position);
                            yield true;
                        }
                        default -> throw new AssertionError("未声明世界访问 " + method.getName());
                    });
        }
    }
}
