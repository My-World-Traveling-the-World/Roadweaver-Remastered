package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 0.9.064：洞口段长从固定 14 站改成「按坡度推」的回归。
 *
 * <p>0.9.063 的问题：{@code PORTAL_TRANSITION_SEGMENTS = 14} 是常量 —— 距任一端 &lt; 14 站的每一站都算
 * 洞口 ⇒ 任何短于 29 站的隧道整段都是明挖。判据能判出隧道（{@code TunnelPipelineIntegrationTest} 的
 * 真实产物是 16 站），施工端却把它挖成一条明槽。本测试钉住四件事：</p>
 * <ol>
 *   <li>纯函数：平坦地形 → 短洞口；陡地形（洞口埋得深）→ 长洞口；超过上限一律截到 32 站；</li>
 *   <li>拿不到地形/采样器 → 退回 14 站并带 {@code no-sampler} / {@code no-terrain} 标记；</li>
 *   <li>两端对称：洞身区间 = [span 起点 + portalStart, span 终点 − portalEnd]，洞身为空必须置
 *       {@code openCutOnly}（{@code WARN} 行的 span= / len= 也在本测试里钉住）；</li>
 *   <li><b>负控</b>：0.9.063 管线用例真实产出的 16 站隧道，{@code openCutOnly} 必须为 {@code false}
 *       —— 它必须仍然是一条隧道，不能被挖成沟。</li>
 * </ol>
 */
class TunnelPortalAdvanceTest {
    @Test
    void anOrdinaryCliffRoadMovesIntoTheMountainAndPublishesAnOpenSide() {
        var road = cliffRoad();
        var selected = DryRoadCutFinalizer.repairSideFill(road, 20, 40, 30, 4,
                columns -> TunnelPortalAdvanceTest::cliffGround, candidate -> true);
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
    void rejectedOrUnsampledCliffCandidatesDoNotReplaceTheOriginalRoute() {
        var road = cliffRoad();
        assertSame(road, DryRoadCutFinalizer.repairSideFill(road, 20, 40, 30, 4,
                columns -> TunnelPortalAdvanceTest::cliffGround, candidate -> false));
        assertSame(road, DryRoadCutFinalizer.repairSideFill(road, 20, 40, 30, 4,
                columns -> column -> Integer.MIN_VALUE, candidate -> {
                    throw new AssertionError("缺少地形的断面不可授权施工");
                }));
    }

    private static RoadData cliffRoad() {
        var centers = java.util.stream.IntStream.range(0, 60).mapToObj(x -> new BlockPos(x, 64, 0)).toList();
        return new RoadData(5, 0, List.of(), List.of(),
                net.shiroha233.roadweaver.postprocess.PathPostProcessor.rasterizeStations(centers, 5),
                List.of(), java.util.Collections.nCopies(60, 64), 121L, 122L);
    }

    private static int cliffGround(BlockPos column) {
        if (column.getX() < 20 || column.getX() > 40) return 64;
        return column.getZ() <= -3 ? 66 : column.getZ() < 0 ? 64 : 55;
    }


    /** 与 0.9.063 管线用例（{@code TunnelPipelineIntegrationTest}）同一套数据。 */
    /** 名义站距，与 {@code RoadConstants.DEFAULT_PATH_GRID_STEP} 一致；管线用例的站也是每站 8 格。 */
    private static final double STEP = 8.0D;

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
        TunnelStationRoles.Ground ground = (x, z, roof) -> { reads.add(x); return false; };
        assertTrue(TunnelStationRoles.isPortal(null, road, centers, profile, 0, 0, 319, ground));
        assertEquals(List.of(), reads, "已知端点不应在施工线程计算整条隧道的原始噪声地形");
        assertFalse(TunnelStationRoles.isPortal(null, road, centers, profile, 160, 0, 319, ground));
        assertFalse(TunnelStationRoles.isPortal(null, road, centers, profile, 160, 0, 319, ground));
        assertFalse(TunnelStationRoles.isPortal(null, road, centers, profile, 160, 0, 319));
        assertEquals(List.of(160), reads, "施工只需判断当前站，重复查询必须复用");
        TunnelStationRoles.prepare(null, road, ground);
        assertEquals(318, reads.size(), "规划预备仍需补齐其余未解析站");
        assertEquals(318, new java.util.HashSet<>(reads).size(), "补齐时不得重算已有站");
        for (int i = 0; i < centers.size(); i++) {
            assertEquals(i == 0 || i == centers.size() - 1,
                    TunnelStationRoles.isPortal(null, road, centers, profile, i, 0, 319, ground));
        }
        assertEquals(318, reads.size());
    }

