/* 文件职责：路口合并核心判据的契约测试 —— 单 junction 选择、代价口径、候选预筛。 */
package net.shiroha233.roadweaver.pathlogic.junction;

import java.util.ArrayList;
import java.util.List;
import net.shiroha233.roadweaver.pathlogic.postprocess.JunctionTrimOps;

import net.minecraft.core.BlockPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.pathlogic.validation.RoadDataValidator;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 离线覆盖路口候选选择、主路资格与施工长度。每条次路只吸附一条主走廊，选择时始终对照原候选。
 */
class JunctionSelectionCoreTest {

    /** 站距两格、高度相同，保证测试候选满足终验的中心步长约束。 */
    private static RoadData road(int x0, int z, int n) {
        List<RoadSegmentPlacement> segments = new ArrayList<>();
        List<Integer> heights = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            BlockPos center = new BlockPos(x0 + i * 2, 64, z);
            segments.add(new RoadSegmentPlacement(center, List.of(center)));
            heights.add(64);
        }
        return new RoadData(4, 1, List.of(), List.of(), segments, List.of(), heights, 1L, 2L);
    }

    @Test
    void owners_为空时原样返回且没有_donor() {
        RoadData secondary = road(0, 0, 12);
        ExistingRoadJunctionService.JunctionSelection s =
                ExistingRoadJunctionService.selectSingleNetworkJunction(List.of(), secondary);
        assertNotNull(s, "空 owners 也必须返回一个选择对象，不能返回 null");
        assertSame(secondary, s.road(), "没有候选时返回的必须是传入的那条路本身（不是副本）");
        assertNull(s.donor(), "没有候选就没有 donor");
    }

    @Test
    void secondary_为_null_时不崩() {
        ExistingRoadJunctionService.JunctionSelection s =
                ExistingRoadJunctionService.selectSingleNetworkJunction(
                        List.of(road(0, 0, 12)), null);
        assertNotNull(s, "secondary 为 null 也必须返回对象而不是抛异常");
        assertNull(s.road(), "secondary 为 null 时 road 也应为 null");
        assertNull(s.donor(), "secondary 为 null 时不可能选出 donor");
    }

    @Test
    void owners_里的_null_元素被忽略() {
        RoadData secondary = road(0, 0, 12);
        List<RoadData> owners = new ArrayList<>();
        owners.add(null);
        owners.add(secondary);
        owners.add(null);
        ExistingRoadJunctionService.JunctionSelection s =
                ExistingRoadJunctionService.selectSingleNetworkJunction(owners, secondary);
        assertSame(secondary, s.road(), "null 候选必须被剔除，不许影响结果");
        assertNull(s.donor(), "剔除 null 与自身后无候选");
    }

    @Test
    void 自排除_owners_里只有自己时不会把自己当_donor() {
        RoadData secondary = road(0, 0, 11);
        ExistingRoadJunctionService.JunctionSelection s =
                ExistingRoadJunctionService.selectSingleNetworkJunction(List.of(secondary), secondary);
        assertSame(secondary, s.road(), "自己不许被当成 donor（否则会生成零长度 reuse span）");
        assertNull(s.donor(), "自排除后没有候选 ⇒ donor 必须是 null");
    }

    @Test
    void 保留绕行后仍接回原端点的可用路口() {
        var current = road(0, 0, 11);
        var stations = new ArrayList<RoadSegmentPlacement>();
        for (int z = 0; z < 12; z++) stations.addAll(road(0, z, 1).roadSegmentList());
        stations.addAll(road(0, 12, 11).roadSegmentList());
        for (int z = 11; z >= 0; z--) stations.addAll(road(20, z, 1).roadSegmentList());
        var detour = new RoadData(4, 1, List.of(), List.of(), stations,
                List.of(new RoadSpan(stations.get(12).middlePos(), stations.get(13).middlePos(), SpanType.JUNCTION_ANCHOR)),
                java.util.Collections.nCopies(stations.size(), 64), 1, 2);
        assertEquals(44, JunctionTrimOps.ordinaryConstructionLength(detour), 1e-9);
        assertTrue(RoadDataValidator.isValidFinalRoad(detour));
        assertTrue(ExistingRoadJunctionService.isAcceptableCandidate(current, detour));
    }

    @Test
    void 多条主路中选择实际可复用的一条() {
        var secondary = road(0, 0, 40);
        var primary = road(0, 4, 40);
        var donor = new RoadData(4, 1, List.of(), List.of(), primary.roadSegmentList(), List.of(),
                primary.targetY(), 3, 4);
        var result = ExistingRoadJunctionService.selectSingleNetworkJunction(List.of(secondary, donor), secondary);
        assertSame(donor, result.donor());
        assertTrue(JunctionTrimOps.networkReuseStationCount(result.road()) > 0);
        assertTrue(RoadDataValidator.isValidFinalRoad(result.road()));
    }

    @Test
    void stackedPrimaryRetainsBothConstructionLayersAtTheActualJunction() {
        var centers = new ArrayList<BlockPos>();
        for (int x = 0; x <= 20; x++) centers.add(new BlockPos(x, 64, 0));
        for (int z = 1; z <= 56; z++) centers.add(new BlockPos(20, 64 + z / 7, z));
        for (int x = 21; x <= 40; x++) centers.add(new BlockPos(x, 72, 56));
        for (int z = 55; z >= 0; z--) centers.add(new BlockPos(40, 72 + (56 - z) / 7, z));
        for (int x = 39; x >= 0; x--) centers.add(new BlockPos(x, 80, 0));
        // 真实盘山路回到同一列的高层，后遍历到的高程不能覆盖低层路口。
        var primary = new RoadData(1, 0, List.of(), List.of(), centers.stream()
                .map(p -> new RoadSegmentPlacement(p, List.of(p))).toList(), List.of(),
                centers.stream().map(BlockPos::getY).toList(), 1, 2);
        assertTrue(RoadDataValidator.validateFinalRoad(primary).valid());
        for (int y : new int[]{64, 80}) {
            for (boolean reverse : new boolean[]{false, true}) {
                var points = java.util.stream.IntStream.rangeClosed(-20, 20)
                        .mapToObj(z -> new BlockPos(10, y, z)).toList();
                var ordered = reverse ? points.reversed() : points;
                var branch = new RoadData(1, 0, List.of(), List.of(), ordered.stream()
                        .map(p -> new RoadSegmentPlacement(p, List.of(p))).toList(), List.of(),
                        java.util.Collections.nCopies(ordered.size(), y), reverse ? 2 : 3, reverse ? 3 : 2);
                var joined = ExistingRoadJunctionService.trimRoadDataToRoad(primary, branch);
                assertNotNull(joined, "同列存在真实同层铺面时应能接入，高程 " + y);
                assertEquals(21, joined.roadSegmentList().size());
                var contact = reverse ? joined.roadSegmentList().getFirst() : joined.roadSegmentList().getLast();
                assertEquals(new BlockPos(10, y, 0), contact.middlePos());
                assertTrue(RoadDataValidator.validateFinalRoad(joined).valid());
                assertTrue(NetworkJunctionDependencies.supports(primary, joined));
            }
        }
        var separated = java.util.stream.IntStream.rangeClosed(-20, 20)
                .mapToObj(z -> new BlockPos(10, 72, z)).toList();
        var middleLayer = new RoadData(1, 0, List.of(), List.of(), separated.stream()
                .map(p -> new RoadSegmentPlacement(p, List.of(p))).toList(), List.of(),
                java.util.Collections.nCopies(separated.size(), 72), 3, 2);
        assertNull(ExistingRoadJunctionService.trimRoadDataToRoad(primary, middleLayer),
                "上下两层都不接触的中间高度不能被连通");
    }

    @Test
    void 施工长度为空不能代替合法性判断() {
        assertEquals(Double.POSITIVE_INFINITY, JunctionTrimOps.ordinaryConstructionLength(null));
        var empty = road(0, 0, 0);
        assertEquals(0.0D, JunctionTrimOps.ordinaryConstructionLength(empty), 1e-9D);
        assertFalse(ExistingRoadJunctionService.isAcceptableCandidate(road(0, 0, 11), empty));
    }

    @Test
    void constructionLength_直线等于首末站距() {
        RoadData straight = road(0, 0, 11);   // 10 段 × 2 格 = 20
        assertEquals(20.0D, JunctionTrimOps.ordinaryConstructionLength(straight), 1e-9D,
                "无 reuse 的直线，构造长度必须等于逐段长度之和");
    }

    @Test
    void constructionLength_把整段_NETWORK_REUSE_排除在外() {
        // 把「全部站点」标成 NETWORK_REUSE ⇒ 这段不需要新建 ⇒ 构造长度应为 0
        RoadData straight = road(0, 0, 11);
        RoadData allReused = withSpan(straight, straight.roadSegmentList().get(0).middlePos(),
                straight.roadSegmentList().get(10).middlePos(), SpanType.NETWORK_REUSE);
        assertEquals(0.0D, JunctionTrimOps.ordinaryConstructionLength(allReused), 1e-9D,
                "★ 这是合并之所以划算的根基：让出给既有路的段不算我们的构造成本。"
                        + "若这里不为 0，合并永远不会被选中，"
                        + "「避免在已有路上再铺一条」这个功能等于失效");
    }

    @Test
    void constructionLength_部分_reuse_只扣掉那段() {
        RoadData straight = road(0, 0, 11);   // 20 格
        // 把站 3..7 标 reuse ⇒ 被跳过的段是 4..7（4 段 × 2 格 = 8 格）⇒ 剩 12 格
        List<RoadSegmentPlacement> seg = straight.roadSegmentList();
        RoadData partial = withSpan(straight,
                seg.get(3).middlePos(), seg.get(7).middlePos(), SpanType.NETWORK_REUSE);
        assertEquals(12.0D, JunctionTrimOps.ordinaryConstructionLength(partial), 1e-9D,
                "部分 reuse 必须只扣掉被复用的那几段，不能把整条路都当免费");
    }

    /** 复制一条路并加一个指定类型的 span。 */
    private static RoadData withSpan(RoadData src, BlockPos from, BlockPos to, SpanType type) {
        return new RoadData(src.width(), src.roadType(), src.materials(), src.slabMaterials(),
                src.roadSegmentList(), List.of(new RoadSpan(from, to, type)),
                src.targetY(), src.ownerA2dKey(), src.ownerB2dKey());
    }


    @Test
    void plausibleDonor_对_null_返回_false() {
        assertFalse(ExistingRoadJunctionService.plausibleDonor(null, road(0, 0, 8), false),
                "null 主路不许当候选");
        assertFalse(ExistingRoadJunctionService.plausibleDonor(road(0, 0, 8), null, false),
                "null 次路不许当候选");
    }

    @Test
    void plausibleDonor_在包围盒超出门槛时返回_false() {
        RoadData near = road(0, 0, 8);
        RoadData far = road(0, 100000, 8);
        assertFalse(ExistingRoadJunctionService.plausibleDonor(far, near, false),
                "包围盒相距 10 万格，远超吸附阈值 ⇒ 纯几何早退必须把它排除掉"
                        + "（否则每个候选都要跑一次真实连接，代价白花）");
    }


    @Test
    void isAcceptableCandidate_拒绝_null_与自身() {
        RoadData current = road(0, 0, 11);
        assertFalse(ExistingRoadJunctionService.isAcceptableCandidate(current, null),
                "null 候选不可接受");
        assertFalse(ExistingRoadJunctionService.isAcceptableCandidate(current, current),
                "候选等于当前路时不可接受（没有意义）");
    }

}
