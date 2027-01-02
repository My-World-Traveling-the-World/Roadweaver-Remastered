/* 文件职责：StructureBoxIndex 的等价性钉 —— 索引结果必须与线性扫描一致（不漏）。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@link StructureBoxIndex} 的回归测试。
 *
 * <h2>钉什么</h2>
 * <ol>
 *   <li><b>不漏</b>：随机盒 + 随机查询矩形，索引返回的集合必须<b>包含</b>线性扫描
 *       判出的所有相交盒。这是索引唯一的正确性要求。</li>
 *   <li><b>超集可以更胖，但不许更瘦</b>：索引允许返回多余的候选（它只按桶粗筛），
 *       所以断言方向只能是「包含」，不能写成「相等」。</li>
 *   <li><b>边界</b>：空索引、null 输入、跨多个桶的长盒、负坐标。</li>
 * </ol>
 */
class StructureBoxIndexTest {
    @Test
    void primitiveChunkLookupKeepsTheFirstHitAndImmutablePublicBuckets() {
        var wall = new BlockPos(-18, 65, 31);
        var pieces = new ArrayList<OwnedStructureBox>();
        for (int i = 0; i < 2; i++) {
            pieces.add(new OwnedStructureBox(new StructureOwnerKey(i, "test:wall"),
                    BoundingBox.fromCorners(wall, wall), java.util.Map.of(wall, Blocks.OAK_PLANKS.defaultBlockState())));
        }
        var snapshot = PlanningSnapshot.forRoute(null, pieces);
        var buckets = snapshot.boxesByChunk();
        var first = buckets.get(ChunkPos.asLong(wall)).getFirst();
        assertThrows(UnsupportedOperationException.class, () -> buckets.entrySet().iterator().next().setValue(List.of()));
        assertThrows(UnsupportedOperationException.class, () -> buckets.get(ChunkPos.asLong(wall)).clear());
        var standard = new PlanningSnapshot(snapshot.boxes(), java.util.Map.copyOf(buckets),
                snapshot.endpointOwners(), snapshot.forcedVerticalOwners(), snapshot.resolvedStarts(),
                snapshot.coveredCandidateChunks(), snapshot.roadRadius());
        for (var current : List.of(snapshot, standard)) {
            assertSame(first, current.findBuildingCollision(-16, 33, 62, 70, 2));
            assertNull(current.findBuildingCollision(-16, 33, 62, 70, 1));
            assertSame(first, current.findConstructionCollision(-18, 31, 65, 65, 65));
        }
    }

    @Test
    void nearbyQueryAvoidsTraversingUnrelatedChunkBuckets() {
        var piece = new OwnedStructureBox(new StructureOwnerKey(1L, "test:house"),
                new BoundingBox(-1, 62, 0, 2, 65, 1));
        var buckets = new java.util.HashMap<Long, List<OwnedStructureBox>>() {
            @Override public java.util.Collection<List<OwnedStructureBox>> values() {
                throw new AssertionError("查询端点只应读取附近的桶");
            }
        };
        buckets.put(ChunkPos.asLong(-1, 0), List.of(piece));
        buckets.put(ChunkPos.asLong(0, 0), List.of(piece));
        var local = StructureBoxIndex.fromChunkBuckets(buckets);
        assertEquals(List.of(piece), local.query(-1, 0, 1, 1));
        assertEquals(2, StructureBoxIndex.fromChunkBuckets(new java.util.HashMap<>(buckets)).size());
    }

    @Test
    void endpointVillageUsesActualWallsAndKeepsItsWalkableFloor() {
        var owner = new StructureOwnerKey(0L, "minecraft:village_plains");
        var floor = new BlockPos(15, 63, -1);
        var wall = floor.above(2);
        var piece = new OwnedStructureBox(owner, new BoundingBox(12, 60, -4, 18, 76, 2),
                java.util.Map.of(floor, Blocks.DIRT_PATH.defaultBlockState(),
                        floor.south(), Blocks.DIRT_PATH.defaultBlockState(),
                        wall, Blocks.STONE_BRICKS.defaultBlockState(),
                        floor.south().above(), Blocks.SHORT_GRASS.defaultBlockState()));
        var connection = new StructureConnection(floor.above(), floor.east(80).above());
        var snapshot = PlanningSnapshot.forRoute(connection, List.of(piece), Set.of(), Set.of(), Set.of(owner));

        assertTrue(snapshot.blocks(floor.above(), 0), "规划必须看见村口站高以上的实墙");
        assertSame(piece, snapshot.findBuildingCollision(15, -1, 62, 70, 0), "局修须定位同一面墙");
        assertSame(piece, snapshot.findConstructionCollision(15, -1, 62, 70, 64), "终验须保护同一面墙");
        assertFalse(snapshot.blocks(floor.south().above(), 0), "村道地板、草及空包围盒不能挡住接入");
        assertNull(snapshot.findConstructionCollision(15, 0, 62, 70, 64));
        assertFalse(snapshot.blocks(floor.above(14), 0), "上层道路不得被下层墙体误挡");
        assertFalse(snapshot.blocks(floor.below(12), 0), "深处隧道不得被地表建筑投影误挡");
    }

