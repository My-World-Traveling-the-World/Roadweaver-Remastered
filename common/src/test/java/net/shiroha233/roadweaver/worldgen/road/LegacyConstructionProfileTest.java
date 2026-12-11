/* 文件职责：直接传入缺target_y的兼容施工只生成本次共享剖面，不迁移或重发存档。 */
package net.shiroha233.roadweaver.worldgen.road;

import net.shiroha233.roadweaver.worldgen.road.PathFeature;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LegacyConstructionProfileTest {
    @Test void persistedRoadKeepsItsInstanceAndNeverReadsAnotherHeight() {
        var road = road(List.of(70, 70, 70, 70, 70));
        assertSame(road, RoadSliceConstruction.constructionProfile(road, new ModConfig(), 4,
                (x, z) -> { throw new AssertionError("定稿剖面不能再取高"); }));
    }

    @Test void missingTargetsBecomeOneCompleteProfileWithoutChangingOwnershipSpansOrFlags() {
        var road = road(List.of());
        var cfg = new ModConfig();
        var first = RoadSliceConstruction.constructionProfile(road, cfg, 1, (x, z) -> 70);
        var reentered = RoadSliceConstruction.constructionProfile(road, cfg, 1, (x, z) -> 70);
        assertEquals(List.of(70, 70, 70, 70, 70), first.targetY());
        assertEquals(first, reentered);
        assertEquals(road.roadSegmentList(), first.roadSegmentList());
        assertEquals(road.spans(), first.spans());
        assertEquals(road.materials(), first.materials());
        assertEquals(road.slabMaterials(), first.slabMaterials());
        assertEquals(road.ownerA2dKey(), first.ownerA2dKey());
        assertEquals(road.ownerB2dKey(), first.ownerB2dKey());
        assertTrue(road.targetY().isEmpty(), "原切片与存档输入保持原值，本次兼容剖面不触发发布");
    }

    private static RoadData road(List<Integer> target) {
        var centers = java.util.stream.IntStream.range(14, 19).mapToObj(x -> new BlockPos(x, 70, 4)).toList();
        var segments = centers.stream().map(p -> new RoadSegmentPlacement(p,
                List.of(p.atY(0), p.south().atY(0)), true, 1)).toList();
        return new RoadData(3, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()),
                List.of(Blocks.STONE_BRICK_SLAB.defaultBlockState()), segments,
                List.of(new RoadSpan(centers.getFirst(), centers.getLast(), SpanType.TUNNEL)), target, 11, 12);
    }
}
