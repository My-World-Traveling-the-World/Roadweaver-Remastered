/* 文件职责：核对道路终验的首个失败原因、站号和旧档归一结果。 */
package net.shiroha233.roadweaver.pathlogic.validation;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 以两格站距的平路为基准，区分需要重建跨度的错误和可以进入末次修坡的高差。 */
class RoadDataValidatorFailureModesTest {

    @Test
    void stackedClearanceDependsOnTheLowerRoadInEitherDirection() {
        var centers = new ArrayList<BlockPos>();
        for (int x = -16; x <= 40; x++) centers.add(new BlockPos(x, 64, 0));
        for (int z = 1; z <= 40; z++) centers.add(new BlockPos(40, 64 + z / 7, z));
        for (int x = 39; x >= 0; x--) centers.add(new BlockPos(x, 64 + (80 - x) / 7, 40));
        for (int z = 39; z >= -16; z--) centers.add(new BlockPos(0, Math.min(78, 64 + (120 - z) / 7), z));
        var lower = new RoadSpan(new BlockPos(-8, 64, 0), new BlockPos(8, 64, 0), SpanType.TUNNEL);
        var upper = new RoadSpan(new BlockPos(0, 78, 8), new BlockPos(0, 78, -8), SpanType.TUNNEL);
        for (var line : List.of(centers, centers.reversed())) {
            var stations = net.shiroha233.roadweaver.pathlogic.postprocess.PathPostProcessor.rasterizeStations(line, 3);
            for (var tunnel : List.of(lower, upper)) {
                var road = new RoadData(3, 1, List.of(), List.of(), stations, List.of(tunnel),
                        line.stream().map(BlockPos::getY).toList(), 1, 2);
                var check = RoadDataValidator.validateForPublication(road);
                assertEquals(tunnel == lower, check.valid(), () -> "下层有洞时允许上跨，反向仍按路面高判断 " + check);
            }
        }
    }

    @Test
    void reloadingPreservesTwoTunnelSpansWithTheSameHorizontalEndpoints() {
        var low = new BlockPos(0, 50, 0);
        var high = low.above(12);
        var centers = new ArrayList<BlockPos>();
        for (int i = 0; i <= 24; i++) centers.add(low.east(i).above(i / 2));
        for (int i = 23; i >= 2; i--) centers.add(high.east(i).north(1));
        centers.add(high.east(2));
        centers.add(high.east());
        centers.add(high);
        var sections = centers.stream().map(p -> new RoadSegmentPlacement(p, List.of(p.north(), p, p.south()))).toList();
        var lower = new RoadSpan(centers.getFirst(), centers.get(2), SpanType.TUNNEL);
        var upper = new RoadSpan(high.east(2), high, SpanType.TUNNEL);
        var repeated = new RoadSpan(lower.end(), lower.start(), SpanType.TUNNEL);
        var heights = centers.stream().map(BlockPos::getY).toList();
        var road = new RoadData(3, 0, List.of(), List.of(), sections, List.of(lower, upper, repeated), heights, 51L, 52L);
        var ops = net.minecraft.nbt.NbtOps.INSTANCE;
        var encoded = RoadData.CODEC.encodeStart(ops, road).getOrThrow();
        var decoded = RoadData.CODEC.parse(ops, encoded).getOrThrow();
        assertEquals(road, decoded);

        // 使用区块存储读档时的真实归一入口。反向重复应清掉，另一层的洞口必须保留。
        var restored = RoadDataValidator.normalizeLegacyRoad(decoded);
        assertEquals(List.of(lower, upper), restored.spans());
        assertEquals(heights, restored.targetY());
        assertTrue(RoadDataValidator.validateFinalRoad(restored).valid());
    }

