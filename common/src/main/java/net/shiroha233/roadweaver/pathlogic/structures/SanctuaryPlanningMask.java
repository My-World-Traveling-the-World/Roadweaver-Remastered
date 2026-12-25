/* 文件职责：在单次规划作用域内按实际群系列避让圣域，不生成或加载区块。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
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
    private final Long2BooleanOpenHashMap columns = new Long2BooleanOpenHashMap();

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
                int sampleX = x;
                int sampleZ = z;
                if (columns.computeIfAbsent(CoordKeys.blockXz(x, z),
                        key -> source.contains(sampleX, sampleZ))) return true;
            }
        }
        return false;
    }
}
