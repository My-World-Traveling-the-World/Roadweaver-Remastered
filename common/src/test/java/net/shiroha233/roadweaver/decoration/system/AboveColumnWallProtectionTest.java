/* 文件职责：验证净空实际清理按逐体素保护，并保留保护范围外的通行空间。 */
package net.shiroha233.roadweaver.decoration.system;

import com.mojang.serialization.Lifecycle;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class AboveColumnWallProtectionTest {
    @Test
    void onlyForeignFeaturesHittingActualPavementOrHeadroomAreBlocked() {
        var surface = new BlockPos(-1745, 70, 392);
        var owner = new ChunkPos(surface);
        var neighbor = new ChunkPos(surface.east());
        var bounds = LevelHeightAccessor.create(-64, 384);
        var biomes = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        var plains = VanillaRegistries.createLookup().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
        biomes.register(Biomes.PLAINS, plains.value(), RegistrationInfo.BUILT_IN);
        biomes.freeze();
        var chunk = new ProtoChunk(owner, UpgradeData.EMPTY, bounds, biomes, null);
        assertFalse(SurfacePlacementUtil.blocksNeighborFeature(neighbor, chunk, surface));
        SurfacePlacementUtil.protectPavement(chunk, surface, 5);
        SurfacePlacementUtil.protectPavement(chunk, surface.below(10), 4);
        for (int dy = -1; dy < 5; dy++) {
            var pos = surface.above(dy);
            assertTrue(SurfacePlacementUtil.blocksNeighborFeature(neighbor, chunk, pos));
            assertFalse(SurfacePlacementUtil.blocksNeighborFeature(owner, chunk, pos), "本块重试仍可落块");
        }
        assertTrue(SurfacePlacementUtil.blocksNeighborFeature(neighbor, chunk, surface.below(10)));
        assertFalse(SurfacePlacementUtil.blocksNeighborFeature(neighbor, chunk, surface.below(2)));
        assertFalse(SurfacePlacementUtil.blocksNeighborFeature(neighbor, chunk, surface.above(5)));
        assertFalse(SurfacePlacementUtil.blocksNeighborFeature(neighbor, chunk, surface.west()));
        var reloaded = new ProtoChunk(owner, UpgradeData.EMPTY, bounds, biomes, null);
        assertFalse(SurfacePlacementUtil.blocksNeighborFeature(neighbor, reloaded, surface));
    }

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
