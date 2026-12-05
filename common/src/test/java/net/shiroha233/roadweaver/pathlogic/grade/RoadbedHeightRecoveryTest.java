package net.shiroha233.roadweaver.pathlogic.grade;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RoadbedHeightRecoveryTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test void missingLowHeightmapChecksNearbyGroundButKeepsVoidAndFluidRefusals() {
        var reads = new ArrayList<BlockPos>();
        var world = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getHeight", "getMinBuildHeight" -> -64;
                    case "getMaxBuildHeight" -> 320;
                    case "getBlockState" -> {
                        var p = ((BlockPos) args[0]).immutable();
                        reads.add(p);
                        yield (p.getX() == 0 && p.getY() <= 111 || p.getX() == 3 && p.getY() >= 144
                                ? Blocks.STONE : p.getX() == 2 && p.getY() == 112 ? Blocks.WATER : Blocks.AIR)
                                .defaultBlockState();
                    }
                    default -> throw new AssertionError(method.getName());
                });
        var columns = List.of(new BlockPos(0, 0, 0), new BlockPos(1, 0, 0),
                new BlockPos(2, 0, 0), new BlockPos(3, 0, 0));
        assertArrayEquals(new int[]{112, -64, -64, -64},
                RoadConstructionSafety.sampleRoadbed(world, columns, new int[]{112, 112, 112, 112}),
                "缺省高度图不能掩盖已存在的路基，真实深空、流体和连续山体仍须拒建");
        assertTrue(reads.stream().allMatch(p -> p.getY() >= 103 && p.getY() <= 144),
                "异常高度复核只读取允许挖填附近的有限高度窗口");
    }
}
