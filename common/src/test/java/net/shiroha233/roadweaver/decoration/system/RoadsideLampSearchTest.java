/* 文件职责：对拍排序前后的灯座搜索，守住落点与世界探测量。 */
package net.shiroha233.roadweaver.decoration.system;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Vec3i;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.shiroha233.roadweaver.decoration.base.Decoration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RoadsideLampSearchTest {
    @org.junit.jupiter.api.BeforeAll
    static void bootstrapBlocks() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void pausedDecorationsConsumeOneCompleteItemAtATimeInOriginalOrder() {
        var placed = new java.util.ArrayList<BlockPos>();
        var pending = new LinkedHashSet<Decoration>();
        var positions = List.of(new BlockPos(4, 64, 8), new BlockPos(6, 64, 8), new BlockPos(8, 64, 8));
        for (var position : positions) {
            pending.add(new Decoration(position, null) {
                @Override public void place() { placed.add(getPos()); }
            });
        }
        var chunk = new ChunkPos(0, 0);
        var iterator = pending.iterator();
        DecorationExecutor.tryPlaceNext(iterator, chunk, pos -> false);
        assertEquals(positions.subList(0, 1), placed);
        assertEquals(2, pending.size());
        DecorationExecutor.tryPlaceNext(iterator, chunk, pos -> false);
        assertEquals(positions.subList(0, 2), placed);
        DecorationExecutor.tryPlaceDecorations(pending, chunk, pos -> false);
        assertEquals(positions, placed);
        assertTrue(pending.isEmpty());
    }

    private WorldGenLevel flatWorld(ChunkPos chunk, Map<BlockPos, BlockState> writes) {
        var biome = Holder.direct(new Biome.BiomeBuilder()
                .hasPrecipitation(true).temperature(0.5F).downfall(0.5F)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0)
                        .waterFogColor(0).skyColor(0).build())
                .generationSettings(BiomeGenerationSettings.EMPTY).mobSpawnSettings(MobSpawnSettings.EMPTY).build());
        return (WorldGenLevel) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{WorldGenLevel.class}, (proxy, method, arguments) -> {
            if (arguments != null && arguments.length > 0 && arguments[0] instanceof BlockPos pos) {
                assertEquals(chunk, new ChunkPos(pos), () -> "装饰越界 " + method.getName() + " " + pos);
            }
            return switch (method.getName()) {
                case "getHeight" -> throw new AssertionError("规划灯座不能再次查询地表高度");
                case "isOutsideBuildHeight" -> false;
                case "getLevel" -> null;
                case "getSeaLevel" -> 63;
                case "getBiome" -> biome;
                case "getBlockState" -> ((BlockPos) arguments[0]).getY() < 90
                        ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState();
                case "setBlock" -> {
                    writes.put(((BlockPos) arguments[0]).immutable(), (BlockState) arguments[1]);
                    yield true;
                }
                default -> throw new AssertionError("未约定的世界调用 " + method.getName());
            };
        });
    }

    @Test
    void lampsAtChunkEdgesUseOnlyTheirOwnVolumeWithoutLoadingNeighbors() {
        for (var center : List.of(new BlockPos(0, 90, 7), new BlockPos(-1, 90, -9))) {
            var chunk = new ChunkPos(center);
            for (var mode : DecorationPlanner.Mode.values()) {
                var writes = new HashMap<BlockPos, BlockState>();
                var world = flatWorld(chunk, writes);
                var candidates = new LinkedHashSet<Decoration>();
                DecorationPlanner.addDecoration(world, new DecorationPlanner.PlacementRequest(candidates, center, 0,
                        center.east(), center.west(), List.of(center), 3, RandomSource.create(42), true, 32, mode));
                assertEquals(1, candidates.size());
                var base = candidates.iterator().next().getPos();
                DecorationExecutor.tryPlaceDecorations(candidates, chunk, pos -> false);
                if (mode == DecorationPlanner.Mode.ARTIFICIAL) {
                    assertEquals(1, Math.abs(center.getX() - base.getX()), "灯罩越界时沿切线找下一个完整灯位");
                    assertEquals(11, writes.size());
                    assertTrue(writes.get(base.above(5)).is(Blocks.REDSTONE_LAMP));
                } else {
                    assertEquals(center.getX(), base.getX(), "单列灯笼可使用边界列");
                    assertEquals(4, writes.size());
                    assertTrue(writes.get(base.above(3)).is(Blocks.LANTERN));
                }
            }
        }
    }

    @Test
    void offsetSignsOutsideTheConstructionChunkAreSkippedBeforeWorldAccess() {
        var center = new BlockPos(8, 90, 15);
        var candidates = new LinkedHashSet<Decoration>();
        DecorationPlanner.addDecoration(null, new DecorationPlanner.PlacementRequest(candidates, center, 8,
                center.east(), center.west(), List.of(center), 3, RandomSource.create(42), true, 32,
                DecorationPlanner.Mode.ARTIFICIAL));
        SkippedBridgeBankSignPlanner.addIfSkippedBridgeBank(null, candidates, center, center.east(),
                center.west(), 3, new boolean[]{true, false}, 1);
        assertTrue(candidates.isEmpty());
    }

    @Test
    void lampPlacementUsesThePlannedBaseWithoutReadingTheHeightmap() {
        var writes = new HashMap<BlockPos, BlockState>();
        var world = flatWorld(new ChunkPos(0, 0), writes);
        var base = new BlockPos(5, 90, 7);
        new net.shiroha233.roadweaver.decoration.types.LanternPostDecoration(base, new Vec3i(1, 0, 0), world).place();
        assertTrue(writes.get(base.above(3)).is(Blocks.LANTERN));
        writes.clear();
        new net.shiroha233.roadweaver.decoration.types.LamppostDecoration(base, new Vec3i(1, 0, 0), world).place();
        assertTrue(writes.get(base.above(5)).is(Blocks.REDSTONE_LAMP));
        writes.clear();
        var candidates = new LinkedHashSet<Decoration>();
        var center = new BlockPos(7, 90, 7);
        for (int attempt = 0; attempt < 2; attempt++) {
            candidates.clear();
            DecorationPlanner.addDecoration(world, new DecorationPlanner.PlacementRequest(candidates, center, 0,
                    center.east(), center.west(), List.of(center), 3, RandomSource.create(42), true, 32,
                    DecorationPlanner.Mode.ARTIFICIAL));
            assertEquals(1, candidates.size(), "上一轮取消后仍能选择同一个灯座");
        }
        var lamp = candidates.iterator().next();
        lamp.restrictToChunk(new ChunkPos(center), pos -> pos.getX() == lamp.getPos().getX() + 1);
        lamp.place();
        assertTrue(writes.isEmpty(), "灯罩横臂压住相邻道路时不能留下半根灯柱");
        candidates.clear();
        SkippedBridgeBankSignPlanner.addIfSkippedBridgeBank(world, candidates, center, center.east(),
                center.west(), 3, new boolean[]{false, true}, 0);
        var sign = candidates.iterator().next();
        sign.restrictToChunk(new ChunkPos(center), sign.getPos()::equals);
        sign.place();
        assertTrue(writes.isEmpty(), "断桥路牌的底座也须避让相邻道路");
    }

    @Test
    void lampPlacementPropagatesCancellationAndFatalWorldFailures() {
        for (var failure : List.of(new java.util.concurrent.CancellationException("取消世界读取"),
                new AssertionError("世界读取致命错误"))) {
            var world = (net.minecraft.world.level.WorldGenLevel) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[]{net.minecraft.world.level.WorldGenLevel.class},
                    (proxy, method, arguments) -> {
                        if (method.getName().equals("getHeight")) return 64;
                        throw failure;
                    });
            var base = new BlockPos(5, 90, 7);
            assertSame(failure, assertThrows(failure.getClass(), () ->
                    new net.shiroha233.roadweaver.decoration.types.LanternPostDecoration(base, new Vec3i(1, 0, 0), world).place()));
            assertSame(failure, assertThrows(failure.getClass(), () ->
                    new net.shiroha233.roadweaver.decoration.types.LamppostDecoration(base, new Vec3i(1, 0, 0), world).place()));
        }
    }

    @Test
    void decorationAlsoClearsTheOtherLegAndSparseBendSegments() {
        var road = List.of(new BlockPos(0, 64, 0), new BlockPos(20, 64, 0),
                new BlockPos(20, 64, 12), new BlockPos(0, 64, 12));
        assertTrue(DecorationPlanner.clearsRoad(new BlockPos(8, 64, -5), road, 5));
        assertFalse(DecorationPlanner.clearsRoad(new BlockPos(8, 64, 9), road, 5));
        assertFalse(DecorationPlanner.clearsRoad(new BlockPos(23, 64, 6), road, 5));
        assertTrue(DecorationPlanner.clearsRoad(new BlockPos(25, 64, 6), road, 5));
        var diagonal = List.of(new BlockPos(-16, 64, -16), new BlockPos(16, 64, 16));
        assertFalse(DecorationPlanner.clearsRoad(new BlockPos(2, 64, 0), diagonal, 5));
    }

    @Test
    void flatStationFindsSameBaseWithOneSupportCheckInsteadOfEightyFour() {
        var road = new BlockPos(8, 64, 8);
        var side = new Vec3i(0, 0, 1);
        var exhaustiveReads = new AtomicInteger();
        var rankedReads = new AtomicInteger();
        var expected = exhaustive(road, side, 2, true, pos -> {
            exhaustiveReads.incrementAndGet();
            return true;
        });
        var actual = DecorationPlanner.findRoadsideLampBase(road, side, 2, true, pos -> {
            rankedReads.incrementAndGet();
            return true;
        });
        assertEquals(road.south(2), expected);
        assertEquals(expected, actual);
        assertEquals(84, exhaustiveReads.get());
        assertEquals(1, rankedReads.get());
    }

    @Test
    void matchesExhaustiveAtTiesAndAtNegativeChunkBoundaries() {
        var road = new BlockPos(-8, 64, -8);
        var side = new Vec3i(0, 0, 1);
        var first = road.offset(-2, -1, 2);
        var tied = Set.of(first, road.offset(-2, 1, 2), road.offset(2, -1, 2), road.offset(2, 1, 2));
        assertEquals(first, exhaustive(road, side, 2, true, tied::contains));
        assertEquals(first, DecorationPlanner.findRoadsideLampBase(road, side, 2, true, tied::contains));
        assertNull(DecorationPlanner.findRoadsideLampBase(road, side, 2, true, p -> false));
        // 走多个区块边角、宽度和方向；支撑图固定，避免按调用次序生成“地形”。
        for (var origin : List.of(road, new BlockPos(-17, 70, 0), new BlockPos(-16, 70, -1),
                new BlockPos(15, 71, 16), new BlockPos(16, 72, 15))) {
            for (var ortho : List.of(side, new Vec3i(-1, 0, 1), new Vec3i(1, 0, 0))) {
                for (int outward : new int[]{2, 3, 5, 8}) {
                    for (boolean left : new boolean[]{false, true}) {
                        for (int seed = 0; seed < 17; seed++) {
                            int salt = seed;
                            Predicate<BlockPos> support = pos -> Math.floorMod(pos.hashCode() ^ salt * 47, 13) == 0;
                            assertEquals(exhaustive(origin, ortho, outward, left, support),
                                    DecorationPlanner.findRoadsideLampBase(origin, ortho, outward, left, support));
                        }
                    }
                }
            }
        }
    }

    private static BlockPos exhaustive(BlockPos road, Vec3i ortho, int side, boolean left,
                                       Predicate<BlockPos> supported) {
        // 保留旧枚举和严格小于判据作对照，不借用新偏移排序。
        BlockPos best = null;
        int score = Integer.MAX_VALUE, signed = left ? 1 : -1;
        for (int lateral = Math.max(1, side); lateral <= side + 3; lateral++) {
            for (int tangent = -3; tangent <= 3; tangent++) {
                int x = road.getX() + signed * ortho.getX() * lateral + ortho.getZ() * tangent;
                int z = road.getZ() + signed * ortho.getZ() * lateral - ortho.getX() * tangent;
                if (Math.floorDiv(x, 16) != Math.floorDiv(road.getX(), 16)
                        || Math.floorDiv(z, 16) != Math.floorDiv(road.getZ(), 16)) continue;
                for (int dy : new int[]{0, -1, 1}) {
                    var candidate = new BlockPos(x, road.getY() + dy, z);
                    if (!supported.test(candidate)) continue;
                    int cost = lateral * 100 + Math.abs(tangent) * 10 + Math.abs(dy) * 3;
                    if (cost < score) {
                        best = candidate;
                        score = cost;
                    }
                }
            }
        }
        return best;
    }
}
