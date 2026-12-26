package net.shiroha233.roadweaver.pathfinding;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.ProfileConflict;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.sub.PlanningConfig.TerrainProfileMode;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.grade.SurfaceGradeLimits;
import net.shiroha233.roadweaver.pathlogic.tunnel.PlannedSectionBuilder;
import net.shiroha233.roadweaver.pathlogic.tunnel.RoadTunnelBuilder;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.AbstractList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static net.shiroha233.roadweaver.pathfinding.SampledTunnelReplay.offlineSampler;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 管线级证据：相同山体和剖面，缓坡按默认策略保留地表，显式隧道优先仍能出洞；
 * 山体突起单独不足以证明地表不可行。
 *
 * <p>离线可跑：{@code level == null}、{@code cache == null} 时提取器退回
 * {@code center.getY()} 当中心站地形高度（见 {@code centerTerrainHeights}），因此只要把
 * {@code middlePos.y} 填成**地形高度**、{@code targetY} 填成**规划路面高度**，就能复现真机的判据输入。
 * 中心列夹具只验证纵向包络；路肩、洞壳和湿列用例另传完整横断面样本。</p>
 */
class TunnelPipelineIntegrationTest {

    @Test
    void tunnelRunConfigurationAppliesToBothExtractorsAndKeepsMandatoryShortBores() {
        var centers = java.util.stream.IntStream.range(0, 9)
                .mapToObj(i -> new BlockPos(i, i >= 2 && i <= 5 ? 72 : 64, 0)).toList();
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var profile = java.util.Collections.nCopies(centers.size(), 64);
        for (int minimum : new int[]{3, 6}) {
            var footprint = new TunnelFootprintSampler(stations, centers, profile, Map.of(), null,
                    new SurfaceGradeLimits(10, 2, 10, 2, 7, minimum));
            var envelope = new ArrayList<RoadSpan>();
            footprint.appendTunnelWithSurfaceMouths(envelope, new boolean[centers.size()], 2, 5);
            assertEquals(minimum == 3, hasTunnel(envelope));
            var lowProfile = new ArrayList<RoadSpan>();
            footprint.appendLowProfileTunnels(lowProfile, new boolean[centers.size()],
                    centers.stream().mapToInt(BlockPos::getY).toArray());
            assertEquals(minimum == 3, hasTunnel(lowProfile));
        }
        var terrain = centers.stream().mapToInt(p -> 64).toArray();
        terrain[4] = 75;
        var mandatory = new TunnelFootprintSampler(stations, centers, profile, Map.of(), null,
                new SurfaceGradeLimits(10, 2, 10, 2, 7, 6));
        var shortBore = new ArrayList<RoadSpan>();
        mandatory.appendLowProfileTunnels(shortBore, new boolean[centers.size()], terrain);
        assertTrue(hasTunnel(shortBore), "单站深挖十一格仍须保留隧道与接坡候选");
    }

