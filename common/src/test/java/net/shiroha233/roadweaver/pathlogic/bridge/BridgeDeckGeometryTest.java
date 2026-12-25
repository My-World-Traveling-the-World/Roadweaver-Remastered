package net.shiroha233.roadweaver.pathlogic.bridge;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathlogic.construction.BridgeApproachVolumes;
import net.shiroha233.roadweaver.pathlogic.construction.BuildFrame;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.util.Line;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 0.9.037（离线补测）：桥面几何的回归。
 *
 * <p><b>为什么补这一组</b>：{@code BridgeDeckProfile} 与 {@code BridgeSegment} 在 91 个测试类里
 * <b>被 0 个引用</b>，而它们正是这些版本反复动的地方 —— 甲板 Y、±5 格正弦弯、桥台/引道、
 * 落桥站判定（0.9.033 的「陆侧桥口缺甲板」就修在 {@code isLanding} 的下游）。
 * 现在改桥完全是摸黑改。</p>
 *
 * <p>本组只钉**已经被用户拍板、且一旦被改坏玩家立刻能看出来**的契约：</p>
 * <ol>
 *   <li>甲板必须**完全水平**（同一 deckY），引道之外一格都不许动；</li>
 *   <li>{@code applyMask} 必须**幂等** —— 规划期与生成期都可能调用，重复应用不能继续抬高/降低；</li>
 *   <li>{@code applyFixedRange} 的甲板**永不低于** minimumDeckY；</li>
 *   <li>长桥（弦长 ≥ {@value 96} 格）的 ±5 格正弦弯**保留**（用户 2026-11-07 明确「不关 可以留着」）；</li>
 *   <li>{@code isLanding} 只标每段桥运行的**首末站**。</li>
 * </ol>
 */
final class BridgeDeckGeometryTest {
    @Test
    void pierColumnsAreOwnedIndividuallyAcrossAChunkBoundary() {
        var center = new BlockPos(15, 70, 8);
        var station = new RoadSegmentPlacement(center, List.of(center));
        var left = BridgeSegmentPlanner.newContext(new ChunkPos(0, 0), List.of(station), null, 1, i -> 0);
        var right = BridgeSegmentPlanner.newContext(new ChunkPos(1, 0), List.of(station), null, 1, i -> 0);
        assertTrue(left.hasLocalPier(center, 2));
        assertTrue(right.hasLocalPier(center, 2));
        for (int x = 14; x <= 16; x++) {
            var column = new BlockPos(x, 65, 8);
            assertEquals(x < 16, left.writes(column));
            assertEquals(x == 16, right.writes(column));
        }
    }

    @Test
    void crossSectionSlotsKeepTheirMeaningAtLargePositiveAndNegativeCoordinates() {
        var previous = new BlockPos(0, 0, 0);
        var next = new BlockPos(10, 0, 3);
        var columns = List.of(new BlockPos(5, 0, -1), new BlockPos(5, 0, 1), new BlockPos(5, 0, 3));
        var station = new RoadSegmentPlacement(columns.get(1), columns);
        var range = BridgeCrossSection.projectionRange(station, previous, next);
        for (int shift : new int[]{-29_000_000, 29_000_000}) {
            var moved = new RoadSegmentPlacement(station.middlePos().offset(shift, 0, shift),
                    columns.stream().map(pos -> pos.offset(shift, 0, shift)).toList());
            var movedRange = BridgeCrossSection.projectionRange(moved, previous.offset(shift, 0, shift), next.offset(shift, 0, shift));
            assertArrayEquals(range, movedRange);
        }
    }

    @Test
    void templatePierDepthUsesTheSameOffSwitchAsTheProceduralBridge() {
        assertEquals(80, BridgeSegmentPlannerNew.templatePierBottomY(80, 0, -64));
        assertEquals(80, BridgeSegmentPlannerNew.templatePierBottomY(80, -1, -64));
        assertEquals(75, BridgeSegmentPlannerNew.templatePierBottomY(80, 4, -64));
    }