    @Test
    void ordinarySlopeRestoresAPlatformWithoutMovingTunnelLanding() {
        // 原存档第 862..869 站含 169→170→171，每两站限一格的配置需要重新分配接坡高度。
        var heights = List.of(168, 168, 169, 169, 169, 170, 171, 171, 171, 172, 172, 173, 174, 174);
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < heights.size(); i++) {
            var center = new BlockPos(1865 + i, heights.get(i), -892);
            stations.add(new RoadSegmentPlacement(center, List.of(center.north(), center, center.south())));
        }
        var span = new RoadSpan(stations.get(11).middlePos(), stations.getLast().middlePos(), SpanType.TUNNEL);
        var draft = new RoadData(3, 0, List.of(), List.of(), stations, List.of(span), heights, 1L, 2L);
        assertTrue(RoadDataValidator.validateFinalRoad(draft).valid());
        assertTrue(draft.targetY().get(6) - draft.targetY().get(4) > 1);

        var revised = RoadDataValidator.softenOrdinaryGrade(draft, 1);
        assertEquals(168, revised.targetY().getFirst());
        assertEquals(heights.subList(8, heights.size()), revised.targetY().subList(8, heights.size()));
        assertEquals(draft.spans(), revised.spans());
        assertEquals(draft.roadSegmentList(), revised.roadSegmentList());
        for (int i = 2; i <= 8; i++) {
            assertTrue(Math.abs(revised.targetY().get(i) - revised.targetY().get(i - 2)) <= 1);
            assertTrue(Math.abs(revised.targetY().get(i) - heights.get(i)) <= 1);
        }
        assertEquals(heights, RoadDataValidator.softenOrdinaryGrade(draft, 2).targetY());
    }

    @Test
    void savedTunnelWholeStepsBecomeHalfStepsInBothDirections() {
        // 1056 原稿 894..939 站的定稿高程，930..934 站原有整格许可。
        var heights = List.of(165, 165, 166, 166, 167, 167, 168, 168, 169, 169, 170, 170,
                171, 171, 172, 172, 173, 173, 174, 174, 175, 175, 176, 176, 177, 177,
                178, 178, 179, 179, 180, 180, 181, 181, 181, 181, 181, 182, 183, 184,
                185, 185, 186, 186, 187, 187);
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < heights.size(); i++) {
            var center = new BlockPos(1856 + i, 125 + i / 8, -892);
            stations.add(new RoadSegmentPlacement(center,
                    List.of(center.north(2), center.north(), center, center.south(), center.south(2)),
                    i >= 36 && i <= 40, 1));
        }
        for (boolean reverse : new boolean[]{false, true}) {
            var ordered = reverse ? stations.reversed() : stations;
            var profile = reverse ? heights.reversed() : heights;
            var span = new RoadSpan(ordered.getFirst().middlePos(), ordered.getLast().middlePos(), SpanType.TUNNEL);
            var draft = new RoadData(5, 0, List.of(), List.of(), ordered, List.of(span), profile, 1L, 2L);
            var revised = RoadDataValidator.softenOrdinaryGrade(draft, 1);
            assertTrue(RoadDataValidator.validateFinalRoad(revised).valid());
            assertEquals(draft.spans(), revised.spans());
            assertEquals(profile.subList(0, 4), revised.targetY().subList(0, 4));
            assertEquals(profile.subList(42, 46), revised.targetY().subList(42, 46));
            var centers = ordered.stream().map(RoadSegmentPlacement::middlePos).toList();
            var targets = revised.targetY().stream().mapToInt(Integer::intValue).toArray();
            var masks = ConstructionSpanMasks.of(revised, 0);
            double previousTop = targets[0];
            for (int i = 0; i < targets.length; i++) {
                assertFalse(revised.roadSegmentList().get(i).steepGrade());
                assertEquals(1, revised.roadSegmentList().get(i).openTunnelSide());
                assertEquals(ordered.get(i).positions(), revised.roadSegmentList().get(i).positions());
                assertTrue(Math.abs(targets[i] - profile.get(i)) <= 2);
                var center = centers.get(i);
                var cells = SegmentPaver.plannedPavementGeometry(
                        revised, i, centers, targets, masks, true,
                        new SegmentPaver.PavementMode(false, true, false));
                double top = cells.stream().filter(cell -> cell.position().getX() == center.getX()
                                && cell.position().getZ() == center.getZ())
                        .mapToDouble(cell -> cell.position().getY()
                                + (cell.material() == SegmentPaver.PavementMaterial.BASE
                                ? 1.0 : 0.5)).max().orElseThrow();
                assertTrue(Math.abs(top - previousTop) <= 0.5, "站号=" + i);
                previousTop = top;
            }
        }
    }

    @Test
    void saved1056HalfStepsMustKeepTheActualPavementConnectedToTheProtectedTail() throws Exception {
        RoadData draft;
        try (var reader = new java.io.InputStreamReader(new java.util.zip.GZIPInputStream(
                java.util.Objects.requireNonNull(getClass().getResourceAsStream(
                        "/construction/1056-original-road.json.gz"))), java.nio.charset.StandardCharsets.UTF_8)) {
            draft = RoadData.CODEC.parse(com.mojang.serialization.JsonOps.INSTANCE,
                    com.google.gson.JsonParser.parseReader(reader)).getOrThrow();
        }
        var revised = RoadDataValidator.softenOrdinaryGrade(draft, 1);
        var centers = revised.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var targets = revised.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = ConstructionSpanMasks.of(revised, 0);
        double previous = Double.NaN;
        for (int i = 950; i <= 961; i++) {
            var center = centers.get(i);
            double top = SegmentPaver.plannedPavementGeometry(revised, i, centers, targets, masks, true,
                            SegmentPaver.pavementMode(revised)).stream()
                    .filter(cell -> cell.position().getX() == center.getX() && cell.position().getZ() == center.getZ())
                    .mapToDouble(cell -> cell.position().getY()
                            + (cell.material() == SegmentPaver.PavementMaterial.BASE ? 1.0 : 0.5))
                    .max().orElseThrow();
            if (i > 950 && Math.abs(top - previous) > 0.5) {
                assertTrue(SegmentPaver.wholeStepEdge(revised.roadSegmentList(), masks, i - 1, i),
                        "真实1056坡面在" + (i - 1) + "→" + i + "仍需保留原整格许可");
            }
            previous = top;
        }
    }

    @Test
    void tunnelHalfStepTrialKeepsWholeStepPermissionWhenTheAdjacentAnchorCannotConnect() {
        var heights = List.of(64, 64, 64, 64, 64, 64, 64, 65, 66, 67, 68, 69, 70, 71, 72, 73);
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < heights.size(); i++) {
            var center = new BlockPos(i, 64, 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center), true));
        }
        var spans = List.of(new RoadSpan(stations.getFirst().middlePos(), stations.getLast().middlePos(), SpanType.TUNNEL),
                new RoadSpan(stations.get(12).middlePos(), stations.getLast().middlePos(), SpanType.PROTECTED_GAP));
        for (boolean reverse : new boolean[]{false, true}) {
            var ordered = reverse ? stations.reversed() : stations;
            var profile = reverse ? heights.reversed() : heights;
            var draft = new RoadData(1, 0, List.of(), List.of(), ordered, spans, profile, 1L, 2L);
            var revised = RoadDataValidator.softenOrdinaryGrade(draft, 1);
            assertEquals(profile, revised.targetY(), "只解窗口内部不能接上固定邻段时须沿用原坡");
            assertTrue(revised.roadSegmentList().stream().allMatch(RoadSegmentPlacement::steepGrade),
                    "半格候选未连上锚点，原整格接坡权限仍须保留");
        }
    }

    /** 造一条 n 站的直路：X 每站 +2，Y 恒 64，Z 固定。 */
    private static RoadData road(int n) {
        List<RoadSegmentPlacement> segments = new ArrayList<>();
        List<Integer> heights = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            BlockPos center = new BlockPos(i * 2, 64, 0);
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
            heights.add(64);
        }
        return new RoadData(4, 1, List.of(), List.of(), segments, List.of(), heights, 1L, 2L);
    }

    private static RoadData withSegments(RoadData src, List<RoadSegmentPlacement> segments,
                                        List<Integer> targetY, List<RoadSpan> spans) {
        return new RoadData(src.width(), src.roadType(), src.materials(), src.slabMaterials(),
                segments, spans, targetY, src.ownerA2dKey(), src.ownerB2dKey());
    }

    // ══════════ 零、正向基线 ══════════

    @Test
    void 合法路必须通过校验() {
        RoadData road = road(11);
        RoadDataValidator.ValidationResult r = RoadDataValidator.validateFinalRoad(road);
        assertTrue(r.valid(),
                "★ 正向基线：本类夹具必须合法，否则下面每条「应当被拒绝」的用例都失去意义。"
                        + "实际 reason=" + r.reason() + " index=" + r.index() + " detail=" + r.detail());
        assertEquals("ok", r.reason(), "合法路的 reason 必须是 ok");
        assertEquals(-1, r.index(), "合法路不该带失败下标");
    }

    // ══════════ 一、target-height-size：targetY 与站点数不一致 ══════════

    @Test
    void targetY_比站点数少时必须拒绝() {
        RoadData base = road(11);
        List<Integer> shorter = new ArrayList<>(base.targetY().subList(0, 10));
        RoadData broken = withSegments(base, base.roadSegmentList(), shorter, List.of());
        RoadDataValidator.ValidationResult r = RoadDataValidator.validateFinalRoad(broken);
        assertFalse(r.valid(), "targetY 少一格必须被拒绝 —— 否则下游按索引取高度会越界");
        assertEquals("target-height-size", r.reason(),
                "reason 必须精确是 target-height-size（下游据此分流修复），实际 " + r.reason());
    }

    @Test
    void targetY_为_null时必须拒绝() {
        RoadData base = road(11);
        RoadData broken = withSegments(base, base.roadSegmentList(), null, List.of());
        RoadDataValidator.ValidationResult r = RoadDataValidator.validateFinalRoad(broken);
        assertFalse(r.valid(), "targetY 为 null 必须被拒绝");
        assertEquals("target-height-size", r.reason(),
                "null 与长度不符共用同一个 reason，实际 " + r.reason());
    }

    // ══════════ 二、invalid-station：站点缺中心或缺 footprint ══════════

    @Test
    void 站点没有_footprint_时必须拒绝() {
        RoadData base = road(11);
        List<RoadSegmentPlacement> segments = new ArrayList<>(base.roadSegmentList());
        BlockPos center = segments.get(5).middlePos();
        // positions 传空表 ⇒ 没有 footprint
        segments.set(5, new RoadSegmentPlacement(center, List.of()));
        RoadData broken = withSegments(base, segments, base.targetY(), List.of());
        RoadDataValidator.ValidationResult r = RoadDataValidator.validateFinalRoad(broken);
        assertFalse(r.valid(), "站点 footprint 为空必须被拒绝");
        assertEquals("invalid-station", r.reason(), "实际 " + r.reason());
        assertEquals(5, r.index(), "失败下标必须指向那一站，实际 " + r.index());
    }

    // ══════════ 三、invalid-center-step：相邻站跨太远 ══════════

    @Test
    void 相邻站中心跨三格时必须拒绝() {
        RoadData base = road(11);
        List<RoadSegmentPlacement> segments = new ArrayList<>(base.roadSegmentList());
        // 把第 6 站推到 +5 格（原始是 +2 ⇒ 相邻步长 5 > MAX_CENTER_STEP=2）
        BlockPos far = new BlockPos(12 + 5, 64, 0);
        segments.set(6, new RoadSegmentPlacement(far, List.of(far)));
        RoadData broken = withSegments(base, segments, base.targetY(), List.of());
        RoadDataValidator.ValidationResult r = RoadDataValidator.validateFinalRoad(broken);
        assertFalse(r.valid(), "相邻站跨 5 格（上限 2）必须被拒绝 —— 否则路会撕开");
        assertEquals("invalid-center-step", r.reason(), "实际 " + r.reason());
    }

    @Test
    void 缺失的跨度列表在构造道路时归一为空表() {
        RoadData base = road(11);
        RoadData built = withSegments(base, base.roadSegmentList(), base.targetY(), null);
        assertEquals(List.of(), built.spans());
        assertTrue(RoadDataValidator.validateFinalRoad(built).valid());
    }

    // ══════════ 五、invalid-span-endpoint：span 端点不在站点上 ══════════

    @Test
    void span_端点不在任何站点上时必须拒绝() {
        RoadData base = road(11);
        // 端点故意用一个不存在的坐标
        RoadSpan stray = new RoadSpan(new BlockPos(999, 64, 999),
                base.roadSegmentList().get(9).middlePos(), SpanType.BRIDGE);
        RoadData broken = withSegments(base, base.roadSegmentList(), base.targetY(), List.of(stray));
        RoadDataValidator.ValidationResult r = RoadDataValidator.validateFinalRoad(broken);
        assertFalse(r.valid(), "span 端点找不到站索引必须被拒绝");
        assertEquals("invalid-span-endpoint", r.reason(), "实际 " + r.reason());
    }

    @Test
    void 单站保护缺口是合法的例外() {
        // 校验器明确允许「只占一个站」的 PROTECTED_GAP（窄建筑可能只压到一个采样站）
        RoadData base = road(11);
        RoadSpan oneStation = new RoadSpan(
                base.roadSegmentList().get(4).middlePos(),
                base.roadSegmentList().get(4).middlePos(), SpanType.PROTECTED_GAP);
        RoadData ok = withSegments(base, base.roadSegmentList(), base.targetY(),
                List.of(oneStation));
        RoadDataValidator.ValidationResult r = RoadDataValidator.validateFinalRoad(ok);
        assertTrue(r.valid(),
                "★ 单站 PROTECTED_GAP 是**明确允许**的例外（注释：窄建筑可能只占一个采样站）。"
                        + "若这里红了，说明那个例外被删掉了 —— 窄建筑的路会被整条丢弃。"
                        + "实际 reason=" + r.reason() + " detail=" + r.detail());
    }

    // ══════════ 六、invalid-height-step：相邻 targetY 差太大 ══════════

    @Test
    void 连续高度跳变超过例外次数时必须拒绝() {
        RoadData base = road(20);
        List<Integer> heights = new ArrayList<>(base.targetY());
        // 让第 1..8 站高度每隔一站跳 2 格 ⇒ 产生 4 次以上 >MAX_HEIGHT_STEP 的跳变，
        // 超过 MAX_HEIGHT_STEP_EXCEPTIONS(3) 的容忍上限
        for (int i = 1; i < heights.size(); i++) {
            heights.set(i, 64 + (i % 2 == 0 ? 0 : 2));
        }
        RoadData broken = withSegments(base, base.roadSegmentList(), heights, List.of());
        RoadDataValidator.ValidationResult r = RoadDataValidator.validateFinalRoad(broken);
        assertFalse(r.valid(), "连续高度跳变超过容忍次数必须被拒绝 —— 否则会挖出断崖");
        assertEquals("invalid-height-step", r.reason(), "实际 " + r.reason());
    }

    @Test
    void 两格间距的稀疏站仍允许在中间补步() {
        RoadData base = road(11);
        List<Integer> heights = new ArrayList<>(base.targetY());
        heights.set(5, 66);   // 单次跳 2 格，在 MAX_HEIGHT_STEP_EXCEPTIONS(3) 之内
        RoadData ok = withSegments(base, base.roadSegmentList(), heights, List.of());
        RoadDataValidator.ValidationResult r = RoadDataValidator.validateFinalRoad(ok);
        assertTrue(r.valid(), r::detail);
    }

    @Test
    void publicationChecksTheActualDeckLengthAfterHeightDriftAndConfigChanges() {
        var base = road(15);
        var stations = base.roadSegmentList();
        var span = new RoadSpan(stations.get(1).middlePos().above(), stations.get(13).middlePos().below(), SpanType.BRIDGE);
        var road = withSegments(base, stations, base.targetY(), List.of(span));
        var config = new ModConfig();
        config.bridge().setUseBuoysInstead(false);
        for (int max : new int[]{24, 16, 24}) {
            config.bridge().setMaxLengthBlocks(max);
            try (var ignored = ConfigService.useRouteSettings(config.snapshot())) {
                var result = RoadDataValidator.validateForPublication(road);
                if (max == 16) {
                    assertEquals("bridge-over-length-limit", result.reason());
                    assertEquals(1, result.index());
                } else assertTrue(result.valid(), result::detail);
            }
        }
    }

    @Test
    void spanErrorsPrecedeHardStepsWhichPrecedeExcessShortSteps() {
        var base = road(8);
        var stations = base.roadSegmentList();
        var heights = List.of(64, 66, 64, 66, 64, 64, 64, 68);
        var cliff = withSegments(base, stations, heights, List.of());
        var result = RoadDataValidator.validateFinalRoad(cliff);
        assertEquals("height-step-over-hard-limit", result.reason());
        assertEquals(7, result.index());

        var bridge = new RoadSpan(stations.get(2).middlePos(), stations.get(4).middlePos(), SpanType.BRIDGE);
        var junction = new RoadSpan(stations.get(5).middlePos(), stations.get(3).middlePos(), SpanType.TUNNEL_JUNCTION);
        var overlap = withSegments(base, stations, heights, List.of(bridge, junction));
        result = RoadDataValidator.validateFinalRoad(overlap);
        assertEquals("junction-crossing-overlap", result.reason());
        assertEquals(3, result.index());

        // 扫完跨度的端点后，才按站号检查已解析的重叠区。
        var invalid = new RoadSpan(stations.get(6).middlePos(), new BlockPos(100, 64, 0), SpanType.BRIDGE);
        var broken = withSegments(base, stations, heights, List.of(bridge, junction, invalid));
        assertEquals("invalid-span-endpoint", RoadDataValidator.validateFinalRoad(broken).reason());
    }

    @Test
    void 首次高度跳变也不能越过硬上限() {
        RoadData base = road(11);
        for (int delta : new int[]{3, -15, 30}) {
            // 只留一次跳变，证明不是靠例外次数耗尽才拒绝断崖。
            List<Integer> heights = new ArrayList<>(base.targetY());
            for (int i = 5; i < heights.size(); i++) heights.set(i, 64 + delta);
            RoadData cliff = withSegments(base, base.roadSegmentList(), heights, List.of());
            var result = RoadDataValidator.validateFinalRoad(cliff);
            assertFalse(result.valid());
            assertEquals("height-step-over-hard-limit", result.reason());
            assertEquals(5, result.index());
            assertEquals(heights, RoadDataValidator.normalizeLegacyRoad(cliff).targetY(),
                    "读盘时仍保留旧档纵断面");
            var repaired = RoadDataValidator.repairFinalHeightSteps(cliff);
            assertEquals(heights.getFirst(), repaired.targetY().getFirst(), "不能移走低位或高位的起点");
            assertEquals(heights.getLast(), repaired.targetY().getLast(), "不能移走低位或高位的终点");
            assertTrue(RoadDataValidator.isValidFinalRoad(repaired), "无解处保留缺口后，两侧仍可交付");
            assertEquals(delta != 3, repaired.hasProtectedGap(), "长度足够时直接接坡，长度不足时隔开断崖");
        }
    }
}
