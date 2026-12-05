/* 文件职责：验收连续升降的长弯桥在跨区块模板施工后仍按半格走通。 */
package net.shiroha233.roadweaver.gametest;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.ChunkPos;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import net.shiroha233.roadweaver.pathlogic.PathFeature;
import net.shiroha233.roadweaver.pathlogic.bridge.BridgeSegment;
import net.shiroha233.roadweaver.persistence.RoadConstructionLedger;
import net.shiroha233.roadweaver.persistence.sharded.RoadShardStorage;
import net.shiroha233.roadweaver.postprocess.PathPostProcessor;

public final class BridgeGradeGameTest implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 400)
    public void risingAndFallingTemplateBridgeKeepsHalfBlockGradesAcrossChunks(GameTestHelper helper) {
        var level = helper.getLevel();
        var start = helper.absolutePos(BlockPos.ZERO).offset(26144, 0, -26144).atY(level.getSeaLevel() + 48);
        int length = 112;
        var centers = IntStream.rangeClosed(0, length).mapToObj(start::east).toList();
        var heights = IntStream.rangeClosed(0, length)
                .map(i -> start.getY() + Math.min(i, length - i) / 2).boxed().toList();
        var road = new RoadData(5, 0, List.of(), List.of(), PathPostProcessor.rasterizeStations(centers, 5),
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.BRIDGE)), heights, 2091L, 2092L);
        long fingerprint = RoadShardStorage.computeFingerprint(road);
        boolean[] mask = new boolean[centers.size()];
        java.util.Arrays.fill(mask, true);
        var bridge = new BridgeSegment(mask, road.roadSegmentList(), heights.stream().mapToInt(Integer::intValue).toArray());
        var mapped = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < centers.size(); i++) {
            var line = bridge.getLine(i);
            mapped.add(new RoadSegmentPlacement(line.mapRoadPosition(centers.get(i).atY(heights.get(i))),
                    line.mapRoadPositions(road.roadSegmentList().get(i).positions())));
        }
        var actualFootprint = new RoadData(road.width(), road.roadType(), road.materials(), road.slabMaterials(),
                mapped, List.of(), heights, road.ownerA2dKey(), road.ownerB2dKey());
        try {
            var chunks = RoadShardStorage.addRoads(level, List.of(road));
            for (long key : chunks) {
                var chunk = new ChunkPos(key);
                level.getChunk(chunk.x, chunk.z);
            }
            // 从远岸倒序建，再验证中段的每次升降，覆盖施工顺序和模板重复投影。
            for (long key : chunks.stream().sorted().toList().reversed()) {
                var chunk = new ChunkPos(key);
                PathFeature.replayLoadedChunk(level, chunk, 41);
                helper.assertTrue(RoadConstructionLedger.isComplete(level, chunk, fingerprint), "坡桥区块未完工 " + chunk);
            }
            helper.assertTrue(RoadWalkability.canWalk(level, List.of(actualFootprint),
                    mapped.getFirst().middlePos(), mapped.getLast().middlePos()), "连续升降长弯桥须按实块半格走到对岸");
        } finally {
            RoadShardStorage.deleteRoad(level, fingerprint);
        }
        helper.succeed();
    }
}