    @Test
    void endpointVillageShoulderIsCheckedAcrossChunkBoundaries() {
        var owner = new StructureOwnerKey(0L, "ctov:small/village_dark_forest");
        var wall = new BlockPos(16, 65, -1);
        var piece = new OwnedStructureBox(owner, BoundingBox.fromCorners(wall, wall),
                java.util.Map.of(wall, Blocks.OAK_PLANKS.defaultBlockState()));
        var connection = new StructureConnection(wall.west(20), wall.east(80));
        var snapshot = PlanningSnapshot.forRoute(connection, List.of(piece), Set.of(), Set.of(), Set.of(owner));
        var center = new BlockPos(14, 64, -1);

        assertFalse(snapshot.blocks(center, 0), "中心线本身没有实墙");
        assertTrue(snapshot.blocks(center, 2), "路肩跨过区块边界后仍须看见村口实墙");
        assertSame(piece, snapshot.findBuildingCollision(14, -1, 62, 70, 2));
        assertSame(snapshot, snapshot.forceVerticalOwner(owner), "村口不得因重试被整列禁行");
    }

    @Test
    void endpointVillageClearanceFollowsTheRouteConfiguration() {
        var config = net.shiroha233.roadweaver.config.ConfigService.get().roadAppearance();
        int previous = config.roadClearHeight();
        var owner = new StructureOwnerKey(0L, "minecraft:village_plains");
        var connection = new StructureConnection(new BlockPos(0, 64, 0), new BlockPos(80, 64, 0));
        try {
            for (int height : new int[]{68, 71}) {
                var roof = new BlockPos(0, height, 0);
                var piece = new OwnedStructureBox(owner, BoundingBox.fromCorners(roof, roof),
                        java.util.Map.of(roof, Blocks.OAK_PLANKS.defaultBlockState()));
                var snapshot = PlanningSnapshot.forRoute(connection, List.of(piece), Set.of(), Set.of(), Set.of(owner));
                assertSame(piece, snapshot.findCollision(0, 0, height, height),
                        "洞壳和清障逐体素查询必须仍能命中实块，不能再次上移两格");
                for (int clearance : new int[]{4, 8}) {
                    config.setRoadClearHeight(clearance);
                    boolean blocked = clearance == 8;
                    assertEquals(blocked, snapshot.blocks(connection.from(), 0), "村口规划不得使用固定六格上界");
                    assertEquals(blocked, snapshot.blocksEndpointBuildingFootprint(connection.from()));
                    assertEquals(blocked, snapshot.findConstructionCollision(0, 0, 62, 63 + clearance, 64) != null);
                }
            }
        } finally {
            config.setRoadClearHeight(previous);
        }
    }

    /** 造一个带 owner 的结构盒。 */
    private static OwnedStructureBox box(int minX, int minZ, int maxX, int maxZ) {
        return new OwnedStructureBox(
                new StructureOwnerKey(0L, "test:probe"),
                BoundingBox.fromCorners(new BlockPos(minX, 0, minZ), new BlockPos(maxX, 63, maxZ)),
                (net.shiroha233.roadweaver.pathlogic.structures.PieceOccupancy) null);
    }

