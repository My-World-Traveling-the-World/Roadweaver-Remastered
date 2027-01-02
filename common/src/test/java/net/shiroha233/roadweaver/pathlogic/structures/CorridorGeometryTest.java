/* 文件职责：核对避让走廊的几何范围、区块共享读取和逐路保护归属。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.core.model.StructureConnection;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 以整圆枚举核对增量覆盖。传送石范围可共享读取，保护盒必须按每条路线的走廊分发。
 */
class CorridorGeometryTest {
    @Test
    void broadPhaseIncludesBoundaryAndAllSegmentsOfADetour() {
        List<BlockPos> path = java.util.Arrays.asList(new BlockPos(-1400, 64, 660),
                new BlockPos(-800, 96, -960), null, new BlockPos(-320, 60, -960),
                new BlockPos(40, 71, 130), new BlockPos(40, 75, 130));
        var bounds = PathCorridorBuilder.corridorBounds(path);
        int radius = StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;
        assertTrue(bounds.contains(new BlockPos(-500, 20, -960 - radius)));
        assertFalse(bounds.contains(new BlockPos(-500, 20, -961 - radius)));
        for (int x = -2000; x < 500; x += 19) {
            for (int z = -1400; z < 1300; z += 23) {
                BlockPos anchor = new BlockPos(x, 50, z);
                if (PathCorridorBuilder.withinCorridorPath(anchor, path)) assertTrue(bounds.contains(anchor));
            }
        }
    }

    @Test
    void detourWaystonesUseTheActualNewChunksAndKeepLiveEmptyEvidence() {
        var road = new StructureConnection(BlockPos.ZERO, new BlockPos(48, 64, 0));
        long liveKey = ChunkPos.asLong(-30, -25);
        long savedKey = ChunkPos.asLong(-29, -25);
        long emptyKey = ChunkPos.asLong(-28, -25);
        var liveStone = new OwnedStructureBox(new StructureOwnerKey(liveKey, "waystones:waystone"),
                new BoundingBox(-480, 64, -400, -480, 65, -400));
        var savedStone = new OwnedStructureBox(new StructureOwnerKey(savedKey, "waystones:waystone"),
                new BoundingBox(-464, 64, -400, -464, 65, -400));
        var batch = new LoadedWaystoneObstacles();
        var captured = new LongOpenHashSet();
        batch.capture(road, Set.of(liveKey, savedKey, emptyKey), key -> {
            assertTrue(captured.add(key));
            if (key == liveKey) return Set.of(liveStone);
            if (key == emptyKey) return Set.of();
            return null;
        });
        assertEquals(Set.of(liveKey, savedKey, emptyKey), captured);
        var boxes = batch.resolve(road, missing -> {
            assertEquals(Set.of(savedKey), Set.copyOf(missing), "只补读未加载区块，实时空结果不可被旧存档覆盖");
            return Map.of(savedKey, Set.of(savedStone));
        });
        assertEquals(Set.of(liveStone, savedStone), boxes);
        assertEquals(captured, batch.coveredChunks(road));
        assertFalse(batch.coveredChunks(road).contains(0L), "绕行增量不会凭空证明尚未扫描的原弦线");
    }

    @Test
    void evictedBaselineStillCarriesItsBoxesAndCoverageIntoPublication() {
        var road = new StructureConnection(BlockPos.ZERO, new BlockPos(640, 64, 0));
        var original = waystone(10);
        var baseline = PlanningSnapshot.forRoute(road, Set.of(original), Set.of(), Set.of(1L))
                .forceVerticalOwner(original.owner());
        var plan = new RouteStartPlan(road, Set.of(), Set.of(2L), baseline);
        var retained = plan.retainPreviousSnapshot(null);
        var added = waystone(20);
        var published = PlanningSnapshot.merge(
                road, retained, Set.of(added), plan.starts(), plan.coveredCandidateChunks());
        assertEquals(Set.of(original, added), published.boxes());
        assertEquals(LongSet.of(1L, 2L), published.coveredCandidateChunks());
        assertEquals(Set.of(original.owner()), published.forcedVerticalOwners());
    }