    @Test
    void crossingMaskBuildsOneIndexForEverySpanAndKeepsCodecLayers() {
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0),
                new BlockPos(3, 64, 0), new BlockPos(4, 64, 0), new BlockPos(4, 68, 1), new BlockPos(4, 72, 2),
                new BlockPos(4, 76, 3), new BlockPos(4, 80, 4), new BlockPos(3, 80, 4), new BlockPos(2, 80, 4),
                new BlockPos(2, 80, 3), new BlockPos(2, 80, 2), new BlockPos(2, 80, 1), new BlockPos(2, 80, 0));
        var spans = List.of(new RoadSpan(centers.get(0), centers.get(4), SpanType.BRIDGE),
                new RoadSpan(centers.get(6), centers.get(8), SpanType.ROAD_CROSSING),
                new RoadSpan(centers.get(10), centers.get(14), SpanType.CULVERT));
        var counted = new CountedCenters(centers);
        var mask = PathSpanExtractor.crossingMask(spans, counted);
        assertEquals(centers.size(), counted.reads, "多跨度一轮只读取一遍中心来建立索引");
        for (int i = 0; i < mask.length; i++) {
            assertEquals(i != 5 && i != 9, mask[i], "站=" + i);
        }

        var placements = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.atY(0)))).toList();
        var road = new RoadData(5, 0, List.of(), List.of(), placements, spans,
                centers.stream().map(BlockPos::getY).toList(), 17, 42);
        var encoded = RoadData.CODEC.encodeStart(net.minecraft.nbt.NbtOps.INSTANCE, road).getOrThrow();
        var reopened = RoadData.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE, encoded).getOrThrow();
        assertEquals(road, reopened);
        var reopenedCenters = new CountedCenters(reopened.roadSegmentList().stream()
                .map(RoadSegmentPlacement::middlePos).toList());
        assertArrayEquals(mask, PathSpanExtractor.crossingMask(reopened.spans(), reopenedCenters));
        assertEquals(centers.size(), reopenedCenters.reads);

        var unused = new CountedCenters(centers);
        PathSpanExtractor.crossingMask(List.of(new RoadSpan(centers.get(0), centers.get(4), SpanType.TUNNEL)), unused);
        assertEquals(0, unused.reads, "没有物理跨越时不建立未使用的整路索引");
    }

    @Test
    void singleWetStationSurvivesExtractionAndClippingOnEitherSideOfABridge() {
        var centers = java.util.stream.IntStream.range(0, 7).mapToObj(i -> new BlockPos(i, 64, i)).toList();
        var isolated = new ArrayList<RoadSpan>();
        PathSpanExtractor.appendNormalizedWaterSpan(isolated, centers, 2, 2, SpanType.ROAD_CROSSING);
        assertEquals(List.of(new RoadSpan(centers.get(2), centers.get(2), SpanType.ROAD_CROSSING)), isolated);
        for (boolean bridgeFirst : List.of(false, true)) {
            var spans = new ArrayList<RoadSpan>();
            if (bridgeFirst) PathSpanExtractor.appendNormalizedWaterSpan(spans, centers, 2, 4, SpanType.BRIDGE);
            PathSpanExtractor.appendNormalizedWaterSpan(spans, centers, 1, 5, SpanType.ROAD_CROSSING);
            if (!bridgeFirst) PathSpanExtractor.appendNormalizedWaterSpan(spans, centers, 2, 4, SpanType.BRIDGE);
            assertEquals(3, spans.size());
            assertArrayEquals(new boolean[]{false, true, true, true, true, true, false},
                    PathSpanExtractor.crossingMask(spans, centers));
            var masks = net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks.build(centers,
                    new net.shiroha233.roadweaver.core.model.RoadData(3, 0, List.of(), List.of(),
                            centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList(),
                            spans, centers.stream().map(BlockPos::getY).toList(), 0, 1), 0);
            assertArrayEquals(new boolean[]{false, true, false, false, false, true, false}, masks.directCrossing());
        }
    }

    @Test
    void waterSpanAppendBuildsAnIndexOnlyWhenOldOppositeSpansNeedResolution() {
        var centers = java.util.stream.IntStream.range(0, 20).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        for (var type : List.of(SpanType.BRIDGE, SpanType.ROAD_CROSSING)) {
            var counted = new CountedCenters(centers);
            var spans = new ArrayList<>(List.of(new RoadSpan(centers.get(10), centers.get(14), SpanType.TUNNEL)));
            PathSpanExtractor.appendNormalizedWaterSpan(spans, counted, 0, 3, type);
            assertEquals(2, counted.reads, "没有待裁剪的旧跨越时只取新跨度两端 " + type);
            assertEquals(new RoadSpan(centers.get(0), centers.get(3), type), spans.getLast());

            var opposite = type == SpanType.BRIDGE ? SpanType.ROAD_CROSSING : SpanType.BRIDGE;
            counted = new CountedCenters(centers);
            spans = new ArrayList<>(List.of(new RoadSpan(centers.get(10), centers.get(12), opposite),
                    new RoadSpan(centers.get(14), centers.get(16), opposite)));
            PathSpanExtractor.appendNormalizedWaterSpan(spans, counted, 0, 3, type);
            assertEquals(centers.size() + 2, counted.reads, "多个旧跨度解析共用一份索引 " + type);
        }
    }

    @Test
    void sharedCrossingIndexRetainsDriftFallbackAndRejectsUnresolvedHintDuplicates() {
        var centers = List.of(new BlockPos(0, 64, 0), new BlockPos(1, 64, 0), new BlockPos(2, 64, 0));
        var drifted = new RoadSpan(new BlockPos(0, 60, 0), new BlockPos(2, 60, 0), SpanType.CULVERT);
        assertArrayEquals(new boolean[]{true, true, true}, PathSpanExtractor.crossingMask(List.of(drifted), centers),
                "共享索引仍保留原有同列漂移回退");
        var duplicate = List.of(new BlockPos(0, 150, 0), new BlockPos(1, 150, 0), new BlockPos(0, 150, 0));
        var ambiguous = new RoadSpan(duplicate.get(1), new BlockPos(0, 150, 0), SpanType.BRIDGE);
        assertThrows(ProfileConflict.Rejected.class, () -> PathSpanExtractor.crossingMask(List.of(ambiguous), duplicate),
                "共享索引不能让失去原引用的重复提示端点静默落到第一条路腿");
    }

    private static final class CountedCenters extends AbstractList<BlockPos> {
        private final List<BlockPos> values;
        private int reads;

        private CountedCenters(List<BlockPos> values) {
            this.values = values;
        }

        @Override
        public BlockPos get(int index) {
            reads++;
            return values.get(index);
        }

        @Override
        public int size() {
            return values.size();
        }
    }

    @Test void insertedHintDuplicatesKeepTheFutureWaterSpanInItsOwnStationRange() {
        var original=List.of(new BlockPos(0,150,0),new BlockPos(4,150,0),new BlockPos(4,150,4),
                new BlockPos(2,150,4),new BlockPos(2,150,0));
        var centers=net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.densifyStationGaps(original,1);
        var bridge=new RoadSpan(original.get(3),original.get(4),SpanType.BRIDGE);
        var mask=PathSpanExtractor.crossingMask(List.of(bridge),centers);
        for(int station=0;station<mask.length;station++) assertEquals(station>=10,mask[station],"站="+station);
        var spans=new ArrayList<>(List.of(bridge));
        PathSpanExtractor.appendNormalizedWaterSpan(spans,centers,0,3,SpanType.ROAD_CROSSING);
        var crossing=spans.stream().filter(s->s.type()==SpanType.ROAD_CROSSING).findFirst().orElseThrow();
        assertEquals(centers.get(3),crossing.end(),"高层桥的末端不能误绑低层新站并裁掉早段跨越");
    }

    private static final int STATIONS = 71;
    private static final int BASE = 64;

    @Test
    void aLowProfileThroughAWideFlatMountainAddsPhysicalTunnelCoreWithoutProminence() {
        int[] terrain = new int[STATIONS];
        java.util.Arrays.fill(terrain, BASE + 32);
        var stations = segments(terrain);
        var low = new ArrayList<>(java.util.Collections.nCopies(STATIONS, BASE + 32));
        for (int i = 20; i <= 50; i++) low.set(i, BASE);
        assertTrue(java.util.Arrays.stream(TunnelEnvelopeCriterion.prominence(terrain,
                TunnelEnvelopeCriterion.ENVELOPE_HALF_WINDOW_STATIONS,
                TunnelEnvelopeCriterion.ENVELOPE_QUANTILE)).allMatch(value -> value < TunnelEnvelopeCriterion.MIN_PROMINENCE_BLOCKS));
        assertTrue(refineInMode(stations, low, TerrainProfileMode.AUTO).stream()
                .anyMatch(span -> span.type() == SpanType.TUNNEL && span.start().getX() <= 20 * 8
                        && span.end().getX() >= 50 * 8), "宽平山没有独立包络突起，真实低位剖面仍能提供覆土洞身");
        assertFalse(refineInMode(stations, surfaceProfile(terrain), TerrainProfileMode.AUTO).stream()
                .anyMatch(span -> span.type() == SpanType.TUNNEL), "贴地路线不能因整片山地较高就被封成隧道");
        for (int i = 0; i < low.size(); i++) low.set(i, terrain[i]);
        low.set(35, terrain[35] - 10);
        assertFalse(refineInMode(stations, low, TerrainProfileMode.AUTO).stream()
                .anyMatch(span -> span.type() == SpanType.TUNNEL), "单站挖深十格仍可明挖");
    }

    @Test
    void shortDeepCutsUseSampledCenterAndKeepBothMouthsOnTheLevelProfile() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < 9; i++) {
            var center = new BlockPos(i, BASE, 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        var profile = java.util.Collections.nCopies(stations.size(), BASE);
        var sampler = offlineSampler();
        var columns = tunnelColumns(stations, profile);
        columns.replaceAll((key, value) -> drySample(BASE));
        long ridge = AccurateHeightSample.key(4, 0);
        columns.put(ridge, drySample(BASE + 10));
        assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                List.of(), stations, profile, columns, sampler, false)));
        for (int count = 1; count <= 2; count++) {
            for (int z = -2; z <= 2; z++) columns.put(AccurateHeightSample.key(3 + count, z), drySample(BASE + 11));
            var spans = LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                    List.of(), stations, profile, columns, sampler, false);
            var expected = new RoadSpan(stations.get(3).middlePos(), stations.get(4 + count).middlePos(), SpanType.TUNNEL);
            assertEquals(List.of(expected), spans, "短山脊应保留平缓路面，向两侧各补一个洞口");
            assertEquals(spans, LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                    spans, stations, profile, columns, sampler, false));
        }
        var protectedGap = new RoadSpan(stations.get(4).middlePos(), stations.get(5).middlePos(), SpanType.PROTECTED_GAP);
        assertEquals(List.of(protectedGap), LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                List.of(protectedGap), stations, profile, columns, sampler, false));
    }

    @Test
    void deepShoulderRequiresASpanEvenWithFlatCenterAndOpenValleySide() {
        var stations = fullWidthFlatMountain();
        var profile = java.util.Collections.nCopies(stations.size(), BASE);
        var sampler = offlineSampler();
        var columns = tunnelColumns(stations, profile);
        columns.replaceAll((key, value) -> drySample(BASE));
        long shoulder = AccurateHeightSample.key(22 * 8, 1);
        long wall = AccurateHeightSample.key(22 * 8, 3);
        columns.put(wall, drySample(BASE + 12));
        columns.put(shoulder, drySample(BASE + 10));
        assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                List.of(), stations, profile, columns, sampler, false)), "铺面外的高墙不计入明挖深度");
        columns.put(shoulder, drySample(BASE + 11));
        var expected = new RoadSpan(stations.get(21).middlePos(), stations.get(23).middlePos(), SpanType.TUNNEL);
        assertEquals(List.of(expected), LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                List.of(), stations, profile, columns, sampler, false), "单侧深挖应进入隧道断面选择");
        columns.remove(wall);
        assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                List.of(), stations, profile, columns, sampler, false)), "缺采的侧墙不能用于授权洞身施工");
        columns.put(wall, new AccurateHeightSample(BASE + 1, BASE, BASE + 1));
        assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                List.of(), stations, profile, columns, sampler, false)), "湿列应交水体判定");
    }

    @Test
    void fullConstructionSectionNeedsEveryDryCoveredColumn() {
        var stations = fullWidthFlatMountain();
        // 十格仍可明挖，只有全幅覆土满足连续洞身条件时才选隧道。
        var low = new ArrayList<>(fiveStationLowProfile());
        for (int i = 20; i <= 24; i++) low.set(i, BASE + 22);
        var columns = tunnelColumns(stations, low);
        var sampler = offlineSampler();
        var first = LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(), stations, low, columns, sampler);
        assertTrue(hasTunnel(first),
                "已采齐的低位路幅、净空和侧墙列应由生产分类器识别洞身");
        assertEquals(first, LandTunnelSpanExtractor.refineTunnelSpansWithSamples(first, stations, low, columns, sampler),
                "最终低位剖面重新分类仍须保留实际洞身，不能只在预览掩码中临时存在");
        long edge = AccurateHeightSample.key(22 * 8, 3);
        assertTrue(columns.containsKey(edge), "反例必须落在铺面外、施工侧壁所在列");
        var missing = new HashMap<>(columns);
        missing.remove(edge);
        assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(), stations, low, missing, sampler)),
                "侧墙缺采不能借中心高程认定全幅岩顶");
        assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(), stations, low, Map.of(), sampler)),
                "真实采样器零命中时也不能回退离线中心地形夹具");
        int cover = Math.max(SurfaceGradeLimits.capture().tunnelCoreOverburden(), RoadTunnelBuilder.minOverburden());
        var shallow = new HashMap<>(columns);
        shallow.put(edge, drySample(low.get(22) + cover - 1));
        assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(), stations, low, shallow, sampler)),
                "中间一站侧墙浅覆土将五站核心分成两个不足三站的片段");
        var wet = new HashMap<>(columns);
        wet.put(edge, new AccurateHeightSample(BASE + 33, BASE + 32, BASE + 33));
        assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(), stations, low, wet, sampler)),
                "中心干燥而侧墙湿列时不能新增陆上洞身");
    }

    @Test
    void missingLiveSamplingContextDoesNotAuthorizeTheOfflineLowProfileCore() {
        var stations = fullWidthFlatMountain();
        var low = fiveStationLowProfile();
        assertTrue(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                List.of(), stations, low, Map.of(), null, true)), "明确无世界的离线夹具保留中心地形回放");
        assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                List.of(), stations, low, Map.of(), null, false)), "实服缺cache不能把未确认断面当成离线中心地形授权");
        assertTrue(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                List.of(), stations, low, tunnelColumns(stations, low), offlineSampler(), false)),
                "实服已提供真实采样器和全断面列时仍能形成低位洞身");
    }

    @Test
    void lowProfileCoreUsesTheConfiguredClearHeightAndTheDiagonalShell() {
        var stations = fullWidthFlatMountain();
        var low = new ArrayList<>(fiveStationLowProfile());
        for (int i = 20; i <= 24; i++) low.set(i, BASE + 22);
        var columns = tunnelColumns(stations, low);
        var sampler = offlineSampler();
        var appearance = ConfigService.get().roadAppearance();
        int saved = appearance.tunnelClearHeight();
        try {
            appearance.setTunnelClearHeight(5);
            assertTrue(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(), stations, low, columns, sampler)));
            appearance.setTunnelClearHeight(16);
            assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(), stations, low, columns, sampler)),
                    "十格采样覆土足够默认净空，放大净空后不够岩顶就不能新增可选洞身");
        } finally {
            appearance.setTunnelClearHeight(saved);
        }
        var diagonal = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < STATIONS; i++) {
            var center = new BlockPos(i * 8, BASE + 32, i * 8);
            diagonal.add(new RoadSegmentPlacement(center, List.of(center)));
        }
        var deep = new ArrayList<>(fiveStationLowProfile());
        for (int i = 20; i <= 24; i++) deep.set(i, BASE + 22);
        var diagonalColumns = tunnelColumns(diagonal, deep);
        assertTrue(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(), diagonal, deep, diagonalColumns, sampler)));
        assertTrue(diagonalColumns.containsKey(AccurateHeightSample.key(22 * 8 - 2, 22 * 8)));
        diagonalColumns.remove(AccurateHeightSample.key(22 * 8 - 2, 22 * 8));
        assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(), diagonal, deep, diagonalColumns, sampler)),
                "斜向断面沿两轴展开的侧墙列也必须真实采齐");
    }

    @Test
    void lowProfileCoreRespectsLandSwitchAndAllPhysicalCrossings() {
        var stations = fullWidthFlatMountain();
        var low = fiveStationLowProfile();
        var columns = tunnelColumns(stations, low);
        var sampler = offlineSampler();
        var appearance = ConfigService.get().roadAppearance();
        boolean saved = appearance.landTunnelEnabled();
        try {
            appearance.setLandTunnelEnabled(false);
            assertFalse(hasTunnel(LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(), stations, low, columns, sampler)));
        } finally {
            appearance.setLandTunnelEnabled(saved);
        }
        for (var type : List.of(SpanType.BRIDGE, SpanType.ROAD_CROSSING, SpanType.CULVERT)) {
            var crossing = new RoadSpan(stations.get(20).middlePos(), stations.get(24).middlePos(), type);
            var spans = LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(crossing), stations, low, columns, sampler);
            assertFalse(hasTunnel(spans), "桥、涵洞和干跨不能因低位剖面被改成陆上隧道 " + type);
            assertTrue(spans.stream().anyMatch(span -> span.type() == type));
        }
    }

    @Test
    void lowProfileMouthsStopAtMissingOrWetConstructionColumns() {
        var stations = fullWidthFlatMountain();
        var low = fiveStationLowProfile();
        var columns = tunnelColumns(stations, low);
        var sampler = offlineSampler();
        long edge = AccurateHeightSample.key(19 * 8, 3);
        for (boolean wet : List.of(false, true)) {
            var blocked = new HashMap<>(columns);
            if (wet) blocked.put(edge, new AccurateHeightSample(BASE + 33, BASE + 32, BASE + 33));
            else blocked.remove(edge);
            var spans = LandTunnelSpanExtractor.refineTunnelSpansWithSamples(List.of(), stations, low, blocked, sampler);
            assertTrue(hasTunnel(spans), "缺采口部旁边的连续安全洞身仍可独立形成候选");
            assertTrue(spans.stream().filter(span -> span.type() == SpanType.TUNNEL)
                    .allMatch(span -> span.start().getX() >= 20 * 8), "洞口外扩不能吞入缺采或湿边列");
        }
    }

    @Test
    void everyRoadWidthSelectsATunnelOnlyPastTheTenBlockOpenCutLimit() {
        var appearance = ConfigService.get().roadAppearance();
        boolean saved = appearance.landTunnelEnabled();
        try {
            appearance.setLandTunnelEnabled(true);
            for (int width : List.of(3, 5, 7, 9)) {
                var stations = new ArrayList<RoadSegmentPlacement>();
                for (int x = 0; x < 9; x++) {
                    var center = new BlockPos(x, BASE, 0);
                    var paving = new ArrayList<BlockPos>();
                    for (int z = -width / 2; z <= width / 2; z++) paving.add(center.offset(0, 0, z));
                    stations.add(new RoadSegmentPlacement(center, paving));
                }
                var profile = java.util.Collections.nCopies(stations.size(), BASE);
                var columns = tunnelColumns(stations, profile);
                columns.replaceAll((key, value) -> drySample(BASE));
                for (int depth : List.of(9, 10, 11)) {
                    for (int z : List.of(0, width / 2)) {
                        long key = AccurateHeightSample.key(4, z);
                        columns.put(key, drySample(BASE + depth));
                        var spans = LandTunnelSpanExtractor.refineTunnelSpansWithSamples(
                                List.of(), stations, profile, columns, offlineSampler(), false);
                        assertEquals(depth > 10, hasTunnel(spans), "宽度=" + width + " 挖深=" + depth + " 横向列=" + z);
                        if (depth > 10) {
                            assertEquals(List.of(new RoadSpan(stations.get(3).middlePos(),
                                    stations.get(5).middlePos(), SpanType.TUNNEL)), spans,
                                    "单站深挖应保留平缓剖面并向两端各接一个地表洞口");
                        }
                        columns.put(key, drySample(BASE));
                    }
                }
            }
        } finally {
            appearance.setLandTunnelEnabled(saved);
        }
    }

    @Test
    void surfaceMouthUsesInterpolatedShoulderCutInBothDirections() {
        var centers = List.of(new BlockPos(0, BASE, 0), new BlockPos(1, BASE, 1),
                new BlockPos(2, BASE + 1, 2));
        var shoulder = new BlockPos(2, 0, 1);
        for (boolean reverse : List.of(false, true)) {
            var ordered = reverse ? centers.reversed() : centers;
            var middle = new RoadSegmentPlacement(ordered.get(1), List.of(ordered.get(1), shoulder));
            var stations = List.of(new RoadSegmentPlacement(ordered.getFirst(), List.of(ordered.getFirst())),
                    middle, new RoadSegmentPlacement(ordered.getLast(), List.of(ordered.getLast())));
            var profile = ordered.stream().map(BlockPos::getY).toList();
            var columns = new HashMap<Long, AccurateHeightSample>();
            columns.put(AccurateHeightSample.key(1, 1), drySample(BASE));
            columns.put(AccurateHeightSample.key(2, 1), drySample(BASE + 11));
            var footprint = new TunnelFootprintSampler(stations, ordered, profile, columns,
                    offlineSampler(), new SurfaceGradeLimits(10, 2, 10, 2, 7, 3));
            var section = PlannedSectionBuilder.plannedSection(middle, 1, ordered,
                    profile.stream().mapToInt(Integer::intValue).toArray(), 1);
            assertEquals(BASE + 1, section.road().getLast().getY(), "斜向肩列实际高一格");
            assertTrue(footprint.fullWidthSurfaceConnected(1), "肩列只明挖十格，可在此接入地表");
            columns.put(AccurateHeightSample.key(2, 1), drySample(BASE - 2));
            assertFalse(footprint.fullWidthSurfaceConnected(1), "肩列实际填三格，不能借中心高程放行两格预算");
        }
    }

    @Test
    void surfaceMouthRejectsUnknownAndWetPavingColumns() {
        var centers = List.of(new BlockPos(0, BASE, 0), new BlockPos(1, BASE, 0),
                new BlockPos(2, BASE, 0));
        var stations = centers.stream().map(center -> new RoadSegmentPlacement(center,
                List.of(center, center.offset(0, 0, 1)))).toList();
        var columns = new HashMap<Long, AccurateHeightSample>();
        columns.put(AccurateHeightSample.key(1, 0), drySample(BASE));
        var footprint = new TunnelFootprintSampler(stations, centers, java.util.Collections.nCopies(3, BASE),
                columns, offlineSampler(), new SurfaceGradeLimits(10, 2, 10, 2, 7, 3));
        assertFalse(footprint.fullWidthSurfaceConnected(1), "缺采的路肩不能按中心高程取消隧道候选");
        assertFalse(new TunnelFootprintSampler(stations, centers, java.util.Collections.nCopies(3, BASE),
                Map.of(), offlineSampler(), footprint.limits()).fullWidthSurfaceConnected(1),
                "实服采样零命中时不能退回离线中心地形夹具");
        columns.put(AccurateHeightSample.key(1, 1), new AccurateHeightSample(BASE + 1, BASE, BASE + 1));
        assertFalse(footprint.fullWidthSurfaceConnected(1), "湿路肩应交回水体规划");
        columns.put(AccurateHeightSample.key(1, 1), drySample(BASE));
        assertTrue(footprint.fullWidthSurfaceConnected(1), "采齐的平地仍可作为洞口");
    }

    @Test
    void tunnelSamplingIncludesEveryInterpolatedPavingAndShellColumn() {
        var centers = List.of(new BlockPos(0, BASE, 0), new BlockPos(1, BASE, 1),
                new BlockPos(2, BASE + 1, 2));
        var middle = new RoadSegmentPlacement(centers.get(1),
                List.of(centers.get(1), new BlockPos(2, 0, 1)));
        var stations = List.of(new RoadSegmentPlacement(centers.getFirst(), List.of(centers.getFirst())),
                middle, new RoadSegmentPlacement(centers.getLast(), List.of(centers.getLast())));
        var profile = centers.stream().map(BlockPos::getY).toList();
        var sampled = new HashSet<Long>();
        for (var position : TunnelFootprintSampler.footprintSamplePositions(stations, centers, profile)) {
            assertTrue(sampled.add(AccurateHeightSample.key(position.getX(), position.getZ())),
                    "相邻横断面的共享地形列只申请一次 " + position);
        }

        var section = PlannedSectionBuilder.plannedSection(middle, 1, centers,
                profile.stream().mapToInt(Integer::intValue).toArray(), 1);
        for (var position : section.road()) {
            assertTrue(sampled.contains(AccurateHeightSample.key(position.getX(), position.getZ())),
                    "施工投影列必须在隧道判定前采样 " + position);
        }
        for (var position : section.shell()) {
            assertTrue(sampled.contains(AccurateHeightSample.key(position.getX(), position.getZ())),
                    "洞壳列必须在覆土判断前采样 " + position);
        }
    }

    private static boolean hasTunnel(List<RoadSpan> spans) {
        return spans.stream().anyMatch(span -> span.type() == SpanType.TUNNEL);
    }

    private static List<RoadSegmentPlacement> fullWidthFlatMountain() {
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < STATIONS; i++) {
            var center = new BlockPos(i * 8, BASE + 32, 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center.offset(0, 0, -1), center, center.offset(0, 0, 1))));
        }
        return stations;
    }

    private static List<Integer> fiveStationLowProfile() {
        var low = new ArrayList<>(java.util.Collections.nCopies(STATIONS, BASE + 32));
        for (int i = 20; i <= 24; i++) low.set(i, BASE);
        return low;
    }

    private static Map<Long, AccurateHeightSample> tunnelColumns(List<RoadSegmentPlacement> stations, List<Integer> target) {
        var centers = stations.stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = target.stream().mapToInt(Integer::intValue).toArray();
        var samples = new HashMap<Long, AccurateHeightSample>();
        for (int i = 0; i < stations.size(); i++) {
            var section = PlannedSectionBuilder.plannedSection(stations.get(i), i, centers, profile, i);
            for (var column : section.shell()) samples.put(AccurateHeightSample.key(column.getX(), column.getZ()), drySample(BASE + 32));
        }
        return samples;
    }

    private static AccurateHeightSample drySample(int height) {
        return new AccurateHeightSample(height, height, height);
    }

    /** 对称帐篷山：20 起 30 站，峰高 12。 */
    private static int[] mountainProfile() {
        int[] terrain = new int[STATIONS];
        java.util.Arrays.fill(terrain, BASE);
        double center = 20 + (30 - 1) / 2.0D;
        for (int i = 20; i < 50; i++) {
            double distance = Math.abs(i - center);
            double fraction = Math.max(0.0D, 1.0D - distance / (30 / 2.0D));
            terrain[i] = BASE + (int) Math.round(12 * fraction);
        }
        return terrain;
    }

    private static List<RoadSegmentPlacement> segments(int[] terrain) {
        List<RoadSegmentPlacement> segments = new ArrayList<>(STATIONS);
        for (int i = 0; i < STATIONS; i++) {
            BlockPos middle = new BlockPos(i * 8, terrain[i], 0);
            segments.add(new RoadSegmentPlacement(middle, List.of(middle)));
        }
        return segments;
    }

    /** 路面贴着地表往上爬（每站只切 1 格）—— 这正是把旧判据「覆土」抹平的那种纵断面。 */
    private static List<Integer> surfaceProfile(int[] terrain) {
        List<Integer> targetY = new ArrayList<>(STATIONS);
        for (int value : terrain) {
            targetY.add(value - 1);
        }
        return targetY;
    }

    @Test
    void explicitTunnelFirstStillBuildsOnMountainWithSurfaceHuggingProfile() {
        int[] terrain = mountainProfile();
        List<RoadSegmentPlacement> segments = segments(terrain);
        List<Integer> targetY = surfaceProfile(terrain);

        // 旧判据的输入：覆土 = 地形 − 规划路面 = 1，恒小于 tunnelCoreOverburden(8) ⇒ 一座山也判不出
        int maxLegacyOverburden = Integer.MIN_VALUE;
        for (int i = 0; i < STATIONS; i++) {
            maxLegacyOverburden = Math.max(maxLegacyOverburden, terrain[i] - targetY.get(i));
        }
        assertEquals(1, maxLegacyOverburden);
        assertTrue(maxLegacyOverburden < 8, "旧判据在这条纵断面上必须判不出隧道");

        List<RoadSpan> spans = refineInMode(segments, targetY, TerrainProfileMode.TUNNEL_FIRST);
        long tunnels = spans.stream().filter(span -> span != null && span.type() == SpanType.TUNNEL).count();
        assertTrue(tunnels >= 1, "隧道优先必须真的产出隧道 span，实际 " + tunnels
                + "（spans=" + spans.size() + "）");

        RoadSpan tunnel = spans.stream()
                .filter(span -> span != null && span.type() == SpanType.TUNNEL)
                .findFirst().orElseThrow();
        int startIndex = tunnel.start().getX() / 8;
        int endIndex = tunnel.end().getX() / 8;
        assertTrue(endIndex - startIndex + 1 >= 3,
                "隧道至少 3 站，实际 " + (endIndex - startIndex + 1));
        System.out.println("TunnelPipeline span=" + startIndex + ".." + endIndex
                + " stations=" + (endIndex - startIndex + 1));
    }

    @Test
    void shortRidgeCannotCancelItsAscentWithTheDescentAtTheOtherPortal() {
        var segments = new ArrayList<RoadSegmentPlacement>();
        var heights = new ArrayList<Integer>();
        for (int i = 0; i < STATIONS; i++) {
            int rise = Math.max(0, Math.min(8, 9 - Math.abs(i - 35)));
            var center = new BlockPos(i, BASE + rise, 0);
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
            heights.add(center.getY());
        }
        // 两端等高，山顶连续三站覆土八格。走地表需在七格内连爬七阶。
        assertTrue(refineInMode(segments, heights, TerrainProfileMode.AUTO).stream()
                .anyMatch(span -> span.type() == SpanType.TUNNEL));
    }

    @Test
    void defaultKeepsSurfaceOnlyWhenRoadFitsBothEarthworksAndGrade() {
        var terrain = mountainProfile();
        var segments = segments(terrain);
        var gentle = surfaceProfile(terrain);
        assertFalse(refineInMode(segments, gentle, TerrainProfileMode.AUTO).stream()
                .anyMatch(span -> span.type() == SpanType.TUNNEL), "浅挖缓坡应保持地表");
        var belowMountain = java.util.Collections.nCopies(STATIONS, BASE);
        assertTrue(refineInMode(segments, belowMountain, TerrainProfileMode.AUTO).stream()
                .anyMatch(span -> span.type() == SpanType.TUNNEL), "覆土过厚不能暗中改成普通路");
        // 同一剖面挤到每格一站：挖填不变，仅坡度变陡，应保留穿山能力。
        var steep = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < terrain.length; i++) {
            var pos = new BlockPos(i, terrain[i], 0);
            steep.add(new RoadSegmentPlacement(pos, List.of(pos)));
        }
        assertTrue(refineInMode(steep, gentle, TerrainProfileMode.AUTO).stream()
                .anyMatch(span -> span.type() == SpanType.TUNNEL), "陡坡不能只凭浅挖填改成露天");
    }

    private static List<RoadSpan> refineInMode(List<RoadSegmentPlacement> segments,
                                                List<Integer> profile, TerrainProfileMode mode) {
        var planning = ConfigService.get().planning();
        var saved = planning.terrainProfileMode();
        try {
            planning.setTerrainProfileMode(mode);
            return PathSpanExtractor.refineTunnelSpans(List.of(), segments, profile, null, null);
        } finally {
            planning.setTerrainProfileMode(saved);
        }
    }

    /** 反向对照：同一套代码，地形换成缓丘就不能产出隧道。 */
    @Test
    void gentleHillStillProducesNoTunnel() {
        int[] terrain = new int[STATIONS];
        java.util.Arrays.fill(terrain, BASE);
        double center = 10 + (60 - 1) / 2.0D;
        int[] gentle = new int[STATIONS];
        java.util.Arrays.fill(gentle, BASE);
        for (int i = 10; i < 70; i++) {
            double distance = Math.abs(i - center);
            double fraction = Math.max(0.0D, 1.0D - distance / (60 / 2.0D));
            gentle[i] = BASE + (int) Math.round(3 * fraction);
        }
        List<RoadSegmentPlacement> segments = segments(gentle);
        List<Integer> targetY = surfaceProfile(gentle);
        List<RoadSpan> spans = PathSpanExtractor.refineTunnelSpans(List.of(), segments, targetY, null, null);
        long tunnels = spans.stream().filter(span -> span != null && span.type() == SpanType.TUNNEL).count();
        assertEquals(0, tunnels, "缓丘不得产出隧道");
        assertFalse(spans.stream().anyMatch(span -> span != null && span.type() == SpanType.TUNNEL));
    }
}