    @Test
    void mergeReusesNegativeBucketsButOnlyGrantsAccessAboveTheEndpointFloor() {
        var owner = new StructureOwnerKey(11L, "test:remote");
        var building = new OwnedStructureBox(owner, new BoundingBox(-21, 60, -18, -17, 71, -15),
                java.util.Map.of(new BlockPos(-19, 65, -16), Blocks.OAK_PLANKS.defaultBlockState(),
                        new BlockPos(-20, 63, -16), Blocks.DIRT_PATH.defaultBlockState()));
        var far = new StructureConnection(new BlockPos(-100, 64, -20), new BlockPos(100, 64, -20));
        var base = PlanningSnapshot.forRoute(far, List.of(building), Set.of(), Set.of(), Set.of());
        assertSame(building, base.findCollision(-19, -16, 63, 68));
        assertSame(building, base.findConstructionCollision(-20, -16, 62, 67, 64),
                "没有端点归属时也要保护地板");
        assertNull(base.findCollision(-19, -16, 0, 5), "允许完全在地基下方的道路");
        var start = new PreparedStartKey("test", 4, ChunkPos.asLong(-2, -1), 0, null);
        var covered = Set.of(ChunkPos.asLong(-2, -1));
        var merged = PlanningSnapshot.merge(far, base, List.of(building), Set.of(start), covered, Set.of(owner));
        var full = PlanningSnapshot.forRoute(far, List.of(building), Set.of(start), covered, Set.of(owner));

        assertSame(base.boxesByChunk(), merged.boxesByChunk(), "仅更新解析状态和归属不应扫包围盒");
        assertEquals(full, merged);
        assertEquals(Set.of(start), merged.resolvedStarts());
        assertEquals(covered, merged.coveredCandidateChunks());
        assertTrue(merged.ownsEndpoint(owner));
        assertSame(building, merged.findCollision(-19, -16, 63, 68), "归属变化不能放行墙体");
        assertNull(merged.findConstructionCollision(-20, -16, 62, 67, 64), "普通路允许平接门前地板");
        assertSame(building, merged.findCollision(-20, -16, 63, 63), "逐格写入仍须保留原地板");
    }

    @Test
    void localRepairReusesBucketsUntilItsRadiusCrossesTheIndexedBoundary() {
        var wall = new BlockPos(-6, 65, -16);
        var piece = new OwnedStructureBox(new StructureOwnerKey(11L, "test:house"),
                BoundingBox.fromCorners(wall, wall), java.util.Map.of(wall, Blocks.OAK_PLANKS.defaultBlockState()));
        var base = PlanningSnapshot.forRoute(null, List.of(piece));
        var local = base.withAdditionalRoadRadius(10 - base.roadRadius());
        assertSame(base.boxesByChunk(), local.boxesByChunk(), "十格局修净空已在原桶内");
        assertFalse(base.blocks(wall.west(10)));
        assertTrue(local.blocks(wall.west(10)), "共享索引仍须按扩宽后的路幅查墙");
        assertFalse(local.blocks(wall.west(11)));

        var wider = local.withAdditionalRoadRadius(1);
        assertNotSame(local.boxesByChunk(), wider.boxesByChunk());
        assertTrue(wider.blocks(wall.west(11)), "第十一格落在负坐标相邻区块，必须补桶");
        var restored = PlanningSnapshot.merge(null, local, List.of(), Set.of(), Set.of());
        assertSame(local.boxesByChunk(), restored.boxesByChunk());
        assertEquals(base, restored);
    }

    @Test
    void mergeReindexesChangedGeometryOrRadiusEvenWithoutNewCoverage() {
        var owner = new StructureOwnerKey(11L, "test:remote");
        var building = new OwnedStructureBox(owner, new BoundingBox(-20, 60, -20, -17, 71, -17),
                java.util.Map.of(new BlockPos(-19, 65, -19), Blocks.OAK_PLANKS.defaultBlockState()));
        var far = new StructureConnection(new BlockPos(-100, 64, -20), new BlockPos(100, 64, -20));
        var base = PlanningSnapshot.forRoute(far, List.of(building), Set.of(), Set.of(), Set.of());
        var wide = base.withAdditionalRoadRadius(32);
        assertTrue(wide.boxesByChunk().size() > base.boxesByChunk().size());
        var narrowed = PlanningSnapshot.merge(far, wide, List.of(), Set.of(), Set.of(), Set.of());
        assertEquals(base.roadRadius(), narrowed.roadRadius());
        assertNotSame(wide.boxesByChunk(), narrowed.boxesByChunk());
        assertEquals(base.boxesByChunk(), narrowed.boxesByChunk());

        var added = new OwnedStructureBox(owner, new BoundingBox(29, 60, -20, 34, 71, -17),
                java.util.Map.of(new BlockPos(32, 65, -19), Blocks.OAK_PLANKS.defaultBlockState()));
        var enlarged = PlanningSnapshot.merge(far, base, List.of(added), Set.of(), Set.of(), Set.of());
        assertNotSame(base.boxesByChunk(), enlarged.boxesByChunk());
        assertSame(added, enlarged.findCollision(32, -19, 63, 68));
        assertNull(base.findCollision(32, -19, 63, 68));
    }

