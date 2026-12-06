package net.shiroha233.roadweaver.pathlogic.construction;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 用真实施工循环记录全部写块；只有外部墙查询和世界读写替换为可控边界。 */
class WallPavementProtectionTest {
    private static final BlockPos WALL = new BlockPos(-1, 64, 0);
    private static final BlockPos OPEN = new BlockPos(4, 64, 0);
    private static final Holder<Biome> BIOME = Holder.direct(new Biome.BiomeBuilder()
            .hasPrecipitation(true).temperature(0.5F).downfall(0.5F)
            .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0)
                    .waterFogColor(0).skyColor(0).build())
            .generationSettings(BiomeGenerationSettings.EMPTY).mobSpawnSettings(MobSpawnSettings.EMPTY).build());

    @Test void wallVetoStopsSurfaceOnlyWritesButNeighborStillPaves() {
        Site site = new Site(true);
        var refusals = new HashMap<Integer, String>();
        assertFalse(pave(site, List.of(WALL, OPEN), true, refusals));
        assertEquals(Map.of(0, "protected-column:great-wall"), refusals);
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(OPEN),
                "夹具必须真正执行只补路面的直接写入分支，不能全段空转");
        assertFalse(site.writes.keySet().stream().anyMatch(p -> sameColumn(p, WALL)),
                "墙列不能写路面、支撑、半砖或净空");
        assertTrue(site.queries.containsAll(List.of(WALL, OPEN)));
        assertEquals(Blocks.CHEST.defaultBlockState(), site.state(OPEN.below()));
    }

    @Test void withoutWallProtectedRoadbedStillGetsSurfaceAndKeepsContainer() {
        Site site = new Site(true);
        assertTrue(pave(site, List.of(WALL), false));
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(WALL));
        assertFalse(site.writes.containsKey(WALL.below()), "墙保护不能把原先补洞能力改成覆盖容器");
    }

    @Test void ordinaryPreflightAllowsSurfaceOnlyPavingOverAProtectedFoundation() {
        var site = new Site(true);
        var center = new BlockPos(4, 64, 0);
        var segment = new RoadSegmentPlacement(center, List.of(center));
        var centers = java.util.stream.IntStream.rangeClosed(2, 6).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var road = new RoadData(1, 0, List.of(), List.of(), segments, List.of(),
                java.util.Collections.nCopies(5, 64), 1, 2);
        var refusals = new HashMap<Integer, String>();
        var profile = new int[]{64, 64, 64, 64, 64};
        var grade = SegmentPaver.planGrade(site.world(), segment, 2, centers, profile, false);
        assertTrue(SegmentPaver.paveSegment(site.world(), road, segment, 2, centers, profile,
                grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(), RandomSource.create(8),
                new ModConfig(), refusals, false, ignored -> false), refusals::toString);
        assertTrue(refusals.isEmpty());
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(center));
        assertFalse(site.writes.containsKey(center.below()));
        assertTrue(site.state(center.below()).is(Blocks.CHEST));
    }

    @Test void legacyRoadWithoutTargetHeightsKeepsItsSuppliedSurface() {
        var site = new Site(false);
        var centers = java.util.stream.IntStream.rangeClosed(2, 6).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var road = new RoadData(1, 0, List.of(), List.of(), segments, List.of(), List.of(), 1, 2);
        var grade = new SegmentPaver.SegmentGrade(new int[]{64}, new int[]{64}, false, false, false);
        var refusals = new HashMap<Integer, String>();
        assertTrue(SegmentPaver.paveSegment(site.world(), road, segments.get(2), 2, centers, null,
                grade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()),
                RandomSource.create(8), new ModConfig(), refusals, false, ignored -> false), refusals::toString);
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(centers.get(2).below()));
    }

    @Test void wallVetoAlsoStopsOrdinaryRoadbedAndSlabWrites() {
        Site site = new Site(false);
        assertFalse(pave(site, List.of(WALL, OPEN), true));
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(OPEN.below()),
                "普通分支必须确实铺出路基");
        assertFalse(site.writes.keySet().stream().anyMatch(p -> sameColumn(p, WALL)));
    }

    @Test void protectedSurfaceKeepsItsBlockAndBuildsSafeColumnsBeforeReportingTheGap() {
        for (var columns : List.of(List.of(WALL, OPEN), List.of(OPEN, WALL))) {
            var site = new Site(false);
            site.initial.put(WALL, Blocks.BEDROCK.defaultBlockState());
            var refusals = new HashMap<Integer, String>();
            assertFalse(pave(site, columns, false, refusals));
            assertEquals(Map.of(0, "protected-column:surface"), refusals);
            assertTrue(site.state(WALL).is(Blocks.BEDROCK));
            assertFalse(site.writes.keySet().stream().anyMatch(p -> sameColumn(p, WALL)));
            assertTrue(site.state(OPEN.below()).is(Blocks.STONE_BRICKS),
                    "受保护列前后出现时，其余路面仍须真正落块");
        }
    }

    @Test void skippedProtectionIsIncompleteEvenWithoutARefusalCollector() {
        var site = new Site(false);
        assertFalse(pave(site, List.of(WALL, OPEN), true, null));
        assertTrue(site.state(OPEN.below()).is(Blocks.STONE_BRICKS));
    }

    @Test void aProtectedRoadbedWithItsSurfaceActuallyPavedHasNoGap() {
        var site = new Site(true);
        var refusals = new HashMap<Integer, String>();
        assertTrue(pave(site, List.of(OPEN), false, refusals));
        assertTrue(refusals.isEmpty());
        assertTrue(site.state(OPEN).is(Blocks.STONE_BRICKS));
        assertTrue(site.state(OPEN.below()).is(Blocks.CHEST));
    }

    @Test void preservedDryApproachBuildsItsRoadbedAndHalfStep() {
        var site = new Site(false);
        var world = site.world();
        var heights = new int[]{66, 66, 66, 67, 67, 68, 68, 68, 68};
        var segments = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < heights.length; i++) {
            var center = new BlockPos(i, heights[i], 0);
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        var centers = segments.stream().map(RoadSegmentPlacement::middlePos).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), segments,
                List.of(new RoadSpan(centers.get(6), centers.getLast(), SpanType.ROAD_CROSSING)),
                java.util.Arrays.stream(heights).boxed().toList(), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var cfg = new ModConfig();
        cfg.bridge().setRampSegments(8);
        int i = 4;
        var grade = SegmentPaver.planGrade(world, segments.get(i), i, centers, heights, false,
                ConstructionSpanMasks.of(road, 8).preserveGradeAt(i));
        assertTrue(SegmentPaver.paveSegment(world, road, segments.get(i), i, centers, heights, grade, 0,
                List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()),
                RandomSource.create(8), cfg, new HashMap<>(), false, ignored -> false));
        // 桥头在回填时没有原生密度填土，路基必须由铺设直接补上。
        var surface = centers.get(i);
        assertTrue(site.state(surface.below(2)).is(Blocks.DIRT));
        assertTrue(site.state(surface.below()).is(Blocks.STONE_BRICKS));
        assertTrue(site.state(surface).is(Blocks.STONE_BRICK_SLAB));

        // 同一条线进入短跨本体后仍铺路面，但应保留路面下的空槽。
        int crossing = 6;
        var crossingGrade = SegmentPaver.planGrade(world, segments.get(crossing), crossing, centers, heights, false,
                ConstructionSpanMasks.of(road, 8).preserveGradeAt(crossing));
        assertTrue(SegmentPaver.paveSegment(world, road, segments.get(crossing), crossing, centers, heights,
                crossingGrade, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), RandomSource.create(8), cfg, new HashMap<>(),
                false, ignored -> false));
        var deck = centers.get(crossing);
        assertTrue(site.state(deck.below()).is(Blocks.STONE_BRICKS));
        assertTrue(site.state(deck.below(2)).isAir());
    }

    @Test void bridgeClearanceKeepsSupportWhenANecessaryCellIsProtected() {
        var blocked = new Site(true);
        var surface = OPEN.below(2);
        assertEquals(0, AboveColumnClearer.clearForcedHeadroom(blocked.world(), surface, null, 4));
        assertTrue(blocked.writes.isEmpty(), "发现保护容器后不可先挖掉它所在列的支撑");
        assertTrue(blocked.state(surface).is(Blocks.STONE));
        assertTrue(blocked.state(surface.above()).is(Blocks.CHEST));
        var open = new Site(false);
        assertEquals(2, AboveColumnClearer.clearForcedHeadroom(open.world(), surface, null, 4));
        assertTrue(open.state(surface).isAir());
        assertTrue(open.state(surface.above()).isAir());
    }

    @Test void actualRoadGradePavesBothDirectionsWithFullBlocksAndBottomSlabs() {
        // 低平台→高平台→低平台：每个边界各需一个低侧底半砖，施工按反序执行。
        var heights = new int[]{64, 64, 65, 65, 65, 64, 64};
        var centers = new ArrayList<BlockPos>();
        for (int i = 0; i < heights.length; i++) centers.add(new BlockPos(i, heights[i], 0));
        var site = new Site(false);
        var world = site.world();
        for (int i : new int[]{6, 5, 4, 3, 2, 1, 0}) {
            var pos = centers.get(i);
            var seg = new RoadSegmentPlacement(pos, List.of(pos));
            var grade = SegmentPaver.planGrade(world, seg, i, centers, heights, false);
            assertTrue(SegmentPaver.paveSegment(world, null, seg, i, centers, heights, grade, 0,
                    List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()),
                    RandomSource.create(8), new ModConfig(), new HashMap<>(), false, ignored -> false));
        }
        var tops = centers.stream().map(pos -> {
            var placed = site.writes.get(pos);
            assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(pos.below()),
                    "测试须实际铺出这一站的整砖");
            if (placed != null && placed.is(Blocks.STONE_BRICK_SLAB)) {
                assertEquals(net.minecraft.world.level.block.state.properties.SlabType.BOTTOM,
                        placed.getValue(net.minecraft.world.level.block.SlabBlock.TYPE));
                return pos.getY() * 2 + 1;
            }
            assertTrue(placed == null || placed.isAir());
            return pos.getY() * 2;
        }).toList();
        assertEquals(List.of(128, 129, 130, 130, 130, 129, 128), tops);
    }

    @Test void clippedDiagonalNeighborUsesTheColumnThatWillActuallyBePaved() {
        // 裁切后的邻站中心列已不归本路。保留列插值为 65，计划中心仍是 64。
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0),
                new BlockPos(3, 65, 1), new BlockPos(4, 65, 2));
        var heights = new int[]{64, 64, 64, 65, 65};
        var segments = new ArrayList<RoadSegmentPlacement>();
        for (var center : centers) segments.add(new RoadSegmentPlacement(center, List.of(center)));
        var clippedColumn = new BlockPos(3, 64, 0);
        segments.set(2, new RoadSegmentPlacement(centers.get(2), List.of(clippedColumn)));
        var road = new RoadData(3, 0, List.of(), List.of(), segments, List.of(),
                List.of(64, 64, 64, 65, 65), 1, 2);
        var site = new Site(false);
        var world = site.world();
        // 低侧可以先建，不能依赖相邻区块已经放过方块。
        for (int i : new int[]{1, 2, 0}) {
            var seg = segments.get(i);
            var grade = SegmentPaver.planGrade(world, seg, i, centers, heights, false);
            assertTrue(SegmentPaver.paveSegment(world, road, seg, i, centers, heights, grade, 0,
                    List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()),
                    RandomSource.create(8), new ModConfig(), new HashMap<>(), false, ignored -> false));
        }
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(centers.get(0).below()));
        assertEquals(Blocks.STONE_BRICKS.defaultBlockState(), site.writes.get(clippedColumn));
        assertEquals(Blocks.STONE_BRICK_SLAB.defaultBlockState()
                .setValue(net.minecraft.world.level.block.SlabBlock.TYPE,
                        net.minecraft.world.level.block.state.properties.SlabType.BOTTOM),
                site.writes.get(centers.get(1)));
    }

    @Test void publicEntryUsesRealWallQueryRatherThanAnUnprotectedAdapter() throws Exception {
        // 行为用例替换了外部查询，还需证明公开入口真的把长城API接进同一生产循环。
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        try (var manager = compiler.getStandardFileManager(null, null, java.nio.charset.StandardCharsets.UTF_8)) {
            var files = manager.getJavaFileObjects(java.nio.file.Path.of(
                    "src/main/java/net/shiroha233/roadweaver/pathlogic/construction/SegmentPaver.java"));
            var task = (com.sun.source.util.JavacTask) compiler.getTask(null, manager, null,
                    List.of("-proc:none"), null, files);
            var methods = new ArrayList<com.sun.source.tree.MethodTree>();
            for (var unit : task.parse()) new com.sun.source.util.TreeScanner<Void, Void>() {
                @Override public Void visitMethod(com.sun.source.tree.MethodTree method, Void ignored) {
                    methods.add(method);
                    return super.visitMethod(method, ignored);
                }
            }.scan(unit, null);
            // 原铺装入口和新洞口入口都须把实际长城 API 接到同一个落块循环。
            for (String finalParam : List.of("openCutStation", "tunnelPavement")) {
                var entry = methods.stream().filter(m -> m.getName().contentEquals("paveSegment")
                        && m.getParameters().getLast().getName().contentEquals(finalParam)).findFirst().orElseThrow();
                var returned = (com.sun.source.tree.ReturnTree) entry.getBody().getStatements().getFirst();
                var call = (com.sun.source.tree.MethodInvocationTree) returned.getExpression();
                assertEquals("paveSegment", call.getMethodSelect().toString());
                assertEquals("SegmentPaver::isWallOwned", call.getArguments().getLast().toString());
            }
            var adapter = methods.stream().filter(m -> m.getName().contentEquals("isWallOwned")).findFirst().orElseThrow();
            var query = (com.sun.source.tree.MethodInvocationTree)
                    ((com.sun.source.tree.ReturnTree) adapter.getBody().getStatements().getFirst()).getExpression();
            assertEquals("net.shiroha233.roadweaver.compat.GreatWallRoadGuard.blocksFor", query.getMethodSelect().toString());
            assertEquals(List.of("net.shiroha233.roadweaver.compat.GreatWallRoadGuard.Ch.SURFACE",
                    "pos.getX()", "pos.getY()", "pos.getZ()"), query.getArguments().stream().map(Object::toString).toList());
        }
    }

    private static boolean pave(Site site, List<BlockPos> columns, boolean protect) {
        return pave(site, columns, protect, new HashMap<>());
    }

    private static boolean pave(Site site, List<BlockPos> columns, boolean protect, Map<Integer, String> refusals) {
        int[] heights = columns.stream().mapToInt(BlockPos::getY).toArray();
        // 采用桥头已确定纵断面，跳过地形预算，仍走正式的单列保护和全部铺材分支。
        return SegmentPaver.paveSegment(site.world(), null, new RoadSegmentPlacement(OPEN, columns),
                0, List.of(OPEN), new int[]{64},
                new SegmentPaver.SegmentGrade(heights, heights.clone(), false, true, !site.containers),
                0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), RandomSource.create(8),
                new ModConfig(), refusals, false, pos -> {
                    site.queries.add(pos);
                    return protect && sameColumn(pos, WALL);
                });
    }

    private static boolean sameColumn(BlockPos a, BlockPos b) {
        return a.getX() == b.getX() && a.getZ() == b.getZ();
    }

    private static final class Site {
        final boolean containers;
        final Map<BlockPos, BlockState> initial = new HashMap<>();
        final Map<BlockPos, BlockState> writes = new HashMap<>();
        final List<BlockPos> queries = new ArrayList<>();
        Site(boolean containers) { this.containers = containers; }
        BlockState state(BlockPos pos) {
            if (writes.containsKey(pos)) return writes.get(pos);
            if (initial.containsKey(pos)) return initial.get(pos);
            if (pos.getY() == 63) return (containers ? Blocks.CHEST : Blocks.STONE).defaultBlockState();
            return (pos.getY() < 63 ? Blocks.STONE : Blocks.AIR).defaultBlockState();
        }
        WorldGenLevel world() {
            return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                    new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getLevel" -> null;
                        case "getBiome" -> BIOME;
                        case "getMinBuildHeight" -> -64;
                        case "getMaxBuildHeight" -> 320;
                        case "getSeaLevel" -> 63;
                        case "getHeight" -> 64;
                        case "getBlockState" -> state((BlockPos) args[0]);
                        // 夹具内的方块都已加载，流体状态与同一份方块状态一致。
                        case "hasChunk" -> true;
                        case "getFluidState" -> state((BlockPos) args[0]).getFluidState();
                        case "setBlock" -> {
                            writes.put(((BlockPos) args[0]).immutable(), (BlockState) args[1]);
                            yield true;
                        }
                        default -> throw new AssertionError("未声明的世界访问：" + method.getName());
                    });
        }
    }
}