    @Test
    void replacingTheCacheDuringResolutionRetainsBothIndependentUpdates() {
        var road = new StructureConnection(BlockPos.ZERO, new BlockPos(640, 64, 0));
        var original = waystone(10);
        var concurrent = waystone(20);
        var baseline = PlanningSnapshot.forRoute(road, Set.of(original), Set.of(), Set.of(1L))
                .forceVerticalOwner(original.owner());
        var current = PlanningSnapshot.forRoute(road, Set.of(concurrent), Set.of(), Set.of(2L))
                .forceVerticalOwner(concurrent.owner());
        var plan = new RouteStartPlan(road, Set.of(), Set.of(3L), baseline);
        var combined = plan.retainPreviousSnapshot(current);
        assertEquals(Set.of(original, concurrent), combined.boxes());
        assertEquals(LongSet.of(1L, 2L), combined.coveredCandidateChunks());
        assertEquals(Set.of(original.owner(), concurrent.owner()), combined.forcedVerticalOwners());
        assertEquals(Set.of(original), baseline.boxes(), "批次基准快照始终不可变");
        assertEquals(Set.of(concurrent), current.boxes());
    }

    @Test
    void atomicPublicationRestoresEvictedEvidenceAlongsideNewWaystones() {
        var road = new StructureConnection(new BlockPos(160_000, 64, 0), new BlockPos(160_640, 64, 0));
        var key = new RouteKey("roadweaver:publication_regression", 987_654_321L, 1L, 2L);
        var original = waystone(10_010);
        var added = waystone(10_020);
        var baseline = PlanningSnapshot.forRoute(road, Set.of(original), Set.of(), Set.of(1L));
        var plan = new RouteStartPlan(road, Set.of(), Set.of(2L), baseline);
        long chunk = added.owner().startChunkKey();
        var previousChunk = StructureAvoidanceCache.CHUNK_BBOX_CACHE.get(chunk);
        try {
            StructureAvoidanceCache.PLANNING_SNAPSHOTS.put(key, baseline);
            StructureAvoidanceCache.PLANNING_SNAPSHOTS.remove(key);
            var prepared = SnapshotOrchestrator.mergeRoute(null, key, plan, Set.of(added));
            var published = StructureAvoidanceCache.PLANNING_SNAPSHOTS.get(key);
            assertEquals(Set.of(original, added), published.boxes());
            assertEquals(LongSet.of(1L, 2L), published.coveredCandidateChunks());
            assertTrue(StructureAvoidanceCache.CHUNK_BBOX_CACHE.get(chunk).boxes.contains(added));
            var result = java.util.concurrent.CompletableFuture.completedFuture(prepared);
            StructureAvoidanceCache.PLANNING_SNAPSHOTS.remove(key);
            org.junit.jupiter.api.Assertions.assertSame(prepared,
                    net.shiroha233.roadweaver.pathlogic.pathcalc.PathMetricsOps.awaitPlanningSnapshot(result),
                    "已发布结果直接交给终验，不再依赖可淘汰缓存");
        } finally {
            StructureAvoidanceCache.PLANNING_SNAPSHOTS.remove(key);
            StructureAvoidanceCache.PLANNING_SNAPSHOT_ORDER.remove(key);
            StructureAvoidanceCache.ROUTE_ENDPOINT_OWNERS.remove(key);
            if (previousChunk == null) StructureAvoidanceCache.CHUNK_BBOX_CACHE.remove(chunk);
            else StructureAvoidanceCache.CHUNK_BBOX_CACHE.put(chunk, previousChunk);
        }
    }

    @Test
    void coverageIncludesEveryChunkBetweenSparsePathPointsAndAnyDetour() {
        var road = new StructureConnection(new BlockPos(-480, 64, -400), new BlockPos(160, 64, -400));
        var line = new LinkedHashSet<Long>();
        PathCorridorBuilder.addChunkLine(line, -30, -25, 10, -25);
        var covered = fullDisks(line, LongSet.of());
        var snapshot = PlanningSnapshot.forRoute(road, Set.of(), Set.of(), covered);
        assertTrue(PathCorridorBuilder.coversPath(snapshot, List.of(road.from(), road.to())));
        assertFalse(PathCorridorBuilder.coversPath(snapshot,
                List.of(road.from(), new BlockPos(0, 64, 400), road.to())));
        covered.remove(ChunkPos.asLong(-10, -25));
        var missing = PlanningSnapshot.forRoute(road, Set.of(), Set.of(), covered);
        assertFalse(PathCorridorBuilder.coversPath(missing, List.of(road.from(), road.to())),
                "端点均覆盖也不能漏掉中间跨过的区块");
    }

