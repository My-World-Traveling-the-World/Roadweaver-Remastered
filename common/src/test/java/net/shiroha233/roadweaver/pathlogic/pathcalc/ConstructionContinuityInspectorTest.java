package net.shiroha233.roadweaver.pathlogic.pathcalc;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathfinding.FillBridgeExtender;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightBackend;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightChunk;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSampler;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConstructionContinuityInspectorTest {
    @Test
    void onlyTwoCompatibleCrossingsSupportAnIsolatedStation() {
        var centers = java.util.stream.IntStream.range(0, 9).mapToObj(x -> new BlockPos(x, 80, 0)).toList();
        var left = new RoadSpan(centers.get(1), centers.get(3), SpanType.ROAD_CROSSING);
        var right = new RoadSpan(centers.get(5), centers.get(7), SpanType.ROAD_CROSSING);
        var support = new RoadSpan(centers.get(4), centers.get(4), SpanType.ROAD_CROSSING);
        for (var order : List.of(centers, centers.reversed())) {
            var surface = new int[]{80, 80, 80, 80, 71, 80, 80, 80, 80};
            var heights = java.util.Collections.nCopies(9, 80);
            var spans = List.of(left, right);
            var joined = FillBridgeExtender.refineFinalFillBridgeSpans(spans, order, heights, surface);
            assertEquals(List.of(left, right, support), joined);
            assertEquals(joined, FillBridgeExtender.refineFinalFillBridgeSpans(joined, order, heights, surface));
            for (var type : List.of(SpanType.TUNNEL, SpanType.PROTECTED_GAP, SpanType.NETWORK_REUSE)) {
                var mixed = List.of(left, new RoadSpan(right.start(), right.end(), type));
                assertEquals(mixed, FillBridgeExtender.refineFinalFillBridgeSpans(mixed, order, heights, surface));
            }
            var step = new java.util.ArrayList<>(heights);
            step.set(5, 82);
            assertEquals(spans, FillBridgeExtender.refineFinalFillBridgeSpans(spans, order, step, surface));
            for (int missingOrDeep : new int[]{Integer.MAX_VALUE, 64}) {
                surface[4] = missingOrDeep;
                assertEquals(spans, FillBridgeExtender.refineFinalFillBridgeSpans(spans, order, heights, surface));
            }
        }
    }

    @Test
    void deepShoulderEndsBeforeTunnelInBothDirections() {
        var centers = java.util.stream.IntStream.range(0, 9).mapToObj(x -> new BlockPos(x, 336, 0)).toList();
        var tunnel = new RoadSpan(centers.get(4), centers.get(8), SpanType.TUNNEL);
        for (var order : List.of(centers, centers.reversed())) {
            var surface = order.stream().mapToInt(pos -> pos.getX() == 3 ? 327 : 336).toArray();
            var spans = FillBridgeExtender.refineFinalFillBridgeSpans(List.of(tunnel), order,
                    java.util.Collections.nCopies(order.size(), 336), surface);
            assertEquals(2, spans.size());
            assertEquals(tunnel, spans.getFirst());
            var crossing = spans.getLast();
            assertEquals(SpanType.ROAD_CROSSING, crossing.type());
            assertEquals(2, Math.min(crossing.start().getX(), crossing.end().getX()));
            assertEquals(3, Math.max(crossing.start().getX(), crossing.end().getX()));
        }
    }

    @Test
    void shortCrossingUsesPavingOwnerOnBothApproaches() throws Exception {
        var shoulder = new BlockPos(3, 196, 4);
        var segments = java.util.stream.IntStream.range(0, 5).mapToObj(x -> {
            var center = new BlockPos(x, 196, 0);
            return new RoadSegmentPlacement(center, x == 2 ? List.of(center, shoulder) : List.of(center));
        }).toList();
        var level = emptyLevel();
        var cache = cacheWith(column -> column.equals(shoulder) ? 191 : 196);
        // 第 2 站外肩由第 3 站铺设。中心填深五格、外肩六格时要补短跨，反过来则无需成桥。
        for (var order : List.of(segments, segments.reversed())) {
            var rising = order.stream().map(s -> s.middlePos().getX() >= 3 ? 197 : 196).toList();
            var falling = order.stream().map(s -> s.middlePos().getX() >= 3 ? 196 : 197).toList();
            var crossing = new RoadSpan(order.get(1).middlePos(), order.get(3).middlePos(), SpanType.ROAD_CROSSING);
            assertEquals(List.of(crossing), FillBridgeExtender.refineFinalFillBridgeSpans(
                    List.of(), order, rising, level, cache));
            assertEquals(List.of(), FillBridgeExtender.refineFinalFillBridgeSpans(
                    List.of(), order, falling, level, cache));
        }
    }

    @Test
    void reopenedApproachKeepsTheStableBankOnLandOnlyWhenTheShortSpanCanCarryEveryDeepColumn() throws Exception {
        var centers = java.util.stream.IntStream.range(0, 12).mapToObj(x -> new BlockPos(x, 71, 0)).toList();
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var crossing = new RoadSpan(centers.get(0), centers.get(2), SpanType.ROAD_CROSSING);
        var profile = List.of(81, 81, 80, 80, 79, 79, 78, 78, 77, 77, 76, 76);
        var level = emptyLevel();
        var bank = cacheWith(column -> 71);
        var deep = cacheWith(column -> column.getX() == 3 ? 64 : 71);
        for (var order : List.of(segments, segments.reversed())) {
            var heights = order.stream().map(s -> profile.get(s.middlePos().getX())).toList();
            var ordinary = FillBridgeExtender.refineFinalFillBridgeSpans(List.of(crossing), order, heights, level, bank);
            assertEquals(SpanType.BRIDGE, ordinary.getLast().type());
            var reopened = FillBridgeExtender.refineReopenedApproaches(List.of(crossing), order, heights, level, bank);
            assertEquals(2, reopened.size());
            var approach = reopened.getLast();
            assertEquals(SpanType.ROAD_CROSSING, approach.type());
            assertEquals(3, Math.min(approach.start().getX(), approach.end().getX()));
            assertEquals(9, Math.max(approach.start().getX(), approach.end().getX()));
            assertEquals(ordinary, FillBridgeExtender.refineReopenedApproaches(
                    List.of(crossing), order, heights, level, deep), "十六格深沟仍按桥处理");
            for (boolean buoys : new boolean[]{true, false}) {
                var settings = new net.shiroha233.roadweaver.config.ModConfig();
                settings.bridge().setEnabled(buoys);
                settings.bridge().setUseBuoysInstead(buoys);
                try (var ignored = net.shiroha233.roadweaver.config.ConfigService.useRouteSettings(settings)) {
                    assertEquals(List.of(crossing), FillBridgeExtender.refineReopenedApproaches(
                            List.of(crossing), order, heights, level, deep), "未铺实体桥时不得以桥标签跳过填深验收");
                }
            }
        }
    }

    @Test
    void jointRepairKeepsDeepCutsAndConnectsBothShouldersToFixedEnds() {
        var profile = java.util.stream.IntStream.range(0, 41)
                .mapToObj(x -> new BlockPos(x, 80, 0)).toList();
        var terrain = new int[41];
        var caps = new int[41];
        java.util.Arrays.fill(terrain, 80);
        java.util.Arrays.fill(caps, 80);
        terrain[1] = 90; // 已可施工的十格路堑应保留原高。
        terrain[10] = 91;
        caps[30] = 79;
        var fixed = new boolean[41];
        fixed[20] = true;
        var scan = new RoadPathCalculator.ConstructionContinuity(true, caps, -1, 0, 6, 11, 10, 41, terrain, null);
        var result = ConstructionHeightRepairer.fitEarthwork(profile, scan, fixed);
        for (int station : List.of(0, 1, 20, 40)) assertEquals(profile.get(station), result.get(station));
        assertEquals(81, result.get(10).getY());
        assertEquals(79, result.get(30).getY());
        for (int i = 7; i < result.size(); i++) {
            assertTrue(Math.abs(result.get(i).getY() - result.get(i - 7).getY()) <= 1);
        }
    }

    @Test
    void reportsCenterFillAndKeepsItsTerrainSample() throws Exception {
        BlockPos center = new BlockPos(12, 74, -8);
        RoadData road = new RoadData(1, 0, List.of(), List.of(),
                List.of(new RoadSegmentPlacement(center, List.of(center))), List.of(), List.of(74),
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        var continuity = RoadPathCalculator.inspectConstructionContinuity(
                road, emptyLevel(), cacheWith(column -> 64), false);

        assertTrue(continuity.requiresRepair());
        assertFalse(continuity.unsafeSideFill());
        assertEquals(10, continuity.maxFillDepth());
        assertEquals(0, continuity.maxCutDepth());
        assertEquals(0, continuity.conflictSegment());
        assertEquals(1, continuity.sampledColumns());
        assertEquals(64, continuity.minimumTerrainBySegment()[0]);
    }

    @Test
    void surfaceProjectionRetainsTheFirstShoulderWhenTheNextCutAppears() throws Exception {
        int[] heights = {64, 64, 64, 64, 64, 66, 65, 64, 64};
        var route = java.util.stream.IntStream.range(0, heights.length)
                .mapToObj(x -> new BlockPos(x, heights[x], 0)).toList();
        // 第 2 站先要抬一格，求坡压低第 5 站后才暴露第二处十一格明挖。
        var sampler = sampler(column -> {
            if (column.getZ() == 1 && column.getX() == 2) return 75;
            if (column.getZ() == 1 && column.getX() == 5) return 76;
            return heights[Math.clamp(column.getX(), 0, heights.length - 1)];
        });
        for (var order : List.of(route, route.reversed())) {
            var result = RoadPathCalculator.projectSurfaceProfile(order, 3, 1, sampler);
            assertNotNull(result);
            assertEquals(order.getFirst(), result.getFirst());
            assertEquals(order.getLast(), result.getLast());
            var forward = order == route ? result : result.reversed();
            assertEquals(10, 75 - forward.get(2).getY());
            assertEquals(10, 76 - forward.get(5).getY());
            for (int i = 2; i < result.size(); i++) {
                assertTrue(Math.abs(result.get(i).getY() - result.get(i - 2).getY()) <= 1);
            }
        }
        var blocked = sampler(column -> column.getX() == 0 && column.getZ() == 1 ? 75 : 64);
        assertNull(RoadPathCalculator.projectSurfaceProfile(route, 3, 1, blocked), "固定接点仍需遵守十格明挖上限");
    }

    @Test
    void mixedShoulderCutsAndFillsKeepTheOriginalPreferenceUntilAProfileRepeats() throws Exception {
        int[] center = {64, 65, 62, 64, 62, 65, 66, 66, 65, 66, 64, 65, 64};
        int[] side = {64, 62, 58, 64, 64, 66, 75, 72, 60, 70, 64, 62, 64};
        var route = java.util.stream.IntStream.range(0, center.length)
                .mapToObj(x -> new BlockPos(x, center[x], 0)).toList();
        var sampler = sampler(column -> {
            int x = Math.clamp(column.getX(), 0, center.length - 1);
            return column.getZ() == 1 ? side[x] : center[x];
        });
        var result = RoadPathCalculator.projectSurfaceProfile(route, 3, 1, sampler);
        assertNotNull(result);
        assertEquals(63, result.get(2).getY(), "低侧只填五格");
        assertEquals(65, result.get(6).getY(), "高侧只挖十格");
    }

    @Test
    void detectsDeepShoulderBeforeConstructionEvenWhenTheCenterIsFlat() throws Exception {
        var center = new BlockPos(0, 70, 0);
        var segment = new RoadSegmentPlacement(center, List.of(center.north(), center, center.south()));
        var road = new RoadData(3, 0, List.of(), List.of(), List.of(segment), List.of(), List.of(70),
                RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
        for (int depth : List.of(10, 11)) {
            var scan = RoadPathCalculator.inspectConstructionContinuity(road, emptyLevel(),
                    cacheWith(column -> column.getZ() == 1 ? 70 + depth : 70), false);
            assertEquals(depth, scan.maxCutDepth());
            assertEquals(depth == 10, RoadPathCalculator.isBuildableContinuity(scan));
        }
    }

    static TerrainSamplingCache cacheWith(java.util.function.ToIntFunction<BlockPos> height) throws Exception {
        TerrainSamplingCache cache = new TerrainSamplingCache();
        Field samplerField = TerrainSamplingCache.class.getDeclaredField("accurateSampler");
        samplerField.setAccessible(true);
        samplerField.set(cache, sampler(height));
        return cache;
    }

    private static AccurateHeightSampler sampler(java.util.function.ToIntFunction<BlockPos> height) throws Exception {
        var backend = new AccurateHeightBackend() {
            @Override
            public Map<Long, AccurateHeightChunk> sampleChunks(Collection<Long> keys) {
                throw new AssertionError("连续性检查应按实际列采样");
            }

            @Override
            public Map<Long, AccurateHeightSample> samplePositions(Collection<BlockPos> positions) {
                Map<Long, AccurateHeightSample> result = new HashMap<>();
                for (BlockPos position : positions) {
                    int y = height.applyAsInt(position);
                    result.put(AccurateHeightSample.key(position.getX(), position.getZ()),
                            new AccurateHeightSample(y, y, y));
                }
                return result;
            }

            @Override
            public String backendName() {
                return "continuity-inspector-test";
            }
        };
        var constructor = AccurateHeightSampler.class.getDeclaredConstructor(
                ServerLevel.class, AccurateHeightBackend.class);
        constructor.setAccessible(true);
        return constructor.newInstance(null, backend);
    }

    static ServerLevel emptyLevel() throws Exception {
        Field unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        return (ServerLevel) ((sun.misc.Unsafe) unsafeField.get(null)).allocateInstance(ServerLevel.class);
    }
}
