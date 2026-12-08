/* 文件职责：用正式地形采样和区块施工检验明挖路堑与外侧保护。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.shiroha233.roadweaver.config.ConfigService;
import net.shiroha233.roadweaver.core.model.ConnectionStatus;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.core.model.StructureConnection;
import net.shiroha233.roadweaver.pathfinding.sampling.TerrainSamplingCache;
import net.shiroha233.roadweaver.worldgen.road.PathFeature;
import net.shiroha233.roadweaver.pathlogic.validation.FinalRoadStructureValidator;
import net.shiroha233.roadweaver.pathlogic.validation.RoadPlanConsistencyService;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.planning.PlanningUtils;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPipeline;
import net.shiroha233.roadweaver.planning.terrain.RoadTerrainPlanningPort;
import net.shiroha233.roadweaver.worldgen.road.RoadChunkPlanCompiler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

public final class RoadCutGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 1000)
    public void refreshingTheSamePathRebuildsAnEvictedSnapshot(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(BlockPos.ZERO).offset(-1024, 0, 1024);
        var connection = new StructureConnection(origin, origin.east(2), ConnectionStatus.PLANNED);
        var path = List.of(origin, origin.east(), origin.east(2));
        var future = java.util.concurrent.CompletableFuture.runAsync(() -> {
            net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps.refreshPlanningSnapshot(level, connection, path);
            var first = StructureAvoidanceService.requirePlanningSnapshot(level, connection);
            WorldgenAvoidance.discardPlanningSnapshot(level, connection);
            net.shiroha233.roadweaver.pathlogic.pathcalc.PathFinalizeOps.refreshPlanningSnapshot(level, connection, path);
            var rebuilt = StructureAvoidanceService.requirePlanningSnapshot(level, connection);
            if (first == rebuilt) throw new AssertionError("淘汰后必须重建真实快照");
        });
        helper.startSequence().thenWaitUntil(() -> helper.assertTrue(future.isDone(), "等待淘汰后的走廊重建"))
                .thenExecute(() -> {
                    try { future.join(); }
                    finally { WorldgenAvoidance.discardPlanningSnapshot(level, connection); }
                }).thenSucceed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 100)
    public void localSpliceUsesItsOriginalRoadSnapshot(GameTestHelper helper) {
        var level = helper.getLevel();
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(-512, 0, 512));
        var center = new BlockPos(chunk.getMinBlockX() + 8, level.getSeaLevel(), chunk.getMinBlockZ() + 8);
        var owner = new StructureConnection(center.west(30), center.east(30), ConnectionStatus.PLANNED);
        var slice = new StructureConnection(center.west(8), center.east(8), ConnectionStatus.PLANNED);
        var key = StructureAvoidanceService.routeKey(level, owner);
        var bounds = new RoadTerrainPlanningPort.Bounds(
                center.getX() - 16, center.getZ() - 16, center.getX() + 16, center.getZ() + 16);
        var config = ConfigService.get().pathfindingCost().withPathGridStep(2);
        // 有效空快照代表查过没有建筑。只有原路键有证据，测试真实求解链是否误用临时键。
        StructureAvoidanceCache.PLANNING_SNAPSHOTS.put(key, PlanningSnapshot.forRoute(owner, List.of()));
        try {
            long before = StructureAvoidanceCache.blindQueryCount();
            var result = new RoadTerrainPlanningPipeline().plan(
                    RoadTerrainPlanningPort.Request.localSplice(level, bounds, slice, config, center, 16, owner));
            var path = result.paths().get(slice);
            if (path == null || path.size() < 2
                    || path.getFirst().getX() != slice.from().getX() || path.getLast().getX() != slice.to().getX()) {
                helper.fail("局部拼接必须使用真实出入口并得到有效草稿");
            }
            if (StructureAvoidanceCache.blindQueryCount() != before) {
                helper.fail("局部拼接按临时端点查找结构快照，丢失了原道路的保护证据");
            }
        } finally {
            StructureAvoidanceCache.PLANNING_SNAPSHOTS.remove(key);
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void shallowCutRespectsTheStampFootprintAndPavesAcrossChunks(GameTestHelper helper) {
        var level = helper.getLevel();
        // 路堑会跨区块改地形，避开同批 GameTest 的命令块和其它试样。
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(512, 0, -512));
        var next = new ChunkPos(chunk.x + 1, chunk.z);
        var source = level.getChunkSource();
        int x = chunk.getMinBlockX() + 8, z = chunk.getMinBlockZ() + 8;
        int naturalY = source.getGenerator().getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG,
                level, source.getGeneratorState().randomState());
        var start = new BlockPos(x, naturalY - 1, z);
        var end = start.east(22).above();
        var connection = new StructureConnection(start, end, ConnectionStatus.GENERATING);
        var draft = road(start, end, true);
        var surface = road(start, end, false);
        var snapshotKey = StructureAvoidanceService.routeKey(level, connection);
        var cache = new TerrainSamplingCache();
        var prediction = ConfigService.get().structurePrediction();
        boolean avoid = prediction.structureAvoidanceEnabled();
        RoadData cut;
        try {
            prediction.setStructureAvoidanceEnabled(true);
            var terrain = new ArrayList<BlockPos>();
            for (int along = -4; along <= 26; along++) {
                for (int across = -4; across <= 4; across++) terrain.add(start.offset(along, 0, across));
            }
            cache.getAccurateSampler(level).samplePositions(terrain);
            // 第三侧列超出三格铺装宽度，只有新区块的地形塑形会触到它。
            var foundation = start.east(14).south(3).below();
            int clear = ConfigService.get().roadClearHeight();
            if (RoadChunkPlanCompiler.compile(next, List.of(draft), false, clear, 1)
                        .densityStamp().density(foundation.getX(), foundation.getY(), foundation.getZ()) != 0
                    || RoadChunkPlanCompiler.compile(next, List.of(surface), false, clear, 1)
                        .densityStamp().density(foundation.getX(), foundation.getY(), foundation.getZ()) <= 0) {
                helper.fail("保护夹具必须只落在新启用的地形塑形范围");
            }
            var building = new OwnedStructureBox(new StructureOwnerKey(0L, "test:shoulder"),
                    BoundingBox.fromCorners(foundation, foundation),
                    Map.of(foundation, Blocks.STONE_BRICKS.defaultBlockState()));
            StructureAvoidanceCache.PLANNING_SNAPSHOTS.put(snapshotKey, PlanningSnapshot.forRoute(connection, List.of(building)));
            Predicate<RoadData> safe = road -> FinalRoadStructureValidator.validate(level, connection, road, cache, null).safe();
            if (!safe.test(surface)
                    || RoadPlanConsistencyService.finalizeTunnelRoles(level, draft, cache, null, safe) != draft) {
                helper.fail("普通落块能避开外侧地基时，塑形也必须保护它");
            }
            StructureAvoidanceCache.PLANNING_SNAPSHOTS.put(snapshotKey, PlanningSnapshot.forRoute(connection, List.of()));
            if (RoadPlanConsistencyService.finalizeTunnelRoles(level, draft, cache, null, null) != draft) {
                helper.fail("手绘指定的跨度应保持原样");
            }
            // 同一个旧矩形内第 4 列的塑形权重为零，放地基不能误挡这次改线。
            var beyondBank = foundation.south();
            if (RoadChunkPlanCompiler.compile(next, List.of(surface), false, clear, 1)
                    .densityStamp().density(beyondBank.getX(), beyondBank.getY(), beyondBank.getZ()) != 0) {
                helper.fail("外侧夹具需要落在实际塑形边界之外");
            }
            var outside = new OwnedStructureBox(new StructureOwnerKey(1L, "test:outside_stamp"),
                    BoundingBox.fromCorners(beyondBank, beyondBank),
                    Map.of(beyondBank, Blocks.STONE_BRICKS.defaultBlockState()));
            StructureAvoidanceCache.PLANNING_SNAPSHOTS.put(snapshotKey, PlanningSnapshot.forRoute(connection, List.of(outside)));
            cut = RoadPlanConsistencyService.finalizeTunnelRoles(level, draft, cache, null, safe);
            if (!cut.spans().isEmpty() || !cut.targetY().equals(draft.targetY())) helper.fail("浅切段应按原标高定稿为路堑");
        } finally {
            StructureAvoidanceCache.PLANNING_SNAPSHOTS.remove(snapshotKey);
            prediction.setStructureAvoidanceEnabled(avoid);
            cache.clear();
        }
        // 用正式区块回放核验低侧半砖和高侧整砖，防止仅在定稿数据里改名。
        level.getChunk(chunk.x, chunk.z);
        level.getChunk(next.x, next.z);
        long id = RoadShardStorage.computeFingerprint(cut);
        try {
            RoadShardStorage.addRoads(level, List.of(cut));
            for (var pos : List.of(chunk, next)) {
                if (PathFeature.replayLoadedChunk(level, pos, 41) != PathFeature.LoadedPlacement.PLACED
                        || !RoadConstructionLedger.isComplete(level, pos, id)) helper.fail("路堑两个区块都应铺设并结案");
            }
            var lowStep = level.getBlockState(start.east(9));
            if (!lowStep.is(Blocks.STONE_BRICK_SLAB) || lowStep.getValue(SlabBlock.TYPE) != SlabType.BOTTOM
                    || !level.getBlockState(start.east(10)).is(Blocks.STONE_BRICKS)) {
                helper.fail("原隧道段应出现连续的底半砖到整砖缓坡");
            }
        } finally {
            RoadShardStorage.deleteRoad(level, id);
        }
        helper.succeed();
    }

    private static RoadData road(BlockPos start, BlockPos end, boolean tunnel) {
        var stations = new ArrayList<RoadSegmentPlacement>();
        var profile = new ArrayList<Integer>();
        for (int i = 0; i <= 22; i++) {
            var center = start.east(i).above(i >= 10 ? 1 : 0);
            stations.add(new RoadSegmentPlacement(center, List.of(center.north(), center, center.south())));
            profile.add(center.getY());
        }
        var spans = tunnel ? List.of(new RoadSpan(start.east(3), start.east(19).above(), SpanType.TUNNEL)) : List.<RoadSpan>of();
        return new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), stations, spans, profile,
                PlanningUtils.pos2dKey(start), PlanningUtils.pos2dKey(end));
    }
}
