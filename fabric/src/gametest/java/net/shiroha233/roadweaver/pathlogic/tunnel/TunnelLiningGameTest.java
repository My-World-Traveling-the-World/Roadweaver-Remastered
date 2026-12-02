/* 文件职责：用实际存档的弯道断面复测石砖衬砌和洞内净空。 */
package net.shiroha233.roadweaver.pathlogic.tunnel;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;

import java.util.ArrayList;
import java.util.List;

public final class TunnelLiningGameTest implements FabricGameTest {
    // 从同种子 0.9.173 存档提取站 345..359，以第 349 站为坐标原点。
    private static final int[][] CENTERS = {
        {0, 2, -4}, {0, 1, -3}, {0, 1, -2}, {0, 0, -1}, {0, 0, 0}, {0, -1, 1},
        {0, -1, 2}, {0, -2, 3}, {1, -2, 3}, {1, -3, 4}, {3, -3, 4},
        {4, -4, 3}, {6, -4, 5}, {8, -5, 7}, {10, -5, 9}
    };
    private static final int[][] TURN_FOOTPRINTS = {
        {-2,0, -1,0, 0,-1, 0,0, 1,-1, 1,0, 2,0},
        {-2,0, -1,0, -2,1, 0,-1, 0,0, -1,1, 1,0, 0,1, -1,2},
        {0,-1, 1,-2, 0,0, 1,-1, 0,1, 1,0},
        {0,2, -2,1, -1,0, -1,1, 0,0, 0,1, 1,0, -1,2},
        {-1,1, 0,0, -1,2, 0,1, 0,2, 1,1, -1,-2, 0,-2, -1,-1, -1,0, 0,-1},
        {0,0, 1,-1, 0,1, 1,0, 2,-1, -1,-2, -1,-1, 0,-2, -1,0, 0,-1, 1,-2},
        {-1,-1, 0,-2, -2,0, -2,1, -1,0, 0,-1, 1,-2, -1,1, 0,0, 1,-1, -1,2, 0,1, 1,0, 2,-1},
        {-2,0, -1,-1, 0,-2, -1,0, 0,-1, -2,1, 1,-2, -1,1, 0,0, 1,-1, -1,2, 0,1, 1,0, 2,-1}
    };

    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void turningLiningPreservesRealTunnelHeadroom(GameTestHelper helper) {
        var level = helper.getLevel();
        // 人工岩壳会改变区块高度图，需要与同批施工用例隔开。
        var chunk = new ChunkPos(helper.absolutePos(BlockPos.ZERO).offset(512, 0, 512));
        int x = chunk.getMinBlockX() + 8;
        int z = chunk.getMinBlockZ() + 8;
        BlockPos origin = new BlockPos(x, level.getMinBuildHeight() + 40, z);
        var centers = new ArrayList<BlockPos>();
        var segments = new ArrayList<RoadSegmentPlacement>();
        for (int i = 0; i < CENTERS.length; i++) {
            var offset = CENTERS[i];
            BlockPos center = origin.offset(offset[0], offset[1], offset[2]);
            centers.add(center);
            var offsetPairs = i < 6 ? new int[]{-2,0, -1,0, 0,0, 1,0, 2,0}
                    : TURN_FOOTPRINTS[Math.min(i - 6, TURN_FOOTPRINTS.length - 1)];
            var columns = new ArrayList<BlockPos>();
            for (int j = 0; j < offsetPairs.length; j += 2) {
                columns.add(center.offset(offsetPairs[j], 0, offsetPairs[j + 1]));
            }
            segments.add(new RoadSegmentPlacement(center, columns));
        }
        var profile = centers.stream().map(BlockPos::getY).toList();
        var span = new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL);
        var pavement = Blocks.POLISHED_ANDESITE.defaultBlockState();
        var road = new RoadData(5, 0, List.of(pavement), List.of(), segments, List.of(span), profile, 31L, 42L);
        int[] heights = profile.stream().mapToInt(Integer::intValue).toArray();

        for (boolean reverse : new boolean[]{false, true}) {
            // 超平坦的原始地面很低。在有效世界高度布置实档已确认的封闭断面和可开凿石壳。
            for (var block : BlockPos.betweenClosed(origin.offset(-6, -7, -7), origin.offset(15, 10, 14))) {
                level.setBlock(block, Blocks.STONE.defaultBlockState(), 2);
            }
            for (int i : List.of(4, 6, 8)) {
                // 铺路已把中心顶面清到地板，随后衬砌不得把已交付的净空和地板盖掉。
                level.setBlock(centers.get(i).below(), pavement, 2);
                level.setBlock(centers.get(i), Blocks.AIR.defaultBlockState(), 2);
            }
            for (int k = 1; k < CENTERS.length - 1; k++) {
                int index = reverse ? CENTERS.length - 1 - k : k;
                var section = PlannedSectionBuilder.plannedSection(segments.get(index), index, centers, heights, 0);
                RoadTunnelBuilder.apply(level, new TunnelPlan(section.interior(), section.walls(), null,
                        false, road, false, false, false, false, false));
            }
            for (int i : List.of(4, 6, 8)) {
                BlockPos center = centers.get(i);
                if (!level.getBlockState(center.below()).is(Blocks.POLISHED_ANDESITE)) {
                    helper.fail("弯道地板被改写，站 " + (345 + i));
                }
                for (int head = 0; head < 3; head++) {
                    if (!level.getBlockState(center.above(head)).isAir()) {
                        helper.fail("侧墙堵住通行净空，站 " + (345 + i) + " 高度偏移 " + head);
                    }
                }
            }
            if (!level.getBlockState(origin.west(4)).is(Blocks.STONE_BRICKS)
                    || !level.getBlockState(origin.above(RoadTunnelBuilder.roofOffset())).is(Blocks.STONE_BRICKS)) {
                helper.fail("直线段必须保留侧墙与洞顶");
            }
        }
        helper.succeed();
    }
}