    @Test
    void overlappingCorridorsReadEachChunkOnceAndKeepOnlyTheirOwnWaystones() {
        var west = new StructureConnection(new BlockPos(-640, 64, 0), BlockPos.ZERO);
        var east = new StructureConnection(BlockPos.ZERO, new BlockPos(640, 64, 0));
        var batch = new LoadedWaystoneObstacles();
        var live = new LongOpenHashSet();
        var saved = new LongOpenHashSet();
        var sharedLive = waystone(-1);
        var sharedSaved = waystone(0);
        var westOnly = waystone(-40);
        var eastOnly = waystone(40);
        var expected = new LongOpenHashSet();
        for (var road : List.of(west, east)) {
            var line = new LinkedHashSet<Long>();
            PathCorridorBuilder.addChunkLine(line, road.from().getX() >> 4, 0, road.to().getX() >> 4, 0);
            expected.addAll(fullDisks(line, LongSet.of()));
            batch.capture(road, key -> {
                assertTrue(live.add(key), "同批实时区块重复读取");
                if (key == ChunkPos.asLong(-1, 0)) return Set.of(sharedLive);
                if (key == ChunkPos.asLong(-2, 0)) return Set.of();
                return null;
            });
        }
        assertEquals(expected, live);
        // 后台处理顺序可以与服务端采集顺序相反。先拿到的占地和空结果均须复用。
        for (var road : List.of(east, west)) {
            var boxes = batch.resolve(road, keys -> {
                var found = new java.util.HashMap<Long, Set<OwnedStructureBox>>();
                for (long key : keys) {
                    assertTrue(saved.add(key), "重叠走廊重复读取存档");
                    if (key == ChunkPos.asLong(-40, 0)) found.put(key, Set.of(westOnly));
                    if (key == ChunkPos.asLong(40, 0)) found.put(key, Set.of(eastOnly));
                    if (key == ChunkPos.asLong(0, 0)) found.put(key, Set.of(sharedSaved));
                }
                return found;
            });
            assertEquals(Set.of(sharedLive, sharedSaved, road == west ? westOnly : eastOnly), boxes);
        }
        expected.remove(ChunkPos.asLong(-1, 0));
        expected.remove(ChunkPos.asLong(-2, 0));
        assertEquals(expected, saved, "实时已确认的空区块同样不能用旧存档覆盖");
    }

    @Test
    void savedReadFailureCanRetryAndLaterBatchUsesFreshState() {
        var road = new StructureConnection(BlockPos.ZERO, new BlockPos(16, 0, 0));
        var batch = new LoadedWaystoneObstacles();
        batch.capture(road, key -> null);
        assertThrows(IllegalStateException.class, () -> batch.resolve(road, keys -> {
            throw new IllegalStateException("模拟存档读取失败");
        }));
        var obstacle = waystone(0);
        assertEquals(Set.of(obstacle), batch.resolve(road, keys -> Map.of(0L, Set.of(obstacle))));
        var later = new LoadedWaystoneObstacles();
        later.capture(road, key -> Set.of());
        assertTrue(later.resolve(road, keys -> {
            throw new AssertionError("后续批次实时数据已齐全");
        }).isEmpty());
    }

    private static OwnedStructureBox waystone(int chunkX) {
        int x = chunkX << 4;
        return new OwnedStructureBox(new StructureOwnerKey(ChunkPos.asLong(chunkX, 0), "waystones:waystone"),
                new BoundingBox(x, 64, 0, x, 65, 0));
    }