    @Test
    void portalRolesReuseOriginalSurfaceAndFallBackOnlyForMissingColumns() {
        var centers = java.util.stream.IntStream.range(0, 5).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        var stations = centers.stream().map(center -> new RoadSegmentPlacement(center, List.of(center))).toList();
        int[] profile = centers.stream().mapToInt(BlockPos::getY).toArray();
        int roof = 64 + RoadTunnelBuilder.roofOffset();
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(),
                java.util.Collections.nCopies(5, 64), 1, 2);
        var samples = Map.of(1, roof + 1, 2, roof);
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
    void bothMouthsUseTheSameBaseTerrainWhenTheConstructionOrderChanges() {
        // 世界生成与回填各自建立施工状态，两端都须按同一原地形决定洞口长度。
        var centers = java.util.stream.IntStream.range(0, 21).mapToObj(i -> new BlockPos(i, 64, 0)).toList();
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p))).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), segments, List.of(),
                java.util.Collections.nCopies(centers.size(), 64), 1, 2);
        int[] profile = new int[centers.size()];
        Arrays.fill(profile, 64);
        var span = new Span(2, 18);
        var generated = RoadTunnelBuilder.resolvePortalSplit((x, z) -> x == 2 ? 65 : 64, road, centers, profile, span);
        var replayed = RoadTunnelBuilder.resolvePortalSplit((x, z) -> x == 2 ? 65 : 64, road, centers, profile, span);
        assertEquals(generated, replayed);
        assertTrue(generated.portalStart() > generated.portalEnd());
        assertFalse(generated.openCutOnly());
        assertFalse(RoadTunnelBuilder.isSpanMouthSegment(generated, span, 17));
    }

    // ── 纯函数：坡度 → 洞口段长 ─────────────────────────────────────────────

    @Test
    void flatTerrainGivesShortPortal() {
        // 路面已经在地表（甚至地表之上）⇒ 没有引道要挖 ⇒ 只要一站让路走进洞身。
        RoadTunnelBuilder.PortalAdvance onSurface =
                RoadTunnelBuilder.portalAdvance((x, z) -> 64, deck(64), STEP);
        assertFalse(onSurface.fallback(), "有地形时必须按坡度推，不得走兜底");
        assertEquals("slope", onSurface.logValue(), "按坡度推出来的必须有 reason=slope");
        assertEquals(1, onSurface.segments(), "平缓地形（覆土 0）洞口段长应为 1 站");

        RoadTunnelBuilder.PortalAdvance aboveSurface =
                RoadTunnelBuilder.portalAdvance((x, z) -> 60, deck(64), STEP);
        assertEquals(1, aboveSurface.segments(), "路面在地表之上时同样取最小 1 站");

        // 覆土 1 格：1 / (0.08 × 8) = 1.5625 ⇒ 2 站，仍然很短。
        RoadTunnelBuilder.PortalAdvance oneDeep =
                RoadTunnelBuilder.portalAdvance((x, z) -> 65, deck(64), STEP);
        assertEquals(2, oneDeep.segments(), "覆土 1 格 ⇒ ceil(1 / 0.64) = 2 站");
    }

    @Test
    void steepTerrainGivesLongPortal() {
        // 洞口埋 5 格（山体在洞口抬得陡）：5 / (0.08 × 8) = 7.8125 ⇒ 8 站。
        RoadTunnelBuilder.PortalAdvance steep =
                RoadTunnelBuilder.portalAdvance((x, z) -> 69, deck(64), STEP);
        assertEquals(8, steep.segments(), "覆土 5 格 ⇒ ceil(5 / 0.64) = 8 站");

        RoadTunnelBuilder.PortalAdvance flat =
                RoadTunnelBuilder.portalAdvance((x, z) -> 64, deck(64), STEP);
        assertTrue(steep.segments() > flat.segments(),
                "洞口越深（地形越陡）洞口段必须更长：steep=" + steep.segments()
                        + " flat=" + flat.segments());

        // 洞口站几列路面里取最深的那一列：最深的列决定引道要开多长。
        List<BlockPos> sloped = List.of(new BlockPos(0, 64, 0), new BlockPos(0, 64, 1), new BlockPos(0, 66, 2));
        RoadTunnelBuilder.PortalAdvance deepest =
                RoadTunnelBuilder.portalAdvance((x, z) -> 70, sloped, STEP);
        assertEquals(10, deepest.segments(), "最深列覆土 6 格 ⇒ ceil(6 / 0.64) = 10 站");
    }

    @Test
    void portalLengthIsCappedAt32() {
        // 覆土 40 格：40 / 0.64 = 62.5 ⇒ 63 站，必须被上限截到 32。
        RoadTunnelBuilder.PortalAdvance deep =
                RoadTunnelBuilder.portalAdvance((x, z) -> 104, deck(64), STEP);
        assertEquals(32, deep.segments(), "超过上限一律截到 32 站（防在山脚无限延伸）");

        // 边界：64 / 0.64 = 100 也一样被截。
        RoadTunnelBuilder.PortalAdvance cliff =
                RoadTunnelBuilder.portalAdvance((x, z) -> 200, deck(64), STEP);
        assertEquals(32, cliff.segments(), "再深也是 32 站");

        // 上限之下不截：覆土 20 格 ⇒ ceil(20 / 0.64) = 32 站（恰好在上限上）。
        RoadTunnelBuilder.PortalAdvance atCap =
                RoadTunnelBuilder.portalAdvance((x, z) -> 84, deck(64), STEP);
        assertEquals(32, atCap.segments(), "覆土 20 格恰好算到上限 32 站");

        // 上限之下一点：覆土 19 格 ⇒ ceil(29.6875) = 30 站，不许被截。
        RoadTunnelBuilder.PortalAdvance belowCap =
                RoadTunnelBuilder.portalAdvance((x, z) -> 83, deck(64), STEP);
        assertEquals(30, belowCap.segments(), "覆土 19 格 ⇒ 30 站，未到上限不得被截");
    }

    // ── 拿不到地形：退回 14 站 + fallback 标记 ───────────────────────────────

    @Test
    void missingTerrainFallsBackToFourteen() {
        RoadTunnelBuilder.PortalAdvance noSampler =
                RoadTunnelBuilder.portalAdvance(null, deck(64), STEP);
        assertTrue(noSampler.fallback(), "拿不到采样器时 fallback 必须为 true");
        assertEquals(14, noSampler.segments(), "拿不到采样器 ⇒ 退回历史常量 14 站");
        assertEquals("no-sampler", noSampler.logValue(), "reason 必须是 no-sampler");

        RoadTunnelBuilder.PortalAdvance noTerrain =
                RoadTunnelBuilder.portalAdvance((x, z) -> null, deck(64), STEP);
        assertTrue(noTerrain.fallback(), "采样拿不到高度时 fallback 必须为 true");
        assertEquals(14, noTerrain.segments(), "采样不到地形 ⇒ 退回 14 站");
        assertEquals("no-terrain", noTerrain.logValue(), "reason 必须是 no-terrain");

        RoadTunnelBuilder.PortalAdvance throwsTerrain =
                RoadTunnelBuilder.portalAdvance((x, z) -> {
                    throw new IllegalStateException("世界生成边界上采样会抛");
                }, deck(64), STEP);
        assertEquals(14, throwsTerrain.segments(), "采样抛异常 ⇒ 退回 14 站，不得否掉整段隧道");
        assertEquals("no-terrain", throwsTerrain.logValue(), "reason 必须是 no-terrain");

        RoadTunnelBuilder.PortalAdvance noRoad =
                RoadTunnelBuilder.portalAdvance((x, z) -> 64, List.of(), STEP);
        assertEquals(14, noRoad.segments(), "洞口站路面列为空 ⇒ 退回 14 站");
        assertEquals("no-terrain", noRoad.logValue(), "reason 必须是 no-terrain");
    }

    // ── 两端对称 + openCutOnly ───────────────────────────────────────────────

    @Test
    void bodyIsSymmetricAndOpenCutOnlyIsFlagged() {
        RoadTunnelBuilder.PortalSplit split = RoadTunnelBuilder.portalSplit(10, 40,
                new RoadTunnelBuilder.PortalAdvance(2, null),
                new RoadTunnelBuilder.PortalAdvance(5, null));
        assertEquals(10, split.spanFirst());
        assertEquals(40, split.spanLast());
        assertEquals(31, split.stations());
        assertEquals(2, split.portalStart(), "起点侧洞口段长原样使用");
        assertEquals(5, split.portalEnd(), "终点侧洞口段长原样使用（两端同一套规则）");
        assertEquals(12, split.bodyStart());
        assertEquals(35, split.bodyEnd());
        assertFalse(split.openCutOnly(), "洞身还有 24 站，不得置 openCutOnly");
        assertNull(split.reason(), "两端都按坡度推出来时 reason 为空");
        assertTrue(split.logLine().startsWith("[TUNNEL-PORTAL] span=10..40 len=31 portalStart=2 portalEnd=5"),
                "诊断行字段顺序： " + split.logLine());

        RoadTunnelBuilder.PortalSplit allMouth = RoadTunnelBuilder.portalSplit(0, 9,
                new RoadTunnelBuilder.PortalAdvance(6, null),
                new RoadTunnelBuilder.PortalAdvance(6, null));
        assertTrue(allMouth.openCutOnly(), "洞身长度 ≤ 0 时必须置 openCutOnly： " + allMouth.logLine());
        assertTrue(allMouth.openCutOnlyLine().contains("span=0..9"),
                "WARN 行必须写明 span=： " + allMouth.openCutOnlyLine());
        assertTrue(allMouth.openCutOnlyLine().contains("len=10"),
                "WARN 行必须写明 len=： " + allMouth.openCutOnlyLine());

        // 兜底 14 站在两端 ⇒ 任何短于 29 站的 span 整段是洞口（这正是 0.9.063 的明槽）。
        RoadTunnelBuilder.PortalSplit fallbackShort = RoadTunnelBuilder.portalSplit(0, 27,
                new RoadTunnelBuilder.PortalAdvance(14, "no-sampler"),
                new RoadTunnelBuilder.PortalAdvance(14, "no-sampler"));
        assertTrue(fallbackShort.openCutOnly(), "28 站 + 兜底 14/14 ⇒ 洞身为空");
        assertEquals("no-sampler", fallbackShort.reason(), "兜底原因必须带出来");
    }

    // ── 负控：0.9.063 管线用例真实产出的 16 站隧道 ──────────────────────────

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

    /** 一个三列的洞口断面，路面都在 {@code deckY}。 */
    private static List<BlockPos> deck(int deckY) {
        return List.of(new BlockPos(0, deckY, 0), new BlockPos(0, deckY, 1), new BlockPos(0, deckY, -1));
    }
}
