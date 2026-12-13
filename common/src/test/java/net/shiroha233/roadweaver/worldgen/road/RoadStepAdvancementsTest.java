/* 文件职责：核对玩家脚下的真实铺装、高程和保护缺口。 */
package net.shiroha233.roadweaver.worldgen.road;

import java.lang.reflect.Proxy;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.shiroha233.roadweaver.core.model.RoadData;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;
import net.shiroha233.roadweaver.core.model.RoadSpan;
import net.shiroha233.roadweaver.core.model.SpanType;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RoadStepAdvancementsTest {
    @Test
    void onlyMatchingPavementUnderfootCounts() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var foot = new BlockPos(1, 63, 1);
        var center = foot.above();
        var level = (WorldGenLevel) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getBlockState")) return Blocks.STONE_BRICKS.defaultBlockState();
                    throw new AssertionError(method);
                });
        var slice = slice(center, List.of());
        assertTrue(RoadStepAdvancements.matches(level, slice, foot));
        assertFalse(RoadStepAdvancements.matches(level, slice, foot.above()));
        assertFalse(RoadStepAdvancements.matches(level, slice, foot.below(8)));
        assertFalse(RoadStepAdvancements.matches(level, slice, foot.east()));
        var gap = new RoadSpan(center, center, SpanType.PROTECTED_GAP);
        assertFalse(RoadStepAdvancements.matches(level, slice(center, List.of(gap)), foot));
    }

    private static RoadChunkSlice slice(BlockPos center, List<RoadSpan> spans) {
        var station = new RoadSegmentPlacement(center, List.of(center.atY(0)));
        var road = new RoadData(1, 0, List.of(Blocks.STONE_BRICKS.defaultBlockState()), List.of(),
                List.of(station), spans, List.of(center.getY()), 1, 2);
        return new RoadChunkSlice(road, new ChunkPos(center), new int[]{0}, new int[0]);
    }
}
