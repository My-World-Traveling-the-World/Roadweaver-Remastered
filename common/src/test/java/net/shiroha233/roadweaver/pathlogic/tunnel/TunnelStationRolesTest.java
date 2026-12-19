package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 验证定稿洞口角色、原始地形复用和露天路堑候选。 */
class TunnelStationRolesTest {
    @Test
    void routeSnapshotSetsTheSameRoofForFluidBypassAndConstruction() {
        int initial = RoadTunnelBuilder.clearHeight();
        var snapshot = ConfigService.captureRouteSettings();
        int clearance = initial == 8 ? 5 : 8;
        snapshot.roadAppearance().setTunnelClearHeight(clearance);
        try (var scope = ConfigService.useRouteSettings(snapshot)) {
            assertEquals(clearance + 1, RoadTunnelBuilder.roofOffset());
            assertEquals(TunnelBuildSettings.from(snapshot).roofOffset(), RoadTunnelBuilder.roofOffset());
        }
        assertEquals(initial, RoadTunnelBuilder.clearHeight());
    }

    @Test
    void theSameRoadRecomputesItsRoleWhenTheRoofHeightChanges() {
        var road = cutCandidate(64);
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var section = PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(8), 8, centers, profile, 1);
        TunnelStationRoles.Ground ground = (x, z, roof) -> roof >= 72;
        try {
            assertFalse(TunnelStationRoles.isPortal(null, road, section, 8, 1, 16, ground, 6));
            assertTrue(TunnelStationRoles.isPortal(null, road, section, 8, 1, 16, ground, 10));
            assertFalse(TunnelStationRoles.isPortal(null, road, section, 8, 1, 16, null, 6));
        } finally {
            TunnelStationRoles.clear();
        }
    }

    @Test
    void disabledLandTunnelsLeaveTheCliffForSurfaceRepair() {
        var snapshot = ConfigService.captureRouteSettings();
        snapshot.roadAppearance().setTunnelEnabled(true);
        snapshot.roadAppearance().setLandTunnelEnabled(false);
        var road = cliffRoad();
        try (var scope = ConfigService.useRouteSettings(snapshot)) {
            assertSame(road, DryRoadCutFinalizer.repairSideFill(road, 20, 40, 30, 4,
                    columns -> { throw new AssertionError("禁用陆上隧道后不应补采挂壁洞"); },
                    candidate -> true));
        }
    }

    @Test
    void anOrdinaryCliffRoadMovesIntoTheMountainAndPublishesAnOpenSide() {
        var road = cliffRoad();
        var selected = DryRoadCutFinalizer.repairSideFill(road, 20, 40, 30, 4,
                columns -> TunnelStationRolesTest::cliffGround, candidate -> true);
        assertTrue(selected != road, "普通路也必须参与靠山切入，不能只处理已有隧道");
        var middle = selected.roadSegmentList().get(30);
        assertEquals(-3, middle.middlePos().getZ());
        assertEquals(1, middle.openTunnelSide());
        assertTrue(middle.positions().stream().allMatch(p -> cliffGround(p) >= 64));
        assertTrue(selected.spans().stream().anyMatch(s -> s.type() == SpanType.TUNNEL));
        assertEquals(road.targetY(), selected.targetY());
        assertEquals(road.roadSegmentList().getFirst(), selected.roadSegmentList().getFirst());
        assertEquals(road.roadSegmentList().getLast(), selected.roadSegmentList().getLast());
    }

    @Test
    void supportedDeepShelfRetainsItsRoofAndStillNeedsSideSupport() {
        var road = cliffRoad();
        var selected = DryRoadCutFinalizer.repairSideFill(road, 20, 40, 30, 4,
                columns -> p -> p.getX() == 30 && p.getZ() <= -3 ? 75 : cliffGround(p), candidate -> true);
        assertTrue(selected.spans().stream().anyMatch(s -> s.type() == SpanType.TUNNEL));
        assertEquals(1, selected.roadSegmentList().get(30).openTunnelSide());
        assertSame(road, DryRoadCutFinalizer.repairSideFill(road, 20, 40, 30, 4,
                columns -> p -> p.getX() == 30 ? (p.getZ() <= -3 ? 75 : 55) : cliffGround(p),
                candidate -> true));
    }

    @Test
    void rejectedOrUnsampledCliffCandidatesDoNotReplaceTheOriginalRoute() {
        var road = cliffRoad();
        assertSame(road, DryRoadCutFinalizer.repairSideFill(road, 20, 40, 30, 4,
                columns -> TunnelStationRolesTest::cliffGround, candidate -> false));
        assertSame(road, DryRoadCutFinalizer.repairSideFill(road, 20, 40, 30, 4,
                columns -> column -> Integer.MIN_VALUE, candidate -> {
                    throw new AssertionError("缺少地形的断面不可授权施工");
                }));
    }

    private static RoadData cliffRoad() {
        var centers = java.util.stream.IntStream.range(0, 60).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        return new RoadData(5, 0, List.of(), List.of(),
                net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(centers, 5),
                List.of(), java.util.Collections.nCopies(60, 64), 121L, 122L);
    }

    private static int cliffGround(BlockPos column) {
        if (column.getX() < 20 || column.getX() > 40) return 64;
        return column.getZ() <= -3 ? 66 : column.getZ() < 0 ? 64 : 55;
    }

    @Test
    void originalGroundReusesAccurateSamplesAndComputesOnlyMissingColumns() {
        var samples = Map.of(new BlockPos(-17, 0, -33), -49, new BlockPos(-16, 0, -33), -48);
        var restored = new ArrayList<BlockPos>();
        var calculated = new ArrayList<BlockPos>();
        var surfaces = new java.util.HashMap<Long, Integer>();
        TunnelStationRoles.CachedSurface cached = (x, z) -> {
            var column = new BlockPos(x, 0, z);
            restored.add(column);
            return samples.get(column);
        };
        TunnelStationRoles.CachedSurface fallback = (x, z) -> {
            calculated.add(new BlockPos(x, 0, z));
            return -32;
        };
        var ground = TunnelStationRoles.originalGround(cached, fallback, surfaces);
        assertFalse(ground.open(-17, -33, -50));
        assertTrue(ground.open(-17, -33, -49));
        assertTrue(ground.open(-16, -33, -48));
        assertFalse(ground.open(-17, -32, -33));
        assertTrue(ground.open(-17, -32, -32));
        var next = TunnelStationRoles.originalGround(cached, fallback, surfaces);
        assertTrue(next.open(-17, -33, -49));
        assertTrue(next.open(-17, -32, -32));
        assertEquals(List.of(new BlockPos(-17, 0, -33), new BlockPos(-16, 0, -33), new BlockPos(-17, 0, -32)), restored,
                "同列的已有精采和缺列检查都只做一次，不因站或顶板高度改变重复读盘");
        assertEquals(List.of(new BlockPos(-17, 0, -32)), calculated, "只有样本库确实缺少的列才重新生成噪声");
    }

    @Test
    void originalTerrainColumnsAreSharedAcrossStationsAndDifferentRoofHeights() {
        var reads = new ArrayList<BlockPos>();
        var surfaces = new java.util.HashMap<Long, Integer>();
        TunnelStationRoles.CachedSurface source = (x, z) -> {
            reads.add(new BlockPos(x, 0, z));
            return -32 + x;
        };
        var first = TunnelStationRoles.originalGround(source, surfaces);
        assertFalse(first.open(-17, -33, -50));
        assertTrue(first.open(-17, -33, -49));
        assertTrue(first.open(-17, -33, -48));
        var next = TunnelStationRoles.originalGround(source, surfaces);
        assertTrue(next.open(-17, -33, -49));
        assertTrue(next.open(-16, -33, -48));
        assertTrue(next.open(-17, -32, -49));
        assertEquals(List.of(new BlockPos(-17, 0, -33), new BlockPos(-16, 0, -33), new BlockPos(-17, 0, -32)), reads,
                "相邻站同列只算一次原始高度，覆土判据仍各自比较实际顶板高程");
    }

    @Test
    void constructionResolvesOnlyTheRequestedTunnelStationAndReusesIt() {
        var centers = java.util.stream.IntStream.range(0, 320).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        int[] profile = centers.stream().mapToInt(BlockPos::getY).toArray();
        var road = new RoadData(3, 0, List.of(), List.of(), stations,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)),
                java.util.Collections.nCopies(centers.size(), 64), 2311, 2312);
        var reads = new ArrayList<Integer>();
        TunnelStationRoles.Ground ground = (x, z, roof) -> {
            reads.add(x);
            return (x == 0 || x == 319 ? 74 : 84) <= roof;
        };
        assertTrue(TunnelStationRoles.isPortal(null, road, centers, profile, 0, 0, 319, ground));
        assertEquals(List.of(0), reads, "端点只核对本站铺面列的挖深");
        assertFalse(TunnelStationRoles.isPortal(null, road, centers, profile, 160, 0, 319, ground));
        assertFalse(TunnelStationRoles.isPortal(null, road, centers, profile, 160, 0, 319, ground));
        assertFalse(TunnelStationRoles.isPortal(null, road, centers, profile, 160, 0, 319));
        assertEquals(List.of(0, 160), reads, "施工只需判断当前站，重复查询必须复用");
        TunnelStationRoles.prepare(null, road, ground);
        assertEquals(320, reads.size(), "规划预备仍需补齐其余未解析站");
        assertEquals(320, new java.util.HashSet<>(reads).size(), "补齐时不得重算已有站");
        for (int i = 0; i < centers.size(); i++) {
            assertEquals(i == 0 || i == centers.size() - 1,
                    TunnelStationRoles.isPortal(null, road, centers, profile, i, 0, 319, ground));
        }
        assertEquals(320, reads.size());
    }

    @Test
    void portalRolesReuseOriginalSurfaceAndFallBackOnlyForMissingColumns() {
        var centers = java.util.stream.IntStream.range(0, 5).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        var stations = centers.stream().map(center -> new RoadSegmentPlacement(center, List.of(center))).toList();
        int[] profile = centers.stream().mapToInt(BlockPos::getY).toArray();
        int roof = 64 + RoadTunnelBuilder.roofOffset();
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(),
                java.util.Collections.nCopies(5, 64), 1, 2);
        var samples = Map.of(0, 64, 1, roof + 1, 2, roof, 4, 64);
        var fallbackCalls = new ArrayList<Integer>();
        var ground = TunnelStationRoles.withCachedSurface((x, z) -> samples.get(x), (x, z, roofY) -> {
            fallbackCalls.add(x);
            return false;
        });
        assertArrayEquals(new boolean[]{true, false, true, false, true},
                TunnelStationRoles.computePortals(road, centers, profile, new Span(0, 4), ground));
        assertEquals(List.of(3), fallbackCalls);
    }

    @Test
    void coveredCoreStaysEnclosedEvenIfTheEstimatedMouthsMeet() {
        // 深洞口的坡长估算会占满十二站，只有真实未覆土的站才应明挖。
        var centers = java.util.stream.IntStream.range(0, 12).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        var sections = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p, p.south()))).toList();
        int[] profile = centers.stream().mapToInt(BlockPos::getY).toArray();
        var span = new Span(0, 11);
        var road = new RoadData(3, 0, List.of(), List.of(), sections, List.of(),
                java.util.Collections.nCopies(centers.size(), 64), 1, 2);
        assertArrayEquals(new boolean[]{true, true, false, false, false, false, false, false,
                        false, false, true, true},
                TunnelStationRoles.computePortals(road, centers, profile, span,
                        (x, z, roof) -> x <= 1 || x >= 10));
        // 完全露天时必须报告每站是洞口，不能为了保比例凭空加洞顶。
        assertArrayEquals(new boolean[]{true, true, true, true, true, true, true, true, true, true, true, true},
                TunnelStationRoles.computePortals(road, centers, profile, span, (x, z, roof) -> true));
    }

    @Test
    void deepCenterKeepsItsRoofAtBothEndsAndBesideAnExposedShoulder() {
        var road = cutCandidate(64);
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        for (int depth : new int[]{10, 11}) {
            TunnelStationRoles.Ground ground = (x, z, roof) -> (z == 0 ? 64 + depth : 64) <= roof;
            for (int i : new int[]{1, 8, 16}) {
                var section = PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(i), i, centers, profile, 1);
                assertEquals(depth == 10, TunnelStationRoles.isPortal(section, ground));
                assertEquals(depth == 10, TunnelStationRoles.isPortal(null, road, section, i, 1, 16, ground, depth),
                        "高洞顶和路肩缺覆土都不能授权深挖，站号 " + i);
            }
            var result = DryRoadCutFinalizer.prefer(road, (c, y, span) -> true,
                    columns -> p -> p.getZ() == 0 ? 64 + depth : 64, candidate -> null);
            assertEquals(depth == 10, result.spans().isEmpty());
        }
    }

    @Test
    void aDeepLastShoulderCannotBeHiddenByAnExposedFirstColumn() {
        var road = cutCandidate(64);
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var section = PlannedSectionBuilder.plannedSection(road.roadSegmentList().get(8), 8, centers, profile, 1);
        for (boolean endpoint : new boolean[]{false, true}) {
            assertTrue(TunnelStationRoles.isPortal(section, (x, z, roof) -> z != 1 || roof >= 74, 6, endpoint));
            assertFalse(TunnelStationRoles.isPortal(section, (x, z, roof) -> z != 1 || roof >= 75, 6, endpoint));
        }
    }

    @Test
    void finalizationCutsTheShallowRoadAndRetainsASealedTunnel() {
        int ground = 74;
        var shallow = cutCandidate(ground - 1);
        var deep = cutCandidate(ground - RoadTunnelBuilder.roofOffset() - 2);
        int[] checked = {0};
        var cut = DryRoadCutFinalizer.prefer(shallow, (c, y, span) -> allOpen(shallow, c, y, span, ground),
                columns -> column -> ground, candidate -> { checked[0]++; return null; });
        assertTrue(cut.spans().isEmpty(), "没有洞身且能正常挖填的浅段应按露天路堑施工");
        assertEquals(shallow.targetY(), cut.targetY(), "不能靠抬高道路假造可施工");
        assertEquals(shallow.roadSegmentList(), cut.roadSegmentList(), "方案只改跨度，不搬走站位");
        assertEquals(1, checked[0], "改动的候选必须经过终验");
        assertSame(deep, DryRoadCutFinalizer.prefer(deep, (c, y, span) -> allOpen(deep, c, y, span, ground),
                columns -> column -> ground, candidate -> { throw new AssertionError("封闭洞身不进入路堑验收"); }));
    }

    @Test
    void shallowerSideMakesTheWholeSectionOpenButAnUnfillableSideRetainsThePlan() {
        var road = cutCandidate(64);
        int highGround = 64 + RoadTunnelBuilder.roofOffset() + 2;
        // 中心与另一侧都有覆土。施工要求整个路幅能盖洞顶，外侧缺覆土仍算明挖。
        DryRoadCutFinalizer.OpenCut section = (centers, y, span) ->
                TunnelStationRoles.allOpen(TunnelStationRoles.computePortals(road, centers, y, span,
                        (x, z, roof) -> (z == 1 ? 63 : highGround) <= roof));
        assertTrue(DryRoadCutFinalizer.prefer(road, section, columns -> p -> p.getZ() == 1 ? 63 : highGround,
                candidate -> null).spans().isEmpty(), "真实路幅只有一侧缺覆土，仍能铺露天路");
        assertSame(road, DryRoadCutFinalizer.prefer(road, section,
                columns -> p -> p.getZ() == 1 ? 55 : highGround,
                candidate -> { throw new AssertionError("外侧超出填方预算，不能提交验收"); }));
    }

    @Test
    void finalValidationRefusalKeepsThePreviouslyAcceptedPortalWork() {
        var road = cutCandidate(73);
        assertSame(road, DryRoadCutFinalizer.prefer(road, (c, y, span) -> allOpen(road, c, y, span, 74),
                columns -> column -> 74, candidate -> {
                    assertTrue(candidate.spans().isEmpty(), "终验收到的必须是确实发生变化的方案");
                    return new DryRoadCutFinalizer.Rejection("test-protection", null);
                }));
    }

    @Test
    void oneRejectedCutDoesNotKeepUnrelatedPortals() {
        var road = threeCuts();
        var protectedSpan = road.spans().get(1);
        var selected = DryRoadCutFinalizer.prefer(road, (c, y, span) -> allOpen(road, c, y, span, 74),
                columns -> p -> 74, candidate -> candidate.spans().contains(protectedSpan)
                        ? null : new DryRoadCutFinalizer.Rejection("test-protection", protectedSpan.start()));
        assertEquals(List.of(protectedSpan), selected.spans(), "只保留命中保护的跨度");
    }

    @Test
    void laterCutsMustPassValidationTogetherWithAcceptedCuts() {
        var road = threeCuts();
        var keepIfFirstWasCut = road.spans().getLast();
        assertTrue(net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator.isValidFinalRoad(road),
                "分段验收夹具必须有合法站距与跨度");
        var selected = DryRoadCutFinalizer.prefer(road, (c, y, span) -> allOpen(road, c, y, span, 74),
                columns -> p -> 74, candidate -> {
                    // 两边各自安全，叠加才触发终验。逐段拼接也必须保有整路验收的证据。
                    boolean unsafe = !candidate.spans().contains(road.spans().getFirst())
                            && !candidate.spans().contains(keepIfFirstWasCut);
                    return unsafe ? new DryRoadCutFinalizer.Rejection("test-combined-volume", null) : null;
                });
        assertEquals(List.of(keepIfFirstWasCut), selected.spans());
    }

    private static RoadData threeCuts() {
        var road = cutCandidate(73);
        var centers = road.roadSegmentList();
        var spans = new ArrayList<RoadSpan>();
        for (int i : new int[] {1, 7, 13}) {
            spans.add(new RoadSpan(centers.get(i).middlePos(), centers.get(i + 3).middlePos(), SpanType.TUNNEL));
        }
        return new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                centers, spans, road.targetY(), road.ownerA2dKey(), road.ownerB2dKey());
    }

    private static boolean allOpen(RoadData road, List<BlockPos> centers, int[] heights, Span span, int ground) {
        return TunnelStationRoles.allOpen(TunnelStationRoles.computePortals(road, centers, heights, span,
                (x, z, roof) -> ground <= roof));
    }

    private static RoadData cutCandidate(int y) {
        var segments = new ArrayList<RoadSegmentPlacement>();
        // 使用合法的一格站距，保护及施工测试不能被不合法的站序抢先拒绝。
        for (int i = 0; i < 18; i++) {
            var p = new BlockPos(i, y, 0);
            segments.add(new RoadSegmentPlacement(p, List.of(p.north(), p, p.south())));
        }
        return new RoadData(3, 0, List.of(), List.of(), segments,
                List.of(new RoadSpan(segments.get(1).middlePos(), segments.get(16).middlePos(), SpanType.TUNNEL)),
                java.util.Collections.nCopies(segments.size(), y), RoadData.NO_OWNER_2D, RoadData.NO_OWNER_2D);
    }

}
