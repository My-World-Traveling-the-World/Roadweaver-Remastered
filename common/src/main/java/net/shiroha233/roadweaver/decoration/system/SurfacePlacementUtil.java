/* 文件职责：读取单列路面下方材质，将表面铺装交给道路方块放置器。 */
package net.shiroha233.roadweaver.decoration.system;

import com.google.common.collect.MapMaker;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.util.RandomSource;
import net.shiroha233.roadweaver.config.ModConfig;
import net.shiroha233.roadweaver.core.model.RoadData;

import java.util.List;
import java.util.concurrent.ConcurrentMap;

/** 普通装饰入口使用配置净空，道路施工入口接收已确定的净空和洞身角色。 */
public final class SurfacePlacementUtil {
    /** 按原型块实例弱引用，生成结束后随块释放。同坐标重开世界、玩家后续改建均不命中。 */
    private static final ConcurrentMap<ChunkAccess, PavedVolume> PAVED = new MapMaker().weakKeys().makeMap();

    private SurfacePlacementUtil() {}

    /** 仅登记本块已读回的铺面与净空。邻块地物的落块范围可能越过生成中心边界。 */
    public static void protectPavement(WorldGenLevel world, BlockPos surface, int height) {
        if (!(world instanceof WorldGenRegion region)) return;
        ChunkAccess chunk = region.getChunk(surface);
        if (chunk.getPos().equals(region.getCenter())) protectPavement(chunk, surface, height);
    }

    static void protectPavement(ChunkAccess chunk, BlockPos surface, int height) {
        PAVED.computeIfAbsent(chunk, ignored -> new PavedVolume()).mark(surface, height);
    }

    /** 写入方已持有目标块，不为保护查询额外加载，本道路重试和同块交汇仍由施工器处理。 */
    public static boolean blocksNeighborFeature(ChunkPos origin, ChunkAccess target, BlockPos pos) {
        if (origin.equals(target.getPos())) return false;
        var volume = PAVED.get(target);
        return volume != null && volume.contains(pos);
    }

    /** 各层单独记格，保留上下层道路之间的地层和洞顶。并行地物查询只锁本块。 */
    private static final class PavedVolume {
        private final LongOpenHashSet cells = new LongOpenHashSet();

        synchronized void mark(BlockPos surface, int height) {
            for (int dy = -1; dy < height; dy++) {
                cells.add(BlockPos.asLong(surface.getX(), surface.getY() + dy, surface.getZ()));
            }
        }

        synchronized boolean contains(BlockPos pos) {
            return cells.contains(pos.asLong());
        }
    }

    /** 自然模式当前铺装概率为一，仍消费一次概率随机数，保留后续装饰的随机序列。 */
    public static void placeOnSurface(WorldGenLevel world, BlockPos placePos, List<BlockState> material, int roadType, RandomSource random, ModConfig cfg) {
        double naturalBlockChance = 1.0;
        BlockPos surfacePos = placePos;
        BlockPos belowTop = surfacePos.below();
        BlockState blockStateAtPos = world.getBlockState(belowTop);
        boolean doPlace = (roadType == 0) || random.nextDouble() < naturalBlockChance;
        if (doPlace) {
            RoadBlockPlacer.placeRoadBlock(world, blockStateAtPos, surfacePos, material, random, cfg);
        } else {
            AboveColumnClearer.clearAboveColumn(world, surfacePos, cfg);
        }
    }

    public static void placeRoadBlock(WorldGenLevel world, BlockState blockBelow, BlockPos surfacePos, List<BlockState> materials, RandomSource random, ModConfig cfg) {
        RoadBlockPlacer.placeRoadBlock(world, blockBelow, surfacePos, materials, random, cfg);
    }

    public static void clearAboveColumn(WorldGenLevel world, BlockPos surfacePos, ModConfig cfg) {
        AboveColumnClearer.clearAboveColumn(world, surfacePos, cfg);
    }

    public static void placeOnSurface(WorldGenLevel world, BlockPos placePos, List<BlockState> material,
            int roadType, RandomSource random, ModConfig cfg, RoadData road, int clearHeight) {
        placeOnSurface(world, placePos, material, roadType, random, cfg, road, clearHeight, false);
    }

    public static void placeOnSurface(WorldGenLevel world, BlockPos placePos, List<BlockState> material,
            int roadType, RandomSource random, ModConfig cfg, RoadData road, int clearHeight,
            boolean stabilizeFallingCap) {
        placeOnSurface(world, placePos, material, roadType, random, cfg, road, clearHeight,
                stabilizeFallingCap, false);
    }

    /**
     * 已确定的道路施工列直接铺装。路型保留在公开入口中，实际材质已由调用方选定。
     * 洞身仅清指定净空，地表与洞口的凸起处理由放置器继续判断。
     */
    public static void placeOnSurface(WorldGenLevel world, BlockPos placePos, List<BlockState> material,
            int roadType, RandomSource random, ModConfig cfg, RoadData road, int clearHeight,
            boolean stabilizeFallingCap, boolean tunnelBody) {
        placeOnSurface(world, placePos, material, random,
                new AboveColumnClearer.PavingClearance(cfg, road, clearHeight, stabilizeFallingCap, tunnelBody));
    }

    /** 正式施工逐列读取现有路基，整站共用同一份净空设置。 */
    public static void placeOnSurface(WorldGenLevel world, BlockPos placePos, List<BlockState> material,
            RandomSource random, AboveColumnClearer.PavingClearance clearance) {
        RoadBlockPlacer.placePavement(world, world.getBlockState(placePos.below()), placePos,
                material, random, clearance);
    }
}
