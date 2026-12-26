/* 文件职责：在单次规划作用域内按实际群系列避让圣域，不生成或加载区块。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.core.model.CoordKeys;

/** 圣域按整列生效，缓存单位与群系的四格采样网格一致，退出规划后随作用域释放。 */
final class SanctuaryPlanningMask {
    static final ThreadLocal<SanctuaryPlanningMask> ACTIVE = new ThreadLocal<>();
    @FunctionalInterface
    interface BiomeColumns { boolean contains(int quartX, int quartZ); }

    private final BiomeColumns source;
    private final ServerLevel level;
    // 粗搜沿网格连续访问。每页覆盖 32×32 个群系列，每列一字节，零值表示尚未取样。
    private static final int PAGE_SHIFT = 5;
    private static final int PAGE_MASK = (1 << PAGE_SHIFT) - 1;
    private static final byte CLEAR = 1;
    private static final byte PROTECTED = 2;
    private final Long2ObjectOpenHashMap<byte[]> pages = new Long2ObjectOpenHashMap<>();
    private long lastPageKey;
    private byte[] lastPage;

    SanctuaryPlanningMask(BiomeColumns source) {
        this(null, source);
    }

    private SanctuaryPlanningMask(ServerLevel level, BiomeColumns source) {
        this.level = level;
        this.source = source;
    }

    static SanctuaryPlanningMask forLevel(ServerLevel level) {
        if (level == null || !FabricLoader.getInstance().isModLoaded("plaincraft_erdtree_sanctuary")) return null;
        var parent = ACTIVE.get();
        if (parent != null && parent.level == level) return parent;
        var chunks = level.getChunkSource();
        var biomes = chunks.getGenerator().getBiomeSource();
        var sampler = chunks.getGeneratorState().randomState().sampler();
        int quartY = level.getSeaLevel() >> 2;
        return new SanctuaryPlanningMask(level, (x, z) -> biomes.getNoiseBiome(x, quartY, z, sampler)
                .unwrapKey().map(key -> "plaincraft_erdtree_sanctuary"
                        .equals(key.location().getNamespace())).orElse(false));
    }

    static boolean blocks(BlockPos position, int radius) {
        var active = ACTIVE.get();
        return active != null && position != null && active.intersects(position, Math.max(0, radius));
    }

    private boolean intersects(BlockPos position, int radius) {
        for (int x = (position.getX() - radius) >> 2; x <= (position.getX() + radius) >> 2; x++) {
            for (int z = (position.getZ() - radius) >> 2; z <= (position.getZ() + radius) >> 2; z++) {
                long key = CoordKeys.blockXz(x >> PAGE_SHIFT, z >> PAGE_SHIFT);
                if (lastPage == null || key != lastPageKey) {
                    lastPage = pages.computeIfAbsent(key, ignored -> new byte[1 << (2 * PAGE_SHIFT)]);
                    lastPageKey = key;
                }
                int index = ((x & PAGE_MASK) << PAGE_SHIFT) | (z & PAGE_MASK);
                var page = lastPage;
                if (page[index] == 0) page[index] = source.contains(x, z) ? PROTECTED : CLEAR;
                if (page[index] == PROTECTED) return true;
            }
        }
        return false;
    }
}