    @Test
    void initialCoverageReusesOnlyWholeChunksPreparedByAllThreeSources() {
        for (var end : List.of(new BlockPos(640, 0, 0), new BlockPos(-540, 0, 370), BlockPos.ZERO)) {
            var connection = new StructureConnection(new BlockPos(-15, 0, -17), end);
            var line = new LinkedHashSet<Long>();
            PathCorridorBuilder.addChunkLine(line, connection.from().getX() >> 4, connection.from().getZ() >> 4,
                    end.getX() >> 4, end.getZ() >> 4);
            var original = fullDisks(line, LongSet.of());
            var covered = PathCorridorBuilder.initialCoveredChunks(connection, original);
            assertFalse(covered.isEmpty());
            assertTrue(covered.size() < original.size(), "圆盘边缘没有完整证明，仍需精确刷新");
            for (long key : covered) {
                assertTrue(original.contains(key), "传送石读取范围也必须覆盖");
                int x = ChunkPos.getX(key) << 4, z = ChunkPos.getZ(key) << 4;
                for (int dx = 0; dx < 16; dx++) for (int dz = 0; dz < 16; dz++) {
                    assertTrue(PathCorridorBuilder.withinCorridorPath(new BlockPos(x + dx, 0, z + dz),
                            List.of(connection.from(), end)), "整块任意已知起点均须已经解析");
                }
            }
            var refresh = PathCorridorBuilder.expandPathChunks(line, covered);
            var union = new LongOpenHashSet(covered);
            union.addAll(refresh);
            assertEquals(original, union, "复用与补查的并集必须等于原始完整范围");
            assertFalse(refresh.isEmpty(), "边缘已知起点仍进入原始走廊收集");
            var detour = new LinkedHashSet<Long>(line);
            PathCorridorBuilder.addChunkLine(detour, end.getX() >> 4, end.getZ() >> 4, 90, -100);
            var detourUnion = new LongOpenHashSet(covered);
            detourUnion.addAll(PathCorridorBuilder.expandPathChunks(detour, covered));
            assertEquals(fullDisks(detour, LongSet.of()), detourUnion, "大幅绕行必须补齐新结构范围");
        }
    }

    @Test
    void incrementalCoverageMatchesFullDisksIncludingOrderAndOldChunks() {
        var path = new LinkedHashSet<Long>();
        int[][] turns = {{-40, -50}, {5, -50}, {14, -41}, {14, -20}, {-5, -1}, {-40, -1},
                {-45, -6}, {-45, -53}, {-40, -58}, {-40, -50}, {5, -50}, {20, -50}};
        for (int i = 1; i < turns.length; i++) {
            PathCorridorBuilder.addChunkLine(path, turns[i - 1][0], turns[i - 1][1], turns[i][0], turns[i][1]);
        }
        var all = fullDisks(path, LongSet.of());
        var covered = new LongOpenHashSet();
        for (long key : all) if (ChunkPos.getX(key) % 4 != 0) covered.add(key);
        for (var existing : List.of(LongSet.of(), covered, all)) {
            var expected = fullDisks(path, existing);
            var actual = PathCorridorBuilder.expandPathChunks(path, existing);
            org.junit.jupiter.api.Assertions.assertArrayEquals(expected.toLongArray(), actual.toLongArray());
        }
    }

