/* 文件职责：验证净空实际清理按逐体素保护，并保留保护范围外的通行空间。 */
package net.shiroha233.roadweaver.decoration.system;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class AboveColumnWallProtectionTest {
    @ParameterizedTest
    @ValueSource(ints = {-32, 64, 200})
    void upperWallCellsSurviveWhileOtherNetCellsAreCleared(int y) {
        var site = new Site();
        var surface = new BlockPos(-17, y, 15);
        var protectedCell = surface.above(2);
        assertEquals(4, AboveColumnClearer.clearNetCells(site.world(), surface,
                AboveColumnClearer.clearExtent(true, 5), protectedCell::equals));
        assertFalse(site.state(protectedCell).isAir());
        assertFalse(site.writes.containsKey(protectedCell));
        for (int dy : new int[]{0, 1, 3, 4}) assertTrue(site.state(surface.above(dy)).isAir());
        assertFalse(site.state(surface.below()).isAir());
        assertFalse(site.state(surface.above(5)).isAir(), "洞顶继续保留");
    }

    @Test
    void protectionPublishedDuringClearingIsCheckedAtTheNextWrite() {
        var site = new Site();
        var published = new AtomicBoolean();
        site.afterWrite = () -> published.set(true);
        var surface = new BlockPos(0, 64, 0);
        var protectedCell = surface.above();
        assertEquals(2, AboveColumnClearer.clearNetCells(site.world(), surface,
                AboveColumnClearer.clearExtent(false, 3), pos -> published.get() && pos.equals(protectedCell)));
        assertTrue(site.state(surface).isAir());
        assertFalse(site.state(protectedCell).isAir());
        assertTrue(site.state(surface.above(2)).isAir());
    }

    private static final class Site {
        final Map<BlockPos, BlockState> writes = new HashMap<>();
        Runnable afterWrite = () -> {};

        BlockState state(BlockPos position) {
            return writes.getOrDefault(position, Blocks.STONE.defaultBlockState());
        }

        WorldGenLevel world() {
            return (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
                    new Class<?>[]{WorldGenLevel.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getBlockState" -> state((BlockPos) args[0]);
                        case "setBlock" -> {
                            writes.put(((BlockPos) args[0]).immutable(), (BlockState) args[1]);
                            afterWrite.run();
                            yield true;
                        }
                        default -> throw new AssertionError("未声明的世界访问 " + method.getName());
                    });
        }
    }
}
