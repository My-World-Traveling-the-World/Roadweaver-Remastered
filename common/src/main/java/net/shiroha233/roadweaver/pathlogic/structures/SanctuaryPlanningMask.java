/* 文件职责：在单次规划作用域内按两座巨构的生效范围和旧版群系列避让，不生成或加载区块。 */
package net.shiroha233.roadweaver.pathlogic.structures;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.compat.SanctuaryRoadGuard;
import net.shiroha233.roadweaver.core.model.CoordKeys;
import net.shiroha233.roadweaver.core.model.RoadSegmentPlacement;

/** 圆形保护精确到方块。仅旧版群系回退使用四格采样网格，退出规划后随作用域释放。 */
final class SanctuaryPlanningMask {
    static final ThreadLocal<SanctuaryPlanningMask> ACTIVE = new ThreadLocal<>();
    @FunctionalInterface
    interface BiomeColumns { boolean contains(int quartX, int quartZ); }

    private final BiomeColumns source;
    private final ServerLevel level;
    private final SanctuaryRoadGuard bounds;
    // 粗搜沿网格连续访问。每页覆盖 32×32 个群系列，每列一字节，零值表示尚未取样。
    private static final int PAGE_SHIFT = 5;
    private static final int PAGE_MASK = (1 << PAGE_SHIFT) - 1;
    private static final byte CLEAR = 1;
    private static final byte PROTECTED = 2;
    private final Long2ObjectOpenHashMap<byte[]> pages;
    private long lastPageKey;
    private byte[] lastPage;

    SanctuaryPlanningMask(BiomeColumns source) {
        this(null, SanctuaryRoadGuard.forLevel(null), source);
    }

    private SanctuaryPlanningMask(ServerLevel level, SanctuaryRoadGuard bounds, BiomeColumns source) {
        this.level = level;
        this.bounds = bounds;
        this.source = source;
        this.pages = source == null ? null : new Long2ObjectOpenHashMap<>();
    }

    static SanctuaryPlanningMask forLevel(ServerLevel level) {
        if (level == null) return null;
        var parent = ACTIVE.get();
        if (parent != null && parent.level == level) return parent;
        var bounds = SanctuaryRoadGuard.forLevel(level);
        if (!bounds.needsBiomes()) return bounds.hasBounds() ? new SanctuaryPlanningMask(level, bounds, null) : null;
        var chunks = level.getChunkSource();
        var biomes = chunks.getGenerator().getBiomeSource();
        var sampler = chunks.getGeneratorState().randomState().sampler();
        int quartY = level.getSeaLevel() >> 2;
        return new SanctuaryPlanningMask(level, bounds,
                (x, z) -> bounds.protectsBiome(biomes.getNoiseBiome(x, quartY, z, sampler)));
    }

    static boolean blocks(BlockPos position, int radius) {
        var active = ACTIVE.get();
        return active != null && position != null && active.intersects(position, Math.max(0, radius));
    }

    /** 平滑和栅格化后路肩可以不对称，直接查实际列，避免重复扩宽。 */
    boolean hits(RoadSegmentPlacement segment) {
        if (segment == null) return false;
        if (segment.positions() == null || segment.positions().isEmpty()) {
            return segment.middlePos() != null && intersects(segment.middlePos(), 0);
        }
        for (var column : segment.positions()) {
            if (column != null && intersects(column, 0)) return true;
        }
        return false;
    }

    /** 道路外包矩形只供排除。旧版群系没有可靠边界，仍须逐格核实。 */
    boolean mayIntersectEdge(BlockPos from, BlockPos to, long radius) {
        return source != null || bounds.intersects(
                Math.min(from.getX(), to.getX()) - radius, Math.min(from.getZ(), to.getZ()) - radius,
                Math.max(from.getX(), to.getX()) + radius, Math.max(from.getZ(), to.getZ()) + radius);
    }

    boolean intersects(BlockPos position, int radius) {
        long blockX = position.getX(), blockZ = position.getZ();
        if (bounds.intersects(blockX - radius, blockZ - radius, blockX + radius, blockZ + radius)) return true;
        if (source == null) return false;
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
