/* 文件职责：验证正式体积枚举的完整路幅、施工高程、模板责任和提前停止行为。 */
package net.shiroha233.roadweaver.pathlogic.construction;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.pathfinding.sampling.AccurateHeightSample;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner.ColumnVolume;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner.Context;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner.Kind;
import net.shiroha233.roadweaver.pathlogic.construction.RoadConstructionVolumePlanner.TemplateBridgePlan;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshotUnavailableException;
import net.shiroha233.roadweaver.pathlogic.structures.FootprintStructureFixture;
import net.shiroha233.roadweaver.pathlogic.structures.PlanningSnapshot;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 覆盖体积规划的完整路幅、路肩关闭、访问器短路和输入长度契约。模板桥复用生产预取入口，以固定地形和河道样本替代世界查询。
 */
class VolumePlannerVisitTest {
    @Test
    void prefetchKeepsTheFirstHeightAndVisitOrderForRepeatedColumns() {
        for (int dz : List.of(0, 1, -1)) {
            var stations = new ArrayList<RoadSegmentPlacement>();
            var expected = new ArrayList<BlockPos>();
            for (int x = -40; x <= 40; x++) {
                var center = new BlockPos(x, 65, x * dz);
                var width = List.of(center.north(), center, center.south());
                expected.addAll(width);
                var positions = new ArrayList<>(width);
                positions.add(center.above(5));
                if (x > -40) positions.add(center.offset(-1, -4, -dz));
                stations.add(new RoadSegmentPlacement(center, positions));
            }
            var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(),
                    java.util.Collections.nCopies(stations.size(), 65), 1L, 2L);
            var actual = RoadConstructionVolumePlanner.terrainSamplePositions(road);
            assertEquals(expected, actual);
            assertThrows(UnsupportedOperationException.class, actual::clear);
        }
    }

    @Test
    void structureOnlyBridgeCheckSkipsRemoteColumnsButKeepsTemplateAndGlassAcrossChunks() {
        var base = straightRoad(80, 64);
        var segments = base.roadSegmentList();
        var span = new net.shiroha233.roadweaver.core.model.RoadSpan(
                segments.getFirst().middlePos(), segments.getLast().middlePos(),
                net.shiroha233.roadweaver.core.model.SpanType.BRIDGE);
        var road = new RoadData(3, 0, List.of(), List.of(), segments, List.of(span), base.targetY(), 1L, 2L);
        var settings = ConfigService.get().snapshot();
        settings.bridge().setEnabled(true);
        try (var scope = ConfigService.useRouteSettings(settings)) {
            var context = new Context(settings, (x, z) -> 52, (x, z) -> false,
                    (RoadConstructionVolumePlanner.ProjectedTemplates) station ->
                            new TemplateBridgePlan(List.of(station.middle().offset(0, 1, -10)), false));
            for (boolean wet : List.of(false, true)) {
                var reads = new ArrayList<BlockPos>();
                var all = bridgeVolumes(road, context, null, wet, reads);
                int fullReads = reads.size();
                assertTrue(fullReads > 0);
                reads.clear();
                var far = FootprintStructureFixture.snapshot(new BlockPos(-500, 64, 0));
                assertTrue(bridgeVolumes(road, context, far, wet, reads).isEmpty());
                assertTrue(reads.isEmpty());
                var outsideProjection = FootprintStructureFixture.snapshot(new BlockPos(-15, 64, 0));
                assertTrue(bridgeVolumes(road, context, outsideProjection, wet, reads).isEmpty());
                assertTrue(reads.isEmpty(), "同块内、模板十格范围外的建筑也不需要桥面水柱");
                // 长桥会弯曲，取生产枚举得到的最外侧壳层，不能把玻璃位置写死在原弦上。
                var edge = all.stream().filter(v -> v.segmentIndex() == 40
                                && v.kind() == (wet ? Kind.BRIDGE_GLASS : Kind.BRIDGE_TEMPLATE))
                        .max(java.util.Comparator.comparingInt(v -> Math.abs(v.z()))).orElseThrow();
                var hit = FootprintStructureFixture.snapshot(new BlockPos(edge.x(), edge.minY(), edge.z()));
                var nearby = bridgeVolumes(road, context, hit, wet, reads);
                java.util.function.Predicate<ColumnVolume> relevant = v -> v.x() == edge.x() && v.z() == edge.z();
                var expected = all.stream().filter(relevant).toList();
                assertFalse(expected.isEmpty());
                assertEquals(expected, nearby.stream().filter(relevant).toList());
                assertTrue(reads.size() > 0 && reads.size() < fullReads);
                System.out.printf("bridge wet=%s full=%d near=%d far=0%n", wet, fullReads, reads.size());
            }
            // 外部模板可以伸出原生投影范围，不能据此跳过远处的结构碰撞。
            var extra = new BlockPos(160, 65, -70);
            var external = new Context(settings, (x, z) -> 52, (x, z) -> false,
                    station -> new TemplateBridgePlan(List.of(extra), false));
            assertTrue(bridgeVolumes(road, external, FootprintStructureFixture.snapshot(extra), false, new ArrayList<>())
                    .stream().anyMatch(v -> v.x() == extra.getX() && v.z() == extra.getZ()));
        }
    }

    private static List<ColumnVolume> bridgeVolumes(RoadData road, Context context, PlanningSnapshot snapshot,
                                                   boolean wet, List<BlockPos> reads) {
        var result = new ArrayList<ColumnVolume>();
        assertTrue(RoadConstructionVolumePlanner.visit(road, context, result::add, null, (column, y) -> {
            reads.add(column);
            return wet;
        }, snapshot));
        return result;
    }

    @Test
    void villageBoundsAloneNeverRequireWaterColumnsButTheActualWallDoes() {
        var snapshot = FootprintStructureFixture.fortEntrance();
        var square = new BlockPos(1760, 167, 460);
        var wall = new BlockPos(1862, 171, 405);
        assertTrue(snapshot.insideAnyStructureBox(square.getX(), square.getZ()));
        assertFalse(snapshot.mayIntersectConstruction(square, 165, 175));
        assertFalse(snapshot.mayIntersectConstruction(1757, 450, 1774, 470, Integer.MIN_VALUE, Integer.MAX_VALUE));
        assertTrue(snapshot.mayIntersectConstruction(wall, 171, 172));
        assertTrue(snapshot.mayIntersectConstruction(1840, 400, 1862, 405, Integer.MIN_VALUE, Integer.MAX_VALUE));
        assertFalse(snapshot.mayIntersectConstruction(wall, 130, 160));
    }

    @Test
    void bridgePrefetchUsesThePierWidthOfTheCurrentRoute() {
        var line = straightRoad(20, 64);
        var segments = line.roadSegmentList();
        var span = new net.shiroha233.roadweaver.core.model.RoadSpan(
                segments.getFirst().middlePos(), segments.getLast().middlePos(),
                net.shiroha233.roadweaver.core.model.SpanType.BRIDGE);
        var road = new RoadData(3, 0, List.of(), List.of(), segments, List.of(span), line.targetY(), 1L, 2L);
        var settings = ConfigService.get().snapshot();
        settings.bridge().setEnabled(true);
        settings.bridge().setPierWidth(3);
        try (var scope = ConfigService.useRouteSettings(settings)) {
            var columns = RoadConstructionVolumePlanner.terrainSamplePositions(road);
            var rim = segments.get(10).middlePos().offset(0, 0, 2);
            assertTrue(columns.stream().anyMatch(p -> p.getX() == rim.getX() && p.getZ() == rim.getZ()));
        }
    }

    @Test
    void diagonalBridgeTreadsAndSupportsEnterThePublishedConstructionVolume() {
        var centers = java.util.stream.IntStream.rangeClosed(0, 112)
                .mapToObj(i -> new BlockPos(i, 0, Math.round(i * 0.4F))).toList();
        var heights = java.util.stream.IntStream.rangeClosed(0, 112).map(i -> 80 + Math.min(i, 112 - i) / 2).boxed().toList();
        var stations = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(centers, 5);
        var spans = List.of(new net.shiroha233.roadweaver.core.model.RoadSpan(centers.getFirst(), centers.getLast(),
                net.shiroha233.roadweaver.core.model.SpanType.BRIDGE));
        var road = new RoadData(5, 0, List.of(), List.of(), stations, spans, heights, 1L, 2L);
        boolean[] bridgeMask = new boolean[centers.size()];
        java.util.Arrays.fill(bridgeMask, true);
        var bridge = new net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment(bridgeMask, stations,
                heights.stream().mapToInt(Integer::intValue).toArray());
        var volumes = collect(road, flatContext(64));
        int turns = 0;
        for (int i = 0; i < stations.size(); i++) {
            var treads = bridge.gradePavements(i);
            turns += Math.max(0, treads.size() - 1);
            for (var tread : treads) {
                int owner = i;
                var deck = tread.deck();
                int bottom = deck.getY() - (tread.halfStep() ? 1 : 0);
                assertTrue(volumes.stream().anyMatch(volume -> volume.segmentIndex() == owner && volume.kind() == Kind.BRIDGE_DECK
                        && volume.x() == deck.getX() && volume.z() == deck.getZ()
                        && volume.minY() <= bottom && volume.maxY() >= deck.getY() + 2),
                        "斜向落脚、支撑与净空必须在发布前可见 " + i + " " + tread);
            }
        }
        assertTrue(turns > 10, "夹具须包含实际斜向补板，不能只验站心");
    }

    @Test
    void exactSamplesAreReusedOnlyInsideOneValidationAndMissesCanRecover() {
        var initial = new AccurateHeightSample(64, 57, 67);
        var later = new AccurateHeightSample(70, 52, 76);
        var known = Map.of(AccurateHeightSample.key(-1, 19), initial);
        var reads = new ArrayList<BlockPos>();
        RoadConstructionVolumePlanner.ExactColumnLookup shared = (x, z) -> {
            reads.add(new BlockPos(x, 0, z));
            return reads.size() == 1 ? null : later;
        };

        var first = new RoadConstructionVolumePlanner.ExactColumnReads(known, shared);
        for (int i = 0; i < 80; i++) assertEquals(initial, first.get(-1, 19));
        assertNull(first.get(19, -1));
        for (int i = 0; i < 80; i++) assertEquals(later, first.get(19, -1));
        assertEquals(List.of(new BlockPos(19, 0, -1), new BlockPos(19, 0, -1)), reads);

        // 新校验必须重新读共享采样，不能借用上轮已经离开作用域的表。
        var next = new RoadConstructionVolumePlanner.ExactColumnReads(Map.of(), shared);
        assertEquals(later, next.get(-1, 19));
        assertEquals(3, reads.size());
    }

    @Test
    void coldBridgeUsesPrefetchedSurfaceAndKnownWaterPlans() {
        var reads = new ArrayList<BlockPos>();
        var columns = new RoadConstructionVolumePlanner.ExactColumnReads(Map.of(
                AccurateHeightSample.key(15, -8), new AccurateHeightSample(64, 50, 64),
                AccurateHeightSample.key(16, -8), new AccurateHeightSample(70, 70, 70)), (x, z) -> {
            reads.add(new BlockPos(x, 0, z));
            return null;
        });
        RoadConstructionVolumePlanner.WatercourseLookup plannedRiver = (x, z) -> x == 37 && z == -8;
        // 同一冷区找得到原版水、旱列和尚未落块的河水。三者都不得触发补采。
        assertTrue(columns.predictedOpenWater(15, -8, plannedRiver));
        assertFalse(columns.predictedOpenWater(16, -8, plannedRiver));
        assertTrue(columns.predictedOpenWater(37, -8, plannedRiver));
        assertTrue(reads.isEmpty());
        assertThrows(PlanningSnapshotUnavailableException.class,
                () -> columns.predictedOpenWater(38, -8, plannedRiver));
        assertEquals(List.of(new BlockPos(38, 0, -8)), reads, "精采缺失不能默作旱列");
    }

    /** RoadData编解码器依赖内置方块注册表，本夹具以采样回调提供地形。 */
    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** 使用固定地形和空模板输入枚举程序道路体积。 */
    private static Context flatContext(int groundY) {
        return new Context(
                ConfigService.get().snapshot(),
                (x, z) -> groundY,              // 地形。
                (x, z) -> groundY,              // 基础。
                (x, z) -> false,                // watercourse：全程无河
                station -> new TemplateBridgePlan(List.of(), false));
    }

    /** 造一条沿 +X 方向的直线路，每站 3 列（宽度 3）。 */
    private static RoadData straightRoad(int stations, int groundY) {
        List<RoadSegmentPlacement> segments = new ArrayList<>(stations);
        List<Integer> targetY = new ArrayList<>(stations);
        for (int i = 0; i < stations; i++) {
            int cx = i * 4;
            List<BlockPos> positions = List.of(
                    new BlockPos(cx, groundY, -1),
                    new BlockPos(cx, groundY, 0),
                    new BlockPos(cx, groundY, 1));
            segments.add(new RoadSegmentPlacement(new BlockPos(cx, groundY, 0), positions));
            targetY.add(groundY);
        }
        return new RoadData(3, 0, List.of(), List.of(), segments, List.of(), targetY, 1L, 2L);
    }

    private static List<ColumnVolume> collect(RoadData road, Context context) {
        List<ColumnVolume> out = new ArrayList<>();
        boolean completed = RoadConstructionVolumePlanner.visit(road, context, volume -> {
            out.add(volume);
            return true;
        });
        assertTrue(completed, "平坦地形上 visit 应当正常走完，不应提前中止");
        return out;
    }

    @Test
    void confirmedWaterIncludesTheGlassOnlyColumnsInFinalProtection() {
        var straight = straightRoad(5, 50);
        var stations = straight.roadSegmentList();
        var road = new RoadData(3, 0, List.of(), List.of(), stations,
                List.of(new net.shiroha233.roadweaver.core.model.RoadSpan(
                        stations.getFirst().middlePos(), stations.getLast().middlePos(),
                        net.shiroha233.roadweaver.core.model.SpanType.BRIDGE)),
                straight.targetY(), 1L, 2L);
        var config = new net.shiroha233.roadweaver.config.ModConfig();
        config.bridge().setClearHeight(4);
        var context = new Context(config, (x, z) -> 44, (x, z) -> true,
                station -> { throw new AssertionError("已定稿水廊不使用模板"); });
        var volumes = new ArrayList<ColumnVolume>();
        assertTrue(RoadConstructionVolumePlanner.visit(road, context, volume -> {
            volumes.add(volume);
            return true;
        }, null, (column, y) -> column.getZ() == 0 && y == 49));
        // 桥面只包 z=-1..1，终验也要拦截 z=4 外壁和净空之上的顶板。
        assertTrue(volumes.contains(new ColumnVolume(2, Kind.BRIDGE_GLASS, 8, 4, 50, 54)));
        assertTrue(volumes.contains(new ColumnVolume(2, Kind.BRIDGE_GLASS, 8, 0, 55, 55)));
        assertFalse(volumes.stream().anyMatch(v -> v.kind() == Kind.BRIDGE_PIER || v.kind() == Kind.BRIDGE_TEMPLATE));
    }

    @Test
    void 同高的中心点和剖面不能把山中洞身算成明挖() {
        RoadData straight = straightRoad(9, 64);
        var centers = straight.roadSegmentList();
        RoadData road = new RoadData(3, 0, List.of(), List.of(), centers,
                List.of(new net.shiroha233.roadweaver.core.model.RoadSpan(
                        centers.getFirst().middlePos(), centers.getLast().middlePos(),
                        net.shiroha233.roadweaver.core.model.SpanType.TUNNEL)),
                straight.targetY(), 1L, 2L);
        var volumes = collect(road, flatContext(84));
        // 即使跨度在山中截断，也不能把二十格覆土的首站挖到地表。
        assertTrue(volumes.stream().anyMatch(v -> v.segmentIndex() == 0 && v.kind() == Kind.TUNNEL));
        assertFalse(volumes.stream().anyMatch(v -> v.kind() == Kind.TUNNEL_PORTAL));
        assertTrue(collect(road, flatContext(74)).stream()
                .anyMatch(v -> v.segmentIndex() == 0 && v.kind() == Kind.TUNNEL_PORTAL));
        var middle = volumes.stream().filter(v -> v.segmentIndex() == 4).toList();
        assertFalse(middle.isEmpty());
        assertTrue(middle.stream().allMatch(v -> v.kind() == Kind.TUNNEL && v.maxY() < 84));
    }

    @Test
    void protectionVisitsTheLowerTunnelAndUpperRoadAtTheirOwnHeights() {
        var low = new BlockPos(0, 60, 0);
        var high = low.above(8);
        var centers = new ArrayList<BlockPos>();
        for (int i = 0; i <= 16; i++) centers.add(low.east(i).above(i / 2));
        for (int i = 15; i >= 0; i--) centers.add(high.east(i).south());
        centers.add(high);
        var stations = centers.stream().map(p -> new RoadSegmentPlacement(p,
                List.of(p.north(), p, p.south()))).toList();
        var tunnel = new net.shiroha233.roadweaver.core.model.RoadSpan(low, centers.get(2),
                net.shiroha233.roadweaver.core.model.SpanType.TUNNEL);
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(tunnel),
                centers.stream().map(BlockPos::getY).toList(), 71L, 72L);
        var volumes = collect(road, flatContext(68));
        // 上层端点共列，体积不能把轴线之间的其他站都变成洞口。
        assertTrue(volumes.stream().anyMatch(v -> v.segmentIndex() == 0 && v.kind() == Kind.TUNNEL_PORTAL));
        assertTrue(volumes.stream().anyMatch(v -> v.segmentIndex() == centers.size() - 1 && v.kind() == Kind.ROAD));
        assertFalse(volumes.stream().anyMatch(v -> v.segmentIndex() > 2
                && (v.kind() == Kind.TUNNEL_PORTAL || v.kind() == Kind.TUNNEL)));
    }

    @Test
    void 每一站的每一列都要有体积不能漏列() {
        int groundY = 64;
        RoadData road = straightRoad(4, groundY);
        List<ColumnVolume> volumes = collect(road, flatContext(groundY));

        // ★ 只收集 Kind.ROAD 的列，不能收集「任意 Kind」。
        //   这一点踩过：第一版断言「列被任意 Kind 覆盖」，
        //   结果故意跳过 ROAD 后 ROAD_FALLING_CAP 仍然覆盖同一列，负控抓不到。
        //   真正要保证的是「路面本体不能漏列」，所以必须按 Kind 精确收。
        Set<Long> roadColumns = new LinkedHashSet<>();
        for (ColumnVolume v : volumes) {
            if (v.kind() != Kind.ROAD) continue;
            roadColumns.add(((long) v.x() << 32) ^ (v.z() & 0xffffffffL));
        }

        // 每一站 positions() 里的列都必须是 ROAD 体积
        for (RoadSegmentPlacement segment : road.roadSegmentList()) {
            for (BlockPos column : segment.positions()) {
                long key = ((long) column.getX() << 32) ^ (column.getZ() & 0xffffffffL);
                assertTrue(roadColumns.contains(key),
                        "列 (" + column.getX() + "," + column.getZ() + ") 属于路面，"
                                + "却没有 ROAD 体积 —— 校验器会看不见这一列"
                                + "（注意：别的 Kind 覆盖同一列不算数）。");
            }
        }
    }

    @Test
    void 不再产出路肩体积() {
        int groundY = 64;
        List<ColumnVolume> volumes = collect(straightRoad(3, groundY), flatContext(groundY));
        // ★ 2026-11-15 补：下面那个循环在 volumes 为空时一次都不执行 ⇒ 测试会**真空转绿**。
        //   同文件的「高度范围包住目标高度」有 sawRoad 兜底，唯独这条没有。
        assertFalse(volumes.isEmpty(),
                "构造前提：平坦直路上必须至少产出一个体积，否则下面的断言空转");

        for (ColumnVolume v : volumes) {
            assertFalse("SHOULDER".equals(v.kind().name()),
                    "出现了路肩体积 —— 但施工端明确不建路肩"
                            + "（SegmentPaver: Road shoulders are intentionally disabled），"
                            + "规划侧再算就是纯浪费采样预算。");
        }
    }

    @Test
    void 平坦地形上路面体积的高度范围包住目标高度() {
        int groundY = 64;
        List<ColumnVolume> volumes = collect(straightRoad(3, groundY), flatContext(groundY));

        boolean sawRoad = false;
        for (ColumnVolume v : volumes) {
            if (v.kind() != Kind.ROAD) continue;
            sawRoad = true;
            assertTrue(v.minY() <= groundY && v.maxY() >= groundY - 1,
                    "路面列 (" + v.x() + "," + v.z() + ") 的体积范围 ["
                            + v.minY() + "," + v.maxY() + "] 没包住地面/目标高度 "
                            + groundY + " —— 校验会看不到需要处理的方块。");
        }
        assertTrue(sawRoad, "平坦直路上应当至少产出一个 ROAD 体积");
    }

    @Test
    void 访问器返回false时立即停止() {
        int groundY = 64;
        RoadData road = straightRoad(8, groundY);
        int[] visited = {0};

        boolean completed = RoadConstructionVolumePlanner.visit(
                road, flatContext(groundY), volume -> {
                    visited[0]++;
                    return false;      // 第一个就喊停
                });

        assertFalse(completed, "访问器拒绝后 visit 必须如实返回 false");
        assertEquals(1, visited[0],
                "访问器已经返回 false，visit 不应再继续访问后面的列");
    }

    @Test
    void targetY长度与站数不符时整体拒绝() {
        int groundY = 64;
        RoadData good = straightRoad(4, groundY);
        // 故意把 targetY 截短一格
        RoadData broken = new RoadData(good.width(), good.roadType(),
                good.materials(), good.slabMaterials(), good.roadSegmentList(),
                good.spans(), good.targetY().subList(0, 3),
                good.ownerA2dKey(), good.ownerB2dKey());

        List<ColumnVolume> out = new ArrayList<>();
        boolean completed = RoadConstructionVolumePlanner.visit(
                broken, flatContext(groundY), volume -> {
                    out.add(volume);
                    return true;
                });

        assertFalse(completed, "targetY 与站数不一致时必须整体返回 false");
        assertTrue(out.isEmpty(),
                "拒绝的输入不应产出任何体积 —— 半途而废比直接拒绝更难排查");
    }

    @Test
    void 空道路与null参数安全返回false() {
        Context context = flatContext(64);
        assertFalse(RoadConstructionVolumePlanner.visit(null, context, v -> true),
                "road 为 null 应返回 false");
        assertFalse(RoadConstructionVolumePlanner.visit(straightRoad(2, 64), null, v -> true),
                "context 为 null 应返回 false");
        assertFalse(RoadConstructionVolumePlanner.visit(straightRoad(2, 64), context, null),
                "visitor 为 null 应返回 false");
    }

    @Test void ordinaryFoundationIncludesTheSecondSupportingBlockBelowTheWalkingHeight() {
        var volumes = collect(straightRoad(5, 64), flatContext(64));
        assertTrue(volumes.stream().anyMatch(volume -> volume.kind() == Kind.ROAD && volume.minY() == 62));
    }

    @Test void optionalBridgeSideClearanceDoesNotEnterRequiredConstructionVolumes() {
        var ordinary = straightRoad(5, 64);
        var spans = List.of(new net.shiroha233.roadweaver.core.model.RoadSpan(
                ordinary.roadSegmentList().getFirst().middlePos(), ordinary.roadSegmentList().getLast().middlePos(),
                net.shiroha233.roadweaver.core.model.SpanType.BRIDGE));
        var road = new RoadData(3, 0, List.of(), List.of(), ordinary.roadSegmentList(), spans, ordinary.targetY(), 1, 2);
        var config = ConfigService.get().snapshot();
        config.roadAppearance().setForcedClearProtected(true);
        config.bridge().setSideClear(2);
        var context = new Context(config, (x, z) -> 64, (x, z) -> 64, (x, z) -> false,
                station -> TemplateBridgePlan.none());
        var volumes = collect(road, context);
        assertFalse(volumes.stream().anyMatch(volume -> volume.kind() == Kind.BRIDGE_HEADROOM),
                "外侧可选削坡遇保护会跳过，不能反过来否决必需甲板");
        config.bridge().setSideClear(0);
        assertFalse(collect(road, context).stream().anyMatch(volume -> volume.kind() == Kind.BRIDGE_HEADROOM));
    }

    @Test
    void proceduralPiersStartTwoBlocksBelowFeetAndUseTheRiverWidth() {
        var ordinary = straightRoad(8, 80);
        var stations = ordinary.roadSegmentList();
        var span = new net.shiroha233.roadweaver.core.model.RoadSpan(stations.getFirst().middlePos(),
                stations.getLast().middlePos(), net.shiroha233.roadweaver.core.model.SpanType.BRIDGE);
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(span), ordinary.targetY(), 1, 2);
        var config = ConfigService.get().snapshot();
        config.bridge().setPierMaxHeight(5);
        config.bridge().setPierInterval(3);
        config.bridge().setPierWidth(2);
        var dry = collect(road, new Context(config, (x, z) -> 64, (x, z) -> false, null)).stream()
                .filter(volume -> volume.segmentIndex() == 3 && volume.kind() == Kind.BRIDGE_PIER).toList();
        var river = collect(road, new Context(config, (x, z) -> 64, (x, z) -> true, null)).stream()
                .filter(volume -> volume.segmentIndex() == 3 && volume.kind() == Kind.BRIDGE_PIER).toList();
        assertEquals(9, dry.size(), "宽度配置为2时，原程序桥墩为中心向四周各一格");
        assertEquals(1, river.size(), "河道桥墩只占中心列");
        for (var volume : dry) {
            assertEquals(74, volume.minY());
            assertEquals(78, volume.maxY());
        }
    }

    @Test
    void rejectedTemplateHeadroomStopsBeforeOptionalPierAuditAndLaterStations() {
        var ordinary = straightRoad(8, 80);
        var stations = ordinary.roadSegmentList();
        var span = new net.shiroha233.roadweaver.core.model.RoadSpan(stations.getFirst().middlePos(),
                stations.getLast().middlePos(), net.shiroha233.roadweaver.core.model.SpanType.BRIDGE);
        var road = new RoadData(3, 0, List.of(), List.of(), stations, List.of(span), ordinary.targetY(), 1, 2);
        var events = new ArrayList<ColumnVolume>();
        var audits = new ArrayList<ColumnVolume>();
        int[] templates = {0};
        var context = new Context(ConfigService.get().snapshot(), (x, z) -> 64, (x, z) -> false, station -> {
            templates[0]++;
            return new TemplateBridgePlan(List.of(station.middle().below()), true);
        });
        assertFalse(RoadConstructionVolumePlanner.visit(road, context, volume -> {
            events.add(volume);
            return volume.kind() != Kind.BRIDGE_HEADROOM;
        }, audits::add));
        assertEquals(Kind.BRIDGE_HEADROOM, events.getLast().kind());
        assertTrue(events.stream().anyMatch(volume -> volume.kind() == Kind.BRIDGE_TEMPLATE));
        assertTrue(events.stream().allMatch(volume -> volume.segmentIndex() == 0));
        assertEquals(1, templates[0]);
        assertTrue(audits.isEmpty(), "模板净空被拒绝后不能继续观察可选桥墩");
    }

}