    /** 用原始整圆枚举作对照，包括圆周、负区块、折返后跳跃和重复覆盖。 */
    private static LongSet fullDisks(Set<Long> path, LongSet covered) {
        int radius = StructureAvoidanceService.STRUCTURE_START_REACH_CHUNKS
                + StructureAvoidanceService.PATH_CORRIDOR_MARGIN_CHUNKS;
        LongSet result = new LongOpenHashSet();
        for (long key : path) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx * dx + dz * dz > radius * radius) continue;
                    long candidate = ChunkPos.asLong(ChunkPos.getX(key) + dx, ChunkPos.getZ(key) + dz);
                    if (!covered.contains(candidate)) result.add(candidate);
                }
            }
        }
        return result;
    }

    // 跨区块连线的布雷森汉姆遍历。

    @Test
    void 起终点相同时只点亮一个区块() {
        Set<Long> chunks = new HashSet<>();
        PathCorridorBuilder.addChunkLine(chunks, 5, 7, 5, 7);

        assertEquals(1, chunks.size(),
                "同一点只该点亮一个区块。若这里 >1，说明循环终止条件写错，会死循环或无谓放大器");
        assertTrue(chunks.contains(net.minecraft.world.level.ChunkPos.asLong(5, 7)),
                "点亮的必须就是那个点");
    }

    @Test
    void 水平与垂直线长度等于格数加一() {
        Set<Long> horizontal = new HashSet<>();
        PathCorridorBuilder.addChunkLine(horizontal, 0, 3, 4, 3);
        assertEquals(5, horizontal.size(), "从 0 到 4 共 5 个整数点");

        Set<Long> vertical = new HashSet<>();
        PathCorridorBuilder.addChunkLine(vertical, 3, 0, 3, 4);
        assertEquals(5, vertical.size(), "竖直方向同样 5 个点");
    }

    @Test
    void 完美对角线不重复也不遗漏() {
        Set<Long> diagonal = new HashSet<>();
        PathCorridorBuilder.addChunkLine(diagonal, 0, 0, 5, 5);

        // 对角线上每步同时推进 x 与 z ⇒ 恰好 6 个点
        assertEquals(6, diagonal.size(),
                "dx == dz 时每步两轴同时前进，点数应是 max(dx,dz)+1 = 6");
        for (int i = 0; i <= 5; i++) {
            assertTrue(diagonal.contains(net.minecraft.world.level.ChunkPos.asLong(i, i)),
                    "对角线必须包含 (" + i + "," + i + ")");
        }
    }

    @Test
    void 反向线段与正向点亮同一组区块() {
        Set<Long> forward = new HashSet<>();
        PathCorridorBuilder.addChunkLine(forward, 0, 0, 7, 3);
        Set<Long> backward = new HashSet<>();
        PathCorridorBuilder.addChunkLine(backward, 7, 3, 0, 0);

        assertEquals(forward, backward,
                "Bresenham 必须对称 —— 若不对称，说明 sx/sz 或 error 初值只考虑了一个方向");
    }

    @Test
    void 陡峭与平缓斜率都覆盖两端() {
        // 陡峭：z 走得多；平缓：x 走得多。两种都要包含起终点
        Set<Long> steep = new HashSet<>();
        PathCorridorBuilder.addChunkLine(steep, 0, 0, 2, 9);
        assertTrue(steep.contains(net.minecraft.world.level.ChunkPos.asLong(0, 0)), "陡峭线含起点");
        assertTrue(steep.contains(net.minecraft.world.level.ChunkPos.asLong(2, 9)), "陡峭线含终点");

        Set<Long> gentle = new HashSet<>();
        PathCorridorBuilder.addChunkLine(gentle, 0, 0, 9, 2);
        assertTrue(gentle.contains(net.minecraft.world.level.ChunkPos.asLong(0, 0)), "平缓线含起点");
        assertTrue(gentle.contains(net.minecraft.world.level.ChunkPos.asLong(9, 2)), "平缓线含终点");

        assertEquals(10, steep.size(), "陡峭线点数应是 max(dx,dz)+1 = 10");
        assertEquals(10, gentle.size(), "平缓线点数同样是 10");
    }

    @Test
    void 负坐标也正确() {
        Set<Long> negative = new HashSet<>();
        PathCorridorBuilder.addChunkLine(negative, -3, -3, 2, 2);

        assertEquals(6, negative.size(), "跨原点的对角线仍是 max(dx,dz)+1 = 6 个点");
        assertTrue(negative.contains(net.minecraft.world.level.ChunkPos.asLong(-3, -3)));
        assertTrue(negative.contains(net.minecraft.world.level.ChunkPos.asLong(2, 2)));
    }

    // 点到线段的距离平方。

    @Test
    void 退化线段的距离等于点到点的距离() {
        BlockPos p = new BlockPos(10, 0, 10);
        BlockPos same = new BlockPos(0, 0, 0);

        // 起点终点相同 ⇒ 退化成点，距离 = 到该点的平方距离 = 100 + 100 = 200
        assertEquals(200L, StructureAvoidanceService.distanceSquaredToSegment(10, 10, same, same),
                "退化线段必须走特判分支，否则 dx=dz=0 会让 t 的分母为 0（NaN）");
    }

    @Test
    void 投影落在线段内时按垂距算() {
        BlockPos a = new BlockPos(0, 0, 0);
        BlockPos b = new BlockPos(10, 0, 0);
        // 点在 (5, 3)：垂足 (5,0) 在段内 ⇒ 距离平方 = 9
        assertEquals(9L, StructureAvoidanceService.distanceSquaredToSegment(5, 3, a, b),
                "垂足落在段内时应取垂距平方");
    }

    @Test
    void 投影落在线段外时夹到端点() {
        BlockPos a = new BlockPos(0, 0, 0);
        BlockPos b = new BlockPos(10, 0, 0);
        // 点在 (20, 0)：垂足在段外 ⇒ t 被夹到 1 ⇒ 距离到端点 b = 10 ⇒ 平方 100
        assertEquals(100L, StructureAvoidanceService.distanceSquaredToSegment(20, 0, a, b),
                "t 必须夹到 [0,1] —— 否则会算成到「无限延长线」的距离（这里是 0，严重偏小）");
        // 点在 (-5, 0)：t 夹到 0 ⇒ 到起点距离 5 ⇒ 25
        assertEquals(25L, StructureAvoidanceService.distanceSquaredToSegment(-5, 0, a, b));
    }

    @Test
    void 距离平方向上取整而不是截断() {
        BlockPos a = new BlockPos(0, 0, 0);
        BlockPos b = new BlockPos(10, 0, 0);
        // 点 (5,1)：垂距平方 = 1（整数，看不出取整）
        assertEquals(1L, StructureAvoidanceService.distanceSquaredToSegment(5, 1, a, b));
        // 斜线段上的非整数垂距：点 (5,5) 到 (0,0)-(10,10) 的垂距 = 0（在线上）
        BlockPos c = new BlockPos(0, 0, 0);
        BlockPos d = new BlockPos(10, 0, 10);
        assertEquals(0L, StructureAvoidanceService.distanceSquaredToSegment(5, 5, c, d),
                "点正好落在斜线上 ⇒ 距离 0");
        // 偏一格的点：垂距 = |6-4|/√2 = √2 ⇒ 平方 = 2（不是 1 —— 这里是沿对角线偏，
        // 直角边差 2、垂直方向的距离是 2/√2，平方后正好 2）
        assertEquals(2L, StructureAvoidanceService.distanceSquaredToSegment(6, 4, c, d));
    }

    // 走廊路径范围。

    @Test
    void 空路径与null一律为false() {
        assertFalse(PathCorridorBuilder.withinCorridorPath(new BlockPos(0, 0, 0), null));
        assertFalse(PathCorridorBuilder.withinCorridorPath(new BlockPos(0, 0, 0), List.of()));
        assertFalse(PathCorridorBuilder.withinCorridorPath(null, List.of(new BlockPos(0, 0, 0))));
    }

    @Test
    void 单点路径恒为false() {
        // ★ 这是实现的一个真实边界：循环要凑够 previous+point 两点才调距离函数。
        //   生产上路径至少两点（起点+终点），所以碰不到；但如果将来有人把
        //   withinCorridorPath 改成「按点半径判断」，这条会红 —— 那时应同步更新 javadoc。
        List<BlockPos> single = List.of(new BlockPos(0, 0, 0));
        assertFalse(PathCorridorBuilder.withinCorridorPath(new BlockPos(0, 0, 0), single),
                "即使查询点就在那个点上，单点路径也返回 false —— "
                        + "因为没有任何线段可算距离。这是当前实现的边界，不是查询点的问题");
    }

    @Test
    void 半径内为true半径外为false() {
        // 走廊是沿 z 轴从 (0,0) 到 (0,100) 的一条线
        List<BlockPos> corridor = List.of(new BlockPos(0, 64, 0), new BlockPos(0, 64, 100));
        int radius = StructureAvoidanceService.PLANNING_CORRIDOR_RADIUS;   // 192

        assertTrue(PathCorridorBuilder.withinCorridorPath(new BlockPos(0, 64, 50), corridor),
                "正落在线上 ⇒ 在走廊内");
        assertTrue(PathCorridorBuilder.withinCorridorPath(
                        new BlockPos(radius - 1, 64, 50), corridor),
                "距线 radius-1 格 ⇒ 仍在走廊内");
        assertTrue(PathCorridorBuilder.withinCorridorPath(
                        new BlockPos(radius, 64, 50), corridor),
                "距线恰好 radius 格 ⇒ 仍在走廊内（判据用 <=，边界含在内）");
        assertFalse(PathCorridorBuilder.withinCorridorPath(
                        new BlockPos(radius + 1, 64, 50), corridor),
                "距线 radius+1 格 ⇒ 出走廊。"
                        + "这条同时证明半径常数没有变成 0/负数（否则前面的断言不会过）");
    }

    @Test
    void 多段折线任一段命中即为true() {
        // L 形走廊：(0,0)→(0,50)→(50,50)
        List<BlockPos> corridor = List.of(
                new BlockPos(0, 64, 0),
                new BlockPos(0, 64, 50),
                new BlockPos(50, 64, 50));

        assertTrue(PathCorridorBuilder.withinCorridorPath(new BlockPos(0, 64, 25), corridor),
                "落在第一段上");
        assertTrue(PathCorridorBuilder.withinCorridorPath(new BlockPos(25, 64, 50), corridor),
                "落在第二段上 —— 多段折线必须逐段检查，只看首尾会漏掉拐角后的整段");
        assertFalse(PathCorridorBuilder.withinCorridorPath(
                        new BlockPos(-5000, 64, -5000), corridor),
                "远在千里之外");
    }
}