    @Test
    void emptyIndexReturnsNothing() {
        assertTrue(StructureBoxIndex.empty().query(-100, -100, 100, 100).isEmpty(), "case=empty");
        assertEquals(0, StructureBoxIndex.empty().size(), "case=empty-size");
    }

    @Test
    void nullAndDegenerateBoxesAreSkipped() {
        List<OwnedStructureBox> in = new ArrayList<>();
        in.add(null);
        StructureBoxIndex idx = StructureBoxIndex.of(in);
        assertEquals(0, idx.size(), "case=null-skipped");
        assertEquals(0, idx.cellCount(), "case=null-nocells");
    }

    @Test
    void singleBoxIsFound() {
        StructureBoxIndex idx = StructureBoxIndex.of(List.of(box(0, 0, 10, 10)));
        assertEquals(1, idx.size(), "case=one");
        assertEquals(1, idx.query(5, 5, 6, 6).size(), "case=one-hit");
        assertTrue(idx.query(100, 100, 110, 110).isEmpty(), "case=one-miss");
    }

    @Test
    void longBoxSpansManyCellsAndIsDeduped() {
        // 横跨 8 个桶（16 格/桶）的长盒
        StructureBoxIndex idx = StructureBoxIndex.of(List.of(box(0, 0, 127, 4)));
        assertTrue(idx.cellCount() >= 8, "case=span-cells, cells=" + idx.cellCount());
        // 查询覆盖整条长盒：结果里同一个盒只出现一次（去重）
        List<OwnedStructureBox> hits = idx.query(0, 0, 127, 4);
        assertEquals(1, hits.size(), "case=span-dedup, hits=" + hits.size());
    }

    @Test
    void negativeCoordinatesWork() {
        StructureBoxIndex idx = StructureBoxIndex.of(List.of(box(-40, -40, -20, -20)));
        assertEquals(1, idx.size(), "case=neg");
        assertEquals(1, idx.query(-30, -30, -25, -25).size(), "case=neg-hit");
        assertTrue(idx.query(30, 30, 40, 40).isEmpty(), "case=neg-miss");
    }