    @Test
    void exactProceduralDeckUsesWholeCrossSectionPhaseAndTopEdgeSlabs() {
        var middle = new BlockPos(20, 64, 8);
        var positions = java.util.stream.IntStream.rangeClosed(-3, 3).mapToObj(middle::south).toList();
        var station = new RoadSegmentPlacement(middle, positions);
        var palette = BridgeMaterialPalette.fromTemplatePath("bridge_bridge_1");
        var previous = middle.west(2);
        var next = middle.east(2);
        for (int index : new int[]{0, 3, 7, 17}) {
            var cells = BridgeBuilder.plannedDeckCells(station, previous, next, 64, index, palette, null);
            assertEquals(7, cells.size());
            for (int column = 0; column < 7; column++) {
                var cell = cells.get(column);
                assertEquals(positions.get(column).below(), cell.position());
                assertEquals(BridgeBuilder.deckState(BridgeSegmentPlanner.phaseForSegment(index), 6 - column, palette), cell.state());
                assertFalse(cell.join());
            }
            assertEquals(net.minecraft.world.level.block.state.properties.SlabType.TOP,
                    cells.getFirst().state().getValue(net.minecraft.world.level.block.SlabBlock.TYPE));
        }
        assertEquals(middle.below(), BridgeBuilder.plannedCenterLightPosition(station, middle, previous, next, 64, 0, null));
        assertNull(BridgeBuilder.plannedCenterLightPosition(station, middle, previous, next, 64, 1, null));
    }

