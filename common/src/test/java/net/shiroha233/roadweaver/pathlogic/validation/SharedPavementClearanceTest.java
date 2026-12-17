package net.shiroha233.roadweaver.pathlogic.validation;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.decoration.system.AboveColumnClearer;
import net.shiroha233.roadweaver.pathlogic.construction.ConstructionSpanMasks;
import net.shiroha233.roadweaver.pathlogic.construction.SegmentPaver;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 封存 B304 道路的八处共列反例，不能用中心线连续代替实际铺面与净空相容。 */
class SharedPavementClearanceTest {
    private String previousProfileMode;

    @Test
    void a1056SharedTunnelColumnsPlanTheSamePhysicalHalfSlab() throws Exception {
        RoadData road;
        try (var stream = getClass().getResourceAsStream("/construction/1056-a103-r3-road.json.gz");
             var gzip = new java.util.zip.GZIPInputStream(Objects.requireNonNull(stream));
             var reader = new InputStreamReader(gzip, StandardCharsets.UTF_8)) {
            road = RoadData.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseReader(reader)).getOrThrow();
        }
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = ConstructionSpanMasks.of(road, 0);
        var column = new BlockPos(1592, 104, -910);
        assertTrue(SegmentPaver.plannedTunnelPavement(road, 564, centers, profile, masks).stream()
                .anyMatch(cell -> cell.position().equals(column)
                        && cell.material() == SegmentPaver.PavementMaterial.SLAB_CHOICE));
        var higher = SegmentPaver.plannedTunnelPavement(road, 567, centers, profile, masks).stream()
                .filter(cell -> cell.position().equals(column)).toList();
        assertEquals(List.of(new SegmentPaver.PavementCell(column, 105,
                SegmentPaver.PavementMaterial.BOTTOM_SLAB)), higher,
                "高站路基和低站上层半砖占同一实际格时，必须统一为底半砖");
        assertTrue(RoadDataValidator.validateForPublication(road).valid(),
                "真实共列已统一铺面形状后保留可用路线");
    }

    @org.junit.jupiter.api.BeforeEach
    void selectDpForDpRegression() {
        previousProfileMode = System.getProperty("roadweaver.profileSolver");
        System.setProperty("roadweaver.profileSolver", "dp");
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProfileMode() {
        if (previousProfileMode == null) System.clearProperty("roadweaver.profileSolver");
        else System.setProperty("roadweaver.profileSolver", previousProfileMode);
    }

    private record Fixture(String name, int sourceFirst, int first, int last, BlockPos column, RoadData road) {
        @Override
        public String toString() {
            return name;
        }
    }

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    static Stream<Fixture> frozenPairs() throws Exception {
        var resource = SharedPavementClearanceTest.class.getResourceAsStream(
                "/construction/e17-shared-pavement.json");
        try (var reader = new InputStreamReader(Objects.requireNonNull(resource), StandardCharsets.UTF_8)) {
            var root = JsonParser.parseReader(reader).getAsJsonObject();
            // 输入是 0.9.304 冻结分片，并非后续隔离服的结果。只裁前后两站，保留原断面和标记。
            assertEquals("evidence_304_B/roads-before/891091074327736985.g11.nbt",
                    root.get("source").getAsString());
            assertEquals("a312cd355411dccf9184c1fd0f0e571d10362fba8d530fd6f99d76ccb9ddf5e0",
                    root.get("source_sha256").getAsString());
            var cases = root.getAsJsonArray("cases");
            assertEquals(8, cases.size());
            return java.util.stream.StreamSupport.stream(cases.spliterator(), false)
                    .map(value -> fixture(value.getAsJsonObject())).toList().stream();
        }
    }

    private static Fixture fixture(JsonObject value) {
        var column = value.getAsJsonArray("column");
        return new Fixture(value.get("name").getAsString(), value.get("source_first").getAsInt(),
                value.get("first").getAsInt(), value.get("last").getAsInt(),
                new BlockPos(column.get(0).getAsInt(), column.get(1).getAsInt(), column.get(2).getAsInt()),
                RoadData.CODEC.parse(JsonOps.INSTANCE, value.get("road")).getOrThrow());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("frozenPairs")
    void publishedProfileMustKeepEveryHigherPavementOutsideTheLowerClearance(Fixture fixture) {
        var road = fixture.road();
        assertEquals(fixture.name(), (fixture.sourceFirst() + fixture.first()) + "-"
                + (fixture.sourceFirst() + fixture.last()));
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        var profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var config = ConfigService.get();
        var masks = ConstructionSpanMasks.of(road, config.bridgeRampSegments());
        var mode = SegmentPaver.pavementMode(road);
        var first = cellsAt(fixture, fixture.first(), centers, profile, masks, mode);
        var last = cellsAt(fixture, fixture.last(), centers, profile, masks, mode);
        assertFalse(first.isEmpty(), "原高位站必须确实铺到争用列");
        assertFalse(last.isEmpty(), "原低位站必须确实铺到争用列");
        int firstY = first.getFirst().materialY();
        int lastY = last.getFirst().materialY();
        assertTrue(Math.abs((long) firstY - lastY) >= 2, "夹具必须保留原路腿高差");
        var higher = firstY > lastY ? first : last;
        int lowerStation = firstY < lastY ? fixture.first() : fixture.last();
        int floor = Math.min(firstY, lastY);
        int height = masks.tunnelAt(lowerStation) ? config.tunnelClearHeight() : config.roadClearHeight();
        long ceiling = (long) floor + AboveColumnClearer.clearExtent(masks.tunnelAt(lowerStation), height).topDy();
        assertTrue(higher.stream().anyMatch(cell -> cell.position().getY() >= floor
                        && cell.position().getY() <= ceiling),
                "真实高位铺面必须侵入低站正式清空范围，不能只依赖中心线高差");

        var clash = RoadDataValidator.findFootprintClash(road, List.of(), ignored -> false);
        assertNotNull(clash, "连续接坡豁免不能吞掉实际铺面冲突");
        assertNotNull(clash.pavementConflict(), "拒绝必须携带真实铺面与低站净空见证");
        assertEquals(fixture.first(), clash.earlier());
        assertEquals(fixture.last(), clash.later());
        assertEquals(fixture.column().getX(), clash.pavementConflict().pavement().getX());
        assertEquals(fixture.column().getZ(), clash.pavementConflict().pavement().getZ());
        assertTrue(RoadDataValidator.validateFinalRoad(road).valid(), "冻结片段应先通过基础结构校验");
        var publication = RoadDataValidator.validateForPublication(road);
        assertFalse(publication.valid(), "共列路幅不可施工的道路不得发布");
        assertEquals("full-width-clearance-conflict", publication.reason());
        assertTrue(publication.detail().contains("pavementConflict="), "发布拒绝必须保留可定位细节");
    }

    @Test
    void explicitTunnelJunctionKeepsItsTunnelPavingAndClearHeight() throws Exception {
        var fixture = frozenPairs().filter(value -> value.name().equals("49-52")).findFirst().orElseThrow();
        var source = fixture.road();
        var spans = source.spans().stream().map(span -> new RoadSpan(span.start(), span.end(),
                span.type() == SpanType.TUNNEL ? SpanType.TUNNEL_JUNCTION : span.type())).toList();
        var road = new RoadData(source.width(), source.roadType(), source.materials(), source.slabMaterials(),
                source.roadSegmentList(), spans, source.targetY(), source.ownerA2dKey(), source.ownerB2dKey());
        assertFalse(ConstructionSpanMasks.of(road, 0).tunnelAt(fixture.first()),
                "回归必须覆盖没有 TUNNEL 物理标记的独立洞内路口");
        var clash = RoadDataValidator.findFootprintClash(road, List.of(), ignored -> false);
        assertNotNull(clash);
        var witness = clash.pavementConflict();
        assertNotNull(witness, "显式洞内路口应使用同一逐列洞身铺面");
        assertEquals(fixture.first(), witness.pavedStation());
        assertEquals(fixture.last(), witness.clearingStation());
        var config = ConfigService.get();
        assertEquals((long) witness.clearanceMinY()
                        + AboveColumnClearer.clearExtent(true, config.tunnelClearHeight()).topDy(),
                witness.clearanceMaxY(), "洞内路口清空高度必须跟实际洞身铺路入口一致");
        assertFalse(RoadDataValidator.validateForPublication(road).valid());
    }

    @Test
    void originalSparseTunnelCornerNeedsFullWidthRepairBeforePublication() throws Exception {
        var resource = SharedPavementClearanceTest.class.getResourceAsStream(
                "/construction/1056-sparse-corner.json");
        Fixture fixture;
        try (var reader = new InputStreamReader(Objects.requireNonNull(resource), StandardCharsets.UTF_8)) {
            var root = JsonParser.parseReader(reader).getAsJsonObject();
            assertEquals("fabric/src/gametest/java/net/shiroha233/roadweaver/pathlogic/construction/"
                            + "DiagonalPavementGameTest.java#sealedTunnelSparseCornerKeepsHalfStepsAcrossChunks",
                    root.get("source").getAsString());
            fixture = fixture(root.getAsJsonObject("case"));
        }
        var road = fixture.road();
        // 保留旧 GameTest 全部 21 站和 180 列，中心可通不能替代每个定稿路幅的净空。
        assertEquals(21, road.roadSegmentList().size());
        assertEquals(180, road.roadSegmentList().stream().mapToInt(station -> station.positions().size()).sum());
        assertEquals(28011, road.ownerA2dKey());
        assertEquals(28012, road.ownerB2dKey());
        assertEquals(147, road.targetY().get(7));
        assertEquals(148, road.targetY().get(9));
        var centers = road.roadSegmentList().stream().map(RoadSegmentPlacement::middlePos).toList();
        int[] profile = road.targetY().stream().mapToInt(Integer::intValue).toArray();
        var masks = ConstructionSpanMasks.of(road, ConfigService.get().bridgeRampSegments());
        var mode = SegmentPaver.pavementMode(road);
        assertEquals(List.of(new SegmentPaver.PavementCell(new BlockPos(8, 146, 0), 147,
                        SegmentPaver.PavementMaterial.BASE)),
                cellsAt(fixture, 7, centers, profile, masks, mode));
        assertEquals(List.of(new SegmentPaver.PavementCell(new BlockPos(8, 148, 0), 149,
                        SegmentPaver.PavementMaterial.BASE)),
                cellsAt(fixture, 9, centers, profile, masks, mode));

        var clash = RoadDataValidator.findFootprintClash(road, List.of(), ignored -> false);
        assertNotNull(clash, "相邻中心只差一格时，实际逐列插值仍可能产生两格高差");
        assertEquals(7, clash.earlier());
        assertEquals(9, clash.later());
        var witness = clash.pavementConflict();
        assertNotNull(witness);
        assertEquals(9, witness.pavedStation());
        assertEquals(7, witness.clearingStation());
        assertEquals(new BlockPos(8, 148, 0), witness.pavement());
        assertEquals(147, witness.clearanceMinY());
        assertEquals(147L + AboveColumnClearer.clearExtent(true,
                ConfigService.get().tunnelClearHeight()).topDy(), witness.clearanceMaxY());
        assertTrue(RoadDataValidator.validateFinalRoad(road).valid());
        var publication = RoadDataValidator.validateForPublication(road);
        assertFalse(publication.valid(), "旧中心通行夹具须先修复整幅，不能跳过发布终验");
        assertEquals("full-width-clearance-conflict", publication.reason());
        assertTrue(publication.detail().contains("pavementConflict="));
    }

    private static List<SegmentPaver.PavementCell> cellsAt(Fixture fixture, int station,
            List<BlockPos> centers, int[] profile, ConstructionSpanMasks.Masks masks,
            SegmentPaver.PavementMode mode) {
        return SegmentPaver.plannedPavementGeometry(fixture.road(), station, centers, profile, masks,
                        masks.tunnelAt(station), mode).stream()
                .filter(cell -> cell.position().getX() == fixture.column().getX()
                        && cell.position().getZ() == fixture.column().getZ()).toList();
    }
}