    @Test
    void indexNeverLosesABoxThatLinearScanFinds() {
        Random rnd = new Random(20261112L);
        List<OwnedStructureBox> all = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            int x = rnd.nextInt(512) - 256;
            int z = rnd.nextInt(512) - 256;
            int w = 1 + rnd.nextInt(48);
            int d = 1 + rnd.nextInt(48);
            all.add(box(x, z, x + w, z + d));
        }
        for (int cellSize : new int[] {8, 16, 32, 64}) {
            StructureBoxIndex idx = StructureBoxIndex.of(all, cellSize);
            for (int q = 0; q < 100; q++) {
                int x0 = rnd.nextInt(560) - 280;
                int z0 = rnd.nextInt(560) - 280;
                int x1 = x0 + rnd.nextInt(64);
                int z1 = z0 + rnd.nextInt(64);
                Set<OwnedStructureBox> expected = new LinkedHashSet<>();
                for (OwnedStructureBox owned : all) {
                    BoundingBox b = owned.box();
                    if (b.maxX() < x0 || b.minX() > x1 || b.maxZ() < z0 || b.minZ() > z1) continue;
                    expected.add(owned);
                }
                List<OwnedStructureBox> got = idx.query(x0, z0, x1, z1);
                assertTrue(got.containsAll(expected),
                        "case=never-lose cellSize=" + cellSize
                                + " rect=[" + x0 + "," + z0 + "," + x1 + "," + z1 + "]"
                                + " expected=" + expected.size() + " got=" + got.size());
            }
        }
    }

    @Test
    void nonPositiveCellSizeFallsBackToDefault() {
        assertEquals(StructureBoxIndex.DEFAULT_CELL_SIZE,
                StructureBoxIndex.of(List.of(), 0).cellSize(), "case=zero-cell");
        assertEquals(StructureBoxIndex.DEFAULT_CELL_SIZE,
                StructureBoxIndex.of(List.of(), -5).cellSize(), "case=neg-cell");
    }

    @Test
    void reversedQueryRectIsNormalized() {
        StructureBoxIndex idx = StructureBoxIndex.of(List.of(box(0, 0, 10, 10)));
        assertEquals(1, idx.query(10, 10, 0, 0).size(), "case=reversed");
    }

    @Test
    void indexIsUsableAfterBuildOnAnotherThread() throws Exception {
        StructureBoxIndex idx = StructureBoxIndex.of(List.of(box(0, 0, 100, 100)));
        final int[] hits = new int[1];
        Thread t = new Thread(() -> hits[0] = idx.query(10, 10, 20, 20).size());
        t.start();
        t.join();
        assertEquals(1, hits[0], "case=cross-thread");
    }
    // ---- fromChunkBuckets：零拷贝复用「区块 → 盒」桶表 ----

    /** 桶键必须与 ChunkPos.asLong 同布局，否则复用现成映射会全部查不到。 */
    @Test
    void chunkBucketKeysMatchChunkPosLayout() {
        OwnedStructureBox owned = box(100, 100, 110, 110);
        long chunkKey = net.minecraft.world.level.ChunkPos.asLong(100 >> 4, 100 >> 4);
        java.util.Map<Long, java.util.List<OwnedStructureBox>> buckets = new java.util.HashMap<>();
        buckets.put(chunkKey, java.util.List.of(owned));
        StructureBoxIndex idx = StructureBoxIndex.fromChunkBuckets(buckets);
        assertEquals(1, idx.size(), "case=chunkKey-size");
        assertEquals(1, idx.query(100, 100, 101, 101).size(), "case=chunkKey-hit");
        assertTrue(idx.query(0, 0, 10, 10).isEmpty(), "case=chunkKey-miss");
    }

    /**
     * 核心不变量：以点为中心查 ±reach 的矩形，必须覆盖所有「到该点水平距离 ≤ reach」的盒。
     * 这条成立 ⇒ 把「全表扫描 + 距离判据」换成「索引查询 + 同一判据」是等价的。
     */
    @Test
    void reachQueryCoversEveryBoxWithinReach() {
        Random rnd = new Random(424242L);
        for (int trial = 0; trial < 50; trial++) {
            List<OwnedStructureBox> all = new ArrayList<>();
            java.util.Map<Long, java.util.List<OwnedStructureBox>> buckets = new java.util.HashMap<>();
            for (int i = 0; i < 120; i++) {
                int x = rnd.nextInt(400) - 200;
                int z = rnd.nextInt(400) - 200;
                int w = rnd.nextInt(24);
                int d = rnd.nextInt(24);
                OwnedStructureBox b = box(x, z, x + w, z + d);
                all.add(b);
                BoundingBox bb = b.box();
                for (int cx = bb.minX() >> 4; cx <= bb.maxX() >> 4; cx++) {
                    for (int cz = bb.minZ() >> 4; cz <= bb.maxZ() >> 4; cz++) {
                        buckets.computeIfAbsent(
                                net.minecraft.world.level.ChunkPos.asLong(cx, cz),
                                k -> new ArrayList<>()).add(b);
                    }
                }
            }
            StructureBoxIndex idx = StructureBoxIndex.fromChunkBuckets(buckets);
            int reach = 16;
            for (int q = 0; q < 40; q++) {
                int px = rnd.nextInt(440) - 220;
                int pz = rnd.nextInt(440) - 220;
                Set<OwnedStructureBox> mustContain = new LinkedHashSet<>();
                for (OwnedStructureBox owned : all) {
                    BoundingBox bb = owned.box();
                    int dx = Math.max(0, Math.max(bb.minX() - px, px - bb.maxX()));
                    int dz = Math.max(0, Math.max(bb.minZ() - pz, pz - bb.maxZ()));
                    if ((long) dx * dx + (long) dz * dz <= (long) reach * reach) mustContain.add(owned);
                }
                List<OwnedStructureBox> got = idx.query(px - reach, pz - reach, px + reach, pz + reach);
                assertTrue(got.containsAll(mustContain),
                        "case=reach-cover trial=" + trial + " px=" + px + " pz=" + pz
                                + " need=" + mustContain.size() + " got=" + got.size());
            }
        }
    }

    @Test
    void emptyChunkBucketsYieldEmptyIndex() {
        assertTrue(StructureBoxIndex.fromChunkBuckets(null).query(0, 0, 10, 10).isEmpty(), "case=null-buckets");
        assertTrue(StructureBoxIndex.fromChunkBuckets(java.util.Map.of()).query(0, 0, 10, 10).isEmpty(), "case=empty-buckets");
    }
}