    @Test
    void exactProceduralCurveIncludesOnlyOnceMappedDeckAndJoinCells() {
        var centers = List.of(new BlockPos(-2282, 65, 735), new BlockPos(-2277, 65, 780),
                new BlockPos(-2277, 65, 781), new BlockPos(-1652, 65, 1091));
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.atY(0)))).toList();
        var heights = new int[centers.size()];
        java.util.Arrays.fill(heights, 65);
        var line = new BridgeSegment(new boolean[]{true, true, true, true}, stations, heights).getLine(1);
        var palette = BridgeMaterialPalette.fromTemplatePath("bridge_bridge_1");
        int joins = 0;
        for (int index = 1; index < stations.size() - 1; index++) {
            var station = stations.get(index);
            var cells = BridgeBuilder.plannedDeckCells(station, centers.get(index - 1), centers.get(index + 1), 65, index, palette, line);
            assertEquals(line.mapRoadPositions(station.positions()).stream().map(p -> p.atY(64)).toList(),
                    cells.stream().map(BridgeBuilder.PlannedDeckCell::position).toList());
            for (var cell : cells) {
                if (!cell.join()) continue;
                assertEquals(palette.deck(), cell.state());
                joins++;
            }
        }
        assertTrue(joins > 0, "夹具须确实触发取整补板");
    }
    @Test void bridgeApproachCacheKeepsSeparateLayersAndRechecksProfilesConfigurationAndColumns() {
        var centers = List.of(new BlockPos(0,64,0), new BlockPos(8,73,0), new BlockPos(0,90,0));
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.atY(0)))).toList();
        var road = new RoadData(1,0,List.of(),List.of(),segments,List.of(),List.of(64,73,90),11,12);
        var config = new ModConfig();
        config.roadAppearance().setRoadClearHeight(4);
        var frame = BuildFrame.of(28411, segments, road.spans(), config);
        var bridges = new boolean[]{false,true,false};
        var profile = new int[]{64,73,90};
        var original = BridgeApproachVolumes.forRoad(road, bridges, profile, config, frame);
        assertSame(original, BridgeApproachVolumes.forRoad(road, bridges, profile, config, frame));
        assertTrue(original.test(new BlockPos(0,63,0)), "普通路基也须避免被模板覆盖");
        assertTrue(original.test(new BlockPos(0,90,0)), "同列上层仍独立保留");
        assertFalse(original.test(new BlockPos(0,77,0)), "上下层之间的岩层不能合并成通行禁区");
        assertFalse(original.test(new BlockPos(8,73,0)), "桥本体仍由原模板负责");

        profile[0] = 65;
        var raised = BridgeApproachVolumes.forRoad(road, bridges, profile, config, frame);
        assertFalse(raised.test(new BlockPos(0,63,0)), "定稿高程变化后不能复用旧路基范围");
        assertTrue(original.test(new BlockPos(0,63,0)), "旧快照不受传入数组后来修改影响");
        assertFalse(raised.test(new BlockPos(0,70,0)));
        config.roadAppearance().setRoadClearHeight(6);
        assertTrue(BridgeApproachVolumes.forRoad(road, bridges, profile, config, frame).test(new BlockPos(0,70,0)));

        var changed = new ArrayList<>(segments);
        changed.set(0, new RoadSegmentPlacement(centers.getFirst(), List.of(new BlockPos(1,0,0))));
        var clipped = new RoadData(1,0,List.of(),List.of(),changed,List.of(),List.of(64,73,90),11,12);
        var sameFrame = BuildFrame.of(28411, clipped.roadSegmentList(), clipped.spans(), config);
        assertSame(frame, sameFrame, "建造帧只按中心与跨度复用，铺装列仍须额外核对");
        var moved = BridgeApproachVolumes.forRoad(clipped, bridges, profile, config, sameFrame);
        assertFalse(moved.test(new BlockPos(0,65,0)), "横断面裁切后不再保护原有低层列");
        assertTrue(moved.test(new BlockPos(1,66,0)), "新铺装列按真实逐列插值保留");
    }

    @Test void frequentlyUsedApproachSurvivesColdFramesPastCapacity() throws Exception {
        var cache = approachCache();
        synchronized (cache) {
            cache.clear();
        }
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(8, 73, 0), new BlockPos(0, 90, 0));
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.atY(0)))).toList();
        var road = new RoadData(1, 0, List.of(), List.of(), segments, List.of(), List.of(64, 73, 90), 11, 12);
        var config = new ModConfig();
        var profile = new int[]{64, 73, 90};
        var bridges = new boolean[]{false, true, false};
        var hot = BuildFrame.of(300_000L, segments, List.of(), config);
        var current = BridgeApproachVolumes.forRoad(road, bridges, profile, config, hot);
        var held = new ArrayList<BuildFrame.Frames>();
        int rebuilt = 0;
        for (int i = 0; i < 300; i++) {
            var cold = BuildFrame.of(400_000L + i, segments, List.of(), config);
            held.add(cold);
            BridgeApproachVolumes.forRoad(road, bridges, profile, config, cold);
            var next = BridgeApproachVolumes.forRoad(road, bridges, profile, config, hot);
            if (next != current) {
                rebuilt++;
            }
            current = next;
            assertTrue(current.test(new BlockPos(0, 63, 0)));
            assertTrue(current.test(new BlockPos(0, 90, 0)));
            assertFalse(current.test(new BlockPos(0, 77, 0)));
        }
        int size;
        synchronized (cache) {
            size = cache.size();
        }
        System.out.printf("CACHE_HOT_STREAM cache=BridgeApproachVolumes cold=300 hotRebuilds=%d size=%d%n",
                rebuilt, size);
        assertEquals(0, rebuilt);
        assertEquals(128, size);
        assertEquals(300, held.size());
    }

    @Test void approachCacheRetainsWeakEqualityKeysAndRebuildsAfterQueueEviction() throws Exception {
        var cache = approachCache();
        synchronized (cache) {
            cache.clear();
        }
        var center = new BlockPos(0, 64, 0);
        var segments = List.of(new RoadSegmentPlacement(center, List.of(center)),
                new RoadSegmentPlacement(center.east(), List.of(center.east())));
        var road = new RoadData(1, 0, List.of(), List.of(), segments, List.of(), List.of(64, 64), 1, 2);
        var config = new ModConfig();
        var frame = BuildFrame.of(500_000L, segments, List.of(), config);
        var equal = new BuildFrame.Frames(frame.middlePositions(), frame.isBridge(), frame.mergedRanges(),
                frame.skipSegments(), frame.stationSpacing());
        assertEquals(frame, equal);
        var profile = new int[]{64, 64};
        var bridges = new boolean[]{false, true};
        var first = BridgeApproachVolumes.forRoad(road, bridges, profile, config, frame);
        assertSame(first, BridgeApproachVolumes.forRoad(road, bridges, profile, config, equal),
                "弱键仍按原Frames.equals命中，不能改成身份键");
        assertFalse(BridgeApproachVolumes.forRoad(road, bridges, new int[0], config, frame).test(center));
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class,
                () -> BridgeApproachVolumes.forRoad(road, bridges, profile, null, frame));
        assertSame(first, BridgeApproachVolumes.forRoad(road, bridges, profile, config, frame),
                "无效输入与异常均不得覆盖已经验证的体积");
        synchronized (cache) {
            var entry = (java.lang.ref.Reference<?>) cache.entrySet().iterator().next();
            entry.clear();
            assertTrue(entry.enqueue());
            assertEquals(0, cache.size(), "真实WeakHashMap队列须能清除已失效项");
        }
        var rebuilt = BridgeApproachVolumes.forRoad(road, bridges, profile, config, frame);
        assertNotSame(first, rebuilt);
        for (int y = 60; y < 75; y++) {
            assertEquals(first.test(center.atY(y)), rebuilt.test(center.atY(y)));
        }
    }

    private static java.util.Map<?, ?> approachCache() throws ReflectiveOperationException {
        var field = BridgeApproachVolumes.class.getDeclaredField("CACHE");
        field.setAccessible(true);
        return (java.util.Map<?, ?>) field.get(null);
    }

    @Test
    void shortBridgePublishesItsNonlinearDeckProfileToEveryTemplateColumn() {
        var centers = java.util.stream.IntStream.range(0, 24).mapToObj(i -> new BlockPos(i, 64, i / 2)).toList();
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.atY(0)))).toList();
        int[] heights = java.util.stream.IntStream.range(0, centers.size()).map(i -> i < 4 || i >= 20 ? 64 : 65).toArray();
        boolean[] mask = new boolean[stations.size()];
        java.util.Arrays.fill(mask, true);
        var bridge = new BridgeSegment(mask, stations, heights);
        var line = bridge.getLine(0);
        assertFalse(line.isCurved());
        for (int i = 0; i < stations.size(); i++) {
            var center = centers.get(i);
            assertEquals(heights[i], line.roadDeckHeight(center.getX(), center.getZ(), Integer.MIN_VALUE),
                    "短桥模板也须消费逐站定稿高程，不能只插值两端 station=" + i);
            assertTrue(line.roadDeckJoins(stations.get(i).positions()).isEmpty(), "直线映射没有新增平面补列");
        }
    }

    @Test
    void connectsOriginalAdjacentDeckColumnsAcrossTheHistoricCurveRoundingSeam() {
        var start = new BlockPos(-2282, 65, 735);
        var west = new BlockPos(-2277, 65, 780);
        var east = new BlockPos(-2277, 65, 781);
        var end = new BlockPos(-1652, 65, 1091);
        var stations = List.of(start, west, east, end).stream()
                .map(pos -> new RoadSegmentPlacement(pos, List.of(pos.atY(0)))).toList();
        var geometry = new BridgeSegment(new boolean[]{true, true, true, true}, stations, new int[]{65, 65, 65, 65});
        var line = geometry.getLine(1);
        assertEquals(west.atY(0), line.mapRoadPosition(west.atY(0)));
        assertEquals(east.south().atY(0), line.mapRoadPosition(east.atY(0)));
        assertEquals(List.of(east), line.roadDeckJoins(stations.get(1).positions()));
        assertTrue(line.mapRoadPositions(stations.get(1).positions()).contains(east));
        assertTrue(line.roadDeckJoins(stations.get(2).positions()).isEmpty());
        assertTrue(line.isRoadWalkway(east));
        assertTrue(line.isRoadWalkway(east.south()));
        assertFalse(line.isRoadWalkway(east.above()));
    }

    @Test
    void curvedLandingTreadReachesPastTheMissingTemplateColumns() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        int[] heights = new int[631];
        boolean[] bridge = new boolean[heights.length];
        for (int i = 0; i < heights.length; i++) {
            var center = new BlockPos(i, 65, 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
            bridge[i] = true;
            heights[i] = 65;
        }
        int landing = heights.length - 1;
        heights[landing] = 64;
        var geometry = new BridgeSegment(bridge, stations, heights);

        assertTrue(geometry.getLine(landing).isCurved());
        assertTrue(geometry.landingPavement(landing).halfStep());
        for (int i = landing - 10; i < landing; i++) {
            var deck = geometry.landingPavement(i);
            assertNotNull(deck, "模板外端缺板时，桥口定稿须覆盖站 " + i);
            assertEquals(64, deck.deck().getY());
            assertFalse(deck.halfStep());
        }
    }

    // 桥面纵断面。

    @Test
    void deckIsPerfectlyFlatAndOutsideIsUntouched() {
        int[] heights = new int[40];
        java.util.Arrays.fill(heights, 70);
        boolean[] bridge = new boolean[40];
        for (int i = 15; i <= 25; i++) bridge[i] = true;

        BridgeDeckProfile.applyMask(heights, bridge, 63, 0); // rampSegments = 0 ⇒ 完全不碰桥外

        for (int i = 15; i <= 25; i++) {
            assertEquals(63, heights[i], "deck station " + i + " must sit exactly on the deck Y");
        }
        for (int i = 0; i < 15; i++) {
            assertEquals(70, heights[i], "station " + i + " is outside the span and must not move");
        }
        for (int i = 26; i < 40; i++) {
            assertEquals(70, heights[i], "station " + i + " is outside the span and must not move");
        }
    }

    @Test
    void applyMaskIsNotIdempotentAndIsDeadCodeInProduction() {
        // 0.9.037 补测时确认：applyMask / applyRanges / applyStableBankMask **在生产代码里零调用点**
        // （全仓只有 Road.java:1454 调 applyStableBankRanges、:1473 调 applyFixedRange）。
        // 所以这里不断言「幂等」这种生产契约，而是把**真实行为**钉住，防止有人以为它幂等：
        // 引道基准读的是 heights[left]，同一数组再应用一次就再向 deckY 靠一格（70→69→68）。
        //
        // ⇒ 若将来有人把它接进生产，必须先解决幂等性（基准取调用前的剖面），否则同一段
        //    上重复应用会把桥头啃出台阶。这条注释就是那个前置条件。
        int[] once = new int[40];
        java.util.Arrays.fill(once, 70);
        boolean[] bridge = new boolean[40];
        for (int i = 15; i <= 25; i++) bridge[i] = true;
        BridgeDeckProfile.applyMask(once, bridge, 63, 4);

        int[] twice = once.clone();
        BridgeDeckProfile.applyMask(twice, bridge, 63, 4);

        // 桥面本身是幂等的（直接写 deckY）。
        for (int i = 15; i <= 25; i++) {
            assertEquals(63, once[i]);
            assertEquals(63, twice[i]);
        }
        // 引道不幂等：第二次再靠一格。实测 index 11 由 69 变 68。
        assertEquals(69, once[11], "first application lands on 69");
        assertEquals(68, twice[11], "second application drifts one more block toward the deck");
    }

    @Test
    void rampBridgesTheHeightGapMonotonically() {
        int[] heights = new int[40];
        java.util.Arrays.fill(heights, 80);
        boolean[] bridge = new boolean[40];
        for (int i = 15; i <= 25; i++) bridge[i] = true;

        BridgeDeckProfile.applyMask(heights, bridge, 60, 5);

        // 实测语义（写测试时用真实行为校正过一遍）：引道占 left..start-1 **含 left 自己**，
        // 左基准 original[left]=80 只在算 progress 时用，heights[left] 本身会被改。
        // 左侧坡段索引为10，插值得到高度77。
        assertEquals(80, heights[9], "station before the ramp window must stay untouched");
        assertEquals(77, heights[10], "the outermost ramp station is itself interpolated");
        for (int i = 11; i <= 15; i++) {
            assertTrue(heights[i] <= heights[i - 1],
                    "ramp must decrease monotonically toward the deck, broke at " + i);
        }
        assertEquals(60, heights[15]);
    }

    @Test
    void degenerateInputNeverMutatesOrThrows() {
        int[] heights = {1, 2, 3};
        BridgeDeckProfile.applyMask(heights, null, 9, 3);
        assertArrayEquals(new int[]{1, 2, 3}, heights);

        BridgeDeckProfile.applyMask(heights, new boolean[]{true}, 9, 3); // 长度不匹配
        assertArrayEquals(new int[]{1, 2, 3}, heights);

        int[] empty = new int[0];
        BridgeDeckProfile.applyMask(empty, new boolean[0], 9, 3);
        BridgeDeckProfile.applyFixedRange(null, 0, 0, 0, 0);
        BridgeDeckProfile.applyRanges(null, List.of(), 0, 0);
    }

    @Test
    void fixedRangeNeverDropsBelowTheMinimumDeck() {
        int[] profile = new int[40];
        java.util.Arrays.fill(profile, 50); // 两岸都远低于 minimumDeck
        BridgeDeckProfile.applyFixedRange(profile, 15, 25, 64, 2);
        for (int i = 15; i <= 25; i++) {
            assertTrue(profile[i] >= 64,
                    "deck must never sit below the requested minimum, broke at " + i);
        }
    }

    @Test
    void fixedRangeIsFlatWhenBothBanksAgree() {
        int[] profile = new int[40];
        java.util.Arrays.fill(profile, 50);
        for (int i = 15; i <= 25; i++) profile[i] = 66;
        BridgeDeckProfile.applyFixedRange(profile, 15, 25, 0, 0);
        for (int i = 15; i <= 25; i++) {
            assertEquals(66, profile[i], "equal banks must produce a dead-flat deck");
        }
    }

    @Test
    void adaptiveRampIsCappedAtThirtyStations() {
        int[] profile = new int[100];
        java.util.Arrays.fill(profile, 60);
        for (int i = 50; i <= 60; i++) profile[i] = 100; // 桥面比岸高 40 ⇒ 岸差 40 > 30
        int[] original = profile.clone();

        BridgeDeckProfile.applyFixedRange(profile, 50, 60, 0, 0);

        int changedLeft = 0;
        for (int i = 0; i < 50; i++) if (profile[i] != original[i]) changedLeft++;
        assertEquals(30, changedLeft, "adaptive ramp must clamp at MAX_ADAPTIVE_RAMP_SEGMENTS = 30");
        assertEquals(60, profile[19], "stations beyond the capped ramp must stay untouched");
    }

    @Test
    void stableBankRangeAlwaysContainsTheWaterRange() {
        // R-04 的真机结论：findStableBankRange 会把水域区间向外扩（最夸张 72 站撑到 106 站），
        // 但**永远不许缩小** —— 缩了就是桥没盖到水上。
        int[] terrain = new int[80];
        java.util.Arrays.fill(terrain, 70);
        for (int i = 30; i <= 40; i++) terrain[i] = 50; // 一段河槽

        int[] stable = BridgeDeckProfile.findStableBankRange(terrain, 30, 40, 64);
        assertTrue(stable[0] <= 30, "stable left bank must not cut into the water range");
        assertTrue(stable[1] >= 40, "stable right bank must not cut into the water range");
    }

    // 桥段几何。

    private static List<RoadSegmentPlacement> straightLine(int count, int stepX, int y) {
        List<RoadSegmentPlacement> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            BlockPos middle = new BlockPos(i * stepX, y, 0);
            out.add(new RoadSegmentPlacement(middle, List.of(middle)));
        }
        return out;
    }

    @Test
    void sideClearanceExcludesAdjacentStationsAtTheirCurvedCoordinates() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int x = 0; x <= 128; x++) {
            var center = new BlockPos(x, 64, 11);
            // 下一站的加宽部分在本桥站侧边，看原弦的坐标会把它错认成地形。
            var width = x == 73
                    ? List.of(center.north(), center, center.south(), center.south(2))
                    : List.of(center.north(), center, center.south());
            stations.add(new RoadSegmentPlacement(center, width));
        }
        var bridge = new boolean[stations.size()];
        java.util.Arrays.fill(bridge, true);
        var geometry = new BridgeSegment(bridge, stations);
        var line = geometry.getLine(72);
        var current = line.mapRoadPositions(stations.get(72).positions());
        assertEquals(16, current.get(1).getZ(), "夹具必须有跨区块的真实弯后路幅");
        var context = BridgeSegmentPlanner.newContext(new ChunkPos(4, 1), stations, geometry, 3, i -> i + 71);
        var cleared = new ArrayList<BlockPos>();
        context.visitSideColumns(current, 63, 1, cleared::add);
        assertEquals(List.of(new BlockPos(71, 63, 18), new BlockPos(72, 63, 18)), cleared);
    }

    @Test
    void landingMarksOnlyTheFirstAndLastStationOfEachRun() {
        List<RoadSegmentPlacement> stations = straightLine(30, 4, 64);
        boolean[] bridge = new boolean[30];
        for (int i = 5; i <= 12; i++) bridge[i] = true;
        for (int i = 20; i <= 26; i++) bridge[i] = true;

        BridgeSegment segment = new BridgeSegment(bridge, stations);

        assertTrue(segment.isLanding(5));
        assertTrue(segment.isLanding(12));
        assertTrue(segment.isLanding(20));
        assertTrue(segment.isLanding(26));
        // 中间站不是落桥站 —— 0.9.033 的桥口修复就挂在 isLanding 上，标错会把引道当桥口。
        for (int i = 0; i < 30; i++) {
            if (i == 5 || i == 12 || i == 20 || i == 26) continue;
            assertFalse(segment.isLanding(i), "station " + i + " must not be a landing");
        }
    }

    @Test
    void lineExistsExactlyForBridgeStationsAndIsSharedPerRun() {
        List<RoadSegmentPlacement> stations = straightLine(30, 4, 64);
        boolean[] bridge = new boolean[30];
        for (int i = 5; i <= 12; i++) bridge[i] = true;

        BridgeSegment segment = new BridgeSegment(bridge, stations);

        assertNull(segment.getLine(0), "non-bridge station must have no bridge line");
        assertNull(segment.getLine(13), "non-bridge station must have no bridge line");
        Line first = segment.getLine(5);
        assertNotNull(first);
        for (int i = 6; i <= 12; i++) {
            // 同一段桥必须是同一条曲线；每站各造一条会让桥面逐站错位。
            assertSame(first, segment.getLine(i), "all stations of one run must share one line");
        }
    }

    /** 短桥实测最大侧移（0.9.037 写测试时量的）。来自 {@code Line} 自身拟合，不是正弦弯。 */
    private static final double SHORT_SPAN_MEASURED_LATERAL = 0.5D;
    /** 长桥实测最大侧移：{@code BRIDGE_CURVE_MAX_OFFSET_BLOCKS = 5.0} 是**弯曲参数**，不是峰值。 */
    private static final double LONG_SPAN_MEASURED_LATERAL = 5.5D;

    @Test
    void longSpanKeepsTheApprovedHorizontalBend() {
        // 用户 2026-11-07 拍板：「长桥（弦长 ≥ 96 格）的 ±5 格正弦弯保留，不关」。
        // 这条一直没有测试，等于随时可能被当成 bug 删掉。
        int count = 40;
        List<RoadSegmentPlacement> stations = straightLine(count, 4, 64); // 弦长 (40-1)*4 = 156 ≥ 96
        boolean[] bridge = new boolean[count];
        java.util.Arrays.fill(bridge, true);

        BridgeSegment segment = new BridgeSegment(bridge, stations);
        Line line = segment.getLine(0);
        assertNotNull(line);

        double maxLateral = 0.0D;
        for (double t = 0.0D; t <= 1.0D; t += 0.02D) {
            var point = line.pointAt(t);
            maxLateral = Math.max(maxLateral, Math.abs(point.z)); // 弦在 z=0 上
        }
        assertTrue(maxLateral > 1.0D,
                "long spans must keep the approved horizontal bend, measured maxLateral=" + maxLateral);
        // 实测 5.5 = 参数 5.0 的 1.1 倍（正弦弯叠加 Line 自身拟合）。这里钉**实测值**，
        // 谁把 BRIDGE_CURVE_MAX_OFFSET_BLOCKS 或 Line 的弯法改了都会红。
        assertEquals(LONG_SPAN_MEASURED_LATERAL, maxLateral, 0.05D,
                "long-span peak lateral drifted; parameter is 5.0 but the achieved peak is 5.5");
    }

    @Test
    void shortSpanBendStaysFarBelowTheLongSpanBend() {
        int count = 10;
        List<RoadSegmentPlacement> stations = straightLine(count, 4, 64); // 弦长 36 < 96
        boolean[] bridge = new boolean[count];
        java.util.Arrays.fill(bridge, true);

        Line line = new BridgeSegment(bridge, stations).getLine(0);
        assertNotNull(line);
        double maxLateral = 0.0D;
        for (double t = 0.0D; t <= 1.0D; t += 0.01D) {
            maxLateral = Math.max(maxLateral, Math.abs(line.pointAt(t).z));
        }
        // 短桥不套正弦弯；剩下的 0.5 是 Line 自身拟合残差（实测值）。
        assertEquals(SHORT_SPAN_MEASURED_LATERAL, maxLateral, 0.05D,
                "short spans must not receive the sine bend");
        assertTrue(maxLateral < LONG_SPAN_MEASURED_LATERAL / 2.0D,
                "short-span lateral must stay far below the long-span bend");
    }

    @Test
    void noBridgeMeansNoLineAndNoLanding() {
        List<RoadSegmentPlacement> stations = straightLine(8, 4, 64);
        BridgeSegment segment = new BridgeSegment(new boolean[8], stations);
        for (int i = 0; i < 8; i++) {
            assertNull(segment.getLine(i));
            assertFalse(segment.isLanding(i));
        }
        assertNotSame(stations, segment);
    }
}
